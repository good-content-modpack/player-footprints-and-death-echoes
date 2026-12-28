package com.goodcontent.footprintsanddeathechoes.network

import com.electronwill.nightconfig.core.CommentedConfig
import com.goodcontent.footprintsanddeathechoes.client.TraceTileKey
import com.goodcontent.footprintsanddeathechoes.client.TracesClientState
import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleBloodPoolDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleDeathEchoDto
import com.goodcontent.footprintsanddeathechoes.echo.*
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class TraceScopeAuthorityTest {
    private val oldLevel = "minecraft:overworld"
    private val newLevel = "minecraft:the_nether"

    @Test fun delayedNoticeAndLogoutCannotLeaveVisibleMetadataInAnotherWorld() {
        TracesConfig.clientSpec.setConfig(CommentedConfig.inMemory())
        val state = TracesClientState
        val note = VisibleAnnotationDto(UUID.randomUUID().toString(), "old-world note", "pin", 0xffffff, 0, 64, 0,
            GLOBAL_TEAM.id, 2, false, canEdit = true)
        val pool = VisibleBloodPoolDto(UUID.randomUUID().toString(), "Actor", 0.5, 64.0, 0.5, 1)
        val clip = EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(0, 1),
            listOf(EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f))))
        val echo = VisibleDeathEchoDto(UUID.randomUUID().toString(), "Actor", 0.5, 64.0, 0.5, 1, EchoClipCodec.encodeQuantized(clip))
        val packet = TraceQueryResponsePacket(emptyList(), listOf(note), bloodPools = listOf(pool),
            deathEchoes = listOf(echo), subscriptionGeneration = 10, dimension = oldLevel)
        state.clearTraceTiles()
        try {
            assertTrue(state.beginTraceSubscription(10, oldLevel, 0))
            state.acceptNetworkPayload(packet)
            assertEquals(listOf(note), state.visibleAnnotations())
            assertEquals(listOf(pool), state.visibleBloodPools())
            assertEquals(1, state.visibleDeathEchoes().size)
            assertTrue(state.invalidateOtherDimension(newLevel))
            assertFalse(state.beginTraceSubscription(10, oldLevel, 0))
            assertTrue(state.beginTraceSubscription(11, newLevel, 0))
            state.acceptNetworkPayload(packet)
            assertFalse(state.hasResponse)
            assertTrue(state.visibleAnnotations().isEmpty() && state.visibleBloodPools().isEmpty() && state.visibleDeathEchoes().isEmpty())

            state.acceptNetworkPayload(packet.copy(subscriptionGeneration = 11, dimension = newLevel))
            assertTrue(state.hasResponse)
            assertEquals(1, state.visibleDeathEchoes().size)
            state.clearTraceTiles()
            assertFalse(state.hasResponse)
            assertEquals(0, state.lastPayloadAnnotationCount)
            assertEquals(0, state.lastUnseenAnnotationCount)
            assertTrue(state.visibleAnnotations().isEmpty() && state.visibleBloodPools().isEmpty() && state.visibleDeathEchoes().isEmpty())
        } finally { state.clearTraceTiles() }
    }

    @Test fun metadataOnlyRefreshKeepsAdvertisedClipButEvictionRetiresIt() {
        TracesConfig.clientSpec.setConfig(CommentedConfig.inMemory())
        val state = TracesClientState
        val clip = EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(0, 1),
            listOf(EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f))))
        val echo = VisibleDeathEchoDto(UUID.randomUUID().toString(), "Actor", 0.5, 64.0, 0.5, 1, ByteArray(0))
        val payload = TraceQueryResponsePacket(emptyList(), emptyList(), deathEchoes = listOf(echo),
            subscriptionGeneration = 27, dimension = oldLevel)
        val delivery = DeathEchoClipPacket(27, oldLevel, echo.id, 1, EchoClipCodec.encodeQuantized(clip))
        state.clearTraceTiles()
        try {
            assertTrue(state.beginTraceSubscription(27, oldLevel, 0, nowMillis = 1, metadataConfirmed = false))
            assertFalse(state.subscriptionFresh(oldLevel, 1))
            assertFalse(state.acceptDeathEchoClip(delivery))
            state.acceptNetworkPayload(payload)
            assertTrue(state.visibleDeathEchoes().isEmpty())
            assertFalse(state.acceptDeathEchoClip(delivery.copy(generation = 26)))
            assertTrue(state.acceptDeathEchoClip(delivery))
            assertFalse(state.acceptDeathEchoClip(delivery))
            repeat(4) { state.acceptNetworkPayload(payload); assertEquals(1, state.visibleDeathEchoes().size) }
            state.acceptNetworkPayload(payload.copy(deathEchoes = emptyList()))
            assertTrue(state.visibleDeathEchoes().isEmpty())
            assertFalse(state.acceptDeathEchoClip(delivery))
        } finally { state.clearTraceTiles() }
    }

    @Test fun unchangedAndEmptySnapshotsAreReissuedAfterReadOutage() {
        TracesConfig.clientSpec.setConfig(CommentedConfig.inMemory())
        val state = TracesClientState
        state.clearTraceTiles()
        try {
            val key = TraceTileKey(0, 0)
            assertTrue(state.beginTraceSubscription(21, oldLevel, 0))
            for (stored in listOf(0L, 12L)) {
                state.evictTraceTiles(21, oldLevel, listOf(key))
                val wire = stored + 3
                assertTrue(state.acceptTraceTilePage(21, oldLevel, key, wire, 0, 1, emptyList()))
                assertFalse(traceTileNeedsPublication(wire, stored, stored, false))
                assertTrue(state.markTraceTileUnavailable(21, oldLevel, key))
                assertTrue(state.traceTileStale(key))
                assertTrue(traceTileNeedsPublication(wire, stored, stored, true))
                val next = issueTraceTileWireRevision(wire, stored, stored)
                assertTrue(next > wire)
                assertTrue(state.acceptTraceTilePage(21, oldLevel, key, next, 0, 1, emptyList()))
                assertFalse(state.traceTileStale(key))
            }
        } finally { state.clearTraceTiles() }
    }

    @Test fun acknowledgementIsBoundToTheCurrentPlayerConnectionAndSubscription() {
        val packet = TraceAnnotationsSeenPacket(10, oldLevel, listOf(SeenAnnotation(UUID.randomUUID().toString(), 4)))
        val bytes = FriendlyByteBuf(Unpooled.buffer())
        try {
            packet.encode(bytes)
            assertEquals(packet, TraceAnnotationsSeenPacket.decode(bytes))
        } finally { bytes.release() }
        fun allowed(current: Long, subscription: String, level: String, connection: Boolean) =
            seenAcknowledgementMayApply(packet.generation, packet.dimension, current, subscription, level, connection)
        assertTrue(allowed(10, oldLevel, oldLevel, true))
        assertFalse(allowed(10, oldLevel, newLevel, true))
        assertFalse(allowed(11, oldLevel, oldLevel, true))
        assertFalse(allowed(10, newLevel, newLevel, true))
        assertFalse(allowed(10, oldLevel, oldLevel, false))
    }
}
