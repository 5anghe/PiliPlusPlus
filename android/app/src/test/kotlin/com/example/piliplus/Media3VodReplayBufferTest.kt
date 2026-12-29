package com.example.piliplus

import androidx.media3.common.C
import androidx.media3.exoplayer.upstream.DefaultAllocator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3VodReplayBufferTest {
    private val pageBytes = 16 * 1024

    @Test
    fun backwardReadReturnsOriginalBytesAcrossPageBoundaries() {
        val replay = Media3VodReplayBuffer(4 * pageBytes)
        val video = Any()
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
    fun fullHistoryKeepsRotatingWithFullReadAheadAndForwardAllocator() {
        val budget = 4 * C.DEFAULT_BUFFER_SEGMENT_SIZE
        val replay = Media3VodReplayBuffer(budget)
        val forward = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val video = Any()
        val highBitrateRead = ByteArray(budget) { (it % 173).toByte() }
        val replayed = ByteArray(1)
        val forwardSamples = ArrayDeque(List(4) { forward.allocate() })
        replay.write(video, 0, highBitrateRead, 0, budget, playheadByte = 0)
        for (index in 1..20) {
            val start = index.toLong() * budget
            replay.write(video, start, highBitrateRead, 0, budget, playheadByte = start)
            val snapshot = replay.snapshot()
            assertEquals(budget, snapshot.historyBytes)
            assertEquals(budget, snapshot.stagingBytes)
            assertEquals(0, snapshot.pooledBytes)
            assertEquals(1, replay.read(video, start - 1, replayed, 0, 1))
            assertArrayEquals(byteArrayOf(highBitrateRead.last()), replayed)
            if (index > 1) assertFalse(replay.contains(video, start - budget - 1))
            assertEquals(budget, forward.totalBytesAllocated)
            forward.release(forwardSamples.removeFirst())
            assertTrue(forward.totalBytesAllocated < budget)
            forwardSamples.addLast(forward.allocate())
        }
    }

    @Test
    fun audioAndVideoShareTheBudgetButNeverReadEachOthersRanges() {
        val replay = Media3VodReplayBuffer(2 * pageBytes + 7)
        val video = Any()
        val audio = Any()
        val target = ByteArray(1)
        replay.write(video, 0, byteArrayOf(18), 0, 1, playheadByte = 0)
        replay.write(audio, 0, byteArrayOf(29), 0, 1, playheadByte = 0)
        assertEquals(1, replay.read(audio, 0, target, 0, 1))
        assertArrayEquals(byteArrayOf(29), target)
        assertEquals(1, replay.read(video, 0, target, 0, 1))
        assertArrayEquals(byteArrayOf(18), target)
        assertEquals(2 * pageBytes, replay.snapshot().stagingBytes)
        replay.invalidate(video)
        assertFalse(replay.contains(video, 0))
        assertTrue(replay.contains(audio, 0))
    }

    @Test
    fun incompletePagesNeverReturnUnwrittenOrEvictedBytes() {
        val replay = Media3VodReplayBuffer(pageBytes)
        val stream = Any()
        replay.write(stream, 0, byteArrayOf(1), 0, 1, playheadByte = 0)
        replay.write(stream, 10, byteArrayOf(2), 0, 1, playheadByte = 0)
        assertFalse(replay.contains(stream, 0))
        assertFalse(replay.contains(stream, 9))
        assertTrue(replay.contains(stream, 10))
        replay.write(stream, pageBytes.toLong(), byteArrayOf(3), 0, 1, playheadByte = 0)
        assertFalse(replay.contains(stream, 10))
        assertFalse(replay.contains(stream, pageBytes.toLong() + 1))
    }

    @Test
    fun closingForSourceReplacementOrDisposalDropsBytesAndRejectsLateWrites() {
        val old = Media3VodReplayBuffer(pageBytes)
        val sameUrl = Any()
        val bytes = byteArrayOf(8)
        old.write(sameUrl, 0, bytes, 0, 1, playheadByte = 0)
        old.write(sameUrl, pageBytes.toLong(), bytes, 0, 1, playheadByte = pageBytes.toLong())
        old.close()
        old.write(sameUrl, 0, bytes, 0, 1, playheadByte = 0)
        assertFalse(old.contains(sameUrl, 0))
        assertEquals(Media3VodReplayBuffer.Snapshot(0, 0, 0, 0), old.snapshot())
        val replacement = Media3VodReplayBuffer(pageBytes)
        assertFalse(replacement.contains(sameUrl, 0))
    }
}
