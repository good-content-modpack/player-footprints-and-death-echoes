package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Player
import java.util.UUID
import kotlin.math.sqrt
import net.minecraft.world.phys.Vec3

internal data class ObservedTeleport(val from: Vec3, val destination: Vec3, val requestedAt: Long) {
    /** The event is intent. Only a bounded, near-destination observation retires the old baseline. */
    fun confirmed(position: Vec3, now: Long): Boolean = now - requestedAt in 0L..2L &&
        position.distanceToSqr(destination) <= 0.25 && position.distanceToSqr(destination) < position.distanceToSqr(from)
}

internal enum class CaptureEligibility { GROUNDED, AIRBORNE, SUPPRESSED }
internal enum class CaptureStep { NONE, LANDING, CURRENT_ONLY, SEGMENT }

internal fun captureStep(prior: CaptureEligibility, horizontalDistance: Double): CaptureStep = when {
    !horizontalDistance.isFinite() -> CaptureStep.NONE
    prior == CaptureEligibility.AIRBORNE -> CaptureStep.LANDING
    horizontalDistance < 1.0e-6 -> CaptureStep.NONE
    prior == CaptureEligibility.SUPPRESSED -> CaptureStep.CURRENT_ONLY
    else -> CaptureStep.SEGMENT
}

class CaptureService(
    private val level: ServerLevel,
    private val storage: TraceStorageManager,
    private val config: TracesConfig.Common
) {
    private data class PlayerState(
        var lastPos: net.minecraft.world.phys.Vec3,
        var lastTick: Long,
        var sequenceId: UUID,
        var sequenceIndex: Int,
        var eligibility: CaptureEligibility,
        var hasTrace: Boolean,
        var distanceSinceEmission: Double,
        var teleport: ObservedTeleport? = null,
    )

    private val states = HashMap<UUID, PlayerState>()

    fun observeTeleport(player: ServerPlayer, from: Vec3, destination: Vec3) {
        states[player.uuid]?.teleport = ObservedTeleport(from, destination, level.gameTime)
    }

    fun onPlayerTick(player: ServerPlayer): Int {
        val uid = player.uuid
        // Ground contact is the authoritative guard for footprints, not a possibly stale flight flag.
        val currentEligibility = when {
            player.isSwimming || player.isFallFlying || player.isSpectator -> CaptureEligibility.SUPPRESSED
            !player.onGround() -> CaptureEligibility.AIRBORNE
            else -> CaptureEligibility.GROUNDED
        }
        val state = states.getOrPut(uid) {
            PlayerState(player.position(), level.gameTime, UUID.randomUUID(), 0, currentEligibility, false, 0.0)
        }
        val nextPos = player.position()
        val now = level.gameTime
        val teleport = state.teleport
        if (teleport != null) {
            state.teleport = null
            if (teleport.confirmed(nextPos, now)) {
                breakSequence(state)
                state.lastPos = nextPos
                state.lastTick = now
                state.eligibility = currentEligibility
                return 0
            }
        }
        if (currentEligibility != CaptureEligibility.GROUNDED) {
            if (state.hasTrace) breakSequence(state)
            state.lastTick = level.gameTime
            state.eligibility = currentEligibility
            state.hasTrace = false
            state.distanceSinceEmission = 0.0
            state.lastPos = player.position()
            return 0
        }

        if (now <= state.lastTick) {
            return 0
        }
        state.lastTick = now

        val priorEligibility = state.eligibility
        state.eligibility = currentEligibility
        val discontinuity = player.lastPosDelta() > MAX_SEGMENT_DISTANCE || nextPos.distanceTo(state.lastPos) > MAX_SEGMENT_DISTANCE
        if (discontinuity) {
            breakSequence(state)
            state.lastPos = nextPos
            return 0
        }
        val movedDistance = horizontalDistance(nextPos.x, nextPos.z, state.lastPos.x, state.lastPos.z)
        val sample = captureStep(priorEligibility, movedDistance)
        if (sample == CaptureStep.NONE) { state.lastPos = nextPos; return 0 }
        val movement = when {
            sample == CaptureStep.LANDING -> MovementClass.JUMP_LANDING
            player.isSprinting -> MovementClass.SPRINT
            player.isCrouching -> MovementClass.SNEAK
            else -> MovementClass.WALK
        }

        val strength = when (movement) {
            MovementClass.SPRINT -> 1.25f
            MovementClass.SNEAK -> 0.6f
            MovementClass.JUMP_LANDING -> 1.05f
            else -> 1.0f
        }

        val points = mutableListOf<Vec3>()
        if (!state.hasTrace) {
            if (state.sequenceIndex > 0) {
                state.sequenceId = UUID.randomUUID()
                state.sequenceIndex = 0
            }
            points += if (sample == CaptureStep.SEGMENT) state.lastPos else nextPos
            state.hasTrace = true
            state.distanceSinceEmission = 0.0
        }
        val sampled = if (sample == CaptureStep.SEGMENT) {
            sampleSegment(state.lastPos, nextPos, state.distanceSinceEmission, captureSpacing(movement), MAX_SEGMENT_POINTS - points.size)
        } else SamplingResult(emptyList(), 0.0)
        points += sampled.points
        state.distanceSinceEmission = sampled.distanceSinceEmission
        val yaw = player.yRot.takeIf { it.isFinite() } ?: 0f
        var emitted = 0
        var omitted = sampled.truncated
        for (point in points) {
            val surface = TraceSupportResolver.resolve(level, point, FOOTPRINT_SUPPORT_DEPTH)
            if (surface == null) { omitted = true; break }
            if (storage.addFootTrace(FootTrace(
                id = UUID.randomUUID(),
                levelKey = level.dimension().location().toString(),
                x = surface.position.x, y = surface.position.y, z = surface.position.z,
                facingYaw = yaw,
                movementClass = movement,
                strength = strength,
                sequenceId = state.sequenceId,
                sequenceIndex = state.sequenceIndex,
                createdAt = now,
                sequenceEpoch = now,
                surviving = true,
                sourcePlayerInternal = player.uuid,
                support = surface.support,
            ))) { state.sequenceIndex++; emitted++ }
            else { omitted = true; break }
        }
        if (omitted) breakSequence(state)
        state.lastPos = nextPos
        return emitted
    }

    private fun breakSequence(state: PlayerState) {
        state.sequenceId = UUID.randomUUID()
        state.sequenceIndex = 0
        state.hasTrace = false
        state.distanceSinceEmission = 0.0
    }

    private fun ServerPlayer.lastPosDelta(): Double {
        return try {
            val x = xOld - this.x
            val z = zOld - this.z
            kotlin.math.sqrt(x * x + z * z)
        } catch (_: Exception) {
            0.0
        }
    }

    internal fun captureSpacing(@Suppress("UNUSED_PARAMETER") movementClass: MovementClass): Double = 0.75

    companion object {
        private const val FOOTPRINT_SUPPORT_DEPTH = 3
        internal const val MAX_SEGMENT_POINTS = 16
        internal const val MAX_SEGMENT_DISTANCE = 8.0
        data class SamplingResult(val points: List<Vec3>, val distanceSinceEmission: Double, val truncated: Boolean = false)

        internal fun sampleSegment(start: Vec3, end: Vec3, carried: Double, spacing: Double = 0.75,
                                   maxPoints: Int = MAX_SEGMENT_POINTS): SamplingResult {
            require(spacing.isFinite() && spacing > 0.0 && maxPoints > 0)
            require(carried.isFinite() && carried >= 0.0 && carried < spacing)
            val dx = end.x - start.x
            val dz = end.z - start.z
            val length = sqrt(dx * dx + dz * dz)
            if (!length.isFinite() || length < 1.0e-9) return SamplingResult(emptyList(), carried)
            val points = mutableListOf<Vec3>()
            var distance = spacing - carried
            while (distance <= length + 1.0e-9) {
                if (points.size >= maxPoints) return SamplingResult(points, 0.0, truncated = true)
                val t = (distance / length).coerceIn(0.0, 1.0)
                points += Vec3(start.x + (end.x - start.x) * t, start.y + (end.y - start.y) * t, start.z + (end.z - start.z) * t)
                distance += spacing
            }
            val remainder = (carried + length) % spacing
            return SamplingResult(points, if (remainder < 1.0e-9 || spacing - remainder < 1.0e-9) 0.0 else remainder)
        }

        internal fun horizontalDistance(x: Double, z: Double, priorX: Double, priorZ: Double): Double {
            val dx = x - priorX
            val dz = z - priorZ
            return sqrt(dx * dx + dz * dz)
        }
    }

    fun onDimensionTeleport(player: Player) {
        states.remove(player.uuid)
    }
}
