package com.example.piliplus

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.DataReader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.SeekMap
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/** One resource per progressive media source. Its extractor and cache run on the same loader. */
internal class Media3VodReplayResource(
    val buffer: Media3VodReplayBuffer,
    val onEntityChanged: () -> Unit = {},
) {
    var response: Response? = null
    var retryIdentity: Response? = null
    var interruptedRead: InterruptedRead? = null

    data class InterruptedRead(val response: Response?)

    fun resetInterruptedRead() {
        interruptedRead = null
    }
    var entityChanged = false
        private set

    fun invalidateEntity() {
        entityChanged = true
        response = null
        retryIdentity = null
        resetInterruptedRead()
        buffer.invalidate(this)
        onEntityChanged()
    }
    private var seekMap: SeekMap? = null
    private var lastPlaybackUs = C.TIME_UNSET
    private var lastPlayheadByte = 0L
    private var lastPromotedByte = -1L

    init {
        buffer.register(this)
    }

    fun updateSeekMap(map: SeekMap) {
        seekMap = map
        lastPlaybackUs = C.TIME_UNSET
        lastPromotedByte = -1L
    }

    fun advanceHistory(): Long {
        val map = seekMap?.takeIf { it.isSeekable } ?: return 0
        val (currentUs, reachedUs) = buffer.takePlaybackPosition(this)
        if (currentUs != lastPlaybackUs) {
            lastPlaybackUs = currentUs
            lastPlayheadByte = map.getSeekPoints(currentUs).first.position.coerceAtLeast(0)
        }
        val reachedByte = if (currentUs == reachedUs) lastPlayheadByte else
            map.getSeekPoints(reachedUs).first.position.coerceAtLeast(0)
        if (reachedByte != lastPromotedByte) {
            buffer.promote(this, reachedByte)
            lastPromotedByte = reachedByte
        }
        return lastPlayheadByte
    }

    fun extractor(factory: ExtractorsFactory = DefaultExtractorsFactory()): ProgressiveMediaExtractor {
        val delegate = BundledExtractorsAdapter(factory)
        return object : ProgressiveMediaExtractor by delegate {
            override fun seek(position: Long, seekTimeUs: Long) {
                // Media3 calls this for a fresh seek/reset, but not for a continuation after a read error.
                resetInterruptedRead()
                delegate.seek(position, seekTimeUs)
            }
            override fun init(
                dataReader: DataReader, uri: Uri, responseHeaders: Map<String, List<String>>,
                position: Long, length: Long, output: ExtractorOutput,
            ) {
                delegate.init(dataReader, uri, responseHeaders, position, length,
                    object : ForwardingExtractorOutput(output) {
                        override fun seekMap(seekMap: SeekMap) {
                            updateSeekMap(seekMap)
                            super.seekMap(seekMap)
                        }
                    },
                )
            }
        }
    }

    data class Response(
        val end: Long,
        val uri: Uri,
        val headers: Map<String, List<String>>,
        val etag: String?,
    ) {
        fun sameEntity(other: Response): Boolean =
            etag != null && etag == other.etag && uri == other.uri && end == other.end

        fun contradicts(other: Response): Boolean = uri == other.uri &&
            (end != other.end || (etag != null && other.etag != null && etag != other.etag))
    }
}

internal class Media3VodReplayDataSource(
    private val upstream: DataSource,
    private val resource: Media3VodReplayResource,
) : DataSource {
    private var position = 0L
    private var cachedEnd = 0L
    private var replay: Media3VodReplayResource.Response? = null
    private var openedResponse: Media3VodReplayResource.Response? = null
    private var openedEnd: Long? = null
    private var openPosition = 0L
    private var trackReadFailures = false
    private var upstreamOpened = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (resource.entityChanged) throw IOException(ENTITY_CHANGED)
        position = dataSpec.position
        openPosition = position
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET || dataSpec.httpBody != null ||
            dataSpec.length != C.LENGTH_UNSET.toLong() || dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)
        ) {
            if (resource.retryIdentity != null) entityChanged()
            // Out-of-scope operations retain the upstream request semantics.
            return openUpstream(dataSpec)
        }

        trackReadFailures = true
        resource.advanceHistory()
        val known = resource.response
        val conditions = dataSpec.httpRequestHeaders.filterKeys { it.equals("If-Range", ignoreCase = true) }
        val request = if (conditions.size <= 1) dataSpec else dataSpec.withIfRange(conditions.values.last())
        val etag = known?.etag
        val conditionalMatch = etag != null && conditions.values.singleOrNull()?.trim() == etag
        val required = resource.retryIdentity ?: known.takeIf { conditionalMatch }
        if (known != null && (conditions.isEmpty() || conditionalMatch)) {
            val end = resource.buffer.contiguousEnd(resource, position, known.end)
            if (end > position) {
                if (end == known.end) return openReplay(known, end)
                if (known.etag != null) {
                    // Establish identity before handing any cached bytes to the extractor.
                    val tail = request.subrange(end - position)
                        .withIfRange(known.etag)
                    val length = try {
                        openUpstream(tail)
                    } catch (error: IOException) {
                        closeAfterFailure(error)
                        if (Thread.currentThread().isInterrupted) throw error
                        return openDirect(request, known, required, error)
                    }
                    val next = response(tail, length)
                    if (next != null && known.sameEntity(next) && (required == null || required.sameEntity(next))) {
                        return openReplay(known, end)
                    }
                    closeUpstream()
                    if (next != null && known.contradicts(next)) entityChanged()
                }
            }
        }
        return openDirect(request, known, required)
    }

    private fun openDirect(
        request: DataSpec,
        known: Media3VodReplayResource.Response?,
        required: Media3VodReplayResource.Response?,
        tailFailure: IOException? = null,
    ): Long {
        val length = try {
            openUpstream(request)
        } catch (error: IOException) {
            tailFailure?.let(error::addSuppressed)
            throw error
        }
        if (length == 0L && httpResponseCode == HTTP_RANGE_NOT_SATISFIABLE) {
            val interrupted = resource.interruptedRead
            val expected = interrupted?.response ?: required ?: known
            if (expected != null) {
                if (expected.end != request.position || expected.uri != upstream.uri ||
                    !Media3HttpRange.confirmsEof(upstream.responseHeaders, expected.headers, request.position)
                ) entityChanged()

                // DefaultHttpDataSource accepts this 416 without opening a body stream.
                resource.retryIdentity = null
                resource.resetInterruptedRead()
                openedEnd = position
                return 0
            }
        }
        val next = response(request, length)
        if (required != null && (next == null || !required.sameEntity(next))) entityChanged()
        if (known != null && next != null && known.contradicts(next)) entityChanged()
        if (known == null || next == null || !known.sameEntity(next)) {
            // Weak or absent validators can retain a complete suffix from this response only.
            resource.buffer.invalidate(resource)
        }
        resource.response = next
        openedResponse = next
        openedEnd = next?.end ?: length.takeIf { it >= 0 && position <= Long.MAX_VALUE - it }?.let { position + it }
        return length
    }

    private fun openUpstream(request: DataSpec): Long {
        upstreamOpened = true // A failed open also needs close().
        return upstream.open(request)
    }

    private val httpResponseCode: Int
        get() = when (upstream) {
            is HttpDataSource -> upstream.responseCode
            is Media3ResumingDataSource -> upstream.responseCode
            else -> -1
        }

    private fun response(request: DataSpec, length: Long): Media3VodReplayResource.Response? {
        val uri = upstream.uri ?: return null
        val headers = upstream.responseHeaders
        if (headers.keys.any { it.equals("icy-metaint", ignoreCase = true) }) return null
        val range = Media3HttpRange.parse(httpResponseCode, headers, request.position, request.length, length) ?: return null
        return Media3VodReplayResource.Response(range.total, uri, headers, range.strongEtag)
    }

    private fun openReplay(known: Media3VodReplayResource.Response, end: Long): Long {
        replay = known
        cachedEnd = end
        openedResponse = known
        openedEnd = known.end
        return known.end - position
    }

    private fun entityChanged(): Nothing {
        val error = IOException(ENTITY_CHANGED)
        closeAfterFailure(error)
        resource.invalidateEntity()
        throw error
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (openedEnd == position && resource.interruptedRead == null) return C.RESULT_END_OF_INPUT
        // A fresh seek can reset the extractor after open(), before this first read.
        val interrupted = resource.interruptedRead
        if (interrupted != null && openedResponse?.let { interrupted.response?.sameEntity(it) } != true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            entityChanged()
        }
        val openedReplay = replay
        if (openedReplay != null && position < cachedEnd) {
            val available = minOf(length.toLong(), cachedEnd - position).toInt()
            val count = resource.buffer.read(resource, position, buffer, offset, available)
            if (count == 0) throw IOException("Media3 VOD replay closed during read")
            // An extractor can reopen before reaching EOF, including during cache-only replay.
            if (openedReplay.etag != null) resource.retryIdentity = openedReplay
            position += count
            if (position == openedReplay.end) resource.retryIdentity = null
            if (interrupted != null) resource.resetInterruptedRead()
            return count
        }
        if (!upstreamOpened) return C.RESULT_END_OF_INPUT
        val expectedEnd = openedEnd
        val count = try {
            upstream.read(buffer, offset, length).also {
                if (it == C.RESULT_END_OF_INPUT && expectedEnd != null && position < expectedEnd) {
                    throw EOFException("Media3 VOD HTTP response ended before byte $expectedEnd")
                }
            }
        } catch (error: IOException) {
            if (trackReadFailures && position > openPosition && !error.isReadCancellation()) {
                resource.interruptedRead = Media3VodReplayResource.InterruptedRead(openedResponse)
            }
            throw error
        }
        if (count > 0) {
            if (openedResponse != null) {
                val playheadByte = resource.advanceHistory()
                resource.buffer.write(resource, position, buffer, offset, count, playheadByte)
            }
            position += count
            if (position == expectedEnd) resource.retryIdentity = null
        }
        if (interrupted != null && count != 0) resource.resetInterruptedRead()
        return count
    }

    override fun getUri(): Uri? = replay?.uri ?: upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = replay?.headers ?: upstream.responseHeaders

    private fun closeUpstream() {
        if (upstreamOpened) {
            upstreamOpened = false
            upstream.close()
        }
    }

    private fun closeAfterFailure(error: IOException) {
        try {
            closeUpstream()
        } catch (closeError: IOException) {
            error.addSuppressed(closeError)
        }
    }

    override fun close() {
        replay = null
        cachedEnd = 0
        openedResponse = null
        openedEnd = null
        trackReadFailures = false
        closeUpstream()
    }
}

private fun IOException.isReadCancellation(): Boolean = Thread.currentThread().isInterrupted ||
    (this is InterruptedIOException && this !is SocketTimeoutException) ||
    (this is HttpDataSource.HttpDataSourceException && reason == PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)

private const val HTTP_RANGE_NOT_SATISFIABLE = 416
private const val ENTITY_CHANGED = "Media3 VOD HTTP entity changed or could not be verified; reopening the media source"
