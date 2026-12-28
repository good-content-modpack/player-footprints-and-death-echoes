package com.goodcontent.footprintsanddeathechoes.network

import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class TraceDeliveryPolicyTest {
    @Test fun oneGlobalTilePerTickReachesBothPhasesAcrossTwoPlayers() {
        val players = listOf(UUID.randomUUID(), UUID.randomUUID())
        val turns = players.associateWith { TraceWorkTurn() }
        val progress = mutableMapOf<Pair<UUID, Boolean>, Int>()
        val budget = TraceStreamBudget(TraceStreamLimits(tilesPerPlayerTick = 1, tilesServerTick = 1))
        repeat(12) { tick ->
            budget.beginTick(tick.toLong())
            for (player in rotatedRoundRobin(players, tick % 2)) {
                val turn = turns.getValue(player)
                val tiles = turn.tilesFirst(metadataPending = true, tilesPending = true)
                if (budget.inspectTile(player)) {
                    turn.charged(tiles)
                    progress.merge(player to tiles, 1, Int::plus)
                }
            }
        }
        for (player in players) {
            assertEquals(3, progress[player to true])
            assertEquals(3, progress[player to false])
        }
        assertEquals(12L, budget.examinedTiles)
    }

    @Test fun subscriptionHandshakeCarriesOnlyTileScopeAndBlockedMetadataCanExpire() {
        val message = TraceSubscriptionStartPacket(6, "minecraft:overworld", 10)
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        try {
            message.encode(buffer)
            assertEquals(message, TraceSubscriptionStartPacket.decode(buffer))
            assertEquals(0, buffer.readableBytes())
        } finally { buffer.release() }
        assertFalse(metadataBlockedTooLong(30, null, true))
        assertFalse(metadataBlockedTooLong(29, 10, true))
        assertTrue(metadataBlockedTooLong(30, 10, true))
        assertFalse(metadataBlockedTooLong(30, 10, false))
        assertTrue(metadataBlockedTooLong(130, 10, false))
    }

    @Test fun failedHeadDoesNotHoldHealthySweepAndStatusOnlyTileIsEvicted() {
        val retries = TraceTileRetryQueue<String>()
        val ordinary = ArrayDeque(listOf("fresh", "second"))
        retries.defer("unavailable", 3)
        retries.defer("unencodable", 2)
        assertEquals("fresh", retries.next(ordinary, 2))
        assertEquals("unencodable", retries.next(ordinary, 3))
        retries.defer("unencodable", 100)
        assertEquals("second", retries.next(ordinary, 3))
        assertEquals("unavailable", retries.next(ordinary, 3))
        assertNull(retries.next(ordinary, 4))
        assertEquals(setOf("status-only", "issued"), leavingTraceTiles(setOf("inside"), setOf("already-pending"),
            setOf("inside", "issued"), setOf("status-only", "already-pending")))
        retries.retain(emptySet())
        assertFalse(retries.waiting("unencodable"))
    }

    @Test fun budgetSeparatesInherentPacketSizeFromWindowAndPreservesUsageAfterUnpin() {
        val budget = TraceStreamBudget(TraceStreamLimits(bytesPerPlayerWindow = 10, bytesServerTick = 12))
        val player = UUID.randomUUID()
        budget.beginTick(1)
        assertFalse(budget.packetFits(11))
        assertTrue(budget.canEncode(player, 8))
        assertTrue(budget.packetFits(4))
        assertTrue(budget.reservePinned(player, 512))
        budget.releasePinned(player, 512)
        assertEquals(0L, budget.pinnedBytes())
        budget.beginTick(2)
        assertFalse(budget.canEncode(player, 4))
        budget.beginTick(6)
        assertTrue(budget.canEncode(player, 4))
    }

    @Test fun noteQueueRejectsUnadvertisedAndRepeatedRequestsAndServicesHealthyEntries() {
        val queue = EchoDeliveryQueue<NoteEchoKey>(2, automatic = false)
        val blocked = NoteEchoKey("blocked", 2); val healthy = NoteEchoKey("healthy", 1); val third = NoteEchoKey("third", 1)
        queue.advertise(listOf(blocked, healthy, third))
        assertFalse(queue.offer(blocked.copy(revision = 1)))
        assertTrue(queue.offer(blocked)); assertFalse(queue.offer(blocked))
        assertTrue(queue.offer(healthy)); assertFalse(queue.offer(third))
        assertEquals(blocked, queue.next(0))
        queue.retry(blocked, 20)
        assertEquals(healthy, queue.next(1))
        queue.complete(healthy)
        assertFalse(queue.offer(healthy)); assertTrue(queue.offer(third))
        queue.advertise(listOf(blocked.copy(revision = 3)))
        assertNull(queue.next(100))
        assertTrue(queue.offer(blocked.copy(revision = 3)))
    }

    @Test fun deathRefreshDoesNotRepeatDeliveredBytesAndPacketLimitsAreAggregate() {
        val queue = EchoDeliveryQueue<DeathEchoKey>(32, automatic = true)
        val a = DeathEchoKey("a", 1); val b = DeathEchoKey("b", 2)
        queue.advertise(listOf(a, b)); assertEquals(a, queue.next(1))
        queue.complete(a); queue.advertise(listOf(a, b))
        assertEquals(b, queue.next(2)); queue.complete(b)
        repeat(5) { queue.advertise(listOf(a, b)); assertNull(queue.next(3)) }
        queue.advertise(listOf(b)); queue.advertise(listOf(a, b)); assertEquals(a, queue.next(4))

        val body = ByteArray(64 * 1024)
        val death = com.goodcontent.footprintsanddeathechoes.dto.VisibleDeathEchoDto("a", "Actor", 0.0, 60.0, 0.0, 1, body)
        val metadata = TraceQueryResponsePacket(emptyList(), emptyList(), deathEchoes = List(32) { death.copy(encodedClip = ByteArray(0)) })
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        try {
            metadata.encode(buffer)
            assertTrue(buffer.readableBytes() < 4096)
            assertTrue(TraceQueryResponsePacket.decode(buffer).deathEchoes.all { it.encodedClip.isEmpty() })
            buffer.clear()
            assertThrows(IllegalArgumentException::class.java) { metadata.copy(deathEchoes = List(3) { death }).encode(buffer) }
            buffer.clear()
            DeathEchoClipPacket(1, "minecraft:overworld", "a", 1, body).encode(buffer)
            assertTrue(buffer.readableBytes() in body.size..body.size + 1024)
            assertArrayEquals(body, DeathEchoClipPacket.decode(buffer).bytes)
        } finally { buffer.release() }
    }

    @Test fun minimumConfiguredMemoryFitsLargestRadiusAndOneTransfer() {
        val minimum = 512L * 1024
        val capacity = traceMetadataCapacity(32, 4096, minimum)
        assertTrue(capacity in 16 until 4096)
        assertEquals(0, traceMetadataCapacity(32, 4096, TRACE_PAGE_RESERVATION_BYTES))
        val budget = TraceStreamBudget(TraceStreamLimits(pinnedPerPlayer = minimum, pinnedServer = minimum))
        budget.beginTick(1)
        val player = UUID.randomUUID()
        val reserved = traceMetadataReservation(32, capacity)
        assertFalse(budget.reservePinned(player, reserved + 1024, TRACE_PAGE_RESERVATION_BYTES))
        assertTrue(budget.reservePinned(player, reserved, TRACE_PAGE_RESERVATION_BYTES))
        assertTrue(budget.reservePinned(player, TRACE_PAGE_RESERVATION_BYTES))
    }
}
