package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import net.minecraft.client.player.LocalPlayer
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3

/** Selects rendered notes independently of whether their original block still exists. */
object AnnotationTargeting {
    private const val MAX_REACH = 8.0
    private const val HIT_THICKNESS = 0.08

    fun pick(
        level: Level,
        player: LocalPlayer,
        annotations: List<VisibleAnnotationDto>,
    ): VisibleAnnotationDto? {
        val eye = player.eyePosition
        val end = eye.add(player.lookAngle.scale(MAX_REACH))
        val obstruction = level.clip(ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player))
        val blockingDistance = obstruction.location.takeIf { obstruction.type == HitResult.Type.BLOCK }?.distanceToSqr(eye)
            ?: MAX_REACH * MAX_REACH
        return annotations.asSequence()
            .mapNotNull { annotation ->
                val quad = SurfaceAnchorResolver.annotationQuad(level, annotation) ?: return@mapNotNull null
                val box = bounds(quad).inflate(0.02, HIT_THICKNESS, 0.02)
                visibleNoteDistance(box, eye, end, blockingDistance)?.let { annotation to it }
            }
            .minByOrNull { it.second }
            ?.first
    }

    internal fun visibleNoteDistance(box: AABB, eye: Vec3, end: Vec3, blockingDistance: Double): Double? =
        box.clip(eye, end).orElse(null)?.distanceToSqr(eye)?.takeIf { it <= blockingDistance + 1.0e-4 }

    private fun bounds(quad: SurfaceQuad): AABB {
        val positions = quad.vertices.map { it.position }
        return AABB(
            positions.minOf { it.x }, positions.minOf { it.y }, positions.minOf { it.z },
            positions.maxOf { it.x }, positions.maxOf { it.y }, positions.maxOf { it.z },
        )
    }
}
