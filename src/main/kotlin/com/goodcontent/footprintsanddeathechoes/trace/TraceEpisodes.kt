package com.goodcontent.footprintsanddeathechoes.trace

import com.goodcontent.footprintsanddeathechoes.api.event.TraceEpisodeEvent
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
            player.serverLevel().dimension().location(), player.blockPosition(), token(player.uuid)
        ).also { returns[player.uuid] = it; save(player, it) }
        if (state.committedPublished) return
        post(player, TraceEpisodeEvent.Kind.COMMITTED, state)
        state.committedPublished = true
        save(player, state)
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

    internal fun token(player: UUID) = "$player:trace:${UUID.randomUUID()}"
    private fun validEpisodeId(value: String) = value.isNotBlank() && value.length <= 128 &&
        value.all { it.code in 0x21..0x7e }
}
