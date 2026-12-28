package com.example.piliplus

import org.junit.Assert.*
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
        session.ready()
        session.resolved(queries.single(), null)
        assertTrue(errors.isEmpty())
        assertTrue(reopened.isEmpty())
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
