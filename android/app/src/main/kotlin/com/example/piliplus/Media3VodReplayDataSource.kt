package com.example.piliplus

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.BundledExtractorsAdapter
import androidx.media3.exoplayer.source.ProgressiveMediaExtractor
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.SeekMap
import java.io.IOException

/** One resource per progressive media source. Different URLs never share ranges. */
internal class Media3VodReplayResource(val buffer: Media3VodReplayBuffer) {
    // ProgressiveMediaPeriod serializes opens and reads on its loader thread.
    var response: Response? = null
    var replayInvalidated = false
    private var seekMap: SeekMap? = null
    private var lastPlaybackUs = C.TIME_UNSET
    private var lastPlayheadByte = 0L

    fun playheadByte(): Long {
        val playbackUs = buffer.playbackPositionUs
        val map = seekMap
        if (map != null && map.isSeekable && playbackUs != lastPlaybackUs) {
            lastPlaybackUs = playbackUs
            lastPlayheadByte = map.getSeekPoints(playbackUs).first.position.coerceAtLeast(0)
        }
        return lastPlayheadByte
    }

    fun extractor(): ProgressiveMediaExtractor {
        val delegate = BundledExtractorsAdapter(DefaultExtractorsFactory())
        return object : ProgressiveMediaExtractor by delegate {
            override fun init(
                dataReader: DataReader, uri: Uri, responseHeaders: Map<String, List<String>>,
                position: Long, length: Long, output: ExtractorOutput,
            ) {
                delegate.init(dataReader, uri, responseHeaders, position, length,
                    object : ForwardingExtractorOutput(output) {
                        override fun seekMap(seekMap: SeekMap) {
                            this@Media3VodReplayResource.seekMap = seekMap
                            lastPlaybackUs = C.TIME_UNSET
                            super.seekMap(seekMap)
                        }
                    },
                )
            }
        }
    }

    data class Response(val end: Long, val uri: Uri?, val headers: Map<String, List<String>>) {
        val etag = headers.header("ETag")?.singleOrNull()
    }
}

internal class Media3VodReplayDataSource(
    private val upstream: DataSource,
    private val resource: Media3VodReplayResource,
) : DataSource {
    private lateinit var request: DataSpec
    private var position = 0L
    private var response: Media3VodReplayResource.Response? = null
    private var upstreamOpened = false
    private var eligible = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (resource.replayInvalidated) throw IOException(RESOURCE_CHANGED)
        request = dataSpec
        position = dataSpec.position
        eligible = dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            dataSpec.length == C.LENGTH_UNSET.toLong() && !dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP)
        val known = resource.response
        val ifRange = dataSpec.httpRequestHeaders.header("If-Range")
        if (eligible && known != null && (ifRange == null || ifRange == known.etag) &&
            resource.buffer.contains(resource, position)
        ) {
            response = known
            return known.end - position
        }
        return openUpstream()
    }

    private fun openUpstream(): Long {
        val replay = response
        upstreamOpened = true // A failed open also needs close().
        val length = upstream.open(request.subrange(position - request.position))
        if (!eligible) return length
        val headers = upstream.responseHeaders
        val next = if (length > 0 && position <= Long.MAX_VALUE - length &&
            headers.header("icy-metaint") == null &&
            headers.header("Content-Encoding").orEmpty().all { it.equals("identity", ignoreCase = true) } &&
            (position == 0L || headers.header("Content-Range")?.singleOrNull().coversTail(position, length))
        ) {
            Media3VodReplayResource.Response(position + length, upstream.uri, headers)
        } else {
            null
        }
        val previous = resource.response
        val matches = next != null && previous != null && next.end == previous.end &&
            next.uri == previous.uri && next.etag == previous.etag
        if (!matches && previous != null) resource.buffer.invalidate(resource)
        resource.response = next
        response = next
        if (replay != null && !matches) {
            // An extractor retry must not continue with samples assembled from two responses.
            resource.replayInvalidated = true
            throw IOException(RESOURCE_CHANGED)
        }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!upstreamOpened) {
            if (position == checkNotNull(response).end) return C.RESULT_END_OF_INPUT
            val cached = resource.buffer.read(resource, position, buffer, offset, length)
            if (cached > 0) {
                position += cached
                return cached
            }
            openUpstream()
        }
        val count = upstream.read(buffer, offset, length)
        if (count > 0) {
            if (response != null) {
                resource.buffer.write(resource, position, buffer, offset, count, resource.playheadByte())
            }
            position += count
        }
        return count
    }

    override fun getUri(): Uri? = if (upstreamOpened) upstream.uri else response?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (upstreamOpened) upstream.responseHeaders else response?.headers.orEmpty()

    override fun close() {
        response = null
        if (upstreamOpened) {
            upstreamOpened = false
            upstream.close()
        }
    }
}

private fun <T> Map<String, T>.header(name: String): T? =
    entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

private val tailRange = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

private fun String?.coversTail(position: Long, length: Long): Boolean {
    val range = this?.let(tailRange::matchEntire)?.groupValues ?: return false
    val end = position + length
    return range[1].toLongOrNull() == position && range[2].toLongOrNull() == end - 1 &&
        range[3].toLongOrNull() == end
}

private const val RESOURCE_CHANGED = "Media3 VOD resource changed while reopening a replayed range"
