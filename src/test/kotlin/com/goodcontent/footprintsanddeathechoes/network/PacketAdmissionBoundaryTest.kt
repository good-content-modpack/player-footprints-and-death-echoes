package com.goodcontent.footprintsanddeathechoes.network

import com.electronwill.nightconfig.core.CommentedConfig
import com.goodcontent.footprintsanddeathechoes.client.TraceTileKey
import com.goodcontent.footprintsanddeathechoes.client.TracesClientState
import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.domain.AnnotationEchoRecord
import com.goodcontent.footprintsanddeathechoes.domain.EchoMutation
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.FriendlyByteBuf
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class PacketAdmissionBoundaryTest {
    private val world = "minecraft:overworld"
    private val request = UUID(1, 1)
    private val trace = VisibleTraceDto("", "", MovementClass.WALK, 0.5, 64.0, 0.5, 0f, 1f, 0)
    private fun note(index: Int, withEcho: Boolean = false) = VisibleAnnotationDto(
        UUID(3, index.toLong()).toString(), "note", "", 0, 0, 64, 0, "global", 3, false, hasEcho = withEcho,
    )
    private fun <T> buffer(use: (FriendlyByteBuf) -> T): T {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        return try { use(buf) } finally { buf.release() }
    }

    @Test fun annotationAdvertisementCannotNameAnUnretrievableEchoRevision() {
        val echo = note(1, true)
        assertEquals(3, echo.echoRevision)
        assertThrows(IllegalArgumentException::class.java) { echo.copy(echoRevision = 0) }
        assertThrows(IllegalArgumentException::class.java) { echo.copy(echoRevision = 2) }
        assertThrows(IllegalArgumentException::class.java) { echo.copy(hasEcho = false) }
        assertThrows(IllegalArgumentException::class.java) { echo.copy(revision = -1, hasEcho = false, echoRevision = 0) }
        buffer { buf ->
            TraceQueryResponsePacket(emptyList(), listOf(echo)).encode(buf)
            assertEquals(echo, TraceQueryResponsePacket.decode(buf).annotations.single())
        }
    }

    @Test fun tilePageLimitMatchesCodecAndClientAssembler() {
        val rows = List(MAX_TRACE_TILE_PAGE_RECORDS) { trace }
        val valid = TraceTileSnapshotPacket(4, world, 0, 0, 1, 0, 1, rows)
        val oversize = valid.copy(traces = rows + trace)
        val decoded = buffer { valid.encode(it); TraceTileSnapshotPacket.decode(it) }
        assertEquals(512, decoded.traces.size)
        buffer { assertThrows(IllegalArgumentException::class.java) { oversize.encode(it) } }
        buffer { buf ->
            buf.writeVarLong(4); buf.writeUtf(world); buf.writeInt(0); buf.writeInt(0); buf.writeVarLong(1)
            buf.writeVarInt(0); buf.writeVarInt(1); buf.writeVarInt(0); buf.writeVarInt(513)
            assertThrows(IllegalArgumentException::class.java) { TraceTileSnapshotPacket.decode(buf) }
        }
        TracesConfig.clientSpec.setConfig(CommentedConfig.inMemory())
        TracesClientState.clearTraceTiles()
        try {
            assertTrue(TracesClientState.beginTraceSubscription(4, world, 0))
            val tile = TraceTileKey(0, 0)
            assertFalse(TracesClientState.acceptTraceTilePage(4, world, tile, 1, 0, 1, oversize.traces))
            assertTrue(TracesClientState.acceptTraceTilePage(4, world, tile, 1, 0, 1, decoded.traces))
        } finally { TracesClientState.clearTraceTiles() }
    }

    @Test fun bulkAcknowledgementsSplitWithoutLosingLaterEntries() {
        val notes = List(MAX_SEEN_ANNOTATIONS * 2 + 1, ::noteWithoutEcho)
        val batches = annotationAckBatches(3, world, notes).toList()
        assertEquals(listOf(256, 256, 1), batches.map { it.annotations.size })
        val decoded = batches.flatMap { batch -> buffer { batch.encode(it); TraceAnnotationsSeenPacket.decode(it).annotations } }
        assertEquals(notes.map { SeenAnnotation(it.id, it.revision) }, decoded)
        buffer { buf ->
            val packet = batches[0].copy(annotations = decoded)
            assertThrows(IllegalArgumentException::class.java) { packet.encode(buf) }
        }
        buffer { buf ->
            val packet = batches[0].copy(annotations = listOf(SeenAnnotation("x".repeat(37), 1)))
            assertThrows(IllegalArgumentException::class.java) { packet.encode(buf) }
        }
    }
    private fun noteWithoutEcho(index: Int) = note(index)

    @Test fun bothTraceWritersRejectNonfiniteAndNegativeAppearance() {
        for (row in listOf(trace.copy(strength = Float.NaN), trace.copy(strength = -1f), trace.copy(sequenceIndex = -1))) {
            buffer { assertThrows(IllegalArgumentException::class.java) { TraceQueryResponsePacket(listOf(row), emptyList()).encode(it) } }
            buffer { assertThrows(IllegalArgumentException::class.java) { TraceTileSnapshotPacket(1, world, 0, 0, 1, 0, 1, listOf(row)).encode(it) } }
        }
    }

    @Test fun echoReadOutageAndUnexpectedErrorAreNeverConfirmedAbsence() {
        val warnings = mutableListOf<RuntimeException>()
        val loading = readNoteEcho<String>({ throw com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException(
            com.goodcontent.footprintsanddeathechoes.storage.ShardRead.Loading) }, warnings::add)
        assertEquals(NoteEchoRead.Loading, loading)
        assertTrue(warnings.isEmpty())
        val error = IllegalStateException("injected")
        assertEquals(NoteEchoRead.Unavailable, readNoteEcho<String>({ throw error }, warnings::add))
        assertEquals(listOf(error), warnings)
        assertEquals(NoteEchoRead.Observed(null), readNoteEcho<String>({ null }, warnings::add))
        val queue = EchoDeliveryQueue<String>(1, automatic = false)
        queue.advertise(listOf("seen"))
        assertTrue(queue.offer("seen"))
        queue.release("seen") // retryable null did not spend the advertisement
        assertTrue(queue.offer("seen"))
        queue.complete("seen")
        assertFalse(queue.offer("seen"))
    }

    @Test fun unavailableEchoIsNullNeverAPresentZeroByteGesture() {
        buffer { buf ->
            AnnotationEchoResponsePacket(note(1).id, 3, null).encode(buf)
            assertNull(AnnotationEchoResponsePacket.decode(buf).encodedClip)
        }
        buffer { buf ->
            buf.writeUtf(note(2).id); buf.writeVarInt(3); buf.writeBoolean(true); buf.writeByteArray(ByteArray(0))
            buf.writeVarLong(0); buf.writeUtf(""); buf.writeBoolean(false)
            assertThrows(IllegalArgumentException::class.java) { AnnotationEchoResponsePacket.decode(buf) }
        }
    }

    @Test fun createAndUpdateRequireTheSamePositiveBoundedReplacementPayload() {
        fun create(clip: ByteArray) = AnnotationCreatePacket(request, 0, "note", "", 0, EchoMutation.REPLACE, clip)
        fun update(clip: ByteArray) = AnnotationUpdatePacket(request, note(1).id, 1, "note", "", 0, EchoMutation.REPLACE, clip)
        val cap = AnnotationEchoRecord.MAX_ENCODED_BYTES
        for (size in listOf(1, cap)) {
            val clip = ByteArray(size) { 4 }
            buffer { create(clip).encode(it); assertArrayEquals(clip, AnnotationCreatePacket.decode(it).encodedClip) }
            buffer { update(clip).encode(it); assertArrayEquals(clip, AnnotationUpdatePacket.decode(it).encodedClip) }
        }
        for (size in listOf(0, cap + 1)) {
            buffer { assertThrows(IllegalArgumentException::class.java) { create(ByteArray(size)).encode(it) } }
            buffer { assertThrows(IllegalArgumentException::class.java) { update(ByteArray(size)).encode(it) } }
        }
    }

    @Test fun campaignMarkRequiresAHorizontalFacingEvenAfterCopy() {
        val valid = CampaignMark(BlockPos.ZERO, Direction.WEST, CampaignMark.Kind.ORIGIN)
        for (vertical in listOf(Direction.UP, Direction.DOWN)) {
            assertThrows(IllegalArgumentException::class.java) { CampaignMark(BlockPos.ZERO, vertical, CampaignMark.Kind.ORIGIN) }
            assertThrows(IllegalArgumentException::class.java) { valid.copy(forward = vertical) }
        }
        buffer { buf ->
            val approach = CampaignApproach(0, listOf(valid))
            approach.encode(buf)
            assertEquals(approach, CampaignApproach.decode(buf))
        }
    }
}
