package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.server.traceScheduleStart
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class RecordMutationBoundaryTest {
    @Test fun rejectedDuplicateCannotReplaceStableOrderedAuthority() {
        val owner = UUID(1, 1)
        val pos = BlockPos(1, 64, 1)
        val first = FootTrace(UUID(2, 1), "minecraft:overworld", pos,
            MovementClass.WALK, 1f, UUID(1, 2), 0, 0, 0, true, owner)
        val second = first.copy(id = UUID(2, 2))
        val updated = first.copy(strength = 2f)
        val traces = TraceRecordSet().apply { add(first); add(second) }
        assertFalse(traces.add(updated))
        assertEquals(first, traces.byId(first.id))
        traces.replace(updated)
        assertEquals(listOf(updated, second), traces.toList())

        val note = TraceAnnotation(UUID(3, 1), "first", "", 0, pos, pos.below(), GLOBAL_TEAM, 1, owner)
        val later = note.copy(id = UUID(3, 2))
        val proposed = note.copy(text = "updated", revision = 2)
        val notes = AnnotationRecordSet().apply { add(note); add(later) }
        assertFalse(notes.add(proposed))
        assertEquals(listOf(note, later), notes.toList())
        notes.replace(proposed)
        assertEquals(listOf(proposed, later), notes.toList())

        val seen = SeenStateRecord(note.id, owner, 5)
        val other = SeenStateRecord(later.id, owner, 1)
        val records = SeenRecordSet().apply { add(seen); add(other) }
        assertFalse(records.add(seen.copy(highestRevision = 0)))
        assertEquals(seen, records.byKey(note.id, owner))
        val newer = seen.copy(highestRevision = 6)
        records.replace(newer)
        assertEquals(listOf(newer, other), records.toList())
    }

    @Test fun negativeTickWrapAlwaysRotatesToARealDimension() {
        assertEquals(1, traceScheduleStart(Int.MIN_VALUE, 3))
        assertEquals(2, traceScheduleStart(-1, 3))
        assertEquals(0, traceScheduleStart(Int.MIN_VALUE, 0))
        assertEquals(2, traceScheduleStart(5, 3))
    }
}
