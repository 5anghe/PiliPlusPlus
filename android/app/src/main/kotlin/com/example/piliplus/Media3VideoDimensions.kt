package com.example.piliplus

import kotlin.math.roundToInt

/** Display dimensions for one session, including pixel aspect ratio and unapplied rotation. */
internal class Media3VideoDimensions {
    var width = 0
        private set
    var height = 0
        private set
    var rotationDegrees = 0
        private set

    fun reset(expectedWidth: Int?, expectedHeight: Int?) {
        val w = expectedWidth ?: 0
        val h = expectedHeight ?: 0
        val known = w > 0 && h > 0
        width = if (known) w else 0
        height = if (known) h else 0
        rotationDegrees = 0
    }

    fun update(textureWidth: Int, textureHeight: Int, rotation: Int, pixelRatio: Float): Boolean {
        // Disabling the renderer during a same-media prepare reports VideoSize.UNKNOWN.
        // Only a new open may clear the dimensions of the last frame.
        if (textureWidth <= 0 || textureHeight <= 0 || !pixelRatio.isFinite() || pixelRatio <= 0f) return false
        val scaledWidth = (textureWidth * pixelRatio).roundToInt().coerceAtLeast(1)
        val rotated = rotation % 180 != 0
        width = if (rotated) textureHeight else scaledWidth
        height = if (rotated) scaledWidth else textureHeight
        rotationDegrees = rotation
        return true
    }
}
