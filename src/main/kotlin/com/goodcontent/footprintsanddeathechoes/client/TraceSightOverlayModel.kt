package com.goodcontent.footprintsanddeathechoes.client

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class TraceSightOverlayTransition(
    val from: Float = 0f,
    val target: Float = 0f,
    val startedAtMillis: Long = 0L,
    val durationMillis: Long = 1L,
) {
    fun valueAt(nowMillis: Long): Float {
        if (from == target) return target
        val linear = ((nowMillis - startedAtMillis).toDouble() / durationMillis.toDouble()).coerceIn(0.0, 1.0)
        val eased = linear * linear * (3.0 - 2.0 * linear)
        return (from + (target - from) * eased).toFloat().coerceIn(0f, 1f)
    }

    fun retarget(active: Boolean, nowMillis: Long): TraceSightOverlayTransition {
        val nextTarget = if (active) 1f else 0f
        if (target == nextTarget) return this
        val current = valueAt(nowMillis)
        val fullDuration = if (active) TraceSightOverlayModel.FADE_IN_MILLIS else TraceSightOverlayModel.FADE_OUT_MILLIS
        val duration = (fullDuration * abs(nextTarget - current)).roundToLong().coerceAtLeast(1L)
        return TraceSightOverlayTransition(current, nextTarget, nowMillis, duration)
    }
}

object TraceSightOverlayModel {
    const val FADE_IN_MILLIS = 200L
    const val FADE_OUT_MILLIS = 150L

    fun alphaByte(maxAlpha: Float, visibility: Float): Int =
        (scaledAlpha(maxAlpha, visibility) * 255f).roundToInt().coerceIn(0, 255)

    fun scaledAlpha(alpha: Float, visibility: Float): Float =
        alpha.coerceIn(0f, 1f) * visibility.coerceIn(0f, 1f)

    fun argb(rgb: Int, maxAlpha: Float, visibility: Float): Int =
        (alphaByte(maxAlpha, visibility) shl 24) or (rgb and 0xFFFFFF)

    fun fontArgb(rgb: Int, maxAlpha: Float, visibility: Float): Int? {
        if (!maxAlpha.isFinite() || !visibility.isFinite()) return null
        val color = argb(rgb, maxAlpha, visibility)
        return color.takeIf { it ushr 24 >= 4 } // Vanilla Font interprets alpha 0..3 as opaque.
    }
}
