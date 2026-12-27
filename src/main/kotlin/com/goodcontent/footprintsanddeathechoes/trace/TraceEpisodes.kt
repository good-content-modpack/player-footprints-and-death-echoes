package com.goodcontent.footprintsanddeathechoes.trace

import com.goodcontent.footprintsanddeathechoes.api.event.TraceEpisodeEvent
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.diagnostics.RuntimeDiagnostics
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraftforge.common.MinecraftForge
import java.util.UUID

/** Owns trace journey identity and publishes domain events without knowing any consumer. */
object TraceEpisodes {
    private const val ROOT = "PlayerTracesThreadEpisode"
    internal data class ReturnState(
        val dimension: ResourceLocation,
        val origin: BlockPos,
        val episodeId: String,
        var armed: Boolean = false,
        var committedPublished: Boolean = false,
    )
    private val returns = mutableMapOf<UUID, ReturnState>()

    fun traceCommitted(player: ServerPlayer) {
        val state = state(player) ?: ReturnState(
            player.serverLevel().dimension().location(), player.blockPosition(), token(player)
        ).also { returns[player.uuid] = it; save(player, it) }
        if (state.committedPublished) return
        post(player, TraceEpisodeEvent.Kind.COMMITTED, state)
        state.committedPublished = true
        save(player, state)
    }

    fun checkReturn(player: ServerPlayer, storage: TraceStorageManager) {
        if (player.tickCount % 20 != 0) return
        val state = state(player) ?: return
        if (player.serverLevel().dimension().location() != state.dimension) {
            if (!state.armed) { state.armed = true; save(player, state) }
            return
        }
        val center = player.blockPosition()
        if (center.distSqr(state.origin) > 16.0 * 16.0) {
            if (!state.armed) { state.armed = true; save(player, state) }
            return
        }
        if (!state.armed) return
        // An archive shard can still be loading after a new trace is recorded. Keep the
        // journey armed and retry on the next player tick instead of throwing on the server thread.
        val oldOwnTrace = try {
            storage.queryTraces(
                BlockPos(center.x - 8, center.y - 8, center.z - 8),
                BlockPos(center.x + 8, center.y + 8, center.z + 8),
            ).any { it.sourcePlayerInternal == player.uuid && it.createdAt <= player.serverLevel().gameTime - 6000 }
        } catch (error: TraceReadUnavailableException) {
            if (error.status != ShardRead.Loading) {
                RuntimeDiagnostics.event("persistence", "trace.return", "deferred", "archive_not_ready")
            }
            return
        }
        if (oldOwnTrace) {
            returns.remove(player.uuid)
            clear(player)
            post(player, TraceEpisodeEvent.Kind.RETURNED, state)
        }
    }

    fun forget(player: ServerPlayer) { returns.remove(player.uuid) }

    private fun post(player: ServerPlayer, kind: TraceEpisodeEvent.Kind, state: ReturnState) {
        val dimension = ResourceKey.create<Level>(net.minecraft.core.registries.Registries.DIMENSION, state.dimension)
        MinecraftForge.EVENT_BUS.post(TraceEpisodeEvent(player, kind, state.episodeId, dimension, state.origin))
    }

    private fun state(player: ServerPlayer): ReturnState? = returns[player.uuid] ?: run {
        val persisted = player.persistentData.getCompound(Player.PERSISTED_NBT_TAG)
        if (!persisted.contains(ROOT, Tag.TAG_COMPOUND.toInt())) return@run null
        decode(persisted.getCompound(ROOT))?.also { returns[player.uuid] = it }
    }

    internal fun decode(root: CompoundTag): ReturnState? {
        if (!root.contains("origin", Tag.TAG_LONG.toInt())) return null
        val dimensionId = ResourceLocation.tryParse(root.getString("dimension"))?.takeIf { it.path.isNotEmpty() }
            ?: return null
        val episodeId = root.getString("token")
        if (!validEpisodeId(episodeId)) return null
        return ReturnState(
            dimensionId,
            BlockPos.of(root.getLong("origin")),
            episodeId,
            root.getBoolean("armed"),
            root.getBoolean("committedPublished"),
        )
    }

    private fun save(player: ServerPlayer, state: ReturnState) {
        val persisted = player.persistentData.getCompound(Player.PERSISTED_NBT_TAG)
        val root = CompoundTag()
        root.putString("dimension", state.dimension.toString())
        root.putLong("origin", state.origin.asLong())
        root.putString("token", state.episodeId)
        root.putBoolean("armed", state.armed)
        root.putBoolean("committedPublished", state.committedPublished)
        persisted.put(ROOT, root)
        player.persistentData.put(Player.PERSISTED_NBT_TAG, persisted)
    }

    private fun clear(player: ServerPlayer) {
        val persisted = player.persistentData.getCompound(Player.PERSISTED_NBT_TAG)
        persisted.remove(ROOT)
        player.persistentData.put(Player.PERSISTED_NBT_TAG, persisted)
    }

    private fun token(player: ServerPlayer) = "${player.uuid}:trace:${UUID.randomUUID()}"
    private fun validEpisodeId(value: String) = value.isNotBlank() && value.length <= 128 &&
        value.all { it.code in 0x21..0x7e }
}
