package com.goodcontent.footprintsanddeathechoes.prototype

import com.goodcontent.footprintsanddeathechoes.client.death.DeathEchoRenderer
import com.goodcontent.footprintsanddeathechoes.echo.*

import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.ChatFormatting
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.world.phys.Vec3
import net.minecraftforge.client.event.RenderGuiEvent
import net.minecraftforge.client.event.RenderLevelStageEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

internal object EchoPrototypeController {
    private val log = LoggerFactory.getLogger("TracesEchoPrototype")
    private var phase = Phase.IDLE
    private var durationSeconds = 3
    private var countdownTicks = 0
    private val sampleClock = PrototypeSamplingClock()
    private var replayStartedNanos = 0L
    private var lastRenderReportAt = Long.MIN_VALUE
    private var owner: PrototypeCaptureOwner? = null
    private var origin: Vec3? = null
    private var originYaw = 0f
    private var cameraAtStart = "unknown"
    private val boneFrames = ArrayList<EchoFrame>()
    private val geometryTrack = PrototypeGeometryTrack()
    private var nextFrame = 0
    private var droppedSamples = 0
    private var rejectedCaptures = 0
    private var capturedSamples = 0
    private var lastCaptureWarningAt = Long.MIN_VALUE
    private val measurements = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1), { job ->
        Thread(job, "traces-prototype-measurement").apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) }
    private var boneClip: EchoClip? = null
    private var geometryClip: EchoClip? = null
    private var status = "F8: record 3s echo | F7: duration | F6: PlayerAnimator bend"
    private var automaticRunStarted = false

    @SubscribeEvent
    fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        if (!observeOwner(mc)) return
        if (phase == Phase.RECORDING && sampleClock.expired(System.nanoTime(), durationSeconds)) abortFailedCapture()
        if (!automaticRunStarted && java.lang.Boolean.getBoolean("traces.echoPrototype")) {
            automaticRunStarted = true
            beginCountdown()
        }
        while (EchoPrototypeKeys.quarkWave.consumeClick()) triggerQuarkWave()
        while (EchoPrototypeKeys.syntheticBend.consumeClick()) {
            val enabled = SyntheticBendAnimation.toggle()
            status = "Synthetic PlayerAnimator bend ${if (enabled) "enabled" else "disabled"}"
            tell(status)
        }
        while (EchoPrototypeKeys.duration.consumeClick()) {
            if (phase == Phase.RECORDING || phase == Phase.COUNTDOWN) continue
            durationSeconds = durationSeconds % EchoClip.MAX_DURATION_SECONDS + 1
            status = "Echo recording duration: ${durationSeconds}s"
            tell(status)
        }
        while (EchoPrototypeKeys.record.consumeClick()) {
            if (phase == Phase.COUNTDOWN || phase == Phase.RECORDING) cancelRecording() else beginCountdown()
        }
        if (phase == Phase.COUNTDOWN) {
            countdownTicks--
            if (countdownTicks <= 0) {
                phase = Phase.RECORDING
                sampleClock.start(System.nanoTime())
                triggerQuarkWave()
                status = "RECORDING ${durationSeconds}s — move or perform an emote"
                tell(status)
            }
        }
    }

    @SubscribeEvent
    fun onRenderLevel(event: RenderLevelStageEvent) {
        if (event.stage != RenderLevelStageEvent.Stage.AFTER_PARTICLES || !observeOwner(Minecraft.getInstance())) return
        if (phase == Phase.RECORDING) captureFrame(event.partialTick)
        if (phase == Phase.REPLAY) renderReplay(event)
    }

    @SubscribeEvent
    fun onRenderGui(event: RenderGuiEvent.Post) {
        val mc = Minecraft.getInstance()
        if (mc.options.hideGui || mc.player == null) return
        val message = when (phase) {
            Phase.COUNTDOWN -> "Echo recording in ${max(1, (countdownTicks + 19) / 20)}…"
            Phase.RECORDING -> "● RECORDING ${boneFrames.size}/${durationSeconds * EchoClip.SAMPLE_RATE}"
            Phase.REPLAY -> "F8 re-record | F7 ${durationSeconds}s | F6 synthetic bend"
            Phase.IDLE -> status
        }
        event.guiGraphics.drawCenteredString(mc.font, Component.literal(message), event.window.guiScaledWidth / 2, 12, 0xA8F8FF)
    }

    private fun observeOwner(mc: Minecraft): Boolean {
        val connection = mc.connection
        val level = mc.level
        val player = mc.player
        if (owner?.matches(connection, level, player) != true) {
            if (owner != null) {
                clearCapture()
                phase = Phase.IDLE
                status = "Echo capture cleared after the client world or actor changed"
                SyntheticBendAnimation.clear()
            }
            owner = if (connection != null && level != null && player != null) PrototypeCaptureOwner(connection, level, player) else null
        }
        return owner != null
    }

    private fun clearCapture() {
        boneFrames.clear()
        geometryTrack.clear()
        origin = null
        nextFrame = 0
        droppedSamples = 0
        rejectedCaptures = 0
        capturedSamples = 0
        lastCaptureWarningAt = Long.MIN_VALUE
        boneClip = null
        geometryClip = null
        lastRenderReportAt = Long.MIN_VALUE
    }

    private fun beginCountdown() {
        clearCapture()
        phase = Phase.COUNTDOWN
        countdownTicks = COUNTDOWN_SECONDS * 20
        status = "Echo recording armed"
        tell("Echo recording starts in $COUNTDOWN_SECONDS seconds. Use Quark or move now.")
    }

    private fun cancelRecording() {
        clearCapture()
        phase = Phase.IDLE
        status = "Echo recording cancelled"
        tell(status)
    }

    private fun captureFrame(partialTick: Float) {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val now = System.nanoTime()
        if (sampleClock.expired(now, durationSeconds)) { abortFailedCapture(); return }
        val desiredFrames = durationSeconds * EchoClip.SAMPLE_RATE
        var targetFrame = sampleClock.nextAttempt(now, desiredFrames) ?: return
        val location = player.getPosition(partialTick)
        val position = location.subtract(origin ?: location)
        if (!prototypeRootFits(position)) { abortFailedCapture("movement exceeded the supported echo capture range"); return }
        val captured = try {
            EchoPoseCapture.capture(player, partialTick)
        } catch (error: RuntimeException) {
            if (lastCaptureWarningAt == Long.MIN_VALUE || now - lastCaptureWarningAt >= 1_000_000_000L) {
                lastCaptureWarningAt = now
                log.warn("Echo pose capture rejected", error)
            }
            null
        }
        val bodyYaw = EchoPoseCapture.radians(lerpDegrees(partialTick, player.yBodyRotO, player.yBodyRot))
        val headYaw = EchoPoseCapture.radians(lerpDegrees(partialTick, player.yHeadRotO, player.yHeadRot))
        if (captured == null || !bodyYaw.isFinite() || !headYaw.isFinite()) {
            rejectedCaptures++
            return
        }
        if (origin == null) {
            origin = location
            originYaw = bodyYaw
            cameraAtStart = mc.options.cameraType.name.lowercase()
            sampleClock.start(now, firstPoseAlreadyCaptured = true)
            targetFrame = 0
        }
        while (nextFrame < targetFrame && boneFrames.isNotEmpty()) {
            boneFrames += boneFrames.last()
            geometryTrack.holdGap()
            droppedSamples++
            nextFrame++
        }
        try {
            boneFrames += EchoFrame(
                EchoRoot(position.x.toFloat(), position.y.toFloat(), position.z.toFloat(), bodyYaw, headYaw),
                captured.boneChannels,
            )
            geometryTrack.add(boneFrames.size, position, captured.geometry)
            capturedSamples++
            nextFrame++
            if (nextFrame >= desiredFrames) finishRecording()
        } catch (invalid: IllegalArgumentException) {
            log.warn("Could not construct the prototype recording", invalid)
            abortFailedCapture("captured frames do not fit the clip format")
        }
    }

    private fun finishRecording() {
        val bone = EchoClip(EchoEncoding.BONE, EchoClip.SAMPLE_RATE, intArrayOf(), boneFrames.toList())
        val geometry = geometryTrack.clip(bone.frames.size)
        boneClip = bone
        geometryClip = geometry
        replayStartedNanos = System.nanoTime()
        phase = Phase.REPLAY
        val substituted = geometryTrack.substituted
        status = when {
            geometry == null -> "Bone replay ready; no usable geometry track captured"
            substituted > 0 -> "Bone and geometry replays ready ($substituted held geometry samples)"
            else -> "Bone and exact-geometry replays ready"
        }
        tell(status)
        val reportDir = Minecraft.getInstance().gameDirectory.toPath().resolve("echo-prototype")
        val report = CaptureReport(reportDir, durationSeconds, cameraAtStart, capturedSamples, droppedSamples,
            rejectedCaptures, geometryTrack.mismatched, geometryTrack.missing, substituted, bone, geometry)
        // The completed clips are immutable to playback. Worker owns their detached frame lists,
        // never touches the client, and can hold at most one running and one queued result.
        try { measurements.execute { writeReport(report) } }
        catch (_: RejectedExecutionException) { log.warn("ECHO_PROTOTYPE_MEASUREMENT_SKIPPED reason=worker_busy") }
    }

    private fun renderReplay(event: RenderLevelStageEvent) {
        val camera = event.camera
        val anchor = origin ?: return
        val bone = boneClip ?: return
        val now = System.nanoTime()
        val elapsed = (now - replayStartedNanos) / 1_000_000_000.0
        val cycle = prototypeReplayCycle(bone)
        val phaseSeconds = (elapsed % cycle).toFloat()
        val playback = phaseSeconds.coerceAtMost(bone.durationSeconds)
        val fade = replayFade(phaseSeconds, bone.durationSeconds)
        if (fade <= 0f) return
        val right = Vec3(cos(originYaw.toDouble()), 0.0, sin(originYaw.toDouble()))
        val pose = event.poseStack
        val relativeAnchor = anchor.subtract(camera.position)
        val buffers = Minecraft.getInstance().renderBuffers().bufferSource()
        pose.pushPose()
        try {
            val boneEdges = DeathEchoRenderer.render(
                bone, relativeAnchor.add(right.scale(-SIDE_OFFSET)), playback, elapsed, pose, buffers, fade,
            )
            val geometryEdges = geometryClip?.let {
                DeathEchoRenderer.render(it, relativeAnchor.add(right.scale(SIDE_OFFSET)), playback, elapsed, pose, buffers, fade)
            } ?: 0
            DeathEchoRenderer.endBatch(buffers)
            if (lastRenderReportAt == Long.MIN_VALUE || now - lastRenderReportAt >= 5_000_000_000L) {
                lastRenderReportAt = now
                log.info("ECHO_PROTOTYPE_RENDER boneEdges={} geometryEdges={} fade={}", boneEdges, geometryEdges, fade)
            }
        } finally {
            pose.popPose()
        }
    }

    private fun replayFade(seconds: Float, clipDuration: Float): Float {
        if (seconds > clipDuration) return 0f
        val fadeIn = (seconds / 0.35f).coerceIn(0f, 1f)
        val fadeOut = ((clipDuration - seconds) / 0.5f).coerceIn(0f, 1f)
        return minOf(fadeIn, fadeOut)
    }

    private fun abortFailedCapture(reason: String = "capture timed out") {
        log.warn("ECHO_PROTOTYPE_CAPTURE_FAILED reason={} rejected={} frames={}", reason, rejectedCaptures, boneFrames.size)
        clearCapture()
        phase = Phase.IDLE
        status = "Echo capture failed: $reason"
        tell(status)
    }

    private data class CaptureReport(val directory: Path, val seconds: Int, val camera: String, val samples: Int,
        val gaps: Int, val rejected: Int, val topologyMismatches: Int, val geometryMisses: Int, val geometrySubstituted: Int,
        val boneClip: EchoClip, val geometryClip: EchoClip?)

    private fun writeReport(input: CaptureReport) {
        try {
            val bone = EchoClipCodec.measure(input.boneClip)
            val geometry = input.geometryClip?.let(EchoClipCodec::measure)
            log.info("ECHO_PROTOTYPE_CAPTURE camera={} requested={} captured={} dropped={} rejected={} topologyMismatches={} geometryMisses={} boneQuantized={} boneDeflated={} geometryQuantized={} geometryDeflated={}",
                input.camera, input.seconds * EchoClip.SAMPLE_RATE, input.samples, input.gaps, input.rejected, input.topologyMismatches,
                input.geometryMisses, bone.quantizedBytes, bone.deflatedQuantizedBytes,
                geometry?.quantizedBytes ?: -1, geometry?.deflatedQuantizedBytes ?: -1)
            Files.createDirectories(input.directory)
            val geometryJson = geometry?.let {
                "{\"raw\":${it.rawBytes},\"quantized\":${it.quantizedBytes},\"deflatedRaw\":${it.deflatedRawBytes},\"deflatedQuantized\":${it.deflatedQuantizedBytes}}"
            } ?: "null"
            val report = """{
  "durationSeconds": ${input.seconds},
  "sampleRate": ${EchoClip.SAMPLE_RATE},
  "cameraAtStart": "${input.camera}",
  "requestedFrames": ${input.seconds * EchoClip.SAMPLE_RATE},
  "capturedFrames": ${input.samples},
  "replayFrames": ${input.boneClip.frames.size},
  "droppedSamples": ${input.gaps},
  "rejectedCaptures": ${input.rejected},
  "topologyMismatches": ${input.topologyMismatches},
  "geometryMisses": ${input.geometryMisses},
  "geometrySubstituted": ${input.geometrySubstituted},
  "geometryVertices": ${(input.geometryClip?.channelCount ?: 0) / 3},
  "geometryEdges": ${(input.geometryClip?.topology?.size ?: 0) / 2},
  "boneBytes": {"raw":${bone.rawBytes},"quantized":${bone.quantizedBytes},"deflatedRaw":${bone.deflatedRawBytes},"deflatedQuantized":${bone.deflatedQuantizedBytes}},
  "geometryBytes": $geometryJson
}
"""
            Files.writeString(input.directory.resolve("latest-report.json"), report)
        } catch (error: Exception) {
            log.warn("Could not write echo prototype report", error)
        }
    }

    private fun tell(message: String) {
        Minecraft.getInstance().player?.displayClientMessage(
            Component.literal("[Echo Prototype] ").withStyle(ChatFormatting.AQUA)
                .append(Component.literal(message).withStyle(ChatFormatting.WHITE)),
            false,
        )
    }

    private fun triggerQuarkWave() {
        try {
            com.goodcontent.footprintsanddeathechoes.client.QuarkEmoteBridge.request("wave")
            log.info("ECHO_PROTOTYPE_QUARK emote=wave triggered=true path=request_to_server")
            tell("Triggered Quark wave")
        } catch (error: RuntimeException) {
            log.error("ECHO_PROTOTYPE_QUARK emote=wave triggered=false", error)
            tell("Could not trigger Quark wave; inspect log")
        }
    }

    private fun lerpDegrees(amount: Float, from: Float, to: Float): Float {
        var delta = (to - from) % 360f
        if (delta < -180f) delta += 360f
        if (delta >= 180f) delta -= 360f
        return from + amount * delta
    }

    private enum class Phase { IDLE, COUNTDOWN, RECORDING, REPLAY }

    private const val COUNTDOWN_SECONDS = 3
    private const val SIDE_OFFSET = 1.35
}
