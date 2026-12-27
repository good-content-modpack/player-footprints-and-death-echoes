package com.goodcontent.footprintsanddeathechoes.events

import com.goodcontent.footprintsanddeathechoes.TracesMod
import net.minecraft.server.level.ServerPlayer
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerEvent
import net.minecraftforge.event.server.ServerStartedEvent
import net.minecraftforge.event.server.ServerStoppingEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.event.entity.living.LivingDeathEvent
import com.goodcontent.footprintsanddeathechoes.network.TracesNetwork
import net.minecraft.server.level.ServerLevel
import net.minecraftforge.event.level.BlockEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.eventbus.api.EventPriority
import com.goodcontent.footprintsanddeathechoes.api.ReturnSummaryApi
import com.goodcontent.footprintsanddeathechoes.trace.TraceEpisodes
object TracesForgeEvents {
    @SubscribeEvent
    fun onServerStarted(event: ServerStartedEvent) {
        TracesMod.getRuntime(event.server)
    }

    @SubscribeEvent
    fun onServerStopping(event: ServerStoppingEvent) {
        TracesNetwork.onServerStopping()
        TracesMod.removeRuntime(event.server)
    }

    @SubscribeEvent
    fun onServerTick(event: TickEvent.ServerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        TracesMod.getRuntime(event.server).onServerTick()
        TracesNetwork.onServerTick(event.server)
    }

    @SubscribeEvent
    fun onPlayerTick(event: TickEvent.PlayerTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val player = event.player as? ServerPlayer ?: return
        TracesMod.getRuntime(player.server).onPlayerTick(player)
    }

    @SubscribeEvent
    fun onPlayerChangedDimension(event: PlayerEvent.PlayerChangedDimensionEvent) {
        val player = event.entity as? ServerPlayer ?: return
        TracesNetwork.onPlayerChangedDimension(player)
        TracesMod.getRuntime(player.server).onPlayerChangedDimension(player, event.from)
    }

    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    fun onPlayerDeath(event: LivingDeathEvent) {
        if (event.isCanceled) return
        val player = event.entity as? ServerPlayer ?: return
        TracesMod.getRuntime(player.server).onPlayerDeath(player, event.source.msgId)
    }

    @SubscribeEvent
    fun onLogin(event: net.minecraftforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent) {
        val player = event.entity as? ServerPlayer ?: return
        val level = player.serverLevel()
        val runtime = TracesMod.getRuntime(player.server)
        runtime.onPlayerLogin(player)
        TracesNetwork.onPlayerLogin(player)
        if (com.goodcontent.footprintsanddeathechoes.server.TraceVisualFixtureGuard.allows(level)) {
            runtime.seedVisualFixture(level, player)
        }
    }

    @SubscribeEvent
    fun onLogout(event: PlayerEvent.PlayerLoggedOutEvent) {
        val player = event.entity as? ServerPlayer ?: return
        // ServerStopping closes and removes the archive owner before PlayerList's final
        // disconnects. A late logout must not create a second writer for that same world.
        TracesMod.runtimeIfPresent(player.server)?.onPlayerLogout(player)
        ReturnSummaryApi.recordLogout(player)
        TraceEpisodes.forget(player)
        TracesNetwork.onPlayerLogout(player)
    }

    @SubscribeEvent
    fun onRespawn(event: PlayerEvent.PlayerRespawnEvent) {
        val player = event.entity as? ServerPlayer ?: return
        TracesMod.getRuntime(player.server).onPlayerRespawn(player)
    }

    @SubscribeEvent
    fun onChunkLoaded(event: ChunkEvent.Load) {
        val level = event.level as? ServerLevel ?: return
        TracesMod.getRuntime(level.server).onChunkLoaded(level, event.chunk.pos.x, event.chunk.pos.z)
    }

    @SubscribeEvent
    fun onChunkUnloaded(event: ChunkEvent.Unload) {
        val level = event.level as? ServerLevel ?: return
        TracesMod.runtimeIfPresent(level.server)?.onChunkUnloaded(level, event.chunk.pos.x, event.chunk.pos.z)
    }

    // Break, piston and explosion events can describe operations that never change a block.
    // ErosionService rechecks actual loaded supports before deleting any saved footprint.
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    fun onFluidPlaced(event: BlockEvent.FluidPlaceBlockEvent) {
        if (event.isCanceled) return
        val level = event.level as? ServerLevel ?: return
        TracesMod.getRuntime(level.server).onFluidPlaced(level, event.pos)
    }


}
