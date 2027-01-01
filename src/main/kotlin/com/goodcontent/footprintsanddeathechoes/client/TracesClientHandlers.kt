package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.network.TracesNetwork
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.chat.Component
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.client.event.InputEvent
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.client.event.RenderLevelStageEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.level.ChunkEvent
import net.minecraftforge.event.level.LevelEvent
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod

@Mod.EventBusSubscriber(value = [Dist.CLIENT], bus = Mod.EventBusSubscriber.Bus.MOD)
object TracesClientKeyBindings {
    @SubscribeEvent
    @JvmStatic
    fun onRegisterBindings(event: RegisterKeyMappingsEvent) {
        event.register(TracesClientConfig.revealToggle)
        event.register(TracesClientConfig.placeAnnotation)
    }

    @SubscribeEvent
    @JvmStatic
    fun onRegisterOverlays(event: RegisterGuiOverlaysEvent) {
        event.registerAboveAll("trace_owner") { _, graphics, _, width, height ->
            TraceObservations.render(graphics, width, height)
        }
    }

}

@Mod.EventBusSubscriber(value = [Dist.CLIENT], bus = Mod.EventBusSubscriber.Bus.FORGE)
object TracesClientHandlers {
    internal const val REVEAL_QUERY_INTERVAL_TICKS = 5
    internal const val HIDDEN_QUERY_INTERVAL_TICKS = 100
    private val queryCadence = TraceQueryCadence()
    private val revealGesture = RevealGesture()
    private val scoutStatus by lazy {
        try {
            Class.forName("com.goodcontent.scoutyourspawn.client.ClientForgeEvents").getMethod("scouting")
        } catch (_: ReflectiveOperationException) {
            null // Scout Your Spawn is optional.
        }
    }

    @SubscribeEvent
    @JvmStatic
    fun onRenderLevelStage(event: RenderLevelStageEvent) {
        TracesClientRenderer.onRenderLevelStage(event)
    }

    @SubscribeEvent
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    fun onKeyInput(event: InputEvent.Key) = drainBlockedInput()

    @SubscribeEvent
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    fun onMouseInput(event: InputEvent.MouseButton.Post) = drainBlockedInput()

    private fun drainBlockedInput() {
        if (!inputContextAvailable(Minecraft.getInstance())) {
            traceInput(false)
            revealGesture.reset()
        }
    }

    private fun traceInput(allowed: Boolean): TraceInputActions = consumeTraceInput(allowed,
        TracesClientConfig.revealToggle::consumeClick, TracesClientConfig.placeAnnotation::consumeClick)

    private fun applyTraceInput(mc: Minecraft) {
        val allowed = inputContextAvailable(mc) && mc.isWindowActive
        val actions = traceInput(allowed)
        val reveal = revealGesture.update(allowed && !TracesClientState.scouting, actions.toggle,
            TracesClientConfig.revealToggle.isDown, net.minecraft.Util.getMillis())
        if (reveal == RevealGesture.Action.LAYERS) {
            mc.setScreen(TraceLayerScreen())
            return
        }
        if (reveal == RevealGesture.Action.TOGGLE) {
            TracesClientState.toggleOverlay()
            queryCadence.reset()
            mc.player?.displayClientMessage(
                Component.translatable(
                    if (TracesClientState.overlayEnabled) "message.traces.enabled" else "message.traces.disabled"
                ),
                true,
            )
        }
        if (actions.edit) {
            val bound = TracesClientConfig.placeAnnotation.key
            val openingKey = bound.value.takeIf { bound.type == InputConstants.Type.KEYSYM }
            if (mc.player != null) {
                val blockHit = (mc.hitResult as? net.minecraft.world.phys.BlockHitResult)
                    ?.takeIf { it.type == net.minecraft.world.phys.HitResult.Type.BLOCK }
                val targetedAnnotation = AnnotationTargeting.pick(
                    mc.level ?: return,
                    mc.player ?: return,
                    if (TraceLayers.shown(TraceLayer.NOTES)) TracesClientState.visibleAnnotations() else emptyList(),
                )
                val target = targetedAnnotation?.let { net.minecraft.core.BlockPos(it.x, it.y, it.z) }
                    ?: blockHit?.blockPos
                if (target != null) {
                    val recent = runCatching { com.goodcontent.footprintsanddeathechoes.client.death.DeathEchoRecorder.freezeRecentAnnotationClip() }
                    val existing = targetedAnnotation ?: TracesClientState.visibleAnnotations().firstOrNull {
                        it.x == target.x && it.y == target.y && it.z == target.z
                    }
                    val retained = AnnotationDrafts.retainedAt(target)
                    if (retained != null) {
                        mc.setScreen(AnnotationEditScreen(retained, openingKeyCode = openingKey))
                    } else if (existing == null || existing.canEdit) {
                        mc.setScreen(AnnotationEditScreen(
                            target, existing, recent.getOrNull(), recent.exceptionOrNull()?.message.orEmpty(), openingKeyCode = openingKey,
                        ))
                    } else {
                        mc.player?.displayClientMessage(Component.literal("This note belongs to another player"), true)
                    }
                } else {
                    // Air-target key explicitly opens previous-connection drafts as read-only text.
                    AnnotationDrafts.previousSessionDraft()?.let { mc.setScreen(AnnotationEditScreen(it, openingKeyCode = openingKey)) }
                }
                if (mc.screen is AnnotationEditScreen && java.lang.Boolean.getBoolean("traces.visualValidation"))
                    TracesClientLog.LOGGER.info("TRACES_VISUAL_EDITOR_OPENED key={}", openingKey)
            }
        }
    }

    internal fun inputContextAvailable(mc: Minecraft): Boolean =
        inputContextAvailable(mc.player != null, mc.screen != null, mc.player?.isPassenger == true)

    internal fun inputContextAvailable(playerPresent: Boolean, screenOpen: Boolean, mounted: Boolean): Boolean =
        playerPresent && !screenOpen && !mounted

    @SubscribeEvent
    @JvmStatic
    fun onClientTick(_event: TickEvent.ClientTickEvent) {
        if (_event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        com.goodcontent.footprintsanddeathechoes.client.death.DeathEchoRecorder.clientTick(mc)
        if (mc.level?.let { TracesClientState.invalidateOtherDimension(it.dimension().location().toString()) } == true) queryCadence.reset()
        AnnotationDrafts.observeContext()
        val scouting = mc.player?.isSpectator == true && scoutStatus?.invoke(null) == true
        if (scouting != TracesClientState.scouting) {
            TracesClientState.scouting = scouting
            queryCadence.reset()
        }
        applyTraceInput(mc)
        TraceSightOverlayRenderer.updateTarget(
            TracesClientState.overlayEnabled && mc.level != null && mc.player != null &&
                (mc.screen == null || mc.screen is TraceLayerScreen),
        )
        val start = if (TraceFixtureTiming.enabled) System.nanoTime() else 0L
        TraceObservations.tick()
        val player = mc.player ?: return
        if (TraceFixtureTiming.enabled && mc.screen == null && TracesClientState.lastPayloadTraceCount > 0) {
            val samples = if (TracesClientState.overlayEnabled) TraceFixtureTiming.visible else TraceFixtureTiming.hidden
            samples.record(start, TracesClientState.lastPayloadTraceCount)
        }
        TracesClientState.rearmViewedApproaches(player.position())
        if (!queryCadence.tick(queryIntervalTicks(TracesClientState.overlayEnabled))) return
        if (TracesConfig.client.visualDiagnostics.get()) {
            TracesClientLog.LOGGER.debug(
                "Requesting nearby traces: overlay={}, player={}, payloadTraces={}",
                TracesClientState.overlayEnabled,
                player.blockPosition(),
                TracesClientState.lastPayloadTraceCount,
            )
        }
        TracesNetwork.requestNearby(TracesConfig.client.maxRenderDistance.get())
    }

    @SubscribeEvent
    @JvmStatic
    fun onClientLevelUnload(event: LevelEvent.Unload) {
        val retired = event.level as? ClientLevel ?: return
        val mc = Minecraft.getInstance()
        if (mc.isSameThread) TracesClientRenderer.releaseGeometry(retired)
        else mc.execute { TracesClientRenderer.releaseGeometry(retired) }
    }

    @SubscribeEvent
    @JvmStatic
    fun onLogout(_event: ClientPlayerNetworkEvent.LoggingOut) {
        TracesClientRenderer.releaseGeometry()
        com.goodcontent.footprintsanddeathechoes.client.death.DeathEchoRecorder.disconnect()
        TracesClientState.scouting = false
        TracesClientState.clearTraceTiles()
        AnnotationDrafts.disconnect()
        TraceObservations.reset()
        revealGesture.reset()
        queryCadence.reset()
    }

    @SubscribeEvent
    @JvmStatic
    fun onChunkLoaded(event: ChunkEvent.Load) { terrainChanged(event) }

    @SubscribeEvent
    @JvmStatic
    fun onChunkUnloaded(event: ChunkEvent.Unload) { terrainChanged(event) }

    private fun terrainChanged(event: ChunkEvent) {
        val level = event.level as? ClientLevel ?: return
        val pos = event.chunk.pos
        val mc = Minecraft.getInstance()
        if (mc.isSameThread) {
            if (mc.level === level) FootprintRenderCache.invalidateTerrainCell(pos.x, pos.z)
        } else mc.execute { if (mc.level === level) FootprintRenderCache.invalidateTerrainCell(pos.x, pos.z) }
    }

    internal fun queryIntervalTicks(overlayEnabled: Boolean): Int =
        if (overlayEnabled) REVEAL_QUERY_INTERVAL_TICKS else HIDDEN_QUERY_INTERVAL_TICKS
}

internal class TraceQueryCadence {
    private var remaining = 0
    fun reset() { remaining = 0 }
    fun tick(interval: Int): Boolean {
        if (remaining > 0 && --remaining > 0) return false
        remaining = interval
        return true
    }
}

internal data class TraceInputActions(val toggle: Boolean, val edit: Boolean)

internal fun consumeTraceInput(allowed: Boolean, consumeToggle: () -> Boolean, consumeEdit: () -> Boolean): TraceInputActions {
    val toggle = consumeToggle()
    val edit = consumeEdit()
    while (consumeToggle()) { /* ignore queued repeats */ }
    while (consumeEdit()) { /* ignore queued repeats */ }
    return TraceInputActions(allowed && toggle, allowed && edit)
}
