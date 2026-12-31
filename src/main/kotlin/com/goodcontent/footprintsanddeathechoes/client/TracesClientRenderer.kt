package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.ChatFormatting
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraftforge.client.event.RenderLevelStageEvent
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.cos
import kotlin.math.sin
import com.goodcontent.footprintsanddeathechoes.client.death.DeathEchoRenderer
import net.minecraft.client.renderer.LevelRenderer

internal inline fun withLabelPose(pose: PoseStack, draw: () -> Unit) {
    pose.pushPose()
    try { draw() } finally { pose.popPose() }
}

object TracesClientRenderer {
    internal const val MAX_RENDERED_FOOTPRINTS = 1_000_000_000
    private var visualStageObserved = false
    private var visualBlockerLevel: net.minecraft.world.level.Level? = null
    private const val NOTE_RGB = 0xFFFFFF
    private const val LABEL_RGB = 0xFFFFFF
    private const val LABEL_OUTLINE_RGB = 0x000000
    internal const val LABEL_SCALE = 0.021f
    internal const val LABEL_HEIGHT = 0.42
    private const val MAX_LABELS = 128
    internal const val GUIDANCE_COOL_RGB = 0x35E7FF
    internal const val GUIDANCE_WARM_RGB = 0xFF9F45
    internal const val GUIDANCE_BASE_ALPHA = 0.50f
    internal const val GUIDANCE_PULSE_ALPHA = 0.90f
    internal const val GUIDANCE_RADIUS = 0.07
    internal const val GUIDANCE_CYLINDER_SIDES = 8
    internal const val GUIDANCE_ELEVATION = 0.085
    private const val GUIDANCE_PULSE_SPACING = 0.34f
    private const val GUIDANCE_PULSE_HALF_WIDTH = 0.07f
    private const val GUIDANCE_PULSE_SPEED = 0.22f

    private data class PointKey(val x: Long, val y: Long, val z: Long) : Comparable<PointKey> {
        override fun compareTo(other: PointKey): Int = compareValuesBy(this, other, PointKey::x, PointKey::y, PointKey::z)
    }
    private data class SegmentKey(val first: PointKey, val second: PointKey)
    private data class GuidanceSegment(
        val from: SurfaceSample,
        val to: SurfaceSample,
        val startProgress: Float,
        val endProgress: Float,
    ) {
        val bounds: AABB = guidanceSegmentBounds(from.position, to.position, GUIDANCE_RADIUS)
    }
    private data class GuidanceVertex(val position: Vec3, val rgb: Int, val alpha: Float)
    private var geometryLevel: net.minecraft.world.level.Level? = null
    private var geometryTerrainRevision = Long.MIN_VALUE
    private var geometryTick = Long.MIN_VALUE
    private val annotationQuads = linkedMapOf<Pair<String, Int>, SurfaceQuad?>()
    private var cachedGuidanceRevision = Long.MIN_VALUE
    private var cachedGuidancePosition: Vec3? = null
    private var cachedGuidanceSegments = linkedMapOf<SegmentKey, GuidanceSegment>()

    internal fun releaseGeometry(level: net.minecraft.world.level.Level? = null) {
        if (level == null || visualBlockerLevel === level) visualBlockerLevel = null
        if (level != null && geometryLevel !== level) return
        geometryLevel = null
        geometryTerrainRevision = Long.MIN_VALUE
        geometryTick = Long.MIN_VALUE
        resetGeometryScratch()
    }

    private fun resetGeometryScratch() {
        annotationQuads.clear()
        cachedGuidanceRevision = Long.MIN_VALUE
        cachedGuidancePosition = null
        cachedGuidanceSegments.clear()
    }

    private fun checkGeometryLevel(level: net.minecraft.world.level.Level) {
        val terrain = FootprintRenderCache.terrainRevision
        // A one-tick ceiling also catches loaded-block edits for which Forge emits no chunk event.
        if (geometryLevel !== level || geometryTerrainRevision != terrain || geometryTick != level.gameTime) {
            geometryLevel = level
            geometryTerrainRevision = terrain
            geometryTick = level.gameTime
            resetGeometryScratch()
        }
    }

    private fun annotationQuad(level: net.minecraft.world.level.Level,
                               annotation: com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto): SurfaceQuad? {
        checkGeometryLevel(level)
        val key = annotation.id to annotation.revision
        if (key in annotationQuads) return annotationQuads[key]
        val quad = SurfaceAnchorResolver.annotationQuad(level, annotation)
        if (annotationQuads.size >= MAX_LABELS) annotationQuads.remove(annotationQuads.keys.first())
        annotationQuads[key] = quad
        return quad
    }

    private fun guidanceSegments(level: net.minecraft.world.level.Level,
                                 routes: List<com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto>,
                                 position: Vec3): LinkedHashMap<SegmentKey, GuidanceSegment> {
        checkGeometryLevel(level)
        if (cachedGuidanceRevision != TracesClientState.guidancePayloadRevision || cachedGuidancePosition != position) {
            cachedGuidanceSegments = buildGuidanceSegments(level, routes, position)
            cachedGuidanceRevision = TracesClientState.guidancePayloadRevision
            cachedGuidancePosition = position
        }
        return cachedGuidanceSegments
    }

    internal fun renderStage(): RenderLevelStageEvent.Stage = RenderLevelStageEvent.Stage.AFTER_PARTICLES

    fun onRenderLevelStage(event: RenderLevelStageEvent) {
        if (event.stage != renderStage()) return
        if (!visualStageObserved && java.lang.Boolean.getBoolean("traces.visualValidation")) {
            visualStageObserved = true
            TracesClientLog.LOGGER.info("Traces render-level stage observed")
            val config = TracesConfig.client
            TracesClientLog.LOGGER.info("TRACES_VISUAL_CLIENT_CONFIG diagnostics={} maxDistance={} labelDistance={} recency={}",
                config.visualDiagnostics.get(), config.maxRenderDistance.get(), config.annotationLabelDistance.get(),
                config.recencyWindowMinutes.get())
        }
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return
        val player = mc.player ?: return
        TracesClientState.invalidateOtherDimension(level.dimension().location().toString())
        val camera = event.camera
        val cameraPosition = camera.position
        val distance = TracesConfig.client.maxRenderDistance.get().toDouble() * 16.0
        val nowMillis = net.minecraft.Util.getMillis()
        val traceVisibility = TraceSightOverlayRenderer.visibility(nowMillis)
        if (traceVisibility <= 0.001f) {
            TracesClientState.playingAnnotationEchoes(player.position(), nowMillis, traceSightVisible = false)
            return
        }
        val footprintData = FootprintRenderCache.renderData(
            level, TracesClientState::visibleTraces, TracesClientState.footprintPayloadRevision,
            TracesClientState::tracesForCell,
        )
        val labelDistance = TracesConfig.client.annotationLabelDistance.get().toDouble()
        fun showsLabel(item: VisibleAnnotationDto) = annotationLabelInRange(cameraPosition, item.x, item.y, item.z, labelDistance)
        val notes = TraceLayers.shown(TraceLayer.NOTES)
        val annotations = selectDrawableAnnotations(if (notes) TracesClientState.visibleAnnotations() else emptyList(), MAX_LABELS,
            { item -> (item.icon.isNotEmpty() || item.text.isNotEmpty() && showsLabel(item)) &&
                visible(BlockPos(item.x, item.y, item.z), camera, event, distance) },
            { item -> player.distanceToSqr(item.x + 0.5, item.y + 0.5, item.z + 0.5) },
            { item -> annotationQuad(level, item) })
        val guidance = TracesClientState.visibleGuidance()
        val deaths = TraceLayers.shown(TraceLayer.DEATHS)
        val bloodPools = if (deaths) TracesClientState.visibleBloodPools() else emptyList()
        val deathEchoes = if (deaths) TracesClientState.visibleDeathEchoes() else emptyList()
        val noteEchoes = TracesClientState.playingAnnotationEchoes(player.position(), nowMillis, traceSightVisible = notes)
        val campaign = if (TraceLayers.shown(TraceLayer.PILLAGERS))
            TracesClientState.campaignDecals(level.dimension().location().toString()) else emptyList()
        if (campaign.isEmpty() && footprintData.cells.isEmpty() && annotations.isEmpty() && guidance.isEmpty() && bloodPools.isEmpty() && deathEchoes.isEmpty() && noteEchoes.isEmpty()) return

        val pose = event.poseStack
        pose.pushPose()
        try {
            val buffer = mc.renderBuffers().bufferSource()
            var drawable = 0
            var submitted = 0
            bloodPools.forEach { pool ->
                val center = Vec3(pool.x, pool.y, pool.z)
                if (camera.position.distanceToSqr(center) > distance * distance ||
                    !event.frustum.isVisible(AABB(center, center).inflate(1.5, 0.25, 1.5))
                ) return@forEach
                emitBloodPool(
                    buffer.getBuffer(TracesRenderTypes.bloodPools), pose.last().pose(), level, pool, cameraPosition, traceVisibility,
                )
                drawable++
                submitted++
            }
            buffer.endBatch(TracesRenderTypes.bloodPools)
            val guidanceSegments = if (TraceLayers.shown(TraceLayer.GUIDANCE))
                guidanceSegments(level, guidance, player.position()) else emptyMap()
            val guidanceConsumer = buffer.getBuffer(TracesRenderTypes.guidance)
            val animationSeconds = renderSeconds(level.gameTime, event.partialTick)
            val guidanceSeconds = guidanceAnimationTime(animationSeconds, TracesConfig.client.guidancePulseSpeed.get())
            guidanceSegments.values.forEach { segment ->
                if (visibleGuidanceSegment(segment.bounds, cameraPosition, distance, event.frustum::isVisible))
                    emitGuidanceSegment(guidanceConsumer, pose.last().pose(), segment, cameraPosition, guidanceSeconds, traceVisibility)
            }
            val sharedApproach = mutableListOf<CampaignDecal>()
            footprintData.cells.forEach cellLoop@{ cell ->
                val cellDistance = distance + FootprintRenderCache.CELL_SIZE_BLOCKS
                if (camera.position.distanceToSqr(cell.bounds.center) > cellDistance * cellDistance ||
                    !event.frustum.isVisible(cell.bounds)
                ) return@cellLoop
                cell.footprints.forEach footprintLoop@{ cached ->
                    val trace = cached.mark.trace
                    if (!TraceLayers.footprint(trace.owner?.id, player.uuid, trace.own)) return@footprintLoop
                    if (camera.position.distanceToSqr(cached.bounds.center) > distance * distance) return@footprintLoop
                    cached.chevron?.let {
                        sharedApproach += it
                        return@footprintLoop
                    }
                    val consumer = buffer.getBuffer(TracesRenderTypes.trace(trace.kind))
                    val alpha = TraceSightOverlayModel.scaledAlpha(cached.mark.alpha, traceVisibility)
                    for (quad in cached.quads) {
                        emitQuad(consumer, pose.last().pose(), quad, cameraPosition, alpha, cached.mark.color, FULL_BRIGHT)
                    }
                    drawable++
                    submitted++
                }
            }
            TracesRenderTypes.traceTypes.forEach(buffer::endBatch)
            // Separate, last footprint batch: keep terrain depth testing, never sort behind player marks.
            if (campaign.isNotEmpty() || sharedApproach.isNotEmpty()) {
                val consumer = buffer.getBuffer(TracesRenderTypes.footprints)
                val alpha = TraceSightOverlayModel.scaledAlpha(CampaignDecal.ALPHA, traceVisibility)
                for (mark in sharedApproach) {
                    for (quad in mark.quads) emitQuad(consumer, pose.last().pose(), quad, cameraPosition, alpha, mark.color, FULL_BRIGHT)
                    drawable++
                    submitted++
                }
                for (mark in campaign) {
                    val feet = mark.feet
                    if (camera.position.distanceToSqr(feet.x + 0.5, feet.y.toDouble(), feet.z + 0.5) > distance * distance ||
                        !event.frustum.isVisible(mark.bounds) || !level.chunkSource.hasChunk(feet.x shr 4, feet.z shr 4)) continue
                    val support = feet.below()
                    val state = level.getBlockState(support)
                    if (!state.fluidState.isEmpty || !state.isFaceSturdy(level, support, net.minecraft.core.Direction.UP)) continue
                    for (quad in mark.quads) emitQuad(consumer, pose.last().pose(), quad, cameraPosition, alpha, mark.color, FULL_BRIGHT)
                }
                buffer.endBatch(TracesRenderTypes.footprints)
            }
            annotations.forEach { (annotation, quad) ->
                drawable++
                if (annotation.icon.isNotEmpty()) emitQuad(
                    buffer.getBuffer(TracesRenderTypes.note(annotation.icon)), pose.last().pose(), quad, cameraPosition,
                    traceVisibility, annotation.color,
                )
                val center = quad.vertices.fold(Vec3.ZERO) { sum, vertex -> sum.add(vertex.position) }
                    .scale(1.0 / quad.vertices.size)
                    .add(0.0, LABEL_HEIGHT, 0.0)
                if (showsLabel(annotation)) emitLabel(mc, buffer, pose, camera, center, annotation.text, traceVisibility)
                if (!annotation.seen && player.distanceToSqr(
                        annotation.x + 0.5,
                        annotation.y + 0.5,
                        annotation.z + 0.5,
                    ) <= 64.0
                ) {
                    TracesClientState.acknowledgeViewed(annotation)
                }
                submitted++
            }
            buffer.endBatch(TracesRenderTypes.guidance)
            com.goodcontent.footprintsanddeathechoes.domain.AnnotationComponents.icons.forEach { buffer.endBatch(TracesRenderTypes.note(it)) }
            deathEchoes.forEach { echo ->
                val center = Vec3(echo.dto.x, echo.dto.y, echo.dto.z)
                if (camera.position.distanceToSqr(center) > distance * distance ||
                    !event.frustum.isVisible(AABB(center, center).inflate(4.0))
                ) return@forEach
                val cycle = echo.clip.durationSeconds + DEATH_ECHO_PAUSE_SECONDS
                val elapsedSeconds = renderSeconds((level.gameTime - echo.dto.createdAt).coerceAtLeast(0L), event.partialTick)
                val phaseSeconds = (elapsedSeconds % cycle).toFloat()
                val playback = phaseSeconds.coerceAtMost(echo.clip.durationSeconds)
                val fade = deathEchoFade(phaseSeconds, echo.clip.durationSeconds)
                if (fade > 0f) {
                    DeathEchoRenderer.render(
                        echo.clip, renderRelative(center, cameraPosition), playback, elapsedSeconds,
                        pose, buffer, fade * traceVisibility,
                    )
                    drawable++
                    submitted++
                }
            }
            noteEchoes.forEach { echo ->
                val surface = SurfaceAnchorResolver.sample(level, echo.dto.x + 0.5, echo.dto.y + 1.0, echo.dto.z + 0.5) ?: return@forEach
                val elapsed = ((nowMillis - echo.startedAt).coerceAtLeast(0L) / 1000.0).toFloat()
                if (elapsed <= echo.clip.durationSeconds) {
                    val edges = DeathEchoRenderer.render(
                        echo.clip, renderRelative(surface.position, cameraPosition), elapsed, animationSeconds,
                        pose, buffer, traceVisibility,
                    )
                    if (edges > 0 && java.lang.Boolean.getBoolean("traces.visualValidation"))
                        TracesClientLog.LOGGER.info("TRACES_VISUAL_NOTE_ECHO annotation={} revision={} noteEchoes={} edges={}",
                            echo.dto.id, echo.dto.echoRevision, noteEchoes.size, edges)
                    drawable++; submitted++
                }
            }
            DeathEchoRenderer.endBatch(buffer)
            buffer.endBatch()
            if (java.lang.Boolean.getBoolean("traces.visualValidation") && System.getProperty("traces.visualFixtureRun") != null &&
                visualBlockerLevel !== level && submitted > 0) {
                val blocker = BlockPos(0, 102, 1)
                if (level.hasChunkAt(blocker) && level.getBlockState(blocker).`is`(net.minecraft.world.level.block.Blocks.STONE) &&
                    event.frustum.isVisible(AABB(blocker))) {
                    val hit = level.clip(net.minecraft.world.level.ClipContext(cameraPosition, Vec3.atCenterOf(blocker),
                        net.minecraft.world.level.ClipContext.Block.COLLIDER, net.minecraft.world.level.ClipContext.Fluid.NONE, player))
                    if (hit.type == net.minecraft.world.phys.HitResult.Type.BLOCK && hit.blockPos.z == 1 &&
                        hit.blockPos.x in -1..1 && hit.blockPos.y in 101..103) {
                        visualBlockerLevel = level
                        TracesClientLog.LOGGER.info("TRACES_VISUAL_CLIENT_BLOCKER x=-1..1 y=101..103 z=1 visible=true")
                    }
                }
            }
            if (TracesConfig.client.visualDiagnostics.get()) {
                TracesClientLog.LOGGER.info(
                    "TRACES_MVP_RENDER accepted={} drawable={} submitted={} footprints={} notes={} noteEchoes={} guidanceSegments={}",
                    TracesClientState.lastPayloadTraceCount + TracesClientState.lastPayloadAnnotationCount,
                    drawable, submitted, footprintData.sourceCount, annotations.size, noteEchoes.size, guidanceSegments.size,
                )
            }
        } finally {
            pose.popPose()
        }
    }

    private fun emitBloodPool(
        consumer: com.mojang.blaze3d.vertex.VertexConsumer,
        matrix: org.joml.Matrix4f,
        level: net.minecraft.world.level.Level,
        pool: com.goodcontent.footprintsanddeathechoes.dto.VisibleBloodPoolDto,
        camera: Vec3,
        alphaScale: Float,
    ) {
        val hash = pool.id.hashCode()
        val halfSize = 0.82 + ((hash ushr 8) and 15) / 100.0
        val angle = (hash and 0xFFFF) / 65535.0 * Math.PI * 2.0
        val right = Vec3(cos(angle) * halfSize, 0.0, sin(angle) * halfSize)
        val forward = Vec3(-sin(angle) * halfSize, 0.0, cos(angle) * halfSize)
        val center = Vec3(pool.x, pool.y, pool.z)
        val positions = listOf(
            center.subtract(right).add(forward),
            center.add(right).add(forward),
            center.add(right).subtract(forward),
            center.subtract(right).subtract(forward),
        )
        val uv = listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)
        val light = LevelRenderer.getLightColor(level, BlockPos.containing(center))
        positions.zip(uv).forEach { (position, texture) ->
            val relative = renderRelative(position, camera)
            consumer.vertex(matrix, relative.x.toFloat(), relative.y.toFloat(), relative.z.toFloat())
                .color(255, 255, 255, TraceSightOverlayModel.alphaByte(235f / 255f, alphaScale))
                .uv(texture.first, texture.second)
                .overlayCoords(OverlayTexture.NO_OVERLAY)
                .uv2(light)
                .normal(0f, 1f, 0f)
                .endVertex()
        }
    }

    internal fun deathEchoFade(seconds: Float, duration: Float): Float {
        if (seconds > duration) return 0f
        return minOf((seconds / 0.28f).coerceIn(0f, 1f), ((duration - seconds) / 0.42f).coerceIn(0f, 1f))
    }

    private fun visible(pos: BlockPos, camera: Camera, event: RenderLevelStageEvent, distance: Double): Boolean =
        camera.position.distanceToSqr(Vec3.atCenterOf(pos)) <= distance * distance && event.frustum.isVisible(AABB(pos).inflate(0.8))

    private fun emitQuad(
        consumer: com.mojang.blaze3d.vertex.VertexConsumer,
        matrix: org.joml.Matrix4f,
        quad: SurfaceQuad,
        camera: Vec3,
        alpha: Float,
        rgb: Int,
        packedLightOverride: Int? = null,
    ) {
        quad.vertices.forEach { vertex ->
            val relative = renderRelative(vertex.position, camera)
            consumer.vertex(matrix, relative.x.toFloat(), relative.y.toFloat(), relative.z.toFloat())
                .color((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255, (alpha.coerceIn(0f, 1f) * 255).toInt())
                .uv(vertex.u, vertex.v)
                .overlayCoords(OverlayTexture.NO_OVERLAY)
                .uv2(packedLightOverride ?: vertex.packedLight)
                .normal(0f, 1f, 0f)
                .endVertex()
        }
    }

    private fun emitLabel(
        mc: Minecraft,
        buffer: MultiBufferSource.BufferSource,
        pose: com.mojang.blaze3d.vertex.PoseStack,
        camera: Camera,
        position: Vec3,
        text: String,
        alphaScale: Float,
    ): Boolean {
        val label = text.trim().take(32)
        if (label.isEmpty()) return false
        val foreground = TraceSightOverlayModel.fontArgb(LABEL_RGB, 1f, alphaScale) ?: return false
        val outline = TraceSightOverlayModel.fontArgb(LABEL_OUTLINE_RGB, 1f, alphaScale) ?: return false
        withLabelPose(pose) {
            val relative = renderRelative(position, camera.position)
            pose.translate(relative.x, relative.y, relative.z)
            pose.mulPose(camera.rotation())
            pose.scale(-LABEL_SCALE, -LABEL_SCALE, LABEL_SCALE)
            val component = Component.literal(label).withStyle(ChatFormatting.BOLD)
            mc.font.drawInBatch8xOutline(component.visualOrderText, -mc.font.width(component) / 2f, 0f,
                foreground, outline, pose.last().pose(), buffer, 0x00F000F0)
        }
        return true
    }

    private fun buildGuidanceSegments(
        level: net.minecraft.world.level.Level,
        routes: List<com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto>,
        playerPosition: Vec3,
    ): LinkedHashMap<SegmentKey, GuidanceSegment> {
        val segments = LinkedHashMap<SegmentKey, GuidanceSegment>()
        routes.forEach { route ->
            val remainingPath = GuidancePathModel.remainingPath(route.path, playerPosition)
            val lengths = remainingPath.zipWithNext().map { (from, to) ->
                val dx = to.x - from.x
                val dy = to.y - from.y
                val dz = to.z - from.z
                sqrt(dx * dx + dy * dy + dz * dz)
            }
            val totalLength = lengths.sum().coerceAtLeast(1.0e-6)
            var traveled = 0.0
            remainingPath.zipWithNext().forEachIndexed { index, (fromPos, toPos) ->
                val startProgress = (traveled / totalLength).toFloat()
                traveled += lengths[index]
                val endProgress = (traveled / totalLength).toFloat()
                if (fromPos == toPos) return@forEachIndexed
                val first = PointKey(fromPos.x.toBits(), fromPos.y.toBits(), fromPos.z.toBits())
                val second = PointKey(toPos.x.toBits(), toPos.y.toBits(), toPos.z.toBits())
                val key = if (first <= second) SegmentKey(first, second) else SegmentKey(second, first)
                if (key in segments) return@forEachIndexed
                val from = SurfaceAnchorResolver.sample(level, fromPos.x, fromPos.y, fromPos.z)
                    ?: return@forEachIndexed
                val to = SurfaceAnchorResolver.sample(level, toPos.x, toPos.y, toPos.z)
                    ?: return@forEachIndexed
                segments[key] = GuidanceSegment(
                    from = from.copy(position = from.position.add(0.0, GUIDANCE_ELEVATION, 0.0)),
                    to = to.copy(position = to.position.add(0.0, GUIDANCE_ELEVATION, 0.0)),
                    startProgress = startProgress,
                    endProgress = endProgress,
                )
            }
        }
        return segments
    }

    private fun emitGuidanceSegment(
        consumer: com.mojang.blaze3d.vertex.VertexConsumer,
        matrix: org.joml.Matrix4f,
        segment: GuidanceSegment,
        camera: Vec3,
        animationSeconds: Double,
        alphaScale: Float,
    ) {
        val from = renderRelative(segment.from.position, camera)
        val to = renderRelative(segment.to.position, camera)
        val direction = to.subtract(from)
        if (!direction.lengthSqr().isFinite() || direction.lengthSqr() < 1.0e-8) return
        val forward = direction.normalize()
        val rightSeed = forward.cross(Vec3(0.0, 1.0, 0.0))
        val right = if (rightSeed.lengthSqr() > 1.0e-8) rightSeed.normalize() else Vec3(1.0, 0.0, 0.0)
        val up = right.cross(forward).normalize()
        val fromColor = guidanceColor(segment.startProgress, animationSeconds)
        val toColor = guidanceColor(segment.endProgress, animationSeconds)
        val fromAlpha = TraceSightOverlayModel.scaledAlpha(guidanceAlpha(segment.startProgress, animationSeconds), alphaScale)
        val toAlpha = TraceSightOverlayModel.scaledAlpha(guidanceAlpha(segment.endProgress, animationSeconds), alphaScale)
        val ring = (0..GUIDANCE_CYLINDER_SIDES).map { side ->
            val angle = Math.PI * 2.0 * side / GUIDANCE_CYLINDER_SIDES
            right.scale(kotlin.math.cos(angle) * GUIDANCE_RADIUS)
                .add(up.scale(kotlin.math.sin(angle) * GUIDANCE_RADIUS))
        }
        for (side in 0 until GUIDANCE_CYLINDER_SIDES) {
            val normalA = ring[side].normalize()
            val normalB = ring[side + 1].normalize()
            emitGuidanceFace(
                consumer,
                matrix,
                listOf(
                    GuidanceVertex(from.add(ring[side]), fromColor, fromAlpha),
                    GuidanceVertex(from.add(ring[side + 1]), fromColor, fromAlpha),
                    GuidanceVertex(to.add(ring[side + 1]), toColor, toAlpha),
                    GuidanceVertex(to.add(ring[side]), toColor, toAlpha),
                ),
                normalA.add(normalB).normalize(),
            )
        }
    }

    private fun emitGuidanceFace(
        consumer: com.mojang.blaze3d.vertex.VertexConsumer,
        matrix: org.joml.Matrix4f,
        vertices: List<GuidanceVertex>,
        normal: Vec3,
    ) {
        val uv = listOf(0f to 1f, 1f to 1f, 1f to 0f, 0f to 0f)
        vertices.zip(uv).forEach { (vertex, texture) ->
            val (position, rgb, alpha) = vertex
            consumer.vertex(matrix, position.x.toFloat(), position.y.toFloat(), position.z.toFloat())
                .color((rgb shr 16) and 255, (rgb shr 8) and 255, rgb and 255, (alpha * 255).toInt())
                .uv(texture.first, texture.second)
                .overlayCoords(OverlayTexture.NO_OVERLAY)
                .uv2(FULL_BRIGHT)
                .normal(normal.x.toFloat(), normal.y.toFloat(), normal.z.toFloat())
                .endVertex()
        }
    }

    internal fun guidanceColor(progress: Float, animationSeconds: Double): Int {
        val amount = progress.coerceIn(0f, 1f)
        val glow = guidancePulse(amount, animationSeconds) * 0.32f
        fun channel(shift: Int): Int {
            val cool = (GUIDANCE_COOL_RGB shr shift) and 255
            val warm = (GUIDANCE_WARM_RGB shr shift) and 255
            val base = cool + (warm - cool) * amount
            return (base + (255f - base) * glow).toInt().coerceIn(0, 255)
        }
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    internal fun guidanceAlpha(progress: Float, animationSeconds: Double): Float =
        GUIDANCE_BASE_ALPHA + (GUIDANCE_PULSE_ALPHA - GUIDANCE_BASE_ALPHA) * guidancePulse(progress, animationSeconds)

    internal fun guidancePulse(progress: Float, animationSeconds: Double): Float {
        val spacing = GUIDANCE_PULSE_SPACING.toDouble()
        val movingPhase = (animationSeconds * GUIDANCE_PULSE_SPEED) % spacing
        val rawPhase = (progress.coerceIn(0f, 1f) - movingPhase) % spacing
        val phase = if (rawPhase < 0.0) rawPhase + spacing else rawPhase
        val distance = minOf(phase, spacing - phase)
        return (1.0 - (distance / GUIDANCE_PULSE_HALF_WIDTH).coerceIn(0.0, 1.0)).pow(3.0).toFloat()
    }

    private const val FULL_BRIGHT = 0x00F000F0
    private const val DEATH_ECHO_PAUSE_SECONDS = 1.2f
}
