package com.example.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Media3VideoDimensionsTest {
    private val display = Media3VideoDimensions()

    private fun assertDisplay(width: Int, height: Int, rotation: Int = 0) {
        assertEquals(width, display.width)
        assertEquals(height, display.height)
        assertEquals(rotation, display.rotationDegrees)
    }

    @Test
    fun rendererDisabledDuringRepeatedReopensKeepsTheLastFrameGeometry() {
        display.reset(1440, 1080)
        assertTrue(display.update(1440, 1080, 0, 1f))
        repeat(3) {
            val accepted = display.update(0, 0, 0, 1f)
            assertDisplay(1440, 1080)
            assertFalse(accepted)
        }
        assertTrue(display.update(1920, 1080, 0, 1f))
        assertDisplay(1920, 1080)
    }

    @Test
    fun incompleteSizesCannotResetRotationOrPixelAspectRatio() {
        assertTrue(display.update(720, 576, 90, 16f / 15))
        assertDisplay(576, 768, 90)
        assertFalse(display.update(0, 1080, 0, 1f))
        assertFalse(display.update(1920, 0, 0, 1f))
        assertFalse(display.update(-1, -1, 0, 1f))
        assertFalse(display.update(1920, 1080, 0, Float.NaN))
        assertFalse(display.update(1920, 1080, 0, 0f))
        assertDisplay(576, 768, 90)
    }

    @Test
    fun newMediaReplacesTheOldAspectEvenIfAnUnknownSizeArrivesFirst() {
        display.reset(null, null)
        assertFalse(display.update(0, 0, 0, 1f))
        assertDisplay(0, 0)
        assertTrue(display.update(1080, 1440, 270, 1f))
        assertDisplay(1440, 1080, 270)

        display.reset(1080, 1920)
        assertFalse(display.update(0, 0, 0, 1f))
        assertDisplay(1080, 1920)
        assertTrue(display.update(720, 1280, 0, 1f))
        assertDisplay(720, 1280)

        display.reset(null, null)
        assertDisplay(0, 0)
        display.reset(640, null)
        assertDisplay(0, 0)
        assertTrue(display.update(800, 800, 0, 1f))
        assertDisplay(800, 800)
    }
}
