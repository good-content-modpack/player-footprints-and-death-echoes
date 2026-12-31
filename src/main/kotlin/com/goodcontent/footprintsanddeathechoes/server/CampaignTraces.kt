package com.goodcontent.footprintsanddeathechoes.server

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.network.CampaignApproach
import com.goodcontent.footprintsanddeathechoes.network.CampaignMark
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Mob
import net.minecraft.resources.ResourceLocation
import com.goodcontent.footprintsanddeathechoes.TracesMod
import kotlin.math.abs

object CampaignTraces {
    // Limit persisted bytes independently of a single nearby response. A long detour should
    // not erase the entire trail just because it spans more than one screenful of marks.
    private const val STORAGE_BYTES = 256 * 1024
    private const val STORAGE_POINTS = STORAGE_BYTES / Long.SIZE_BYTES

    /** Optional JVM entry point used after successful insertion, on the server thread. */
    @JvmStatic @JvmOverloads
    fun recordApproach(level: ServerLevel, path: List<BlockPos>, supports: List<ResourceLocation>, force: String = "PILLAGERS") {
        if (!TracesConfig.common.campaignApproaches.get() || level.gameTime < 0) return
        TracesMod.getRuntime(level.server).campaign(level).approach(level.dimension().location().toString(),
            level.gameTime, path, supports, com.goodcontent.footprintsanddeathechoes.domain.CampaignForce.parse(force))
    }

    @JvmStatic
    fun observeMember(mob: Mob) {
        val level = mob.level() as? ServerLevel ?: return
        if (TracesConfig.common.campaignApproaches.get()) TracesMod.getRuntime(level.server).campaign(level).observe(level, mob)
    }

    internal fun packApproach(path: List<BlockPos>): LongArray? {
        if (path.size !in 2..STORAGE_POINTS) return null
        val points = LongArray(path.size)
        for (i in path.indices) {
            val mark = path[i]
            points[i] = mark.asLong()
            if (BlockPos.of(points[i]) != mark || (i > 0 && step(path[i - 1], mark) == null)) return null
        }
        return points
    }

    private fun step(from: BlockPos, to: BlockPos): Direction? {
        val dx = to.x.toLong() - from.x
        val dz = to.z.toLong() - from.z
        if (abs(dx) + abs(dz) != 1L || to.y.toLong() - from.y !in -2L..1L) return null
        return Direction.fromDelta(dx.toInt(), 0, dz.toInt())
    }

    internal fun snapshot(dimension: String, time: Long, points: LongArray) = CompoundTag().apply {
        putString("dimension", dimension)
        putLong("time", time)
        putLongArray("path", points.copyOf())
    }

    internal fun visible(tag: CompoundTag, dimension: String, center: BlockPos, radius: Int): CampaignApproach? {
        if (tag.getString("dimension") != dimension || !tag.contains("time", Tag.TAG_LONG.toInt()) ||
            !tag.contains("path", Tag.TAG_LONG_ARRAY.toInt())) return null
        val time = tag.getLong("time")
        val path = tag.getLongArray("path")
        if (time < 0 || path.size !in 2..STORAGE_POINTS) return null
        val marks = mutableListOf<CampaignMark>()
        var from = BlockPos.of(path[0])
        for (i in 1..path.lastIndex) {
            val to = BlockPos.of(path[i])
            val direction = step(from, to) ?: return null
            if (abs(from.x - center.x) <= radius && abs(from.z - center.z) <= radius) {
                marks += CampaignMark(from, direction, if (i == 1) CampaignMark.Kind.ORIGIN else CampaignMark.Kind.STEP)
            }
            if (i == path.lastIndex && abs(to.x - center.x) <= radius && abs(to.z - center.z) <= radius) {
                marks += CampaignMark(to, direction, CampaignMark.Kind.SPAWN)
            }
            from = to
        }
        if (marks.isEmpty()) return null
        if (marks.size <= CampaignApproach.MAX_POINTS) return CampaignApproach(time, marks)
        // Retain the nearest marks and their original directions; never join clipped segments.
        val nearest = marks.indices.sortedBy { marks[it].feet.distSqr(center) }
            .take(CampaignApproach.MAX_POINTS).sorted()
        return CampaignApproach(time, nearest.map(marks::get))
    }
}
