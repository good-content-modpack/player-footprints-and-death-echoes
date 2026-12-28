package com.goodcontent.footprintsanddeathechoes.commands

import com.goodcontent.footprintsanddeathechoes.TracesMod
import com.goodcontent.footprintsanddeathechoes.logic.TraceQueryService
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.arguments.FloatArgumentType
import net.minecraft.ChatFormatting
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import java.util.WeakHashMap
import net.minecraft.server.MinecraftServer
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException

import net.minecraftforge.event.RegisterCommandsEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
object TracesCommands {
    private val exportCooldowns = WeakHashMap<MinecraftServer, TraceExportCooldown>()

    @SubscribeEvent
    fun onRegisterCommands(event: RegisterCommandsEvent) {
        val dispatcher = event.dispatcher
        dispatcher.register(
            Commands.literal("footprintsanddeathechoes")
                .then(
                    Commands.literal("debug")
                        .requires { it.hasPermission(2) }
                        .then(
                            Commands.literal("stats").executes { ctx ->
                                val server = ctx.source.server
                                val runtime = TracesMod.getRuntime(server)
                                ctx.source.sendSystemMessage(Component.literal("active levels: ${runtime.storageCount()}"))
                                1
                            }
                        )
                        .then(
                            Commands.literal("nearby").executes { ctx ->
                                val source = ctx.source
                                val player = source.player ?: return@executes 0
                                val level = player.serverLevel()
                                val (min, max) = traceColumnBounds(player.blockPosition(), 24, level.minBuildHeight, level.maxBuildHeight)
                                val storage = TracesMod.storageFor(source.server, level)
                                val count = try { storage.queryAnnotations(min, max).size } catch (_: TraceReadUnavailableException) {
                                    source.sendFailure(Component.literal("Trace archive unavailable; try again shortly"))
                                    return@executes 0
                                }
                                source.sendSystemMessage(Component.literal("annotations nearby: ${count}"))
                                1
                            }
                        )
                        .then(
                            Commands.literal("probe").executes { ctx ->
                                val source = ctx.source
                                val player = source.player ?: return@executes 0
                                val msg = com.goodcontent.footprintsanddeathechoes.item.trafficProbeReport {
                                    TraceQueryService().trafficPotential(player.serverLevel(), player.blockPosition())
                                }
                                source.sendSystemMessage(Component.literal(msg).withStyle(ChatFormatting.GREEN))
                                1
                            }
                        )
                        .then(
                            Commands.literal("storage").executes { ctx ->
                                val runtime = TracesMod.getRuntime(ctx.source.server)
                                sourceStorageLine(ctx.source, runtime.storageCount())
                                ctx.source.sendSystemMessage(Component.literal(runtime.storageOutageStatus()))
                                1
                            }
                        )
                        .then(
                            Commands.literal("graph").executes { ctx ->
                                ctx.source.sendSystemMessage(Component.literal("guidance graph active, no synthetic routes emitted"))
                                1
                            }
                        )
                        .then(
                            Commands.literal("annotation").then(
                                Commands.argument("id", StringArgumentType.string()).executes { ctx ->
                                    val player = ctx.source.player ?: return@executes 0
                                    executeAnnotationLookup(StringArgumentType.getString(ctx, "id"),
                                        { id -> TracesMod.getRuntime(player.server).storage(player.serverLevel()).annotationById(id) },
                                        { ctx.source.sendSystemMessage(Component.literal(it)) },
                                        { ctx.source.sendFailure(Component.literal(it)) })
                                }
                            )
                        )
                )
                .then(
                    Commands.literal("export").requires { it.hasPermission(2) }.then(
                        Commands.argument("format", StringArgumentType.word()).executes { ctx ->
                            val source = ctx.source
                            val format = traceExportFormat(StringArgumentType.getString(ctx, "format"), source.hasPermission(2))
                            if (format == null) {
                                source.sendFailure(Component.literal("format must be json or csv"))
                                return@executes 0
                            }
                            val player = source.player ?: return@executes 0
                            val admission = synchronized(exportCooldowns) { exportCooldowns.getOrPut(player.server) { TraceExportCooldown() } }
                            if (!admission.admit(player.uuid, player.server.overworld().gameTime)) {
                                source.sendFailure(Component.literal("Trace export is on cooldown; try again shortly"))
                                return@executes 0
                            }
                            val level = player.serverLevel()
                            val (min, max) = traceColumnBounds(player.blockPosition(), 160, level.minBuildHeight, level.maxBuildHeight)
                            val storage = TracesMod.getRuntime(player.server).storage(level)
                            val sample = try { sampleTraceExport(min, max, storage::maintenanceTile) }
                            catch (_: TraceReadUnavailableException) {
                                source.sendFailure(Component.literal("Trace archive unavailable; try again shortly"))
                                return@executes 0
                            }
                            source.sendSystemMessage(Component.literal(formatTraceExport(sample, format)))
                            if (sample.truncated && format == TraceExportFormat.CSV)
                                source.sendSystemMessage(Component.literal("Export limited to 128 matching rows and 4096 examined records"))
                            1
                        }
                    )
                )
                .then(
                    Commands.literal("dev")
                        .requires { source ->
                            val player = source.player
                            player != null && traceFixtureCommandAllowed(
                                com.goodcontent.footprintsanddeathechoes.server.TraceVisualFixtureGuard.allows(source.level),
                                source.hasPermission(2),
                                !source.server.isDedicatedServer && !source.server.isPublished &&
                                    source.server.isSingleplayerOwner(player.gameProfile),
                            )
                        }
                        .then(
                            Commands.literal("preparecapture")
                                .executes { ctx ->
                                    val player = ctx.source.player ?: return@executes 0
                                    TracesMod.getRuntime(player.server).preparePlayerCaptureFixture(player.serverLevel(), player)
                                    ctx.source.sendSuccess({ Component.literal("player capture fixture prepared") }, false)
                                    1
                                }
                        )
                        .then(
                            Commands.literal("captureyaw")
                                .then(Commands.argument("degrees", FloatArgumentType.floatArg(-180f, 180f))
                                    .executes { ctx ->
                                        val player = ctx.source.player ?: return@executes 0
                                        TracesMod.getRuntime(player.server).setPlayerCaptureYaw(
                                            player.serverLevel(), player, FloatArgumentType.getFloat(ctx, "degrees"),
                                        )
                                        1
                                    }
                                )
                        )
                        .then(
                            Commands.literal("verifycapture")
                                .executes { ctx ->
                                    val player = ctx.source.player ?: return@executes 0
                                    runTraceFixtureCommand({ ctx.source.sendFailure(Component.literal(it)) }) {
                                        TracesMod.getRuntime(player.server).verifyPlayerCaptureFixture(player.serverLevel(), player)
                                        ctx.source.sendSuccess({ Component.literal("player capture verified") }, false)
                                    }
                                }
                        )
                        .then(
                            Commands.literal("die")
                                .executes { ctx ->
                                    val player = ctx.source.player ?: return@executes 0
                                    player.kill()
                                    1
                                }
                        )
                        .then(
                            Commands.literal("deathview")
                                .executes { ctx ->
                                    val player = ctx.source.player ?: return@executes 0
                                    runTraceFixtureCommand({ ctx.source.sendFailure(Component.literal(it)) }) {
                                        TracesMod.getRuntime(player.server).prepareDeathTraceView(player.serverLevel(), player)
                                    }
                                }
                        )
                        .then(
                            Commands.literal("fixture")
                                .executes { ctx ->
                                    if (!com.goodcontent.footprintsanddeathechoes.config.TracesConfig.common.devVisualFixture.get() && !java.lang.Boolean.getBoolean("traces.visualValidation")) {
                                        ctx.source.sendFailure(Component.literal("devVisualFixture is disabled"))
                                        return@executes 0
                                    }
                                    val player = ctx.source.player ?: return@executes 0
                                    TracesMod.getRuntime(player.server).seedVisualFixture(player.serverLevel(), player)
                                    ctx.source.sendSuccess({ Component.literal("visual fixture seeded") }, true)
                                    1
                                }
                        )
                        .then(
                            Commands.literal("connected")
                                .executes { ctx ->
                                    if (!com.goodcontent.footprintsanddeathechoes.config.TracesConfig.common.devVisualFixture.get() && !java.lang.Boolean.getBoolean("traces.visualValidation")) {
                                        ctx.source.sendFailure(Component.literal("devVisualFixture is disabled"))
                                        return@executes 0
                                    }
                                    val player = ctx.source.player ?: return@executes 0
                                    TracesMod.getRuntime(player.server).connectVisualFixture(player.serverLevel(), player)
                                    ctx.source.sendSuccess({ Component.literal("visual fixture connected") }, false)
                                    1
                                }
                        )
                        .then(
                            Commands.literal("disconnected")
                                .executes { ctx ->
                                    if (!com.goodcontent.footprintsanddeathechoes.config.TracesConfig.common.devVisualFixture.get() && !java.lang.Boolean.getBoolean("traces.visualValidation")) {
                                        ctx.source.sendFailure(Component.literal("devVisualFixture is disabled"))
                                        return@executes 0
                                    }
                                    val player = ctx.source.player ?: return@executes 0
                                    TracesMod.getRuntime(player.server).disconnectVisualFixture(player.serverLevel(), player)
                                    ctx.source.sendSuccess({ Component.literal("visual fixture disconnected") }, false)
                                    1
                                }
                        )
                        .then(
                            Commands.literal("occlusion")
                                .executes { ctx ->
                                    if (!com.goodcontent.footprintsanddeathechoes.config.TracesConfig.common.devVisualFixture.get() && !java.lang.Boolean.getBoolean("traces.visualValidation")) {
                                        ctx.source.sendFailure(Component.literal("devVisualFixture is disabled"))
                                        return@executes 0
                                    }
                                    val player = ctx.source.player ?: return@executes 0
                                    TracesMod.getRuntime(player.server).occludeVisualFixture(player.serverLevel())
                                    ctx.source.sendSuccess({ Component.literal("visual occlusion fixture placed") }, false)
                                    1
                                }
                        )
                )
        )
    }

    private fun sourceStorageLine(source: CommandSourceStack, levels: Int) {
        source.sendSystemMessage(Component.literal("storage dimensions loaded: $levels"))
    }
}
