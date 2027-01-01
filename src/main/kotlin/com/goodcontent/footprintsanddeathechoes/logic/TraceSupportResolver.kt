package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.domain.TraceSupport
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.SnowLayerBlock
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.CollisionContext
import net.minecraft.world.phys.shapes.VoxelShape
import kotlin.math.floor

data class ResolvedTraceSurface(
    val position: Vec3,
    val support: TraceSupport,
)

object TraceSupportResolver {
    fun resolve(level: ServerLevel, point: Vec3, maxDepth: Int): ResolvedTraceSurface? {
        if (!point.x.isFinite() || !point.y.isFinite() || !point.z.isFinite()) return null
        val x = floor(point.x).toInt()
        val z = floor(point.z).toInt()
        val startY = floor(point.y + STEP_TOLERANCE).toInt().coerceIn(level.minBuildHeight, level.maxBuildHeight - 1)
        val localX = point.x - x
        val localZ = point.z - z
        // Player-traces runs from player-tick hooks. Never turn a telemetry lookup into a
        // synchronous chunk load or world-generation request; support is absent until the
        // containing chunk is already available to the server.
        val chunk = level.chunkSource.getChunkNow(x shr 4, z shr 4) ?: return null
        for (y in startY downTo maxOf(level.minBuildHeight, startY - maxDepth.coerceAtLeast(0))) {
            val blockPos = BlockPos(x, y, z)
            val state = chunk.getBlockState(blockPos)
            // Snow layers are temporary cover, not a second persistent floor. Keep the
            // backing support through accumulation and melt (including the empty first layer).
            if (state.isAir || state.block is SnowLayerBlock) continue
            val shape = state.getCollisionShape(level, blockPos, CollisionContext.empty())
            val top = sampledTraceTop(shape, localX, localZ, point.y - blockPos.y) ?: continue
            return ResolvedTraceSurface(
                Vec3(point.x, blockPos.y + top + CAPTURED_TRACE_OFFSET, point.z),
                TraceSupport(blockPos.immutable(), BuiltInRegistries.BLOCK.getKey(state.block)),
            )
        }
        return null
    }

}

/** Visible snow is one eighth taller than collision, even at the first layer. */
internal fun visibleSnow(level: Level, support: BlockPos): Double {
    val above = level.getBlockState(support.above())
    return if (above.block is SnowLayerBlock) above.getValue(SnowLayerBlock.LAYERS) / 8.0 else 0.0
}

internal const val CAPTURED_TRACE_OFFSET = 0.012

/** Local shape height at the actual X/Z, limited relative to the actor's feet. */
internal fun sampledTraceTop(shape: VoxelShape, x: Double, z: Double, localFeetY: Double): Double? =
    collisionTopAt(shape, x, z, localFeetY + STEP_TOLERANCE)

internal fun collisionTopAt(shape: VoxelShape, x: Double, z: Double, maximumLocalY: Double = Double.POSITIVE_INFINITY): Double? {
    val tolerance = 1.0e-6
    var top = Double.NEGATIVE_INFINITY
    shape.forAllBoxes { minX, _, minZ, maxX, maxY, maxZ ->
        if (x >= minX - tolerance && x <= maxX + tolerance && z >= minZ - tolerance && z <= maxZ + tolerance &&
            maxY <= maximumLocalY + tolerance) top = maxOf(top, maxY)
    }
    return top.takeIf(Double::isFinite)
}

private const val STEP_TOLERANCE = 0.25
