package com.example.piliplus

import androidx.media3.common.C
import androidx.media3.extractor.IndexSeekMap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3VodReplayBufferTest {
    private val pageBytes = 16 * 1024

    @Test
    fun backwardReadReturnsOriginalBytesAcrossPageBoundaries() {
        val replay = Media3VodReplayBuffer(4 * pageBytes)
        val video = Any()
        replay.register(video)
        val payload = ByteArray(3 * pageBytes) { (it % 251).toByte() }
        replay.write(video, 0, payload, 0, payload.size, playheadByte = 3L * pageBytes)
        val seekAt = pageBytes - 137
        val target = ByteArray(pageBytes)
        var read = replay.read(video, seekAt.toLong(), target, 0, target.size)
        assertEquals(137, read)
        read += replay.read(video, (seekAt + read).toLong(), target, read, target.size - read)
        assertEquals(target.size, read)
        assertArrayEquals(payload.copyOfRange(seekAt, seekAt + read), target)
        assertEquals(read.toLong(), replay.snapshot().readBytes)
    }

    @Test
    fun fullHistoryKeepsRotatingWithFullReadAhead() {
        val budget = 4 * C.DEFAULT_BUFFER_SEGMENT_SIZE
        val replay = Media3VodReplayBuffer(budget)
        val video = Any()
        replay.register(video)
        val highBitrateRead = ByteArray(budget) { (it % 173).toByte() }
        val replayed = ByteArray(1)
        replay.write(video, 0, highBitrateRead, 0, budget, playheadByte = 0)
        for (index in 1..20) {
            val start = index.toLong() * budget
            replay.promote(video, start)
            replay.write(video, start, highBitrateRead, 0, budget, playheadByte = start)
            val snapshot = replay.snapshot()
            assertEquals(budget, snapshot.historyBytes)
            assertEquals(budget, snapshot.stagingBytes)
            assertEquals(0, snapshot.pooledBytes)
            if (index > 1) assertEquals(start - budget - 1, replay.contiguousEnd(video, start - budget - 1, start))
            assertEquals(1, replay.read(video, start - 1, replayed, 0, 1))
            assertArrayEquals(byteArrayOf(highBitrateRead.last()), replayed)
        }
    }

    @Test
    fun audioAndVideoShareTheBudgetButNeverReadEachOthersRanges() {
        val replay = Media3VodReplayBuffer(2 * pageBytes + 7, streamCount = 2)
        val video = Any()
        val audio = Any()
        replay.register(video)
        replay.register(audio)
        val target = ByteArray(1)
        replay.write(video, 0, byteArrayOf(18), 0, 1, playheadByte = 0)
        replay.write(audio, 0, byteArrayOf(29), 0, 1, playheadByte = 0)
        assertEquals(1, replay.read(audio, 0, target, 0, 1))
        assertArrayEquals(byteArrayOf(29), target)
        assertEquals(1, replay.read(video, 0, target, 0, 1))
        assertArrayEquals(byteArrayOf(18), target)
        assertEquals(2 * pageBytes, replay.snapshot().stagingBytes)
        replay.invalidate(video)
        assertEquals(0L, replay.contiguousEnd(video, 0L, 1L))
        assertEquals(1L, replay.contiguousEnd(audio, 0L, 1L))
    }

    @Test
    fun playbackTicksPromoteEachStreamsOwnSeekPointsAfterAQuietReadyInterval() {
        val replay = Media3VodReplayBuffer(6 * pageBytes, streamCount = 2)
        val video = Media3VodReplayResource(replay)
        val audio = Media3VodReplayResource(replay)
        video.updateSeekMap(IndexSeekMap(longArrayOf(0, 2L * pageBytes, 4L * pageBytes),
            longArrayOf(0, 2_000_000, 4_000_000), 6_000_000))
        audio.updateSeekMap(IndexSeekMap(longArrayOf(0, pageBytes.toLong(), 2L * pageBytes),
            longArrayOf(0, 1_000_000, 2_000_000), 6_000_000))
        val readAhead = ByteArray(3 * pageBytes) { 7 }
        replay.write(video, 0, readAhead, 0, readAhead.size, video.advanceHistory())
        replay.write(audio, 0, readAhead, 0, readAhead.size, audio.advanceHistory())

        replay.updatePlaybackPosition(1_750_000)
        assertEquals(0L, video.advanceHistory()) // Still between video keyframes.
        assertEquals(pageBytes.toLong(), audio.advanceHistory())
        assertEquals(pageBytes, replay.snapshot().historyBytes)
        replay.updatePlaybackPosition(2_250_000) // Advance without any reads or state events.
        replay.updatePlaybackPosition(0) // Then seek back before the next loader operation.
        assertEquals(0L, video.advanceHistory())
        assertEquals(0L, audio.advanceHistory())

        val target = ByteArray(1)
        assertEquals(1, replay.read(video, 0, target, 0, 1))
        assertEquals(1, replay.read(audio, 0, target, 0, 1))
        assertEquals(1, replay.read(video, 2L * pageBytes, target, 0, 1))
        assertEquals(2L, replay.snapshot().historyReadBytes)
        assertEquals(1L, replay.snapshot().stagingReadBytes)

        // The large video request evicts its own staging pages, leaving audio's suffix intact.
        replay.write(video, 3L * pageBytes, readAhead, 0, readAhead.size, video.advanceHistory())
        val end = 3L * pageBytes
        assertEquals(2L * pageBytes, replay.contiguousEnd(video, 0, end))
        assertEquals(end, replay.contiguousEnd(audio, 0, end))
        val snapshot = replay.snapshot()
        assertTrue(snapshot.historyBytes + snapshot.stagingBytes + snapshot.pooledBytes <= 2 * replay.budgetBytes)
    }
    @Test
    fun incompletePagesNeverReturnUnwrittenOrEvictedBytes() {
        val replay = Media3VodReplayBuffer(pageBytes)
        val stream = Any()
        replay.register(stream)
        replay.write(stream, 0, byteArrayOf(1), 0, 1, playheadByte = 0)
        replay.write(stream, 10, byteArrayOf(2), 0, 1, playheadByte = 0)
        assertEquals(0L, replay.contiguousEnd(stream, 0L, 11L))
        assertEquals(9L, replay.contiguousEnd(stream, 9L, 11L))
        assertEquals(11L, replay.contiguousEnd(stream, 10L, 11L))
        replay.write(stream, pageBytes.toLong(), byteArrayOf(3), 0, 1, playheadByte = 0)
        assertEquals(10L, replay.contiguousEnd(stream, 10L, pageBytes.toLong() + 1))
        val end = pageBytes.toLong() + 1
        assertEquals(end, replay.contiguousEnd(stream, end, end + 1))
    }

    @Test
    fun closingForSourceReplacementOrDisposalDropsBytesAndRejectsLateWrites() {
        val old = Media3VodReplayBuffer(pageBytes)
        val sameUrl = Any()
        old.register(sameUrl)
        val bytes = byteArrayOf(8)
        old.write(sameUrl, 0, bytes, 0, 1, playheadByte = 0)
        old.promote(sameUrl, pageBytes.toLong())
        old.write(sameUrl, pageBytes.toLong(), bytes, 0, 1, playheadByte = pageBytes.toLong())
        old.close()
        old.write(sameUrl, 0, bytes, 0, 1, playheadByte = 0)
        assertEquals(0L, old.contiguousEnd(sameUrl, 0L, 1L))
        assertEquals(Media3VodReplayBuffer.Snapshot(0, 0, 0, 0, 0), old.snapshot())
        val replacement = Media3VodReplayBuffer(pageBytes)
        replacement.register(sameUrl)
        assertEquals(0L, replacement.contiguousEnd(sameUrl, 0L, 1L))
    }
}
