package com.example.piliplus

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Media3ResumingDataSourceTest {
    private val unknown = C.LENGTH_UNSET.toLong()
    private val tag = mapOf("eTaG" to listOf("\"vod-1\""))

    private fun partial(
        range: String = "bytes 139264-401407/524288",
        headers: Map<String, List<String>> = tag,
        opened: Long = 262144,
    ) = Media3ResumeEntity.parse(
        206, headers + ("Content-Range" to listOf(range)), 139264, 262144, opened,
    )

    @Test
    fun boundedRequestKeepsItsOriginalEndAcrossMultipleResumes() {
        val first = Media3ResumeEntity.parse(
            206, tag + ("content-range" to listOf("bytes 8192-401407/524288")), 8192, 393216, 393216,
        )
        assertEquals(Media3ResumeEntity("\"vod-1\"", 524288, 401408), first)
        assertEquals(first, partial())
        val last = Media3ResumeEntity.parse(
            206, tag + ("CONTENT-RANGE" to listOf("BYTES 270336-401407/524288")), 270336, 131072, 131072,
        )
        assertEquals(first, last)
    }

    @Test
    fun unboundedFullResponseAndItsTailDescribeTheSameEntity() {
        val full = Media3ResumeEntity.parse(
            200, tag + ("Content-Length" to listOf("524288")), 0, unknown, 524288,
        )
        assertEquals(Media3ResumeEntity("\"vod-1\"", 524288, 524288), full)
        assertEquals(full, Media3ResumeEntity.parse(
            206, tag + ("Content-Range" to listOf("bytes 131072-524287/524288")), 131072, unknown, unknown,
        ))
        assertNull(Media3ResumeEntity.parse(
            206, tag + ("Content-Range" to listOf("bytes 131072-524286/524288")), 131072, unknown, unknown,
        ))
        assertNull(Media3ResumeEntity.parse(200, tag, 0, unknown, unknown))
    }

    @Test
    fun rejectsChangedEntityOrTotalEvenWhenTheRequestedRangeMatches() {
        val expected = partial()
        assertNotEquals(expected, partial(headers = mapOf("ETag" to listOf("\"vod-2\""))))
        assertNotEquals(expected, partial(range = "bytes 139264-401407/524289"))
    }

    @Test
    fun rejectsMissingWeakOrAmbiguousValidatorsAndEncodedBodies() {
        assertNull(partial(headers = emptyMap()))
        assertNull(partial(headers = mapOf("ETag" to listOf("W/\"vod-1\""))))
        assertNull(partial(headers = mapOf("ETag" to listOf("vod-1"))))
        assertNull(partial(headers = tag + ("ETAG" to listOf("\"vod-2\""))))
        assertNull(partial(headers = tag + ("Content-Encoding" to listOf("gzip"))))
    }

    @Test
    fun rejectsShiftedShortOversizedOrMalformedRanges() {
        for (range in listOf(
            "bytes 139263-401406/524288",
            "bytes 139264-401406/524288",
            "bytes 139264-401408/524288",
            "bytes 139264-401407/401407",
            "bytes 139264-401407/*",
            "bytes 139264-401407/9223372036854775808",
            "bytes 139264-401407/524288, 1-3/524288",
        )) assertNull(range, partial(range))
    }

    @Test
    fun rejectsConflictingLengthsAndUnexpectedStatus() {
        assertNull(partial(opened = 262143))
        assertNull(partial(headers = tag + ("Content-Length" to listOf("262145"))))
        assertNull(partial(headers = tag + ("Content-Length" to listOf("262144", "262143"))))
        assertNull(Media3ResumeEntity.parse(416, tag, 0, 1, 1))
    }
}
