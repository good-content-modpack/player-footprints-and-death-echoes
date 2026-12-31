package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.hudnotifications.GameplayNotice
import com.goodcontent.hudnotifications.NoticeClient
import com.goodcontent.hudnotifications.NoticeTheme
import net.minecraft.Util
import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import com.goodcontent.footprintsanddeathechoes.domain.CampaignForce
import com.goodcontent.footprintsanddeathechoes.dto.TraceOwner
import net.minecraft.resources.ResourceLocation
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.PlayerFaceRenderer
import net.minecraft.client.resources.DefaultPlayerSkin
import net.minecraft.network.chat.Component
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import kotlin.math.abs

/** Client-only adapter: bounded nearby tile candidates once per tick; HUD consumes selected state. */
object TraceObservations {
    private const val NOTICE_KEY = "traces:nearby"
    private const val CAMPAIGN_NOTICE = "traces:incursions_nearby"
    private val pillager = TraceOwner(CampaignSource.MEMBER.id)
    private val faces = CampaignForce.entries.associateWith { force ->
        if (force == CampaignForce.PILLAGERS) ResourceLocation("minecraft", "textures/entity/illager/pillager.png")
        else ResourceLocation("footprints_and_death_echoes", "textures/gui/${force.name.lowercase()}.png")
    }
    private var nearbyForce: CampaignForce? = null
    private val campaignEncounter = TraceEncounter()
    private var campaignNear = false
    private val aim = TraceAimSelection()
    private val encounter = TraceEncounter()
    private var world: Any? = null
    private var epoch = Long.MIN_VALUE
    private var near = false
    private var fresh = false
    private var ownerSummary: Component? = null
    private var nextCountAt = 0L

    internal val selectedOwner get() = aim.selected?.owner

    fun reset(preserveCooldown: Boolean = false) {
        NoticeClient.cancelTransient(NOTICE_KEY)
        NoticeClient.cancelTransient(CAMPAIGN_NOTICE)
        campaignNear = false
        campaignEncounter.reset(preserveCooldown)
        aim.clear(); encounter.reset(preserveCooldown); TraceOwnerSkins.clear()
        world = null; epoch = Long.MIN_VALUE; near = false; fresh = false
        ownerSummary = null
    }

    private fun presentationAllowed(mc: Minecraft): Boolean =
        mc.player != null && mc.level != null && mc.screen == null && !mc.options.hideGui

    private fun hintPresentationAllowed(mc: Minecraft): Boolean =
        presentationAllowed(mc) && TracesClientHandlers.inputContextAvailable(mc)

    private fun hintValid(campaign: Boolean = false): Boolean {
        val mc = Minecraft.getInstance()
        return hintPresentationAllowed(mc) && !TracesClientState.overlayEnabled && mc.level === world &&
            epoch == TracesClientState.observationEpoch && fresh && (if (campaign) campaignNear else near) &&
            TracesClientState.subscriptionFresh(mc.level!!.dimension().location().toString())
    }

    fun tick(now: Long = Util.getMillis()) {
        val mc = Minecraft.getInstance()
        val level = mc.level
        val player = mc.player
        if (level == null || player == null) { if (world != null) reset(preserveCooldown = true); return }
        if (world !== level) { reset(preserveCooldown = true); world = level }
        if (epoch != TracesClientState.observationEpoch) {
            epoch = TracesClientState.observationEpoch
            aim.clear(); near = false; ownerSummary = null
            NoticeClient.cancelTransient(NOTICE_KEY)
            NoticeClient.cancelTransient(CAMPAIGN_NOTICE)
        }
        fresh = TracesClientState.subscriptionFresh(level.dimension().location().toString(), now)
        near = false
        campaignNear = false
        nearbyForce = null
        var closest = Double.POSITIVE_INFINITY
        var campaignOuter = false
        var outer = false
        val candidates = ArrayList<TraceAimCandidate>()
        if (fresh) {
            val camera = mc.gameRenderer.mainCamera
            val eye = player.eyePosition
            val origin = camera.position
            val direction = Vec3(camera.lookVector).normalize()
            val aiming = TracesClientState.overlayEnabled && presentationAllowed(mc)
            val local = (TracesClientState.nearbyTraces(player.x, player.z, 13.0).filter {
                abs(it.y - player.y) <= 5.0 && it.owner?.id?.let { id -> id != player.uuid } == true
            } + if (aiming) {
                TracesClientState.nearbyTraces(origin.x, origin.z, 13.0).filter { abs(it.y - origin.y) <= 13.0 }
            } else emptyList()).distinct()
            val marks = FootprintRenderCache.localFootprints(level, local)
            fun unobstructed(from: Vec3, to: Vec3): Boolean {
                val hit = level.clip(ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
                return hit.type == HitResult.Type.MISS || from.distanceToSqr(hit.location) + 0.0025 >= from.distanceToSqr(to)
            }
            fun observe(center: Vec3, owner: TraceOwner?, key: String) {
                val force = CampaignSource.forceOf(owner?.id)
                if (force != null) {
                    if (TraceObservationGeometry.inside(center, player.position(), 12.0, 4.0)) campaignOuter = true
                    val distance = center.distanceToSqr(eye)
                    if (distance < closest && TraceObservationGeometry.inside(center, player.position(), 8.0, 3.0) && unobstructed(eye, center)) {
                        campaignNear = true
                        nearbyForce = force
                        closest = distance
                    }
                } else if (owner != null && owner.id != player.uuid) {
                    if (TraceObservationGeometry.inside(center, player.position(), 12.0, 4.0)) outer = true
                    if (!near && TraceObservationGeometry.inside(center, player.position(), 8.0, 3.0) && unobstructed(eye, center)) near = true
                }
                if (aiming) {
                    TraceObservationGeometry.aim(center, origin, direction) { unobstructed(origin, center) }?.let { (perpendicular, along) ->
                        candidates += TraceAimCandidate(owner, perpendicular, along, key)
                    }
                }
            }
            marks.forEach { mark ->
                val trace = mark.mark.trace
                if (!TraceLayers.footprint(trace.owner?.id, player.uuid, trace.own)) return@forEach
                val owner = trace.owner
                observe(mark.chevron?.feet?.let { Vec3.atBottomCenterOf(it).add(0.0, 0.006, 0.0) } ?: mark.bounds.center,
                    owner, "${owner?.id}:${trace.x}:${trace.y}:${trace.z}:${trace.sequenceIndex}:${trace.kind}")
            }
            if (TraceLayers.shown(TraceLayer.PILLAGERS)) {
                for (mark in TracesClientState.campaignDecals(level.dimension().location().toString())) {
                    val center = Vec3.atBottomCenterOf(mark.feet).add(0.0, 0.006, 0.0)
                    if (center.distanceToSqr(eye) > 225 && (!aiming || center.distanceToSqr(origin) > 144)) continue
                    val floor = mark.feet.below()
                    if (!level.hasChunkAt(floor)) continue
                    val state = level.getBlockState(floor)
                    if (state.fluidState.isEmpty && state.isFaceSturdy(level, floor, net.minecraft.core.Direction.UP))
                        observe(center, pillager, "campaign:${mark.feet.asLong()}")
                }
            }
        }
        if (fresh && TracesClientState.overlayEnabled && presentationAllowed(mc)) {
            aim.update(candidates, now)
            if (ownerSummary == null || now >= nextCountAt) {
                ownerSummary = FootprintRenderCache.loadedOwners(level, player.position(), player.uuid)?.let { count ->
                    Component.translatable("message.traces.loaded_owners", FootprintRenderCache.OWNER_RADIUS, count)
                }
                nextCountAt = now + 500L
            }
        } else {
            aim.clear()
            ownerSummary = null
        }
        if (!hintValid(true)) NoticeClient.cancelTransient(CAMPAIGN_NOTICE)
        if (campaignEncounter.update(now, fresh, campaignNear, campaignOuter, TracesClientState.overlayEnabled, hintPresentationAllowed(mc))) {
            val force = nearbyForce
            if (force != null) NoticeClient.submitTransient(CAMPAIGN_NOTICE, GameplayNotice(
                "traces:${force.name.lowercase()}_nearby", NoticeTheme.COMBAT,
                Component.translatable("message.traces.${force.name.lowercase()}_nearby"),
                Component.translatable("message.traces.nearby_hint", Component.keybind("key.traces.reveal")), force.color),
                { hintValid(true) && nearbyForce == force }, { campaignEncounter.shown(Util.getMillis()) })
        }
        if (!hintValid()) NoticeClient.cancelTransient(NOTICE_KEY)
        if (encounter.update(now, fresh, near, outer, TracesClientState.overlayEnabled, hintPresentationAllowed(mc))) {
            NoticeClient.submitTransient(NOTICE_KEY, GameplayNotice(NOTICE_KEY, NoticeTheme.TRACES,
                Component.translatable("message.traces.nearby"),
                Component.translatable("message.traces.nearby_hint", Component.keybind("key.traces.reveal"))),
                { hintValid() }, { encounter.shown(Util.getMillis()) })
        }
    }

    fun render(graphics: GuiGraphics, width: Int, height: Int) {
        val mc = Minecraft.getInstance()
        if (!presentationAllowed(mc) || !TracesClientState.overlayEnabled || !fresh || world !== mc.level ||
            epoch != TracesClientState.observationEpoch || !TracesClientState.subscriptionFresh(mc.level!!.dimension().location().toString())) return
        val alpha = TraceSightOverlayRenderer.visibility()
        if (alpha < 0.02f) return
        val opacity = (alpha * 255).toInt() shl 24
        ownerSummary?.let { graphics.drawString(mc.font, it, 6, 6, opacity or 0xFFFFFF, true) }
        val selected = aim.selected ?: return
        val owner = selected.owner
        val force = CampaignSource.forceOf(owner?.id)
        val label = when {
            force != null -> Component.translatable("message.traces.${force.name.lowercase()}")
            owner?.id == mc.player?.uuid -> Component.translatable("message.traces.owner_self")
            owner?.name != null -> Component.translatable("message.traces.owner", owner.name)
            else -> Component.translatable("message.traces.owner_unknown")
        }.string
        val centerX = width / 2
        val available = (centerX - 18 - 4).coerceAtLeast(0)
        if (available < 8 || centerX + 18 + 16 > width - 4) return
        val text = if (mc.font.width(label) <= available) label else
            mc.font.plainSubstrByWidth(label, (available - mc.font.width("…")).coerceAtLeast(0)) + "…"
        val color = opacity or (force?.color ?: owner?.let(TraceRecencyPalette::player) ?: 0xFFFFFF)
        graphics.drawString(mc.font, text, centerX - 18 - mc.font.width(text), height / 2 - 4, color, true)
        val texture = force?.let(faces::getValue) ?: owner?.let(TraceOwnerSkins::texture) ?: DefaultPlayerSkin.getDefaultSkin(java.util.UUID(0L, 0L))
        com.mojang.blaze3d.systems.RenderSystem.enableBlend()
        com.mojang.blaze3d.systems.RenderSystem.defaultBlendFunc()
        graphics.setColor(1f, 1f, 1f, alpha)
        try {
            if (force == CampaignForce.PILLAGERS) graphics.blit(texture, centerX + 18, height / 2 - 10, 16, 20, 8f, 8f, 8, 10, 64, 64)
            else if (force != null) graphics.blit(texture, centerX + 18, height / 2 - 8, 0f, 0f, 16, 16, 16, 16)
            else PlayerFaceRenderer.draw(graphics, texture, centerX + 18, height / 2 - 8, 16, true, false)
        }
        finally {
            graphics.setColor(1f, 1f, 1f, 1f)
            com.mojang.blaze3d.systems.RenderSystem.disableBlend()
        }
    }
}
