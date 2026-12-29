package com.example.piliplus

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3BufferPolicyTest {
    @Test
    fun defaultVodGetsFourMiBPerDirectionAndSixteenSecondsForward() {
        val policy = resolveMedia3BufferPolicy(4 * MIB, 16000, isLive = false)
        assertEquals(4 * MIB, policy.targetBufferBytes)
        assertEquals(4 * MIB, policy.replayBufferBytes)
        assertEquals(8 * MIB, policy.localTargetBufferBytes)
        assertEquals(16000, policy.minBufferMs)
        assertEquals(16000, policy.maxBufferMs)
        assertEquals(1000, policy.bufferForPlaybackMs)
        assertEquals(2000, policy.bufferForPlaybackAfterRebufferMs)
    }

    @Test
    fun customBudgetAndShortDurationAreAppliedIndependently() {
        val bytes = 6 * MIB + MIB / 4
        val policy = resolveMedia3BufferPolicy(bytes, 250, isLive = false)
        assertEquals(bytes, policy.targetBufferBytes)
        assertEquals(bytes, policy.replayBufferBytes)
        assertEquals(500, policy.maxBufferMs)
        assertEquals(500, policy.bufferForPlaybackMs)
        assertEquals(500, policy.bufferForPlaybackAfterRebufferMs)
        assertEquals(64 * 1024, resolveMedia3BufferPolicy(1, 950, false).targetBufferBytes)
    }

    @Test
    fun veryLargeVodSettingsHaveAHeapBoundForEachDirection() {
        val policy = resolveMedia3BufferPolicy(Int.MAX_VALUE, 16000, false, 192L * MIB)
        assertEquals(16 * MIB, policy.targetBufferBytes)
        assertEquals(16 * MIB, policy.replayBufferBytes)
        assertEquals(Int.MAX_VALUE, policy.localTargetBufferBytes)
    }

    @Test
    fun liveHonorsItsIndependentSettingsAndNeverGetsReplay() {
        val policy = resolveMedia3BufferPolicy(2 * MIB, 3000, isLive = true)
        assertEquals(2 * MIB, policy.targetBufferBytes)
        assertEquals(3000, policy.minBufferMs)
        assertEquals(0, policy.replayBufferBytes)
        assertEquals(0, policy.replayBudgetFor(true, "https", C.CONTENT_TYPE_OTHER))
        for (duration in listOf(0, -1, Int.MAX_VALUE)) {
            val unlimited = resolveMedia3BufferPolicy(8 * MIB, duration, isLive = true)
            assertEquals(Int.MAX_VALUE, unlimited.maxBufferMs)
            assertEquals(8 * MIB, unlimited.targetBufferBytes)
        }
    }

    @Test
    fun onlyProgressiveHttpVodGetsReplayEvenAcrossSourceTypes() {
        val policy = resolveMedia3BufferPolicy(4 * MIB, 16000, isLive = false)
        assertEquals(4 * MIB, policy.replayBudgetFor(false, "https", C.CONTENT_TYPE_OTHER))
        assertEquals(0, policy.replayBudgetFor(true, "https", C.CONTENT_TYPE_OTHER))
        assertEquals(0, policy.replayBudgetFor(false, "file", C.CONTENT_TYPE_OTHER))
        assertEquals(0, policy.replayBudgetFor(false, "content", C.CONTENT_TYPE_OTHER))
        assertEquals(0, policy.replayBudgetFor(false, "https", C.CONTENT_TYPE_HLS))
    }

    @Test
    fun startThresholdsNeverExceedTheBufferingTarget() {
        for (requested in listOf(0, 1, 400, 900, 1500, 16000, 60000)) {
            for (isLive in listOf(false, true)) {
                val policy = resolveMedia3BufferPolicy(8 * MIB, requested, isLive)
                assertTrue(policy.bufferForPlaybackMs <= policy.minBufferMs)
                assertTrue(policy.bufferForPlaybackAfterRebufferMs <= policy.minBufferMs)
                assertTrue(policy.minBufferMs <= policy.maxBufferMs)
            }
        }
    }

    private companion object {
        const val MIB = 1024 * 1024
    }
}
