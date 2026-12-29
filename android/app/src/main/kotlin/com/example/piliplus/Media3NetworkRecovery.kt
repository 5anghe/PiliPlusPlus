package com.example.piliplus

import androidx.media3.common.Player
import com.example.piliplus.Media3RecoveryPolicy.Action
import java.util.concurrent.atomic.AtomicLong

internal data class Media3StreamUrls(
    val video: String,
    val audio: String?,
    val videoFallbacks: List<String> = emptyList(),
    val audioFallbacks: List<String> = emptyList(),
) {
    val online get() = video.isHttp() && (audio.isNullOrBlank() || audio.isHttp())
    val hasFallback get() = videoFallbacks.isNotEmpty() || audioFallbacks.isNotEmpty()

    // A backup is a different resource. Never append its bytes to a running extractor.
    fun fallback() = Media3StreamUrls(
        videoFallbacks.firstOrNull() ?: video,
        audioFallbacks.firstOrNull() ?: audio,
        videoFallbacks.drop(1),
        audioFallbacks.drop(1),
    )

    companion object {
        fun fromMap(map: Map<*, *>): Media3StreamUrls? {
            val video = map["videoUrl"] as? String ?: return null
            val audio = map["audioUrl"] as? String
            fun backups(key: String, primary: String?): List<String> {
                if (primary.isNullOrBlank()) return emptyList()
                return (map[key] as? List<*>)?.filterIsInstance<String>()
                    ?.filter { it != primary && it.isHttp() }?.distinct().orEmpty()
            }
            return Media3StreamUrls(video, audio, backups("videoFallbackUrls", video),
                backups("audioFallbackUrls", audio))
        }

        private fun String.isHttp() = startsWith("https://", true) || startsWith("http://", true)
    }
}

/** One per open. All decisions run on the player thread, including callbacks from loaders. */
internal class Media3NetworkRecovery(
    private var urls: Media3StreamUrls,
    private val live: Boolean,
    private val now: () -> Long,
    private val reopen: (Media3StreamUrls) -> Unit,
    private val refresh: (Long) -> Unit,
    private val exhausted: (String) -> Unit,
) {
    private val policy = Media3RecoveryPolicy()
    private var serial = 0L
    private var refreshing: Long? = null
    private var refreshStartedMs = 0L
    var terminal = false
        private set

    // Each prepared MediaSource owns a separate counter. Retired loaders cannot affect the
    // throughput or trigger a reopen on the next source, even during concurrent DASH reads.
    class Load {
        val bytes = AtomicLong()
        val createdNs = System.nanoTime()
        @Volatile var invalidated = false
        var invalidationHandled = false // Player thread only.
        @Volatile var boundaryNs = Long.MAX_VALUE
            private set
        @Volatile var epoch = 0L
            private set

        fun reconnect(next: Long, boundary: Long = Long.MAX_VALUE) {
            boundaryNs = boundary
            epoch = next
        }
    }
    private var load: Load? = null
    val requiresReplacement: Boolean get() = load?.invalidated == true
    fun newLoad() = Load().also {
        invalidate()
        load = it
    }

    private fun invalidate() {
        refreshing = null
        serial++
    }

    fun close() {
        invalidate()
        load = null
    }

    fun seek(networkFailure: Boolean = false): Boolean {
        // While the invalid load is being handled, keep its required refresh in control.
        if (requiresReplacement && !terminal) return false
        val shouldReopen = terminal || networkFailure
        invalidate()
        terminal = false
        policy.reset()
        return shouldReopen
    }

    fun playbackStateChanged(state: Int) {
        if (refreshing != null && (state == Player.STATE_ENDED ||
                state == Player.STATE_READY && !requiresReplacement)
        ) invalidate()
    }

    fun handover(idle: Boolean, boundaryNs: Long = Long.MAX_VALUE) {
        val active = load ?: return
        val invalidated = active.invalidated
        if ((invalidated && !terminal) || (!idle && active.createdNs >= boundaryNs)) return
        invalidate()
        if (terminal) policy.reset()
        terminal = false
        policy.reconnected(now())
        if (live || idle || invalidated) reopen(urls) else active.reconnect(serial, boundaryNs)
    }

    fun resumeFailed(request: Load, epoch: Long) {
        if (load !== request || request.invalidated || epoch != serial || epoch != request.epoch || terminal) return
        perform(Action.REOPEN)
    }

    fun entityChanged(request: Load, state: Int = Player.STATE_BUFFERING) {
        if (load !== request || request.invalidationHandled || terminal) return
        request.invalidationHandled = true
        request.invalidated = true
        if (state == Player.STATE_ENDED) {
            playbackStateChanged(state)
            return
        }
        if (refreshing == null) perform(policy.unverifiableResume(now(), urls.hasFallback))
    }

    fun sample(
        buffering: Boolean,
        playing: Boolean,
        bufferedMs: Long,
        bitrate: Long,
        speed: Double = 1.0,
    ) {
        val active = load ?: return
        if (terminal) return
        if (refreshing != null) {
            if (playing && !active.invalidated) {
                invalidate()
            } else {
                // Also bound the wait if the event channel is detached before Dart can reply.
                refreshTimedOut()
                return
            }
        }
        if (active.invalidated) return
        perform(
            policy.sample(
                now(), buffering, playing,
                bufferedMs = (bufferedMs / speed).toLong(),
                totalBytes = active.bytes.get(),
                bitrate = (bitrate * speed).toLong(),
                hasFallback = urls.hasFallback,
            ),
        )
    }

    // Explicit load errors come through Flutter's existing retry budget and delay.
    fun retry(lastAttempt: Boolean) {
        if (load == null || requiresReplacement || refreshing != null || terminal) return
        perform(policy.failed(now(), urls.hasFallback, lastAttempt))
    }

    private fun perform(action: Action) {
        when (action) {
            Action.NONE -> return
            Action.RECONNECT -> {
                if (live) reopen(urls) else load?.reconnect(++serial)
            }
            Action.REOPEN, Action.FALLBACK -> {
                if (action == Action.FALLBACK) urls = urls.fallback()
                policy.reopened(now())
                reopen(urls)
            }
            Action.REFRESH -> {
                refreshStartedMs = now()
                refreshing = ++serial
                refresh(serial)
            }
            Action.EXHAUSTED -> finish("Network recovery attempts exhausted")
        }
    }

    fun resolved(token: Long, value: Media3StreamUrls?, state: Int = Player.STATE_BUFFERING) {
        if (refreshing != token) return
        playbackStateChanged(state)
        if (refreshing != token || refreshTimedOut()) return
        refreshing = null
        if (value == null || !value.online || value.audio.isNullOrBlank() != urls.audio.isNullOrBlank()) {
            finish("Failed to refresh matching playback URLs")
            return
        }
        urls = value
        policy.reopened(now())
        reopen(urls)
    }

    private fun refreshTimedOut(): Boolean {
        if (now() - refreshStartedMs < 15_000L) return false
        finish("Playback URL refresh timed out")
        return true
    }
    private fun finish(reason: String) {
        terminal = true
        invalidate()
        exhausted(reason)
    }
}
