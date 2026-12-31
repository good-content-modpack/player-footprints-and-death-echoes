package com.goodcontent.footprintsanddeathechoes.server

import com.goodcontent.footprintsanddeathechoes.domain.*
import com.goodcontent.footprintsanddeathechoes.logic.CaptureService
import com.goodcontent.footprintsanddeathechoes.logic.TraceSupportResolver
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Mob
import net.minecraft.world.phys.Vec3
import java.util.UUID
import java.util.WeakHashMap

/** Per-level server-thread capture. A proof supplies terrain IDs even for unloaded terrain.
 * The trace archive is independent of Minecraft chunk residency. */
internal class CampaignCapture {
    private data class Stride(var last: Vec3, var tick: Long, val sequence: UUID = UUID.randomUUID(),
                              var index: Int = 0, var distance: Double = 0.0)
    private val members = WeakHashMap<Mob, Stride>()
    private val pending = ArrayDeque<FootTrace>()

    fun observe(level: ServerLevel, mob: Mob) {
        if (!mob.isAlive || !mob.onGround() || mob.isPassenger || mob.isInWaterOrBubble || mob.isInLava) {
            members.remove(mob); return
        }
        val point = mob.position()
        val prior = members[mob]
        if (prior == null || level.gameTime != prior.tick + 1 || prior.last.distanceToSqr(point) > 4.0) {
            members[mob] = Stride(point, level.gameTime)
            return
        }
        val sampled = CaptureService.sampleSegment(prior.last, point, prior.distance)
        prior.distance = sampled.distanceSinceEmission
        prior.last = point
        prior.tick = level.gameTime
        for (sample in sampled.points) {
            val surface = TraceSupportResolver.resolve(level, sample, 3)
            if (surface == null || pending.size >= MAX_PENDING) { members.remove(mob); return }
            val p = surface.position
            pending.addLast(FootTrace(UUID.randomUUID(), level.dimension().location().toString(), p.x, p.y, p.z,
                mob.yRot.takeIf { it.isFinite() } ?: 0f, MovementClass.WALK, 1f, prior.sequence, prior.index++,
                level.gameTime, level.gameTime, true,
                CampaignSource.MEMBER.idFor(CampaignForce.parse(mob.persistentData.getString("IncursionForce"))),
                support = surface.support))
        }
    }

    fun approach(dimension: String, time: Long, path: List<BlockPos>, supports: List<ResourceLocation>,
                 force: CampaignForce = CampaignForce.PILLAGERS) {
        if (path.size !in 2..(MAX_PENDING - pending.size) || supports.size != path.size ||
            CampaignTraces.packApproach(path) == null) return
        val sequence = UUID.randomUUID()
        path.forEachIndexed { index, feet ->
            val i = minOf(index, path.lastIndex - 1)
            val delta = path[i + 1].subtract(path[i])
            val yaw = requireNotNull(Direction.fromDelta(delta.x, 0, delta.z)).toYRot()
            val source = when (index) {
                0 -> CampaignSource.ORIGIN
                path.lastIndex -> CampaignSource.SPAWN
                else -> CampaignSource.STEP
            }
            pending.addLast(FootTrace(UUID.randomUUID(), dimension, feet.x + 0.5,
                feet.y + com.goodcontent.footprintsanddeathechoes.logic.CAPTURED_TRACE_OFFSET, feet.z + 0.5,
                yaw, MovementClass.WALK, 1f, sequence, index, time, time, true, source.idFor(force),
                support = TraceSupport(feet.below(), supports[index])))
        }
    }

    /** Never turn an unavailable shard into an empty one, or block the server waiting for it. */
    fun flush(storage: TraceStorageManager, now: Long) = drain(now) { trace ->
        val pos = trace.blockPos
        when (storage.maintenanceTile(pos.x shr 4, pos.z shr 4)) {
            is ShardRead.Present, ShardRead.Absent -> storage.addFootTrace(trace)
            else -> false
        }
    }

    internal fun drain(now: Long, write: (FootTrace) -> Boolean): Boolean {
        repeat(minOf(pending.size, 128)) {
            val trace = pending.first()
            if (!write(trace) && now - trace.createdAt < 1200L) return false
            pending.removeFirst()
        }
        return pending.isEmpty()
    }

    private companion object { const val MAX_PENDING = 32_768 }
}
