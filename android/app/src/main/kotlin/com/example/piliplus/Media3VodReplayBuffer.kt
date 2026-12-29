package com.example.piliplus

/** Bounded HTTP payload storage, independent of Media3's sample allocator. */
internal class Media3VodReplayBuffer(val budgetBytes: Int) {
    private companion object {
        const val PAGE_BYTES = 16 * 1024
    }

    private data class Key(val resource: Any, val page: Long)

    private class Page(val bytes: ByteArray, var start: Int, var end: Int)

    data class Snapshot(val historyBytes: Int, val stagingBytes: Int, val pooledBytes: Int, val readBytes: Long)

    private val pageBytes = minOf(budgetBytes, PAGE_BYTES)
    private val maxPages = budgetBytes / pageBytes
    private val history = LinkedHashMap<Key, Page>(16, 0.75f, true)
    private val staging = LinkedHashMap<Key, Page>(16, 0.75f, true)
    private val reusablePages = ArrayDeque<ByteArray>()
    private val boundaries = mutableMapOf<Any, Long>()
    private var closed = false
    private var hitBytes = 0L

    @Volatile var playbackPositionUs = 0L

    @Synchronized
    fun contains(resource: Any, position: Long): Boolean {
        val key = Key(resource, position / pageBytes)
        val page = history[key] ?: staging[key] ?: return false
        return (position % pageBytes).toInt() in page.start until page.end
    }

    @Synchronized
    fun read(resource: Any, position: Long, target: ByteArray, offset: Int, length: Int): Int {
        val key = Key(resource, position / pageBytes)
        val page = history[key] ?: staging[key] ?: return 0
        val start = (position % pageBytes).toInt()
        if (start < page.start || start >= page.end) return 0
        val count = minOf(length, page.end - start)
        page.bytes.copyInto(target, offset, start, start + count)
        hitBytes += count
        return count
    }

    @Synchronized
    fun write(resource: Any, position: Long, source: ByteArray, offset: Int, length: Int, playheadByte: Long) {
        if (closed) return
        // Align the boundary down so a page that straddles it stays in staging.
        val boundary = playheadByte / pageBytes
        val previous = boundaries.put(resource, boundary)
        if (previous != null && boundary > previous) {
            movePages(staging, history, resource) { it < boundary }
        } else if (previous != null && boundary < previous) {
            movePages(history, staging, resource) { it >= boundary }
        }
        var copied = 0
        while (copied < length) {
            val absolute = position + copied
            val key = Key(resource, absolute / pageBytes)
            val start = (absolute % pageBytes).toInt()
            val count = minOf(length - copied, pageBytes - start)
            val end = start + count
            val pool = if (key.page < boundary) history else staging
            val page = pool[key] ?: addPage(pool, key, start)
            if (end < page.start || start > page.end) {
                // Never claim that an unwritten gap in the page can be replayed.
                page.start = start
                page.end = end
            } else {
                page.start = minOf(page.start, start)
                page.end = maxOf(page.end, end)
            }
            source.copyInto(page.bytes, start, offset + copied, offset + copied + count)
            copied += count
        }
    }

    private inline fun movePages(
        from: LinkedHashMap<Key, Page>, to: LinkedHashMap<Key, Page>, resource: Any,
        shouldMove: (Long) -> Boolean,
    ) {
        val iterator = from.entries.iterator()
        while (iterator.hasNext()) {
            val (key, page) = iterator.next()
            if (key.resource !== resource || !shouldMove(key.page)) continue
            iterator.remove()
            if (to.size == maxPages) reusablePages.addLast(removeOldest(to).bytes)
            to[key] = page
        }
    }

    private fun addPage(pool: LinkedHashMap<Key, Page>, key: Key, start: Int): Page {
        val bytes = when {
            pool.size == maxPages -> removeOldest(pool).bytes
            reusablePages.isNotEmpty() -> reusablePages.removeFirst()
            else -> ByteArray(pageBytes)
        }
        return Page(bytes, start, start).also { pool[key] = it }
    }

    private fun removeOldest(pool: LinkedHashMap<Key, Page>): Page {
        val oldest = pool.entries.iterator()
        return oldest.next().value.also { oldest.remove() }
    }

    @Synchronized
    fun invalidate(resource: Any) {
        history.keys.removeAll { it.resource === resource }
        staging.keys.removeAll { it.resource === resource }
        boundaries.remove(resource)
    }

    @Synchronized
    fun snapshot() = Snapshot(
        history.size * pageBytes, staging.size * pageBytes, reusablePages.size * pageBytes, hitBytes,
    )

    @Synchronized
    fun close() {
        closed = true
        history.clear()
        staging.clear()
        reusablePages.clear()
        boundaries.clear()
    }
}
