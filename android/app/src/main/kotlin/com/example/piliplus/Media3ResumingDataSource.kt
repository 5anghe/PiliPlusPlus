package com.example.piliplus

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.EOFException
import java.io.IOException
import java.net.HttpURLConnection

/** Keeps the extractor and its buffered samples alive across a change of network. */
internal class Media3ResumingDataSource(
    private val upstream: DataSource.Factory,
    private val epoch: () -> Long,
    private val bytesRead: (Int) -> Unit,
    private val onResumeFailure: (Long) -> Unit,
    private val boundaryNs: () -> Long = { Long.MAX_VALUE },
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var source: DataSource? = null
    private lateinit var original: DataSpec
    private var entity: Media3ResumeEntity? = null
    private var openedEpoch = 0L
    private var openedAtNs = 0L
    private var delivered = 0L
    private var expectedLength = C.LENGTH_UNSET.toLong()
    private var resumed = false
    internal val responseCode: Int get() = (source as? HttpDataSource)?.responseCode ?: -1

    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in listeners) {
            listeners.add(transferListener)
            source?.addTransferListener(transferListener)
        }
    }

    override fun open(dataSpec: DataSpec): Long {
        check(source == null)
        openedEpoch = epoch()
        openedAtNs = System.nanoTime()
        original = dataSpec
        delivered = 0
        resumed = false
        entity = null
        val initial = newSource()
        val opened = initial.open(dataSpec)
        if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET && dataSpec.httpBody == null &&
            initial is HttpDataSource
        ) {
            entity = Media3ResumeEntity.parse(
                initial.responseCode, initial.responseHeaders, dataSpec.position, dataSpec.length, opened,
            )
        }
        expectedLength = entity?.let { it.endExclusive - dataSpec.position } ?: opened
        return opened
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (delivered == expectedLength) return C.RESULT_END_OF_INPUT
        var oldError: IOException? = null
        while (true) {
            val target = epoch()
            if (target != openedEpoch) {
                if (openedAtNs >= boundaryNs()) {
                    openedEpoch = target
                    if (oldError != null) throw oldError
                    continue
                }
                try {
                    resume(target)
                } catch (error: IOException) {
                    oldError?.let(error::addSuppressed)
                    fail(target, error)
                }
                // Network selection may have changed again while open() blocked.
                continue
            }
            val count = try {
                val result = checkNotNull(source).read(buffer, offset, length)
                if (result == C.RESULT_END_OF_INPUT && delivered < expectedLength &&
                    (resumed || epoch() != openedEpoch)
                ) {
                    throw EOFException("Media3 response ended before the requested range")
                }
                result
            } catch (error: IOException) {
                if (Thread.currentThread().isInterrupted) throw error
                if (epoch() != openedEpoch) {
                    oldError = error
                    continue
                }
                if (resumed) fail(openedEpoch, error)
                throw error
            }
            if (count > 0) {
                delivered += count
                bytesRead(count)
            }
            return count
        }
    }

    private fun resume(target: Long) {
        val expected = entity ?: throw IOException("Media3 cannot verify the original HTTP entity")
        val remaining = expectedLength - delivered
        if (remaining <= 0) throw IOException("Media3 invalid resume position")
        val expectedUri = uri
        val request = original.subrange(delivered, remaining)
            .withIfRange(expected.etag)
        close()
        val next = newSource()
        next.addTransferListener(RequirePartialResponse)
        openedAtNs = System.nanoTime()
        val opened = next.open(request)
        if (next !is HttpDataSource || next.uri != expectedUri || next.responseCode != HttpURLConnection.HTTP_PARTIAL ||
            Media3ResumeEntity.parse(
                next.responseCode, next.responseHeaders, request.position, request.length, opened,
            ) != expected
        ) {
            throw IOException("Media3 resume response does not match the original range or entity")
        }
        openedEpoch = target
        resumed = true
    }

    private fun newSource(): DataSource = upstream.createDataSource().also { next ->
        source = next
        listeners.forEach(next::addTransferListener)
    }

    private fun fail(target: Long, error: IOException): Nothing {
        try {
            close()
        } catch (closeError: IOException) {
            error.addSuppressed(closeError)
        }
        if (!Thread.currentThread().isInterrupted && epoch() == target) onResumeFailure(target)
        throw error
    }

    override fun getUri(): Uri? = source?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders.orEmpty()

    override fun close() {
        val current = source
        source = null
        current?.close()
    }

    // DefaultHttpDataSource fires transferStarted before skipFully. Reject an ignored Range
    // here so open() cannot download and discard the entire prefix of a large video.
    private object RequirePartialResponse : TransferListener {
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            if (source !is HttpDataSource || source.responseCode != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("Media3 server ignored the resume Range")
            }
        }

        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    }
}

internal fun DataSpec.withIfRange(etag: String): DataSpec = withRequestHeaders(
    httpRequestHeaders.filterKeys { !it.equals("If-Range", ignoreCase = true) } + ("If-Range" to etag),
)
/** Byte range validated against the actual HTTP response and the DataSource's open length. */
internal data class Media3HttpRange(
    val total: Long,
    val endExclusive: Long,
    val strongEtag: String?,
) {
    companion object {
        private val strongTag = Regex("\"[!#-~\\x80-\\xff]*\"")
        private val contentRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        private val unsatisfiedRange = Regex("bytes \\*/([0-9]+)", RegexOption.IGNORE_CASE)

        fun confirmsEof(
            headers: Map<String, List<String>>,
            previousHeaders: Map<String, List<String>>,
            position: Long,
        ): Boolean {
            val total = headers.singleHeader("Content-Range")?.let(unsatisfiedRange::matchEntire)
                ?.groupValues?.get(1)?.toLongOrNull()
            if (total != position) return false
            val previousTag = previousHeaders.singleHeader("ETag")
            val actualTag = headers.singleHeader("ETag")
            return actualTag == null || strongTag.matches(actualTag.removePrefix("W/")) &&
                (previousTag == null || actualTag == previousTag)
        }

        fun parse(
            code: Int,
            headers: Map<String, List<String>>,
            position: Long,
            length: Long,
            opened: Long,
        ): Media3HttpRange? {
            val tag = headers.singleHeader("ETag")?.takeIf(strongTag::matches)
            if (headers.singleHeader("Content-Encoding")?.equals("identity", ignoreCase = true) == false) return null

            val size = headers.singleHeader("Content-Length")?.let { it.toLongOrNull() ?: return null }
            val range = headers.singleHeader("Content-Range")
            val bounded = length != C.LENGTH_UNSET.toLong()
            val total = when (code) {
                HttpURLConnection.HTTP_OK -> {
                    if (range != null || size == null || position >= size ||
                        (bounded && length > size - position)
                    ) return null
                    size
                }
                HttpURLConnection.HTTP_PARTIAL -> {
                    val fields = contentRange.matchEntire(range ?: return null)?.groupValues ?: return null
                    val start = fields[1].toLongOrNull() ?: return null
                    val end = fields[2].toLongOrNull() ?: return null
                    val total = fields[3].toLongOrNull() ?: return null
                    if (start != position || end < start || end >= total ||
                        end - start + 1 != (if (bounded) length else total - start) ||
                        (size != null && size != end - start + 1)
                    ) return null
                    total
                }
                else -> return null
            }
            val requested = if (bounded) length else total - position
            if (opened != C.LENGTH_UNSET.toLong() && opened != requested) return null
            return Media3HttpRange(total, position + requested, tag)
        }
    }
}

private fun Map<String, List<String>>.singleHeader(name: String): String? {
    val matches = entries.filter { it.key.equals(name, ignoreCase = true) }
    if (matches.isEmpty()) return null
    return matches.singleOrNull()?.value?.singleOrNull()?.trim() ?: ""
}

/** Only a strong validator can establish byte-for-byte identity for a network handover. */
internal data class Media3ResumeEntity(val etag: String, val total: Long, val endExclusive: Long) {
    companion object {
        fun parse(
            code: Int,
            headers: Map<String, List<String>>,
            position: Long,
            length: Long,
            opened: Long,
        ): Media3ResumeEntity? {
            val range = Media3HttpRange.parse(code, headers, position, length, opened) ?: return null
            val tag = range.strongEtag ?: return null
            return Media3ResumeEntity(tag, range.total, range.endExclusive)
        }
    }
}
