package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.*
import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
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
            assertThrows(IllegalArgumentException::class.java) { state.updateWeakness(trace.blockPos, factor) }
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

    private fun foot() = FootTrace(UUID.randomUUID(), "minecraft:overworld", 1.5, 64.0, 1.5,
        0f, MovementClass.WALK, 1f, UUID.randomUUID(), 0, 1L, 1L, true, UUID.randomUUID(),
        support = TraceSupport(BlockPos(1, 63, 1), ResourceLocation("minecraft", "stone")))
}
