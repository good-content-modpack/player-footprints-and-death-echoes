package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class RegionalStrengthTest {
    @Test fun continuouslyMutatingShardCompletesAnExactSummaryWithinItsVisitBudget() {
        val region = TraceShardId("minecraft:overworld", 0, 0)
        val state = TraceShardState()
        val owner = UUID(4, 1)
        val at = BlockPos(1, 64, 1)
        fun trace(index: Int, strength: Float, pos: BlockPos = at) = FootTrace(UUID(9, index.toLong()),
            region.dimension, pos, MovementClass.WALK, strength, UUID(1, 1), index, 1, 0, true, owner, TraceKind.DEPARTURE)
        repeat(2_000) { i -> state.addFootTrace(trace(i, (i + 1) / 8f, at.offset(i % 32, 0, i % 12))) }
        val index = TraceSummaryIndex()
        index.schedule(region)
        var turn = 0
        while (!index.ready() && turn < 2_000) {
            assertTrue(index.tick({ ShardRead.Present(state) }, 12) <= 12)
            if (!index.ready()) {
                val injected = trace(10_000 + turn, 0.5f, at.offset((turn % 13) * 16, 0, 0))
                val previous = state.currentGeneration()
                state.addFootTrace(injected)
                index.traceChanged(region, previous, state, null, injected)
                if (turn % 3 == 0) {
                    state.removeTraceById(UUID(9, turn.toLong()))
                    index.schedule(region) // real bulk/non-delta caller: active cursor still sees the indexed erasure
                }
                if (turn % 5 == 0) state.updateTraceWeakness(UUID(9, 1), 0.9)
                if (turn % 7 == 0) {
                    val id = UUID(8, (turn % 4).toLong())
                    val old = state.annotationById(id)
                    val next = com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation(id, "note", "", 0, at, at.below(),
                        com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM, (old?.revision ?: 0) + 1, owner)
                    val oldGeneration = state.currentGeneration()
                    state.applyPublishedAnnotation(id, next, UUID.randomUUID())
                    index.noteChanged(region, oldGeneration, state, old, next)
                }
            }
            turn++
        }
        assertTrue(index.ready(), "hot mutations must not continually restart the full summary")
        val rows = state.footTracesSnapshot().filter { it.surviving }
        val expected = rows.sumOf { it.strength.toDouble() }.toFloat()
        assertEquals(expected, index.serverStrength()!!, 0.02f)
        assertEquals(expected, index.regionalStrength(region, state, 0, 128)!!, 0.02f)
        assertEquals(rows.count { it.strength <= 1f }.toFloat() / rows.size, index.percentile(1f)!!, 0.00001f)
        state.annotationsSnapshot().forEach { assertEquals(region, index.knownNoteShard(it.id)) }
    }

    @Test fun denseRegionUsesExactBuildHeightAndRejectsAStaleSummary() {
        val region = TraceShardId("minecraft:overworld", 0, 0)
        val state = TraceShardState()
        repeat(12_000) { row ->
            state.addFootTrace(FootTrace(UUID(0, row.toLong()), region.dimension, BlockPos(1, if (row % 3 == 0) 600 else 64, 1),
                MovementClass.WALK, 0.5f, UUID(1, 1), row, 1, 0, true, UUID(2, 1), TraceKind.DEPARTURE))
        }
        val summary = TraceSummaryIndex()
        summary.schedule(region)
        assertNull(summary.regionalStrength(region, state, -64, 319))
        repeat(20) { if (!summary.ready()) summary.tick({ ShardRead.Present(state) }, 1000) }
        assertEquals(4000f, summary.regionalStrength(region, state, -64, 319))
        assertEquals(6000f, summary.regionalStrength(region, state, -2048, 2048))
        val trace = state.traceById(UUID(0, 1))!!
        val before = state.currentGeneration()
        state.updateTraceWeakness(trace.id, 0.5)
        assertNull(summary.regionalStrength(region, state, -64, 319))
        summary.traceChanged(region, before, state, trace, state.traceById(trace.id))
        assertEquals(3999.75f, summary.regionalStrength(region, state, -64, 319))
    }
}
