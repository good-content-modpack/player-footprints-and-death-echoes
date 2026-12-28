package com.goodcontent.footprintsanddeathechoes.client.death

import com.goodcontent.footprintsanddeathechoes.TracesMod
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec
import com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding
import com.goodcontent.footprintsanddeathechoes.echo.EchoFrame
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import com.goodcontent.footprintsanddeathechoes.network.DeathCaptureRequestPacket
import com.goodcontent.footprintsanddeathechoes.network.DeathEchoSubmitPacket
import com.goodcontent.footprintsanddeathechoes.network.TracesNetwork
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.Minecraft
import net.minecraft.client.model.PlayerModel
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.player.AbstractClientPlayer
import net.minecraft.client.renderer.entity.player.PlayerRenderer
import net.minecraft.world.phys.Vec3
import net.minecraftforge.api.distmarker.Dist
import net.minecraftforge.client.event.RenderLevelStageEvent
import net.minecraftforge.client.event.RenderPlayerEvent
import net.minecraftforge.eventbus.api.EventPriority
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.common.Mod
import org.slf4j.LoggerFactory
import kotlin.math.PI
import com.goodcontent.footprintsanddeathechoes.logic.AnnotationClipTools
import com.goodcontent.footprintsanddeathechoes.logic.AnnotationEchoValidation
import com.goodcontent.footprintsanddeathechoes.logic.ClipAnchor

@Mod.EventBusSubscriber(modid = TracesMod.MOD_ID, value = [Dist.CLIENT], bus = Mod.EventBusSubscriber.Bus.FORGE)
object DeathEchoRecorder {
    private val log = LoggerFactory.getLogger(DeathEchoRecorder::class.java)
    private val session = PoseCaptureSession<AbsoluteFrame>(EchoClip.SAMPLE_RATE * RECORDING_SECONDS) {
        log.warn("Gesture capture callback failed", it)
    }
    private var activePlayer: AbstractClientPlayer? = null
    private var capturedBones: FloatArray? = null

    @SubscribeEvent
    @JvmStatic
    fun onRenderLevel(event: RenderLevelStageEvent) {
        if (event.stage != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return
        val mc = Minecraft.getInstance()
        if (!observeClientContext(mc)) return
        val player = mc.player ?: return
        val level = mc.level ?: return
        session.sample(level.gameTime) {
            val channels = captureBones(player, event.partialTick) ?: return@sample null
            AbsoluteFrame(position = player.getPosition(event.partialTick),
                bodyYaw = radians(lerpDegrees(event.partialTick, player.yBodyRotO, player.yBodyRot)),
                headYaw = radians(lerpDegrees(event.partialTick, player.yHeadRotO, player.yHeadRot)), channels = channels)
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    @JvmStatic
    fun captureFinalModel(event: RenderPlayerEvent.Post) {
        if (event.entity !== activePlayer) return
        capturedBones = encodeParts(event.renderer.model)
    }

    fun onDeathConfirmed(request: DeathCaptureRequestPacket) {
        val mc = Minecraft.getInstance()
        if (!observeClientContext(mc)) return
        // Detach and consume this life before encoding, network work or UI callbacks.
        val snapshot = session.consumeDeath()
        if (snapshot.isEmpty()) {
            log.warn("TRACES_DEATH_ECHO_SKIPPED reason=no_rolling_frames nonce={}", request.nonce)
            return
        }
        val encoded = runCatching { encodeDeath(snapshot, Vec3(request.x, request.y, request.z)) }.getOrElse {
            log.warn("TRACES_DEATH_ECHO_SKIPPED reason=encode_failed nonce={}", request.nonce, it)
            return
        }
        runCatching {
            TracesNetwork.submitDeathEcho(DeathEchoSubmitPacket(request.nonce, encoded))
            log.info("TRACES_DEATH_ECHO_SUBMITTED camera={} bytes={} nonce={}",
                mc.options.cameraType.name.lowercase(), encoded.size, request.nonce)
        }.onFailure {
            log.warn("TRACES_DEATH_ECHO_SKIPPED reason=submit_failed nonce={}", request.nonce, it)
        }
    }

    private fun encodeDeath(frames: List<AbsoluteFrame>, anchor: Vec3): ByteArray {
        require(frames.isNotEmpty()) { "no player pose frames were captured" }
        val relativeFrames = frames.map { frame ->
            val offset = frame.position.subtract(anchor)
            EchoFrame(
                EchoRoot(offset.x.toFloat(), offset.y.toFloat(), offset.z.toFloat(), frame.bodyYaw, frame.headYaw),
                frame.channels.copyOf(),
            )
        }
        return EchoClipCodec.encodeQuantized(EchoClip(EchoEncoding.BONE, EchoClip.SAMPLE_RATE, intArrayOf(), relativeFrames))
    }

    internal fun bufferedFrameCount(): Int = session.size

    fun freezeRecentAnnotationClip(): ByteArray {
        require(observeClientContext(Minecraft.getInstance())) { "no connected rendering session" }
        return encodeAnnotation(session.snapshot(), ClipAnchor.END, trim = false)
    }

    fun captureSelectedEmote(startEmote: () -> Unit, complete: (ByteArray) -> Unit, fail: (Throwable) -> Unit) {
        val mc = Minecraft.getInstance()
        require(observeClientContext(mc)) { "no connected rendering session" }
        val now = checkNotNull(mc.level).gameTime
        session.beginSelection(now, { frames -> runCatching { encodeAnnotation(frames, ClipAnchor.START, trim = true) }.fold(complete, fail) }, fail, startEmote)
    }

    internal fun observeClientContext(mc: Minecraft): Boolean {
        if (!mc.isSameThread) return false
        return session.observe(mc.connection, mc.level, mc.player, mc.player?.isAlive == true)
    }

    internal fun clientTick(mc: Minecraft) {
        if (observeClientContext(mc)) mc.level?.let { session.tick(it.gameTime) }
    }

    internal fun disconnect() {
        val mc = Minecraft.getInstance()
        if (!mc.isSameThread) { mc.execute { disconnect() }; return }
        session.observe(null, null, null, false)
    }

    private fun encodeAnnotation(frames: List<AbsoluteFrame>, anchor: ClipAnchor, trim: Boolean): ByteArray {
        require(frames.isNotEmpty()) { "no player pose frames were captured" }
        val base = if (anchor == ClipAnchor.START) frames.first().position else frames.last().position
        val clip = EchoClip(EchoEncoding.BONE, EchoClip.SAMPLE_RATE, intArrayOf(), frames.map { frame ->
            val offset = frame.position.subtract(base)
            EchoFrame(EchoRoot(offset.x.toFloat(), offset.y.toFloat(), offset.z.toFloat(), frame.bodyYaw, frame.headYaw), frame.channels.copyOf())
        })
        val normalized = AnnotationClipTools.normalize(clip, anchor)
        val ready = if (trim) AnnotationClipTools.trimStaticPadding(normalized) else normalized
        val encoded = EchoClipCodec.encodeQuantized(ready)
        AnnotationEchoValidation.decode(encoded)
        return encoded
    }

    private fun captureBones(player: AbstractClientPlayer, partialTick: Float): FloatArray? {
        val renderer = Minecraft.getInstance().entityRenderDispatcher.getRenderer(player) as? PlayerRenderer ?: return null
        activePlayer = player
        capturedBones = null
        return try {
            val bodyYaw = lerpDegrees(partialTick, player.yBodyRotO, player.yBodyRot)
            renderer.render(player, bodyYaw, partialTick, PoseStack(), PoseOnlyBufferSource(), FULL_BRIGHT)
            capturedBones
        } catch (error: RuntimeException) {
            log.debug("Could not sample rolling death echo pose", error)
            null
        } finally {
            activePlayer = null
            capturedBones = null
        }
    }

    private fun encodeParts(model: PlayerModel<AbstractClientPlayer>): FloatArray {
        val parts = listOf(
            model.head, model.hat, model.body, model.jacket,
            model.leftArm, model.leftSleeve, model.rightArm, model.rightSleeve,
            model.leftLeg, model.leftPants, model.rightLeg, model.rightPants,
        )
        return FloatArray(EchoClip.BONE_CHANNEL_COUNT).also { channels ->
            parts.forEachIndexed { index, part -> encodePart(part, channels, index * EchoClip.CHANNELS_PER_BONE) }
        }
    }

    private fun encodePart(part: ModelPart, output: FloatArray, offset: Int) {
        output[offset] = part.x; output[offset + 1] = part.y; output[offset + 2] = part.z
        output[offset + 3] = part.xRot; output[offset + 4] = part.yRot; output[offset + 5] = part.zRot
        output[offset + 6] = part.xScale; output[offset + 7] = part.yScale; output[offset + 8] = part.zScale
    }

    private fun lerpDegrees(amount: Float, from: Float, to: Float): Float {
        var delta = (to - from) % 360f
        if (delta < -180f) delta += 360f
        if (delta >= 180f) delta -= 360f
        return from + amount * delta
    }

    private fun radians(degrees: Float): Float = degrees * (PI.toFloat() / 180f)

    private data class AbsoluteFrame(
        val position: Vec3,
        val bodyYaw: Float,
        val headYaw: Float,
        val channels: FloatArray,
    )

    private const val RECORDING_SECONDS = 3
    private const val FULL_BRIGHT = 0x00F000F0
}
