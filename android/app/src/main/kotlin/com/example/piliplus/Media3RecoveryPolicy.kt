package com.example.piliplus

/** Main-thread recovery budget for one media item. Times use the same monotonic clock. */
internal class Media3RecoveryPolicy {
    // Ordered by the furthest recovery step already spent, including external recoveries.
    enum class Action { NONE, RECONNECT, REOPEN, FALLBACK, REFRESH, EXHAUSTED }

    private var spent = Action.NONE
    private var lastRecoveryMs = 0L
    private var playingSinceMs: Long? = null
    private var windowStartMs: Long? = null
    private var windowStartBytes = 0L

    fun reset() {
        spent = Action.NONE
        playingSinceMs = null
        windowStartMs = null
    }

    fun reconnected(nowMs: Long) = record(nowMs, Action.RECONNECT)

    fun reopened(nowMs: Long) = record(nowMs, Action.REOPEN)

    /** A failed request can no longer resume. Spend the next step even between samples. */
    fun failed(nowMs: Long, hasFallback: Boolean, lastAttempt: Boolean = false): Action {
        // Flutter already waited for the user's retry delay. Prefer a different URL on
        // a hard failure, reserving the final attempt for a fresh signed URL.
        if (lastAttempt) record(nowMs, Action.FALLBACK)
        else if (hasFallback) record(nowMs, Action.REOPEN)
        return advance(nowMs, hasFallback, allowReconnect = false)
    }

    fun unverifiableResume(nowMs: Long, hasFallback: Boolean): Action =
        advance(nowMs, hasFallback, allowReconnect = false)

    fun sample(
        nowMs: Long,
        buffering: Boolean,
        playing: Boolean,
        bufferedMs: Long,
        totalBytes: Long,
        bitrate: Long,
        hasFallback: Boolean,
    ): Action {
        if (playing) {
            windowStartMs = null
            val since = playingSinceMs ?: nowMs.also { playingSinceMs = it }
            if (spent != Action.NONE && nowMs - since >= STABLE_PLAYBACK_MS) reset()
            return Action.NONE
        }
        playingSinceMs = null
        if (!buffering || bufferedMs >= ENOUGH_BUFFER_MS || spent == Action.EXHAUSTED) {
            windowStartMs = null
            return Action.NONE
        }

        // Measure a whole window so gaps between segment bursts don't look like stalls.
        val start = windowStartMs
        if (start == null || totalBytes < windowStartBytes ||
            (bitrate <= 0 && totalBytes != windowStartBytes)
        ) {
            windowStartMs = nowMs
            windowStartBytes = totalBytes
            return Action.NONE
        }
        val elapsedMs = nowMs - start
        val windowMs = if (bitrate > 0) SAMPLE_WINDOW_MS else NO_PROGRESS_WINDOW_MS
        if (elapsedMs < windowMs ||
            (spent != Action.NONE && nowMs - lastRecoveryMs < RECOVERY_INTERVAL_MS)
        ) return Action.NONE

        val bytes = totalBytes - windowStartBytes
        if (bitrate > 0 && bytes * 8_000.0 >= bitrate * LOW_RATE_FRACTION * elapsedMs) {
            windowStartMs = nowMs
            windowStartBytes = totalBytes
            return Action.NONE
        }
        return advance(nowMs, hasFallback, allowReconnect = true)
    }

    private fun advance(nowMs: Long, hasFallback: Boolean, allowReconnect: Boolean): Action {
        val next = when (spent) {
            Action.NONE -> if (allowReconnect) Action.RECONNECT else Action.REOPEN
            Action.RECONNECT -> Action.REOPEN
            Action.REOPEN -> if (hasFallback) Action.FALLBACK else Action.REFRESH
            Action.FALLBACK -> Action.REFRESH
            Action.REFRESH, Action.EXHAUSTED -> Action.EXHAUSTED
        }
        record(nowMs, next)
        return next
    }

    private fun record(nowMs: Long, action: Action) {
        spent = maxOf(spent, action)
        lastRecoveryMs = nowMs
        playingSinceMs = null
        windowStartMs = null
    }

    private companion object {
        const val ENOUGH_BUFFER_MS = 2_000L
        const val SAMPLE_WINDOW_MS = 2_000L
        const val LOW_RATE_FRACTION = 0.5
        const val NO_PROGRESS_WINDOW_MS = 4_000L
        const val RECOVERY_INTERVAL_MS = 3_000L
        const val STABLE_PLAYBACK_MS = 10_000L
    }
}
