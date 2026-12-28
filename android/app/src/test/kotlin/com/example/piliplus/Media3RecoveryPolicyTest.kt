package com.example.piliplus

import com.example.piliplus.Media3RecoveryPolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class Media3RecoveryPolicyTest {
    private val policy = Media3RecoveryPolicy()

    private fun sample(
        nowMs: Long,
        bytes: Long = 0L,
        bitrate: Long = 800_000L,
        bufferedMs: Long = 0L,
        playing: Boolean = false,
        buffering: Boolean = !playing,
        hasFallback: Boolean = true,
    ) = policy.sample(nowMs, buffering, playing, bufferedMs, bytes, bitrate, hasFallback)

    @Test
    fun sustainedLowRateEscalatesOncePerStepThenStops() {
        val actions = (0L..30_000L step 500L).mapNotNull { ms ->
            // 10 kB/s delivered against a demand of 100 kB/s.
            val action = sample(ms, bytes = 9_000_000L + ms * 10)
            if (action == Action.NONE) null else ms to action
        }
        assertEquals(
            listOf(
                2_000L to Action.RECONNECT,
                5_000L to Action.REOPEN,
                8_000L to Action.FALLBACK,
                11_000L to Action.REFRESH,
                14_000L to Action.EXHAUSTED,
            ),
            actions,
        )
    }

    @Test
    fun onlyContinuousBufferingWithTooLittleBufferCounts() {
        assertEquals(Action.NONE, sample(0))
        assertEquals(Action.NONE, sample(1_500, buffering = false))
        assertEquals(Action.NONE, sample(30_000, buffering = false))
        assertEquals(Action.NONE, sample(30_500))
        assertEquals(Action.NONE, sample(32_500, bufferedMs = 2_000))
        assertEquals(Action.NONE, sample(35_000, bufferedMs = 8_000))
        assertEquals(Action.NONE, sample(35_500))
        assertEquals(Action.NONE, sample(37_000))
        assertEquals(Action.RECONNECT, sample(37_500))
    }

    @Test
    fun segmentBurstsAndHalfTheDemandDoNotTriggerRecovery() {
        assertEquals(Action.NONE, sample(0))
        assertEquals(Action.NONE, sample(500, bytes = 200_000))
        assertEquals(Action.NONE, sample(2_000, bytes = 200_000))
        assertEquals(Action.NONE, sample(3_500, bytes = 200_000))
        assertEquals(Action.NONE, sample(4_000, bytes = 300_000))
        assertEquals(Action.RECONNECT, sample(6_000, bytes = 399_999))
    }

    @Test
    fun unknownBitrateNeedsFourSecondsWithoutAnyProgress() {
        for (ms in 0L..6_000L step 500L) {
            assertEquals(Action.NONE, sample(ms, bytes = ms / 3_000, bitrate = -1))
        }
        assertEquals(Action.NONE, sample(9_500, bytes = 2, bitrate = 0))
        assertEquals(Action.RECONNECT, sample(10_000, bytes = 2, bitrate = 0))
    }

    @Test
    fun externalReconnectDiscardsOldSamplesAndConsumesTheReconnectStep() {
        assertEquals(Action.NONE, sample(0))
        policy.reconnected(1_500)
        assertEquals(Action.NONE, sample(2_000))
        assertEquals(Action.NONE, sample(4_000))
        assertEquals(Action.REOPEN, sample(4_500))
    }

    @Test
    fun externalReopensAndNetworkChangesCannotRestoreSpentSteps() {
        policy.reopened(0)
        assertEquals(Action.FALLBACK, policy.failed(100, hasFallback = true))
        policy.reopened(200)
        policy.reconnected(300)
        assertEquals(Action.REFRESH, policy.failed(400, hasFallback = true))
        policy.reopened(500)
        assertEquals(Action.EXHAUSTED, policy.failed(600, hasFallback = true))
        assertEquals(Action.EXHAUSTED, policy.failed(700, hasFallback = true))
    }

    @Test
    fun explicitFailureSkipsReconnectAndMissingFallback() {
        assertEquals(Action.REOPEN, policy.failed(0, hasFallback = false))
        assertEquals(Action.REFRESH, policy.failed(1, hasFallback = false))
        assertEquals(Action.EXHAUSTED, policy.failed(2, hasFallback = true))
        assertEquals(Action.NONE, sample(3_000))
        assertEquals(Action.NONE, sample(6_000))
    }

    @Test
    fun shortPlaybackAndReopenGapsDoNotReplenishTheBudget() {
        policy.reopened(0)
        assertEquals(Action.NONE, sample(500, playing = true))
        assertEquals(Action.NONE, sample(1_000, buffering = false))
        assertEquals(Action.NONE, sample(20_000, playing = true))
        assertEquals(Action.NONE, sample(29_500, playing = true))
        assertEquals(Action.NONE, sample(30_000))
        assertEquals(Action.FALLBACK, sample(32_000))
    }

    @Test
    fun uninterruptedPlaybackRestoresEvenAnExhaustedBudget() {
        repeat(3) { policy.failed(it.toLong(), hasFallback = false) }
        for (ms in 500L..10_500L step 500L) {
            assertEquals(Action.NONE, sample(ms, playing = true))
        }
        assertEquals(Action.NONE, sample(11_000))
        assertEquals(Action.RECONNECT, sample(13_000))
    }

    @Test
    fun seekOrSourceChangeResetsBothWindowAndBudget() {
        policy.reopened(0)
        assertEquals(Action.NONE, sample(5_000))
        policy.reset()
        assertEquals(Action.NONE, sample(7_000))
        assertEquals(Action.RECONNECT, sample(9_000))
        assertEquals(Action.REOPEN, policy.failed(9_001, hasFallback = false))
        assertEquals(Action.NONE, sample(9_500, hasFallback = false))
        assertEquals(Action.REFRESH, sample(12_500, hasFallback = false))
    }
}
