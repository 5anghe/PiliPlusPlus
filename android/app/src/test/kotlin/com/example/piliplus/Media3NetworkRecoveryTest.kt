package com.example.piliplus

import org.junit.Assert.*
import androidx.media3.common.Player
import org.junit.Test

class Media3NetworkRecoveryTest {
    private val source = Media3StreamUrls(
        "https://cdn/v", "https://cdn/a", listOf("https://backup/v"), listOf("https://backup/a"),
    )
    private var time = 0L
    private val reopened = mutableListOf<Media3StreamUrls>()
    private val queries = mutableListOf<Long>()
    private val errors = mutableListOf<String>()
    private lateinit var load: Media3NetworkRecovery.Load

    private fun session(live: Boolean = false): Media3NetworkRecovery {
        lateinit var recovery: Media3NetworkRecovery
        recovery = Media3NetworkRecovery(
            source, live, { time },
            reopen = {
                reopened += it
                load = recovery.newLoad()
            },
            refresh = { queries += it },
            exhausted = { errors += it },
        )
        load = recovery.newLoad()
        return recovery
    }

    @Test
    fun onlyOnlineSourcesParticipateAndBackupsBelongToTheirOwnStream() {
        assertFalse(Media3StreamUrls("/local", null).online)
        assertFalse(Media3StreamUrls("content://media/1", null).online)
        assertFalse(Media3StreamUrls("https://cdn/v", "file:///a").online)
        val audioOnly = Media3StreamUrls.fromMap(mapOf(
            "videoUrl" to "https://cdn/a",
            "videoFallbackUrls" to listOf("https://cdn/a", "file:///a", "https://b/a", "https://b/a"),
            "audioFallbackUrls" to listOf("https://stale/track"),
        ))!!
        assertTrue(audioOnly.online)
        assertEquals(Media3StreamUrls("https://b/a", null), audioOnly.fallback())
    }

    @Test
    fun oldNetworkFailureCannotReopenAfterSecondHandoverSeekOrRelease() {
        val session = session()
        session.handover(false)
        val old = load.epoch
        assertTrue(old > 0)
        session.handover(false)
        session.resumeFailed(load, old)
        session.seek()
        session.resumeFailed(load, load.epoch)
        session.handover(false)
        session.close()
        session.resumeFailed(load, load.epoch)
        session.handover(true)
        assertTrue(reopened.isEmpty())
    }

    @Test
    fun concurrentDashFailuresReopenOnlyOnceAndDetachRetiredLoad() {
        val session = session()
        val previous = load
        session.handover(false)
        session.resumeFailed(previous, previous.epoch)
        session.resumeFailed(previous, previous.epoch)
        assertNotSame(previous, load)
        assertEquals(listOf(source), reopened)
    }

    @Test
    fun entityChangeReopensOnlyTheCurrentLoadAcrossBothDashTracks() {
        val session = session()
        val changed = load
        session.entityChanged(changed)
        session.entityChanged(changed)
        assertNotSame(changed, load)
        assertEquals(listOf(source), reopened)

        session.close()
        session.entityChanged(load)
        assertEquals(listOf(source), reopened)
    }

    @Test
    fun repeatedUnverifiableRetriesSpendTheExistingRecoveryBudget() {
        val session = session()
        session.entityChanged(load)
        session.entityChanged(load)
        session.entityChanged(load)
        session.entityChanged(load) // Another DASH track fails while the URL refresh is in progress.
        val fresh = Media3StreamUrls("https://fresh/v", "https://fresh/a")
        session.resolved(queries.single(), fresh)
        repeat(3) { session.entityChanged(load) }
        assertEquals(listOf(source, source.fallback(), fresh), reopened)
        assertEquals(1, queries.size)
        assertEquals(1, errors.size)
        assertTrue(session.terminal)
    }

    @Test
    fun permanentlyInvalidLoadAcceptsRefreshWhileOldSamplesStillPlay() {
        val session = session()
        repeat(3) { session.entityChanged(load) }
        val fresh = Media3StreamUrls("https://fresh/v", "https://fresh/a")
        val token = queries.single()
        val invalid = load
        session.playbackStateChanged(Player.STATE_READY)
        session.sample(buffering = false, playing = true, bufferedMs = 30_000, bitrate = 512_000)
        session.seek()
        session.handover(idle = true)
        session.entityChanged(invalid)
        session.resolved(token - 1, fresh, Player.STATE_READY)
        assertSame(invalid, load)
        assertTrue(session.requiresReplacement)
        session.resolved(token, fresh, Player.STATE_READY)
        assertEquals(listOf(source, source.fallback(), fresh), reopened)
        assertFalse(session.requiresReplacement)
        session.resolved(token, fresh, Player.STATE_READY)
        session.entityChanged(invalid)
        assertEquals(3, reopened.size)
    }

    @Test
    fun readyRefreshReplyForInvalidSourceReopensEvenWithPausedPlayback() {
        val session = session()
        repeat(3) { session.entityChanged(load) }
        val fresh = Media3StreamUrls("https://fresh/v", "https://fresh/a")
        session.sample(buffering = false, playing = false, bufferedMs = 20_000, bitrate = 512_000)
        session.resolved(queries.single(), fresh, Player.STATE_READY)
        assertEquals(fresh, reopened.last())
        assertFalse(session.requiresReplacement)
    }

    @Test
    fun loaderInvalidationProtectsAnInFlightOrdinaryRefreshBeforeItsCallback() {
        val session = session()
        session.retry(true)
        val retired = load
        val fresh = Media3StreamUrls("https://fresh/v", "https://fresh/a")
        retired.invalidated = true // Loader reports the invalidation before posting its callback.
        session.playbackStateChanged(Player.STATE_READY)
        session.sample(buffering = false, playing = true, bufferedMs = 10_000, bitrate = 512_000)
        session.resolved(queries.single(), fresh, Player.STATE_READY)
        session.entityChanged(retired, Player.STATE_READY)
        assertEquals(listOf(fresh), reopened)
        assertEquals(1, queries.size)
    }

    @Test
    fun requiredRefreshTimesOutWhilePlayingOldSamplesOrWhenLateReplyArrivesFirst() {
        for (sampleFirst in listOf(false, true)) {
            val initialOpens = reopened.size
            val initialErrors = errors.size
            val session = session()
            repeat(3) { session.entityChanged(load) }
            val token = queries.last()
            time += 15_000
            if (sampleFirst) session.sample(false, true, 20_000, 512_000)
            session.resolved(token, source, Player.STATE_READY)
            assertTrue(session.terminal)
            assertEquals(initialOpens + 2, reopened.size)
            assertEquals(initialErrors + 1, errors.size)
            assertEquals("Playback URL refresh timed out", errors.last())
        }
    }

    @Test
    fun manualSeekPreparesFreshLoadAfterRequiredRefreshTimesOut() =
        assertTerminalRefreshReplacement(timeout = true, recover = ::seekAndPrepare)

    @Test
    fun manualSeekPreparesFreshLoadAfterRequiredRefreshFails() =
        assertTerminalRefreshReplacement(timeout = false, recover = ::seekAndPrepare)

    @Test
    fun validatedHandoverPreparesFreshLoadAfterRequiredRefreshTimesOut() =
        assertTerminalRefreshReplacement(timeout = true, recover = ::validatedHandover)

    @Test
    fun validatedHandoverPreparesFreshLoadAfterRequiredRefreshFails() =
        assertTerminalRefreshReplacement(timeout = false, recover = ::validatedHandover)

    private fun seekAndPrepare(session: Media3NetworkRecovery) {
        // Same decision as ExoPlayerSession.seekTo: only the recovery branch prepares a new load.
        if (session.seek()) load = session.newLoad()
    }

    private fun validatedHandover(session: Media3NetworkRecovery) {
        session.handover(idle = true, boundaryNs = System.nanoTime())
    }

    private fun assertTerminalRefreshReplacement(
        timeout: Boolean,
        recover: (Media3NetworkRecovery) -> Unit,
    ) {
        val session = session()
        repeat(2) { session.entityChanged(load) }
        session.handover(idle = false)
        val retired = load
        session.entityChanged(retired)
        val token = queries.single()
        val fresh = Media3StreamUrls("https://late/v", "https://late/a")

        session.playbackStateChanged(Player.STATE_READY)
        session.sample(buffering = false, playing = true, bufferedMs = 20_000, bitrate = 512_000)
        session.sample(buffering = false, playing = false, bufferedMs = 20_000, bitrate = 512_000)
        assertFalse(session.seek(networkFailure = true))
        validatedHandover(session)
        assertSame(retired, load)
        assertTrue(errors.isEmpty())

        if (timeout) {
            time = 15_000
            session.sample(buffering = false, playing = false, bufferedMs = 0, bitrate = 0)
        } else {
            session.resolved(token, null, Player.STATE_READY)
        }
        assertEquals(1, errors.size)
        assertTrue(session.terminal)
        session.resolved(token, fresh, Player.STATE_IDLE)
        session.sample(buffering = true, playing = false, bufferedMs = 0, bitrate = 0)
        session.retry(lastAttempt = true)
        assertEquals(listOf(source, source.fallback()), reopened)
        assertSame(retired, load)

        recover(session)
        assertNotSame("Terminal recovery must prepare a fresh load", retired, load)
        assertFalse(session.terminal)
        assertTrue(retired.invalidated)
        val replacement = load
        val opensAfterRecovery = reopened.toList()
        session.resolved(token, fresh)
        session.entityChanged(retired)
        session.resumeFailed(retired, retired.epoch)
        assertSame(replacement, load)
        assertEquals(opensAfterRecovery, reopened)

        // The replacement gets a finite recovery budget again.
        repeat(2) { session.entityChanged(load) }
        val nextToken = queries.last()
        assertEquals(2, queries.size)
        session.resolved(token, fresh)
        session.resolved(nextToken, null)
        repeat(3) { session.retry(lastAttempt = true) }
        assertTrue(session.terminal)
        assertEquals(2, errors.size)
        assertEquals(opensAfterRecovery + source.fallback(), reopened)
    }

    @Test
    fun requiredReplyCannotReviveCompletedReleasedOrReplacedLoad() {
        for (retire in listOf<(Media3NetworkRecovery) -> Unit>(
            { it.playbackStateChanged(Player.STATE_ENDED) }, { it.close() }, { load = it.newLoad() },
        )) {
            val initialOpens = reopened.size
            val session = session()
            repeat(3) { session.entityChanged(load) }
            retire(session)
            session.resolved(queries.last(), source, Player.STATE_READY)
            assertEquals(initialOpens + 2, reopened.size)
            assertTrue(errors.isEmpty())
        }
    }

    @Test
    fun liveAndIdleStartFreshSourcesImmediately() {
        session(live = true).handover(false)
        session().handover(true)
        assertEquals(listOf(source, source), reopened)
    }

    @Test
    fun persistentSlowTransferDrivesOneBoundedSequence() {
        val session = session()
        fun sample() {
            load.bytes.addAndGet(25)
            session.sample(true, false, 0, 512_000)
            time += 250
        }
        repeat(9) { sample() }
        assertTrue(load.epoch > 0)
        assertTrue(reopened.isEmpty())
        repeat(60) { sample() }
        assertEquals(listOf(source, source.fallback()), reopened)
        val refreshed = Media3StreamUrls("https://fresh/v", "https://fresh/a")
        session.resolved(queries.single(), refreshed)
        session.resolved(queries.single(), source)
        repeat(120) { sample() }
        assertEquals(listOf(source, source.fallback(), refreshed), reopened)
        assertEquals(1, queries.size)
        assertEquals(1, errors.size)
    }

    @Test
    fun explicitFailureUsesBackupThenRefreshAndNeverLoops() {
        val session = session()
        session.retry(false)
        assertEquals(source.fallback(), reopened.single())
        session.retry(true)
        session.resolved(queries.single(), source)
        session.retry(true)
        assertEquals(1, queries.size)
        assertEquals(1, errors.size)
    }

    @Test
    fun staleRefreshDoesNotReplaceNewMediaOrPosition() {
        val session = session()
        session.retry(true)
        session.seek()
        session.resolved(queries.last(), source)
        session.retry(true)
        session.handover(false)
        session.resolved(queries.last(), source)
        session.seek()
        session.retry(true)
        session.close()
        session.resolved(queries.last(), source)
        assertEquals(3, queries.size)
        assertTrue(reopened.isEmpty())
    }

    @Test
    fun alreadyReadyButPausedDoesNotAcceptLateRefresh() {
        val session = session()
        session.retry(true)
        session.resolved(queries.single(), null, Player.STATE_READY)
        assertTrue(errors.isEmpty())
        assertTrue(reopened.isEmpty())
    }

    @Test
    fun ordinaryRefreshReplyIsIgnoredAfterPlaybackRecoversButWrongTokenCannotClearIt() {
        val session = session()
        session.retry(true)
        val token = queries.single()
        session.resolved(token + 1, source, Player.STATE_READY)
        session.resolved(token, source, Player.STATE_BUFFERING)
        assertEquals(listOf(source), reopened)
        val another = session()
        another.retry(true)
        another.sample(buffering = false, playing = true, bufferedMs = 10_000, bitrate = 512_000)
        another.resolved(queries.last(), source, Player.STATE_BUFFERING)
        assertEquals(listOf(source), reopened)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun doubleSpeedUsesPlayoutTimeForTheBufferThreshold() {
        val session = session()
        repeat(9) {
            session.sample(true, false, 2_500, 512_000, speed = 2.0)
            time += 250
        }
        assertTrue(load.epoch > 0)
    }

    @Test
    fun mediaPreparedDuringValidationDoesNotReconnectTwice() {
        val session = session()
        val boundary = load.createdNs
        session.handover(false, boundary)
        assertEquals(0L, load.epoch)
        session.handover(false, boundary + 1)
        assertEquals(boundary + 1, load.boundaryNs)
        assertTrue(load.epoch > 0)
    }
    @Test
    fun detachedChannelTimesOutOnceAndNextValidatedNetworkCanRecover() {
        val session = session()
        session.retry(true)
        time = 15_000
        session.sample(false, false, 0, 0)
        session.resolved(queries.single(), source)
        session.retry(true)
        assertEquals(1, errors.size)
        assertTrue(session.terminal)
        assertTrue(reopened.isEmpty())
        session.handover(true)
        assertFalse(session.terminal)
        assertEquals(listOf(source), reopened)
        session.retry(false)
        assertEquals(source.fallback(), reopened.last())
    }

    @Test
    fun playbackRecoveringByItselfInvalidatesOutstandingRefresh() {
        val session = session()
        session.retry(true)
        session.sample(false, true, 4_000, 0)
        session.resolved(queries.single(), source)
        assertTrue(reopened.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun missingAudioInResponseFailsRatherThanDroppingATrack() {
        val session = session()
        session.retry(true)
        session.resolved(queries.single(), Media3StreamUrls(source.video, null))
        assertEquals(1, errors.size)
        assertTrue(reopened.isEmpty())
    }
}
