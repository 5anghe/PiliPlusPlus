package com.example.piliplus

/** Bounded HTTP payload storage, independent of Media3's sample allocator. */
internal class Media3VodReplayBuffer(val budgetBytes: Int, streamCount: Int = 1) {
    private companion object {
        const val PAGE_BYTES = 16 * 1024
    }

    private class Page(val bytes: ByteArray, var start: Int, var end: Int)

    private class Stream(initialPositionUs: Long) {
        val history = LinkedHashMap<Long, Page>(16, 0.75f, true)
        val staging = LinkedHashMap<Long, Page>(16, 0.75f, true)
        val reusablePages = ArrayDeque<ByteArray>()
        var pendingPositionUs = initialPositionUs
    }

    data class PlaybackPosition(val currentUs: Long, val reachedUs: Long)

    data class Snapshot(
        val historyBytes: Int,
        val stagingBytes: Int,
        val pooledBytes: Int,
        val historyReadBytes: Long,
        val stagingReadBytes: Long,
    ) {
        val readBytes: Long get() = historyReadBytes + stagingReadBytes
    }

    // Each loader can reserve a contiguous range while opening HTTP. A sibling loader cannot evict it.
    private val streamCount = streamCount.also { require(it > 0 && budgetBytes >= it) }
    private val pageBytes = minOf(budgetBytes / streamCount, PAGE_BYTES)
    private val maxPages = budgetBytes / streamCount / pageBytes
    private val streams = mutableMapOf<Any, Stream>()
    private var playbackPositionUs = 0L
    private var closed = false
    private var historyReadBytes = 0L
    private var stagingReadBytes = 0L

    @Synchronized
    fun register(resource: Any) {
        check(!closed && streams.size < streamCount && resource !in streams)
        streams[resource] = Stream(playbackPositionUs)
    }

    @Synchronized
    fun updatePlaybackPosition(positionUs: Long) {
        playbackPositionUs = positionUs
        for (stream in streams.values) {
            // Preserve playback reached since the last loader operation, even if a seek follows.
            stream.pendingPositionUs = maxOf(stream.pendingPositionUs, positionUs)
        }
    }

    @Synchronized
    fun takePlaybackPosition(resource: Any): PlaybackPosition {
        val stream = streams[resource]
        val reachedUs = stream?.pendingPositionUs ?: playbackPositionUs
        stream?.pendingPositionUs = playbackPositionUs
        return PlaybackPosition(playbackPositionUs, reachedUs)
    }

    @Synchronized
    fun promote(resource: Any, playheadByte: Long) {
        val stream = streams[resource] ?: return
        val boundary = playheadByte / pageBytes
        val iterator = stream.staging.entries.iterator()
        while (iterator.hasNext()) {
            val (key, page) = iterator.next()
            if (key >= boundary) continue
            iterator.remove()
            if (stream.history.size == maxPages) stream.reusablePages.addLast(removeOldest(stream.history).bytes)
            stream.history[key] = page
        }
    }

    @Synchronized
    fun contiguousEnd(resource: Any, position: Long, limit: Long): Long {
        val stream = streams[resource] ?: return position
        var end = position
        while (end < limit) {
            val key = end / pageBytes
            val page = stream.history[key] ?: stream.staging[key] ?: break
            val start = (end % pageBytes).toInt()
            if (start !in page.start until page.end) break
            end += minOf((page.end - start).toLong(), limit - end)
        }
        return end
    }

    @Synchronized
    fun read(resource: Any, position: Long, target: ByteArray, offset: Int, length: Int): Int {
        val stream = streams[resource] ?: return 0
        val key = position / pageBytes
        val historyPage = stream.history[key]
        val page = historyPage ?: stream.staging[key] ?: return 0
        val start = (position % pageBytes).toInt()
        if (start !in page.start until page.end) return 0
        val count = minOf(length, page.end - start)
        page.bytes.copyInto(target, offset, start, start + count)
        if (historyPage != null) historyReadBytes += count else stagingReadBytes += count
        return count
    }

    @Synchronized
    fun write(resource: Any, position: Long, source: ByteArray, offset: Int, length: Int, playheadByte: Long) {
        val stream = streams[resource] ?: return
        // Keep previously played pages in history across backward seeks.
        val boundary = playheadByte / pageBytes
        var copied = 0
        while (copied < length) {
            val absolute = position + copied
            val key = absolute / pageBytes
            val start = (absolute % pageBytes).toInt()
            val count = minOf(length - copied, pageBytes - start)
            val end = start + count
            val pool = if (key < boundary) stream.history else stream.staging
            val page = stream.history[key] ?: stream.staging[key] ?: addPage(stream, pool, key, start)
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

    private fun addPage(stream: Stream, pool: LinkedHashMap<Long, Page>, key: Long, start: Int): Page {
        val bytes = when {
            pool.size == maxPages -> removeOldest(pool).bytes
            stream.reusablePages.isNotEmpty() -> stream.reusablePages.removeFirst()
            else -> ByteArray(pageBytes)
        }
        return Page(bytes, start, start).also { pool[key] = it }
    }

    private fun removeOldest(pool: LinkedHashMap<Long, Page>): Page {
        val oldest = pool.entries.iterator()
        return oldest.next().value.also { oldest.remove() }
    }

    @Synchronized
    fun invalidate(resource: Any) {
        val stream = streams[resource] ?: return
        stream.history.clear()
        stream.staging.clear()
        stream.reusablePages.clear()
    }

    @Synchronized
    fun snapshot() = Snapshot(
        streams.values.sumOf { it.history.size } * pageBytes,
        streams.values.sumOf { it.staging.size } * pageBytes,
        streams.values.sumOf { it.reusablePages.size } * pageBytes,
        historyReadBytes,
        stagingReadBytes,
    )

    @Synchronized
    fun close() {
        closed = true
        streams.clear()
        historyReadBytes = 0
        stagingReadBytes = 0
    }
}
