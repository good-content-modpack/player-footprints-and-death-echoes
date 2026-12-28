package com.goodcontent.footprintsanddeathechoes.prototype

import com.goodcontent.footprintsanddeathechoes.client.death.GeometryCaptureLimit
import com.goodcontent.footprintsanddeathechoes.client.death.GeometrySnapshot
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec
import net.minecraft.world.phys.Vec3

class PrototypeSamplingClock {
    private var started = 0L
    private var attemptedSlot = -1
    fun start(now: Long, firstPoseAlreadyCaptured: Boolean = false) {
        started = now
        attemptedSlot = if (firstPoseAlreadyCaptured) 0 else -1
    }

    fun expired(now: Long, durationSeconds: Int): Boolean = now - started >= (durationSeconds + 1L) * 1_000_000_000L

    fun nextAttempt(now: Long, frames: Int): Int? {
        val elapsed = (now - started).coerceAtLeast(0L)
        val slot = (elapsed / (1_000_000_000L / EchoClip.SAMPLE_RATE)).coerceAtMost(frames - 1L).toInt()
        if (slot <= attemptedSlot) return null
        attemptedSlot = slot
        return slot
    }
}

fun prototypeRootFits(position: Vec3): Boolean =
    position.x in -EchoClip.MAX_ROOT_DISPLACEMENT.toDouble()..EchoClip.MAX_ROOT_DISPLACEMENT.toDouble() &&
        position.y in -EchoClip.MAX_ROOT_DISPLACEMENT.toDouble()..EchoClip.MAX_ROOT_DISPLACEMENT.toDouble() &&
        position.z in -EchoClip.MAX_ROOT_DISPLACEMENT.toDouble()..EchoClip.MAX_ROOT_DISPLACEMENT.toDouble()

fun validatedPrototypePose(bones: FloatArray, geometry: () -> GeometrySnapshot): CapturedPose? {
    if (bones.size != EchoClip.BONE_CHANNEL_COUNT || !bones.all(EchoClipCodec::acceptsChannel)) return null
    val snapshot = try { geometry().takeIf { it.vertices.all(EchoClipCodec::acceptsChannel) } }
        catch (_: GeometryCaptureLimit) { null }
    return CapturedPose(bones, snapshot)
}

fun prototypeReplayCycle(recorded: EchoClip): Double = recorded.durationSeconds.toDouble() + 0.8

class PrototypeCaptureOwner(val session: Any, val level: Any, val player: Any) {
    fun matches(session: Any?, level: Any?, player: Any?): Boolean =
        this.session === session && this.level === level && this.player === player
}
