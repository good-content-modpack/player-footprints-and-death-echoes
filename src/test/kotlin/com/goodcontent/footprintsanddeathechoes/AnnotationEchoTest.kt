package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.AnnotationEchoPlayback
import com.goodcontent.footprintsanddeathechoes.client.TracesClientState
import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import net.minecraft.world.phys.Vec3
import com.goodcontent.footprintsanddeathechoes.domain.AnnotationComponents
import com.goodcontent.footprintsanddeathechoes.domain.AnnotationEchoRecord
import com.goodcontent.footprintsanddeathechoes.domain.EchoMutation
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec
import com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding
import com.goodcontent.footprintsanddeathechoes.echo.EchoFrame
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import com.goodcontent.footprintsanddeathechoes.echo.RollingPoseBuffer
import com.goodcontent.footprintsanddeathechoes.logic.AnnotationClipTools
import com.goodcontent.footprintsanddeathechoes.logic.AnnotationEchoValidation
import com.goodcontent.footprintsanddeathechoes.logic.ClipAnchor
import com.goodcontent.footprintsanddeathechoes.network.AnnotationCreatePacket
import com.goodcontent.footprintsanddeathechoes.network.AnnotationEchoResponsePacket
import com.goodcontent.footprintsanddeathechoes.network.AnnotationMutationResultPacket
import com.goodcontent.footprintsanddeathechoes.network.AnnotationUpdatePacket
import com.goodcontent.footprintsanddeathechoes.storage.AnnotationEchoSavedData
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.random.Random

class AnnotationEchoTest {
    @Test
    fun scoutingForcesSightWithoutChangingThePlayersToggle() {
        com.goodcontent.footprintsanddeathechoes.config.TracesConfig.clientSpec.setConfig(
            com.electronwill.nightconfig.core.CommentedConfig.inMemory())
        val state = TracesClientState
        val prior = state.overlayEnabled
        try {
            for (preference in listOf(false, true)) {
                state.overlayEnabled = preference
                state.scouting = true
                check(state.overlayEnabled)
                state.toggleOverlay()
                check(state.overlayEnabled)
                state.scouting = false
                check(state.overlayEnabled == preference)
            }
        } finally {
            state.scouting = false
            state.overlayEnabled = prior
        }
    }

    private fun frame(x: Float, channel: Float = x): EchoFrame = EchoFrame(
        EchoRoot(x, x / 2f, -x, x / 10f, -x / 10f), FloatArray(EchoClip.BONE_CHANNEL_COUNT) { index ->
            if (index % EchoClip.CHANNELS_PER_BONE >= 6) 1f else channel
        },
    )

    private fun clip(vararg frames: EchoFrame): EchoClip = EchoClip(EchoEncoding.BONE, 20, intArrayOf(), frames.toList())

    @Test fun rollingRecorderKeepsExactlyTheLatestThreeSeconds() {
        val buffer = RollingPoseBuffer<Int>(60)
        repeat(75) { buffer.add(it) }
        assertEquals(60, buffer.size)
        assertEquals((15 until 75).toList(), buffer.snapshot())
        val frozen = buffer.snapshot()
        buffer.add(75)
        assertEquals(74, frozen.last())
    }

    @Test fun recentAndSelectedClipsUseOppositeAnchors() {
        val source = clip(*listOf(2f, 4f, 7f).map { x -> frame(x).let { EchoFrame(it.root.copy(bodyYaw = 0f), it.channels) } }.toTypedArray())
        val recent = AnnotationClipTools.normalize(source, ClipAnchor.END)
        assertEquals(-5f, recent.frames.first().root.x)
        assertEquals(0f, recent.frames.last().root.x)
        val selected = AnnotationClipTools.normalize(source, ClipAnchor.START)
        assertEquals(0f, selected.frames.first().root.x)
        assertEquals(5f, selected.frames.last().root.x)
    }

    @Test fun anchoredGestureKeepsForwardTravelAtAQuarterTurn() {
        val heading = (Math.PI / 2).toFloat()
        val first = EchoFrame(EchoRoot(2f, 0f, 7f, heading, heading), frame(0f).channels)
        val second = EchoFrame(first.root.copy(x = 1f), first.channels) // Minecraft forward at +90 degrees is -X.
        val source = clip(first, second)
        val selected = AnnotationClipTools.normalize(source, ClipAnchor.START)
        assertEquals(0f, selected.frames.last().root.bodyYaw)
        assertEquals(0f, selected.frames.last().root.x, 1e-5f)
        assertEquals(1f, selected.frames.last().root.z, 1e-5f)
        val recent = AnnotationClipTools.normalize(source, ClipAnchor.END)
        assertEquals(0f, recent.frames.first().root.x, 1e-5f)
        assertEquals(-1f, recent.frames.first().root.z, 1e-5f)
        assertEquals(0f, recent.frames.last().root.bodyYaw)
    }

    @Test fun staticPaddingDoesNotEatSlowCumulativeMotion() {
        val source = clip(*Array(60) { index -> frame(0f, 0.0009f * index) })
        val trimmed = AnnotationClipTools.trimStaticPadding(source)
        assertTrue(trimmed.frames.size >= 58)
        assertTrue(trimmed.frames.last().channels.first() - trimmed.frames.first().channels.first() > .05f)
    }

    @Test fun staticPaddingIsTrimmedButMotionRemains() {
        val source = clip(frame(0f, 0f), frame(0f, 0f), frame(1f, 1f), frame(2f, 2f), frame(2f, 2f))
        val trimmed = AnnotationClipTools.trimStaticPadding(source)
        assertEquals(3, trimmed.frames.size)
        assertEquals(0f, trimmed.frames.first().root.x)
        assertEquals(2f, trimmed.frames.last().root.x)
    }

    @Test fun componentsAllowEveryNonEmptyCombination() {
        AnnotationComponents.validate("text", "", 0, false)
        AnnotationComponents.validate("", "pin", AnnotationComponents.colors.getValue("cyan"), false)
        AnnotationComponents.validate("", "", 0, true)
        AnnotationComponents.validate("text", "warning", AnnotationComponents.colors.getValue("red"), true)
        assertThrows(IllegalArgumentException::class.java) { AnnotationComponents.validate("", "", 0, false) }
        for (invisible in listOf("§r", "§q\u200B\u00A0", "\uFE0F\u034F\u200D", "§")) {
            assertThrows(IllegalArgumentException::class.java) { AnnotationComponents.validate(invisible, "", 0, false) }
        }
        AnnotationComponents.validate("§rBienvenue", "", 0, false)
        AnnotationComponents.validate("\uD83D\uDE00", "", 0, false)
        AnnotationComponents.validate("§r", "pin", AnnotationComponents.colors.getValue("cyan"), false)
        assertThrows(IllegalArgumentException::class.java) { AnnotationComponents.validate("x", "skull", 0xFFFFFF, false) }
        assertThrows(IllegalArgumentException::class.java) { AnnotationComponents.validate("x", "pin", 0x123456, false) }
    }

    @Test fun annotationValidationIsBoneOnlyAndBounded() {
        val valid = EchoClipCodec.encodeQuantized(clip(frame(0f), frame(1f)))
        assertEquals(2, AnnotationEchoValidation.decode(valid).frames.size)
        val geometry = EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(0, 1), listOf(
            EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 1f, 1f, 1f)),
        ))
        assertThrows(IllegalArgumentException::class.java) { AnnotationEchoValidation.decode(EchoClipCodec.encodeQuantized(geometry)) }
        assertThrows(IllegalArgumentException::class.java) { AnnotationEchoValidation.decode(ByteArray(AnnotationEchoRecord.MAX_ENCODED_BYTES + 1)) }
    }

    @Test fun echoedPlayerTransformsAreBoundedForNotesAndDeaths() {
        for ((axis, unsafe) in listOf(0 to 97f, 3 to 33f, 6 to 0f, 7 to -1f, 8 to 8.25f)) {
            val pose = frame(0f)
            pose.channels[axis] = unsafe
            val encoded = EchoClipCodec.encodeQuantized(clip(pose))
            assertThrows(IllegalArgumentException::class.java) { AnnotationEchoValidation.decode(encoded) }
            assertThrows(IllegalArgumentException::class.java) {
                com.goodcontent.footprintsanddeathechoes.logic.DeathEchoValidation.decodeSubmission(encoded)
            }
        }
        val moddedPose = frame(0f)
        moddedPose.channels[0] = -24f; moddedPose.channels[3] = 12f; moddedPose.channels[6] = 0.125f
        val accepted = EchoClipCodec.encodeQuantized(clip(moddedPose))
        assertEquals(0.125f, AnnotationEchoValidation.decode(accepted).frames.single().channels[6])
        assertEquals(-24f, com.goodcontent.footprintsanddeathechoes.logic.DeathEchoValidation.decodeSubmission(accepted).frames.single().channels[0])
        assertThrows(IllegalArgumentException::class.java) { AnnotationEchoValidation.decode(accepted.copyOf(3)) }
    }

    @Test fun mutationAndEchoPacketsRoundTrip() {
        val encoded = EchoClipCodec.encodeQuantized(clip(frame(0f), frame(1f)))
        val create = AnnotationCreatePacket(UUID.randomUUID(), 42L, "", "help", 0xFFFFFF, EchoMutation.REPLACE, encoded)
        val createBuffer = FriendlyByteBuf(Unpooled.buffer()).also(create::encode)
        val decodedCreate = AnnotationCreatePacket.decode(createBuffer)
        assertEquals(create.requestId, decodedCreate.requestId)
        assertEquals(create.sessionId, decodedCreate.sessionId)
        assertEquals(create.dimension, decodedCreate.dimension)
        assertArrayEquals(encoded, decodedCreate.encodedClip)

        val update = AnnotationUpdatePacket(UUID.randomUUID(), UUID.randomUUID().toString(), 3, "hello", "", 0, EchoMutation.REMOVE, null)
        val updateBuffer = FriendlyByteBuf(Unpooled.buffer()).also(update::encode)
        assertEquals(update, AnnotationUpdatePacket.decode(updateBuffer))

        val result = AnnotationMutationResultPacket(UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
            com.goodcontent.footprintsanddeathechoes.network.NoteWireStatus.REJECTED, "", 0,
            com.goodcontent.footprintsanddeathechoes.storage.NoteRejectReason.OUT_OF_REACH)
        val resultBuffer = FriendlyByteBuf(Unpooled.buffer()).also(result::encode)
        assertEquals(result, AnnotationMutationResultPacket.decode(resultBuffer))
        val uncertain = result.copy(status = com.goodcontent.footprintsanddeathechoes.network.NoteWireStatus.INDETERMINATE, reason = null)
        assertEquals(uncertain, AnnotationMutationResultPacket.decode(FriendlyByteBuf(Unpooled.buffer()).also(uncertain::encode)),
            "unknown publication is not wire-encoded as rejection")
        val pending = uncertain.copy(status = com.goodcontent.footprintsanddeathechoes.network.NoteWireStatus.PENDING)
        assertEquals(pending, AnnotationMutationResultPacket.decode(FriendlyByteBuf(Unpooled.buffer()).also(pending::encode)))
        val deleted = AnnotationMutationResultPacket(UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld",
            com.goodcontent.footprintsanddeathechoes.network.NoteWireStatus.COMMITTED, UUID.randomUUID().toString(), 2, deleted = true)
        assertEquals(deleted, AnnotationMutationResultPacket.decode(FriendlyByteBuf(Unpooled.buffer()).also(deleted::encode)))
        val delete = com.goodcontent.footprintsanddeathechoes.network.AnnotationDeletePacket(UUID.randomUUID().toString(), 2,
            UUID.randomUUID(), UUID.randomUUID(), "minecraft:overworld")
        assertEquals(delete, com.goodcontent.footprintsanddeathechoes.network.AnnotationDeletePacket.decode(
            FriendlyByteBuf(Unpooled.buffer()).also(delete::encode)))

        val response = AnnotationEchoResponsePacket(UUID.randomUUID().toString(), 4, encoded, 3L, "minecraft:overworld")
        val responseBuffer = FriendlyByteBuf(Unpooled.buffer()).also(response::encode)
        val decodedResponse = AnnotationEchoResponsePacket.decode(responseBuffer)
        assertArrayEquals(encoded, decodedResponse.encodedClip)
        assertEquals(response.generation, decodedResponse.generation)
        assertEquals(response.dimension, decodedResponse.dimension)
    }

    @Test fun echoPersistenceRoundTripsAndPrunesOrphans() {
        val encoded = EchoClipCodec.encodeQuantized(clip(frame(0f), frame(1f)))
        val annotation = UUID.randomUUID()
        val record = AnnotationEchoRecord(annotation, 2, UUID.randomUUID(), encoded)
        val data = AnnotationEchoSavedData().also { it.replace(record) }
        val restored = AnnotationEchoSavedData.load(data.save(CompoundTag()))
        assertNotNull(restored.get(annotation))
        assertEquals(0, restored.prune(mapOf(annotation to 2)))
        assertEquals(1, restored.prune(mapOf(annotation to 3)))
        assertEquals(0, restored.count())
    }

    @Test fun bothStartPathsConsumeTheDeadlineAndNewSightUsesFreshStagger() {
        val playback = AnnotationEchoPlayback(Random(42))
        playback.onSightOpened(listOf("approach", "automatic", "closed"), 0)
        assertTrue(playback.approach("approach", true, 1))
        playback.onSightOpened(listOf("approach"), 2501)
        assertFalse(playback.due("approach", 2501, 0))
        assertTrue(playback.due("automatic", 2501, 0))
        assertFalse(playback.approach("automatic", true, 2502, alreadyPlaying = true))
        assertFalse(playback.approach("automatic", true, 3500))
        playback.onSightClosed()
        playback.onSightOpened(listOf("closed", "automatic"), 5000)
        assertFalse(playback.due("closed", 5000, 0))
        assertTrue(playback.due("closed", 7501, 0))
        assertFalse(playback.due("automatic", 7501, 0))
    }

    @Test fun distantExitAndReplacementCannotReusePreviousPlayback() {
        com.goodcontent.footprintsanddeathechoes.config.TracesConfig.clientSpec.setConfig(
            com.electronwill.nightconfig.core.CommentedConfig.inMemory())
        val state = TracesClientState
        state.clearTraceTiles()
        val priorOverlay = state.overlayEnabled
        state.overlayEnabled = true
        try {
            val first = VisibleAnnotationDto("echo", "", "", 0, 0, 0, 0, "", 1, false, hasEcho = true)
            val second = first.copy(revision = 2, echoRevision = 2)
            val oldClip = clip(frame(0f), frame(1f))
            val newClip = clip(frame(0f), frame(2f))
            val inside = Vec3(0.5, 0.5, 0.5)
            state.replaceAnnotationMetadata(listOf(first))
            assertTrue(state.cacheAdvertisedAnnotationEcho(first.id, 1, oldClip))
            assertEquals(0L, state.playingAnnotationEchoes(inside, 0L).single().startedAt)
            assertTrue(state.playingAnnotationEchoes(Vec3(30.0, 0.5, 0.5), 1000L).isEmpty())
            assertEquals(11_000L, state.playingAnnotationEchoes(inside, 11_000L).single().startedAt)
            state.replaceAnnotationMetadata(listOf(second))
            assertFalse(state.cacheAdvertisedAnnotationEcho(first.id, 1, oldClip))
            assertTrue(state.playingAnnotationEchoes(inside, 11_001L).isEmpty())
            assertTrue(state.cacheAdvertisedAnnotationEcho(second.id, 2, newClip))
            val active = state.playingAnnotationEchoes(inside, 11_002L).single()
            assertEquals(2, active.dto.echoRevision)
            assertTrue(active.clip === newClip)
            assertEquals(11_002L, active.startedAt)
        } finally { state.clearTraceTiles(); state.overlayEnabled = priorOverlay }
    }

    @Test fun playbackStaggersCapsCooldownAndRearmsApproach() {
        val playback = AnnotationEchoPlayback(Random(7))
        playback.onSightOpened(listOf("a", "b", "c", "d"), 0)
        val due = (750L..2_500L).firstNotNullOfOrNull { now ->
            listOf("a", "b", "c", "d").firstOrNull { playback.due(it, now, 0) }?.let { now to it }
        }
        assertNotNull(due)
        assertFalse(playback.due(due!!.second, due.first, 0))
        assertTrue(playback.approach("touch", true, 0))
        assertFalse(playback.approach("touch", false, 5_000))
        assertFalse(playback.approach("touch", true, 12_000))
        assertFalse(playback.approach("touch", false, 12_001))
        assertFalse(playback.approach("touch", false, 22_000))
        assertFalse(playback.approach("touch", false, 22_001))
        assertTrue(playback.approach("touch", true, 22_002))
        assertFalse(playback.due("other", Long.MAX_VALUE - 1, AnnotationEchoPlayback.MAX_SIMULTANEOUS))
    }
}
