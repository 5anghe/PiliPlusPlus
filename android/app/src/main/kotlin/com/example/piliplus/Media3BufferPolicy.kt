package com.example.piliplus

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator

internal data class Media3BufferPolicy(
    val targetBufferBytes: Int,
    val localTargetBufferBytes: Int,
    val replayBufferBytes: Int,
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
) {
    fun replayBudgetFor(isLive: Boolean, scheme: String?, contentType: Int): Int =
        if (!isLive && isHttp(scheme) && contentType == C.CONTENT_TYPE_OTHER) replayBufferBytes else 0
}

internal fun resolveMedia3BufferPolicy(
    targetBufferBytes: Int,
    bufferDurationMs: Int,
    isLive: Boolean,
    maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
): Media3BufferPolicy {
    val maximumMs = if (isLive && bufferDurationMs <= 0) {
        Int.MAX_VALUE
    } else {
        bufferDurationMs.coerceAtLeast(MIN_MEDIA3_BUFFER_DURATION_MS)
    }
    val configuredBytes = targetBufferBytes.coerceAtLeast(C.DEFAULT_BUFFER_SEGMENT_SIZE)
    // A custom value can be much larger than Android's per-process Java heap.
    // Reserve at most one twelfth per online VOD pool, leaving room for playback and UI.
    val vodBytes = minOf(configuredBytes.toLong(), (maxHeapBytes / 12)
        .coerceAtLeast(C.DEFAULT_BUFFER_SEGMENT_SIZE.toLong())).toInt()
    val localBytes = if (isLive) configuredBytes else {
        (targetBufferBytes.toLong() * 2).coerceIn(
            C.DEFAULT_BUFFER_SEGMENT_SIZE.toLong(), Int.MAX_VALUE.toLong(),
        ).toInt()
    }
    return Media3BufferPolicy(
        targetBufferBytes = if (isLive) configuredBytes else vodBytes,
        localTargetBufferBytes = localBytes,
        replayBufferBytes = if (isLive) 0 else vodBytes,
        minBufferMs = maximumMs,
        maxBufferMs = maximumMs,
        bufferForPlaybackMs = minOf(DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS, maximumMs),
        bufferForPlaybackAfterRebufferMs = minOf(
            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS, maximumMs,
        ),
    )
}

/** Keeps the existing local-file target even when a session switches source type. */
internal class Media3LoadControl(private val policy: Media3BufferPolicy) : DefaultLoadControl(
    DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
    policy.minBufferMs,
    DEFAULT_MIN_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    policy.maxBufferMs,
    DEFAULT_MAX_BUFFER_FOR_LOCAL_PLAYBACK_MS,
    policy.bufferForPlaybackMs,
    DEFAULT_BUFFER_FOR_PLAYBACK_FOR_LOCAL_PLAYBACK_MS,
    policy.bufferForPlaybackAfterRebufferMs,
    DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_FOR_LOCAL_PLAYBACK_MS,
    C.LENGTH_UNSET,
    false,
    DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS_FOR_LOCAL_PLAYBACK,
    0,
    false,
    emptyMap(),
) {
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    override fun calculateTargetBufferBytes(
        parameters: LoadControl.Parameters,
        trackSelectionArray: Array<out ExoTrackSelection?>,
    ): Int {
        val timeline = parameters.timeline
        val windowIndex = timeline.getPeriodByUid(parameters.mediaPeriodId.periodUid, period).windowIndex
        val uri = timeline.getWindow(windowIndex, window).mediaItem.localConfiguration?.uri
        return if (isHttp(uri?.scheme)) policy.targetBufferBytes else policy.localTargetBufferBytes
    }
}

private fun isHttp(scheme: String?): Boolean =
    scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)

private const val MIN_MEDIA3_BUFFER_DURATION_MS = 500
