package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.*
import com.goodcontent.footprintsanddeathechoes.util.Geometry
import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.UUID

class TraceMutationAuthorityTest {
    private val a = TraceShardId("minecraft:overworld", 0, 0)
    private val b = TraceShardId("minecraft:overworld", 1, 0)

    @Test fun destructiveOperationCannotReachDetachedStateWhenOnlyOneSlotFits() {
        val state = TraceShardState()
        val first = foot()
        state.addFootTrace(first)
        state.clearDirtyIfUnchanged(state.currentGeneration())
        val pinned = mutableSetOf<TraceShardId>()
        val loaded = mutableMapOf(a to state)
        val result = withPinnedTraceAuthorities(
            listOf(a, b),
            pin = { id ->
                val current = loaded[id] ?: loaded.keys.firstOrNull { it !in pinned }?.let { evictable ->
                    loaded.remove(evictable)
                    TraceShardState().also { loaded[id] = it }
                }
                current?.also { pinned += id }
            },
            finish = { id, _ -> pinned.remove(id) },
        ) { fail<Int>("work must not run on a detached shard") }
        assertNull(result)
        assertTrue(pinned.isEmpty())
        assertSame(state, loaded[a])
        assertEquals(first, state.traceById(first.id))
        assertFalse(state.dirty)
    }

    @Test fun pinsOnFailureUnwindAndSuccessfulWorkRunsWithBothAuthorities() {
        val pinned = mutableSetOf<TraceShardId>()
        fun run(fail: Boolean) = withPinnedTraceAuthorities(listOf(a, b),
            pin = { id -> pinned.add(id); id },
            finish = { id, _ -> pinned.remove(id) },
        ) { ids ->
            assertEquals(setOf(a, b), pinned)
            if (fail) throw IllegalStateException("fixture mutation rejected")
            ids.size
        }
        assertThrows(IllegalStateException::class.java) { run(true) }
        assertTrue(pinned.isEmpty())
        assertEquals(2, run(false))
        assertTrue(pinned.isEmpty())
    }

    @Test fun knownSummaryNotePopulatesOnlyItsValidatedMutationAuthority() {
        val id = UUID.randomUUID()
        val actor = UUID.randomUUID()
        val note = TraceAnnotation(id, "trail", "pin", 0, BlockPos.ZERO, BlockPos.ZERO, GLOBAL_TEAM, 2, actor)
        val live = TraceShardState().also { it.putAnnotation(note) }
        val catalog = mutableMapOf<UUID, TraceShardId>()
        assertThrows(TraceReadUnavailableException::class.java) { resolveTraceNote(id, b, catalog) { live } }
        assertTrue(catalog.isEmpty())
        val location = resolveTraceNote(id, a, catalog) { live }!!
        assertEquals(a, catalog[id])
        assertEquals(note, location.note)
        val seen = SeenStateRecord(id, actor, 2)
        location.state.seenStates.add(seen)
        location.state.indexSeen(seen)
        assertEquals(2, resolveTraceNote(id, catalog[id], catalog) { live }!!.state.seenRevision(actor, id))
        assertThrows(TraceReadUnavailableException::class.java) {
            resolveTraceNote(id, a, catalog) { throw TraceReadUnavailableException(ShardRead.Loading) }
        }
        assertEquals(a, catalog[id], "a pending archive read is not deletion")
        assertTrue(location.state.removeAnnotation(id))
        assertNull(resolveTraceNote(id, catalog[id], catalog) { live })
        assertFalse(id in catalog)
    }

    @Test fun invalidErosionNeverWritesDirtyStateAndImmutableNotesCanShareASnapshot() {
        val state = TraceShardState()
        val trace = foot()
        state.addFootTrace(trace)
        state.clearDirtyIfUnchanged(state.currentGeneration())
        val generation = state.currentGeneration()
        for (factor in listOf(Double.NaN, -0.01, 1.01, Double.MAX_VALUE, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { state.updateTraceWeakness(trace.id, factor) }
            assertThrows(IllegalArgumentException::class.java) { state.updateWeakness(trace.blockPos, 9, factor) }
        }
        assertFalse(state.dirty)
        assertEquals(generation, state.currentGeneration())
        assertEquals(trace, state.traceById(trace.id))

        val pos = BlockPos.MutableBlockPos(1, 64, 1)
        val bytes = byteArrayOf(1, 2, 3)
        val note = TraceAnnotation(UUID.randomUUID(), "trail", "pin", 0, pos, pos, GLOBAL_TEAM, 1, UUID.randomUUID(), bytes)
        state.putAnnotation(note)
        val snapshot = state.snapshot().first
        bytes[0] = 0
        pos.set(900, 0, 900)
        snapshot.annotationById(note.id)!!.encodedEcho!![1] = 0
        state.removeAnnotation(note.id)
        assertSame(note, snapshot.annotationById(note.id))
        assertArrayEquals(byteArrayOf(1, 2, 3), snapshot.annotationById(note.id)!!.encodedEcho)
        assertEquals(BlockPos(1, 64, 1), snapshot.annotationById(note.id)!!.position)
    }

    @Test fun delayedFluidCleanupKeepsTheEventCutoffWhenArchiveBecomesReadable() {
        val queue = com.goodcontent.footprintsanddeathechoes.logic.PendingFluidWash<BlockPos>(1)
        val old = foot()
        val sameTick = foot().copy(createdAt = 20)
        val newer = foot().copy(createdAt = 21)
        val loaded = TraceShardState().also { it.addFootTrace(old); it.addFootTrace(sameTick); it.addFootTrace(newer) }
        assertTrue(queue.offer(20, old.support!!.position))
        assertFalse(queue.offer(21, BlockPos.ZERO))
        val unavailable = com.goodcontent.footprintsanddeathechoes.logic.PendingFluidWash.Result.UNAVAILABLE
        val complete = com.goodcontent.footprintsanddeathechoes.logic.PendingFluidWash.Result.COMPLETE
        assertEquals(1, queue.tick(20, 8, 600) { _, _ -> unavailable }.attempts)
        assertEquals(1, queue.tick(30, 8, 600) { cutoff, pos ->
            assertEquals(20L, cutoff)
            assertTrue(loaded.washBefore(pos, cutoff))
            complete
        }.attempts)
        assertNull(loaded.traceById(old.id))
        assertEquals(sameTick, loaded.traceById(sameTick.id))
        assertEquals(newer, loaded.traceById(newer.id))
        assertEquals(0, queue.tick(31, 8, 600) { _, _ -> fail("completed event replayed") }.attempts)
        assertTrue(queue.offer(31, BlockPos.ZERO))
        assertEquals(1, queue.tick(700, 8, 600) { _, _ -> fail("expired event replayed") }.expired)
    }

    @Test fun storageStatusDistinguishesActiveOutageAndHistoricalRejections() {
        assertEquals("no active storage outage; historical rejections: captures=0 annotations=0",
            StorageOutageStatus.format(StorageOutageFrontier(0, 0, emptySet())))
        val history = StorageOutageStatus.format(StorageOutageFrontier(10, 3, emptySet()))
        assertTrue(history.startsWith("no active storage outage"))
        assertTrue(history.contains("captures=10 annotations=3"))
        assertFalse(history.contains("may be lost"))
        val affected = StorageOutageStatus.format(StorageOutageFrontier(0, 0, setOf(a)))
        assertTrue(affected.startsWith("active storage outage: affected regions=1"))
        assertTrue(affected.contains("must not be treated as empty"))
        assertTrue(StorageOutageStatus.format(StorageOutageFrontier(0, 0, emptySet(), writeAdmissionPaused = true))
            .startsWith("active storage outage: affected regions=0; write admission is paused"))
    }

    @Test fun erosionRadiusIsAnInclusiveCircleAcrossShardEdges() {
        val left = TraceShardState(); val right = TraceShardState()
        fun add(shard: TraceShardState, x: Double, z: Double = 0.5) = foot().copy(x = x, z = z,
            support = TraceSupport(BlockPos.containing(x, 63.0, z), ResourceLocation("minecraft", "stone")))
            .also { shard.addFootTrace(it) }
        val atCenter = add(left, 255.5)
        val neighbor = add(left, 254.5)
        val atEdge = add(right, 265.5)
        val outside = add(right, 265.5, 1.5)
        left.updateWeakness(atCenter.blockPos, 0, 0.5)
        assertEquals(0.5f, left.traceById(atCenter.id)?.strength)
        assertEquals(1f, left.traceById(neighbor.id)?.strength)
        for (state in listOf(left, right)) state.updateWeakness(atCenter.blockPos, 10, 0.5)
        assertEquals(0.5f, left.traceById(neighbor.id)?.strength)
        assertEquals(0.5f, right.traceById(atEdge.id)?.strength)
        assertEquals(1f, right.traceById(outside.id)?.strength)
        assertThrows(IllegalArgumentException::class.java) { right.updateWeakness(atCenter.blockPos, -1, 0.5) }
    }

    @Test fun recoveredShardsUseTheSameCapacityAndSummaryAdmissionAsFirstReads() {
        val loaded = linkedMapOf(a to TraceShardState())
        val original = loaded.getValue(a)
        val recovered = TraceShardState()
        val admitted = mutableListOf<TraceShardId>()
        val accept: (TraceShardId, TraceShardState) -> Unit = { id, _ -> admitted += id }
        assertNull(admitPresentShard(loaded, b, recovered, { false }, accept))
        assertEquals(setOf(a), loaded.keys)
        assertTrue(admitted.isEmpty())
        assertSame(original, admitPresentShard(loaded, a, recovered, { fail("must not evict live state") }, accept)?.value)
        assertTrue(admitted.isEmpty())
        assertSame(recovered, admitPresentShard(loaded, b, recovered, { loaded.remove(a); true }, accept)?.value)
        assertEquals(setOf(b), loaded.keys)
        assertEquals(listOf(b), admitted)
    }

    @Test fun durableNoteDoesNotRotateAgainUnlessLiveRecordsAdvanced() {
        val id = UUID.randomUUID()
        val request = UUID.randomUUID()
        val note = TraceAnnotation(id, "trail", "pin", 0, BlockPos.ZERO, BlockPos.ZERO, GLOBAL_TEAM, 1, UUID.randomUUID())
        for (advanced in listOf(false, true)) {
            val state = TraceShardState()
            val previouslyDirty = foot()
            state.addFootTrace(previouslyDirty)
            val captured = state.currentGeneration()
            val published = state.archiveRevision() + 2
            val later = foot()
            if (advanced) state.addFootTrace(later)
            state.applyCommittedAnnotation(id, note, request, captured, published)
            assertEquals(note, state.annotationById(id))
            assertEquals(request, state.noteReceipts[id])
            assertEquals(advanced, state.dirty)
            assertEquals(published + if (advanced) 1L else 0L, state.archiveRevision())
            assertEquals(previouslyDirty, state.traceById(previouslyDirty.id))
            if (advanced) assertEquals(later, state.traceById(later.id))
        }
    }

    @Test fun maxReadableTileRevisionNeverWrapsOrMutatesExistingRecords() {
        val bounds = Geometry.shardToBounds(0, 0)
        val state = TraceShardState()
        val original = foot()
        state.addFootTrace(original)
        val tile = TraceTileId.containing(original.blockPos)
        state.replaceLoadedTileRevisions(mapOf(tile to Long.MAX_VALUE - 2))
        val reopened = TraceSerializer.decodeV4(TraceSerializer.encodeV4(state, bounds), Path.of("original"))
        assertTrue(reopened.updateTraceWeakness(original.id, 0.5))
        assertEquals(Long.MAX_VALUE - 1, reopened.tileRevision(tile.chunkX, tile.chunkZ))
        val valid = TraceSerializer.encodeV4(reopened, bounds)
        val exhausted = TraceSerializer.decodeV4(valid, Path.of("exhausted"))
        assertFalse(exhausted.dirty)
        assertFalse(exhausted.updateTraceWeakness(original.id, 0.5))
        exhausted.updateWeakness(original.blockPos, 9, 0.0)
        assertEquals(0, exhausted.removeAtPosition(original.blockPos))
        assertThrows(IllegalStateException::class.java) { exhausted.addFootTrace(foot()) }
        assertFalse(exhausted.dirty)
        assertArrayEquals(valid, TraceSerializer.encodeV4(exhausted, bounds))
    }

    @Test fun detachedNoteOverlayAndByteBudgetRoundTripWithoutQueryIndexes() {
        val state = TraceShardState()
        val original = foot()
        state.addFootTrace(original)
        val id = UUID.randomUUID()
        val actor = UUID.randomUUID()
        val note = TraceAnnotation(id, "trail", "pin", 0, BlockPos.ZERO, BlockPos.ZERO, GLOBAL_TEAM, 1, actor)
        state.putAnnotation(note)
        state.seenStates.add(SeenStateRecord(id, actor, 1))
        val captured = state.persistenceSnapshot()
        val request = UUID.randomUUID()
        val staged = captured.withNote(id, null, request, captured.archiveRevision + 2)
        state.removeAtPosition(original.blockPos)
        val bounds = Geometry.shardToBounds(0, 0)
        val bytes = TraceSerializer.encodeV4(staged, bounds)
        assertArrayEquals(bytes, TraceSerializer.encodeV4(staged, bounds, bytes.size))
        assertThrows(IllegalArgumentException::class.java) { TraceSerializer.encodeV4(staged, bounds, bytes.size - 1) }
        val saved = TraceSerializer.decodeV4(bytes, Path.of("note-overlay"))
        assertEquals(original, saved.traceById(original.id))
        assertNull(saved.annotationById(id))
        assertEquals(0, saved.seenRevision(actor, id))
        assertEquals(request, saved.noteReceipts[id])
        assertEquals(note, state.annotationById(id))
        assertEquals(1, state.seenRevision(actor, id))
    }

    @Test fun archiveSummaryBudgetsTheFirstReadAndEachSubsequentRecordSeparately() {
        val shard = TraceShardState().apply { addFootTrace(foot()) }
        val summaries = TraceSummaryIndex()
        summaries.schedule(a)
        var reads = 0
        val read: (TraceShardId) -> ShardRead<TraceShardState> = { reads++; ShardRead.Present(shard) }
        assertEquals(1, summaries.tick(read, 1), "the admission visit cannot also consume the first record")
        assertFalse(summaries.ready())
        repeat(10) { assertTrue(summaries.tick(read, 1) in 0..1) }
        assertEquals(1, reads)
        assertTrue(summaries.ready())
        assertEquals(1f, summaries.serverStrength())
    }

    private fun foot() = FootTrace(UUID.randomUUID(), "minecraft:overworld", 1.5, 64.0, 1.5,
        0f, MovementClass.WALK, 1f, UUID.randomUUID(), 0, 1L, 1L, true, UUID.randomUUID(),
        support = TraceSupport(BlockPos(1, 63, 1), ResourceLocation("minecraft", "stone")))
}
