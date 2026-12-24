package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.events.TracesForgeEvents
import com.goodcontent.footprintsanddeathechoes.commands.TracesCommands
import com.goodcontent.footprintsanddeathechoes.item.TracesItems
import com.goodcontent.footprintsanddeathechoes.logic.TraceQueryService
import com.goodcontent.footprintsanddeathechoes.network.TracesNetwork
import com.goodcontent.footprintsanddeathechoes.server.TraceServerRuntime
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import com.goodcontent.footprintsanddeathechoes.storage.ArenaDuelArchiveApi
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.fml.ModLoadingContext
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.config.ModConfig
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext
import net.minecraftforge.registries.DeferredRegister
import net.minecraftforge.registries.ForgeRegistries
import java.util.WeakHashMap

@Mod(TracesMod.MOD_ID)
class TracesMod {
    init {
        com.goodcontent.footprintsanddeathechoes.diagnostics.RuntimeDiagnostics.initialize()
        val modBus = FMLJavaModLoadingContext.get().modEventBus
        TracesItems.REGISTRY.register(modBus)
        MinecraftForge.EVENT_BUS.register(TracesForgeEvents)
        MinecraftForge.EVENT_BUS.register(TracesCommands)

        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, TracesConfig.serverSpec)
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, TracesConfig.clientSpec)

        TracesNetwork.register()
    }

    companion object {
        const val MOD_ID = "footprints_and_death_echoes"

        private val runtimes = WeakHashMap<MinecraftServer, TraceServerRuntime>()

        fun getRuntime(server: MinecraftServer): TraceServerRuntime {
            return runtimes.getOrPut(server) { TraceServerRuntime(server) }
        }

        fun runtimeIfPresent(server: MinecraftServer): TraceServerRuntime? = runtimes[server]

        fun removeRuntime(server: MinecraftServer) {
            runtimes.remove(server)?.close()
        }

        fun storageFor(server: MinecraftServer, level: ServerLevel): TraceStorageManager =
            getRuntime(server).storage(level)

        fun queryService(): TraceQueryService = TraceQueryService()

        @JvmStatic fun appendArenaDuel(level: ServerLevel, arenaId: String, trace: ByteArray): Int =
            ArenaDuelArchiveApi.append(level, arenaId, trace)

        @JvmStatic fun arenaDuelCount(level: ServerLevel, arenaId: String): Int =
            ArenaDuelArchiveApi.count(level, arenaId)

        @JvmStatic fun arenaDuel(level: ServerLevel, arenaId: String, index: Int): ByteArray? =
            ArenaDuelArchiveApi.get(level, arenaId, index)
    }
}
