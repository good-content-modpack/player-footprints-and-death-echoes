package com.goodcontent.footprintsanddeathechoes.server

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.network.CampaignApproach
import com.goodcontent.footprintsanddeathechoes.network.CampaignMark
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Player
import kotlin.math.abs

object CampaignTraces {
    private const val KEY = "footprints_and_death_echoes:campaign_approach_v1"

    /** Optional JVM entry point used after successful insertion, on the server thread. */
    @JvmStatic
    fun recordApproach(viewers: List<ServerPlayer>, path: List<BlockPos>) {
        if (!TracesConfig.common.campaignApproaches.get() || path.size !in 2..CampaignApproach.MAX_POINTS) return
        val points = LongArray(path.size) { path[it].asLong() }
        for (viewer in viewers) {
            val data = viewer.persistentData
            val persisted = data.getCompound(Player.PERSISTED_NBT_TAG)
            persisted.put(KEY, snapshot(viewer.serverLevel().dimension().location().toString(), viewer.serverLevel().gameTime, points))
            data.put(Player.PERSISTED_NBT_TAG, persisted)
        }
    }

    internal fun snapshot(dimension: String, time: Long, points: LongArray) = CompoundTag().apply {
        putString("dimension", dimension)
        putLong("time", time)
        putLongArray("path", points.copyOf())
    }

    internal fun query(viewer: ServerPlayer, center: BlockPos, radius: Int): CampaignApproach? {
        if (!TracesConfig.common.campaignApproaches.get()) return null
        val tag = viewer.persistentData.getCompound(Player.PERSISTED_NBT_TAG).getCompound(KEY)
        return visible(tag, viewer.serverLevel().dimension().location().toString(), center, radius)
    }

    internal fun visible(tag: CompoundTag, dimension: String, center: BlockPos, radius: Int): CampaignApproach? {
        if (tag.getString("dimension") != dimension) return null
        val time = tag.getLong("time")
        val path = tag.getLongArray("path")
        if (time < 0 || path.size !in 2..CampaignApproach.MAX_POINTS) return null
        val marks = mutableListOf<CampaignMark>()
        var from = BlockPos.of(path[0])
        for (i in 1..path.lastIndex) {
            val to = BlockPos.of(path[i])
            val dx = to.x - from.x
            val dz = to.z - from.z
            if (abs(dx) + abs(dz) != 1 || to.y - from.y !in -2..1) return null
            val direction = Direction.fromDelta(dx, 0, dz) ?: return null
            if (abs(from.x - center.x) <= radius && abs(from.z - center.z) <= radius) {
                marks += CampaignMark(from, direction, if (i == 1) CampaignMark.Kind.ORIGIN else CampaignMark.Kind.STEP)
            }
            if (i == path.lastIndex && abs(to.x - center.x) <= radius && abs(to.z - center.z) <= radius) {
                marks += CampaignMark(to, direction, CampaignMark.Kind.SPAWN)
            }
            from = to
        }
        return if (marks.isEmpty()) null else CampaignApproach(time, marks)
    }
}
