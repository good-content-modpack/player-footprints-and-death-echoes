package com.goodcontent.footprintsanddeathechoes.api

import com.goodcontent.footprintsanddeathechoes.TracesMod
import com.goodcontent.footprintsanddeathechoes.storage.AnnotationUpdateIndex
import com.goodcontent.footprintsanddeathechoes.storage.DeathTraceSavedData
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerPlayer
import java.util.UUID

data class ReturnSummary(
    val distinctNewPathSequences: Int,
    val changedNotes: Int,
    val bloodPools: Int,
    val deathEchoes: Int,
) {
    fun hasChanges(): Boolean = distinctNewPathSequences + changedNotes + bloodPools + deathEchoes > 0
}

sealed interface ReturnSummaryResult {
    data class Ready(val summary: ReturnSummary) : ReturnSummaryResult
    data object NoBaseline : ReturnSummaryResult
    data object Pending : ReturnSummaryResult
    data object Unavailable : ReturnSummaryResult
}

/** Truthful login-area changes since this player's last logout in this dimension. */
object ReturnSummaryApi {
    private const val ROOT = "PlayerTracesReturnHistory"
    private const val RADIUS = 96

    /** Server thread only. Pending starts/observes a cold load; callers may retry a bounded number of later ticks. */
    @JvmStatic fun summarize(player: ServerPlayer): ReturnSummaryResult {
        val level = player.serverLevel()
        val key = level.dimension().location().toString()
        val history = player.persistentData.getCompound(PlayerTag.PERSISTED).getCompound(ROOT)
        val cutoff = cutoff(history, key) ?: return ReturnSummaryResult.NoBaseline
        val now = level.gameTime
        if (now < cutoff) {
            recordLogout(player)
            return ReturnSummaryResult.NoBaseline
        }
        return readSummary { readArea(player, cutoff) }
    }

    private fun readArea(player: ServerPlayer, cutoff: Long): ReturnSummary {
        val level = player.serverLevel()
        val center = player.blockPosition()
        val min = BlockPos(center.x - RADIUS, center.y - RADIUS, center.z - RADIUS)
        val max = BlockPos(center.x + RADIUS, center.y + RADIUS, center.z + RADIUS)
        val storage = TracesMod.getRuntime(player.server).storage(level)
        val paths = storage.queryTracesAfter(min, max, cutoff).asSequence()
            .filter { it.sourcePlayerInternal != player.uuid }
            .map { it.sequenceId }.distinct().count()
        val updates = AnnotationUpdateIndex.get(level)
        val notes = storage.queryAnnotations(min, max).count { annotation ->
            annotation.createdByInternal != player.uuid && (updates.updatedAt(annotation.id)?.let { it > cutoff } == true)
        }
        val deaths = TracesMod.getRuntime(player.server).deathTraces(level)
        val (pools, echoes) = recentOtherDeaths(deaths, player.uuid, player.x, player.z, cutoff)
        return ReturnSummary(paths, notes, pools, echoes)
    }

    internal fun recentOtherDeaths(deaths: DeathTraceSavedData, viewer: UUID, x: Double, z: Double, cutoff: Long): Pair<Int, Int> {
        val pools = deaths.poolsWithin(x - RADIUS, x + RADIUS, z - RADIUS, z + RADIUS)
            .count { it.createdAt > cutoff && it.ownerId != viewer }
        val echoes = deaths.echoesWithin(x - RADIUS, x + RADIUS, z - RADIUS, z + RADIUS)
            .count { it.createdAt > cutoff && it.ownerId != viewer }
        return pools to echoes
    }

    internal fun cutoff(history: CompoundTag, dimension: String): Long? =
        if (history.contains(dimension, Tag.TAG_LONG.toInt())) history.getLong(dimension).takeIf { it >= 0 } else null

    internal fun readSummary(read: () -> ReturnSummary): ReturnSummaryResult = try { ReturnSummaryResult.Ready(read()) }
    catch (error: TraceReadUnavailableException) {
        if (error.status == ShardRead.Loading) ReturnSummaryResult.Pending else ReturnSummaryResult.Unavailable
    }

    @JvmStatic fun recordLogout(player: ServerPlayer) {
        val persisted = player.persistentData.getCompound(PlayerTag.PERSISTED)
        val history = persisted.getCompound(ROOT)
        history.putLong(player.serverLevel().dimension().location().toString(), player.serverLevel().gameTime)
        persisted.put(ROOT, history)
        player.persistentData.put(PlayerTag.PERSISTED, persisted)
    }

    private object PlayerTag { const val PERSISTED = "PlayerPersisted" }
}
