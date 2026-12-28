package com.goodcontent.footprintsanddeathechoes.network

import com.goodcontent.footprintsanddeathechoes.client.TraceTileKey
import com.goodcontent.footprintsanddeathechoes.client.TracesClientState
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

/** Authored source-only; execution requires separate explicit human authorization. */
class Gate3SourceTest {
    private val dimension = "minecraft:overworld"
    private fun mark(x: Int) = VisibleTraceDto("", "", MovementClass.WALK,
        x.toDouble(), 64.0, 0.5, 0f, 1f, x)

    @Test fun fiveTickAndServerBudgetsCountExaminedWorkAndActualBytes() {
        val budget = TraceStreamBudget()
        val a = UUID(1, 2); val b = UUID(3, 4)
        val limits = TraceStreamLimits(tilesPerPlayerTick = 2, tilesServerTick = 3,
            recordsPerPlayerWindow = 3, recordsServerTick = 4, bytesPerPlayerWindow = 8,
            bytesServerTick = 12, pinnedPerPlayer = 4, pinnedServer = 6)
        budget.beginTick(100, limits)
        assertTrue(budget.inspectTile(a)); assertTrue(budget.inspectTile(a)); assertFalse(budget.inspectTile(a))
        assertTrue(budget.inspectTile(b)); assertFalse(budget.inspectTile(b))
        repeat(3) { assertTrue(budget.inspectRecord(a)) }
        assertFalse(budget.inspectRecord(a)); assertTrue(budget.inspectRecord(b)); assertFalse(budget.inspectRecord(b))
        assertTrue(budget.canEncode(a, 8)); assertFalse(budget.canEncode(a, 1))
        assertTrue(budget.canEncode(b, 4)); assertFalse(budget.canEncode(b, 1))
        assertTrue(budget.reservePinned(a, 4)); assertFalse(budget.reservePinned(a, 1))
        assertFalse(budget.reservePinned(b, 3)); assertTrue(budget.reservePinned(b, 2))
        budget.beginTick(104, limits)
        assertFalse(budget.inspectRecord(a))
        assertFalse(budget.canEncode(a, 1))
        budget.beginTick(105, limits)
        assertTrue(budget.inspectRecord(a)); assertTrue(budget.canEncode(a, 1))
        assertEquals(6, budget.pinnedBytes())
        budget.releasePinned(a, 4); budget.forget(b)
        assertEquals(0, budget.pinnedBytes())
    }

    @Test fun nearestFirstOrderIncludesEntireRadiusWithoutDensityErasure() {
        val offsets = nearestTileOffsets(2)
        assertEquals(25, offsets.size)
        assertEquals(25, offsets.toSet().size)
        assertEquals(TileCoordinate(0, 0), offsets.first())
        val distances = offsets.map { it.chunkX * it.chunkX + it.chunkZ * it.chunkZ }
        assertEquals(distances.sorted(), distances)
    }

    @Test fun connectionRotationDoesNotAlwaysSpendTheGlobalBudgetOnTheSamePlayer() {
        val players = listOf("a", "b", "c", "d")
        assertEquals(players, rotatedRoundRobin(players, 0))
        assertEquals(listOf("b", "c", "d", "a"), rotatedRoundRobin(players, 1))
        assertEquals(listOf("c", "d", "a", "b"), rotatedRoundRobin(players, 2))
        assertEquals(emptyList<String>(), rotatedRoundRobin(emptyList<String>(), 0))
    }

    @Test fun boundedMetadataTopKMatchesCompleteGlobalSortRegardlessOfVisitOrder() {
        val anchor = BlockPos(0, 64, 0)
        val notes = (1..1_024).map { i -> MetadataNote(UUID(0, i.toLong()), "note-$i", "", 0xFFFFFF,
            BlockPos(i % 32 - 16, 64, i / 32 - 16), 1, UUID(7, 8), false) }
        val targets = notes.takeLast(40).mapTo(HashSet()) { it.id.toString() }
        val order = metadataRankComparator(anchor, targets)
        val expected = notes.sortedWith(order).take(64)
        fun bounded(source: List<MetadataNote>): List<MetadataNote> {
            val ranked = java.util.TreeSet(order)
            source.forEach { ranked.add(it); if (ranked.size > 64) ranked.pollLast() }
            return ranked.toList()
        }
        assertEquals(expected, bounded(notes))
        assertEquals(expected, bounded(notes.reversed()))
        assertTrue(expected.take(40).all { it.id.toString() in targets })
    }

    @Test fun metadataScanRejectsSameCountNoteUpdateBothMidTileAndAtFinalPinPass() {
        val state = TraceShardState()
        val owner = UUID(90, 91)
        val at = BlockPos(1, 64, 1)
        val first = TraceAnnotation(UUID(10, 11), "old", "", 0xFFFFFF, at, at, GLOBAL_TEAM, 1, owner)
        val second = TraceAnnotation(UUID(12, 13), "another", "", 0xFFFFFF, at, at, GLOBAL_TEAM, 1, owner)
        state.putAnnotation(first); state.putAnnotation(second)
        val budget = TraceStreamBudget()
        val limits = TraceStreamLimits(tilesPerPlayerTick = 1, tilesServerTick = 1,
            recordsPerPlayerWindow = 1, recordsServerTick = 1)
        val read: (Int, Int) -> ShardRead<TraceShardState> = { x, z ->
            if (x == 0 && z == 0) ShardRead.Present(state) else ShardRead.Absent
        }
        val work = TraceMetadataSelection(BlockPos.ZERO, 2, 1, emptySet(), 16, 0, 256)
        budget.beginTick(0, limits)
        assertFalse(work.advance(read, budget, owner))
        state.applyPublishedAnnotation(first.id, first.copy(text = "updated", revision = 2), UUID(14, 15))
        budget.beginTick(5, limits)
        assertFalse(work.advance(read, budget, owner))
        assertTrue(work.invalidated)
        assertFalse(work.complete)

        val secondPass = TraceMetadataSelection(BlockPos.ZERO, 2, 2, emptySet(), 16, 0, 256)
        val fast = TraceStreamLimits(tilesPerPlayerTick = 1, tilesServerTick = 1,
            recordsPerPlayerWindow = 16, recordsServerTick = 16)
        var tick = 10L
        while (!secondPass.scanned && tick < 100) {
            budget.beginTick(tick++, fast)
            assertFalse(secondPass.advance(read, budget, owner))
        }
        assertTrue(secondPass.scanned)
        assertFalse(secondPass.complete, "all visited tiles still require budgeted final validation")
        state.applyPublishedAnnotation(second.id, second.copy(text = "changed", revision = 2), UUID(16, 17))
        budget.beginTick(tick, fast)
        assertFalse(secondPass.advance(read, budget, owner))
        assertTrue(secondPass.invalidated)
        assertFalse(secondPass.complete)
    }

    @Test fun footTraceInvalidationDoesNotInvalidateAnAnnotationPin() {
        val at = BlockPos(1, 64, 1)
        val actor = UUID(91, 92)
        val state = TraceShardState().apply {
            putAnnotation(TraceAnnotation(UUID(12, 13), "note", "", 0xffffff, at, at, GLOBAL_TEAM, 1, actor))
        }
        val read: (Int, Int) -> ShardRead<TraceShardState> = { x, z ->
            if (x == 0 && z == 0) ShardRead.Present(state) else ShardRead.Absent
        }
        val selection = TraceMetadataSelection(BlockPos.ZERO, 2, 1, emptySet(), 16, 0, 256)
        val budget = TraceStreamBudget()
        budget.beginTick(1)
        assertTrue(selection.advance(read, budget, actor))
        selection.beginValidation(2)
        state.invalidateGuidance() // a support erase affects route geometry, not the note or seen revision
        state.markDirty()
        budget.beginTick(2)
        assertTrue(selection.advance(read, budget, actor))
        selection.beginValidation(3)
        state.invalidateAnnotationViews()
        budget.beginTick(3)
        assertFalse(selection.advance(read, budget, actor))
        assertTrue(selection.invalidated)
    }

    @Test fun metadataRejectsAReplacementCursorAndMaterializesTheSelectionOnce() {
        val owner = UUID(90, 91)
        val at = BlockPos(1, 64, 1)
        val a = TraceAnnotation(UUID(11, 1), "first", "", 0xffffff, at, at, GLOBAL_TEAM, 1, owner)
        val b = TraceAnnotation(UUID(11, 2), "second", "", 0xffffff, at, at, GLOBAL_TEAM, 1, owner)
        var state = TraceShardState().apply { putAnnotation(a); putAnnotation(b) }
        val olderRevision = state.archiveRevision()
        val read: (Int, Int) -> ShardRead<TraceShardState> = { x, z ->
            if (x == 0 && z == 0) ShardRead.Present(state) else ShardRead.Absent
        }
        val budget = TraceStreamBudget()
        val selection = TraceMetadataSelection(BlockPos.ZERO, 2, 1, emptySet(), 16, 0, 256)
        val thin = TraceStreamLimits(tilesPerPlayerTick = 1, tilesServerTick = 1, recordsPerPlayerWindow = 1, recordsServerTick = 1)
        budget.beginTick(0, thin)
        assertFalse(selection.advance(read, budget, owner))
        assertEquals(1, selection.progressStamp.record)
        state = TraceShardState().apply { putAnnotation(b); putAnnotation(b.copy(id = UUID(11, 3))) }
        assertEquals(olderRevision, state.archiveRevision(), "archive number alone cannot resume the previous ordinal")
        budget.beginTick(5, thin)
        assertFalse(selection.advance(read, budget, owner))
        assertTrue(selection.invalidated)

        val clean = TraceMetadataSelection(BlockPos.ZERO, 2, 1, emptySet(), 16, 0, 256)
        budget.beginTick(6, TraceStreamLimits())
        assertTrue(clean.advance(read, budget, owner))
        val rows = clean.selected()
        assertEquals(listOf(UUID(11, 2), UUID(11, 3)), rows.map { it.id })
        clean.beginValidation(7)
        budget.beginTick(7)
        assertTrue(clean.advance(read, budget, owner))
        assertSame(rows, clean.selected())
    }

    @Test fun clientPublishesOnlyWholeRevisionAndKeepsLastConfirmedOnOutage() {
        TracesClientState.clearTraceTiles()
        val key = TraceTileKey(0, 0)
        assertTrue(TracesClientState.beginTraceSubscription(17, dimension, 0, nowMillis = 100))
        val old = mark(1)
        assertTrue(TracesClientState.acceptTraceTilePage(17, dimension, key, 1, 0, 1, listOf(old)))
        assertEquals(listOf(old), TracesClientState.visibleTraces())
        assertFalse(TracesClientState.acceptTraceTilePage(17, dimension, key, 2, 0, 2, listOf(mark(2))))
        assertEquals(listOf(old), TracesClientState.visibleTraces())
        assertTrue(TracesClientState.markTraceTileUnavailable(17, dimension, key))
        assertTrue(TracesClientState.traceTileStale(key))
        assertEquals(listOf(old), TracesClientState.visibleTraces())
        assertFalse(TracesClientState.acceptTraceTilePage(16, dimension, key, 4, 0, 1, emptyList()))
        assertFalse(TracesClientState.acceptTraceTilePage(17, "minecraft:the_nether", key, 4, 0, 1, emptyList()))
        assertFalse(TracesClientState.acceptTraceTilePage(17, dimension, key, 3, 0, 2, listOf(mark(3))))
        assertTrue(TracesClientState.acceptTraceTilePage(17, dimension, key, 3, 1, 2, listOf(mark(4))))
        assertEquals(listOf(mark(3), mark(4)), TracesClientState.visibleTraces())
        assertFalse(TracesClientState.traceTileStale(key))
        TracesClientState.clearTraceTiles()
    }

    @Test fun retainedTileSameRevisionCanRecoverUnlessNewerWorkIsKnown() {
        com.goodcontent.footprintsanddeathechoes.config.TracesConfig.clientSpec.setConfig(
            com.electronwill.nightconfig.core.CommentedConfig.inMemory())
        val state = TracesClientState
        state.clearTraceTiles()
        try {
            val key = TraceTileKey(0, 0)
            state.beginTraceSubscription(31, dimension, 0)
            assertTrue(state.acceptTraceTilePage(31, dimension, key, 1, 0, 1, listOf(mark(1))))
            assertTrue(state.markTraceTileUnavailable(31, dimension, key))
            assertTrue(state.acceptTraceTilePage(31, dimension, key, 1, 0, 1, listOf(mark(1))))
            assertFalse(state.traceTileStale(key))
            assertFalse(state.acceptTraceTilePage(31, dimension, key, 2, 0, 2, listOf(mark(2))))
            for (n in 1..128) assertFalse(state.acceptTraceTilePage(31, dimension, TraceTileKey(n, 0), 1, 0, 2, emptyList()))
            assertTrue(state.traceTileStale(key))
            assertFalse(state.acceptTraceTilePage(31, dimension, key, 1, 0, 1, listOf(mark(1))))
            assertEquals(listOf(mark(1)), state.visibleTraces())
            assertFalse(state.acceptTraceTilePage(31, dimension, key, 2, 0, 2, listOf(mark(2))))
            assertTrue(state.traceTileStale(key))
            assertTrue(state.acceptTraceTilePage(31, dimension, key, 2, 1, 2, listOf(mark(3))))
            assertFalse(state.traceTileStale(key))
            assertEquals(listOf(mark(2), mark(3)), state.visibleTraces())
        } finally { state.clearTraceTiles() }
    }

    @Test fun statusPacketRoundTripsAndPageEncodingIsMeasurable() {
        val status = TraceTileUnavailablePacket(5, dimension, 12, -4)
        val statusBytes = FriendlyByteBuf(Unpooled.buffer())
        try {
            status.encode(statusBytes)
            assertEquals(status, TraceTileUnavailablePacket.decode(statusBytes))
        } finally { statusBytes.release() }
        val tile = TraceTileSnapshotPacket(5, dimension, 12, -4, 7, 0, 2, List(512, ::mark))
        val bytes = FriendlyByteBuf(Unpooled.buffer())
        try {
            tile.encode(bytes)
            assertTrue(bytes.readableBytes() in 1..512 * 1024)
            assertEquals(tile, TraceTileSnapshotPacket.decode(bytes))
        } finally { bytes.release() }
    }
}
