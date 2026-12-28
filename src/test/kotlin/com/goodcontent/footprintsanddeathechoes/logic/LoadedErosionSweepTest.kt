package com.goodcontent.footprintsanddeathechoes.logic

import java.lang.ref.WeakReference
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LoadedErosionSweepTest {
    @Test fun staleEntriesAreChargedBeforeLookupAndCannotExhaustAnUnboundedRotation() {
        val sweep = LoadedErosionSweep<Int>(naturalOrder())
        repeat(240) { sweep.add(it) }
        val examined = mutableListOf<Int>()
        assertEquals(4, sweep.run(4, 64) { key, _ -> examined.add(key); sweep.remove(key); 0 })
        assertEquals(listOf(0, 1, 2, 3), examined)
        assertEquals(2, sweep.run(2, 64) { key, _ -> examined.add(key); sweep.remove(key); 0 })
        assertEquals(listOf(0, 1, 2, 3, 4, 5), examined)
    }

    @Test fun smallTileUsesOnlyOneSlotAndInterruptedPassLeavesNextTileFirst() {
        val sweep = LoadedErosionSweep<Int>(naturalOrder())
        sweep.add(1)
        assertEquals(2, sweep.run(4096, 64) { _, remaining -> assertEquals(4095, remaining); 1 })
        sweep.add(2); sweep.add(3)
        val examined = mutableListOf<Int>()
        repeat(3) { assertEquals(1, sweep.run(1, 64) { key, remaining -> assertEquals(0, remaining); examined.add(key); 0 }) }
        assertEquals(listOf(2, 3, 1), examined)
    }

    @Test fun staleOrCollectedAuthorityCannotResumeOldOrdinal() {
        val original = Any()
        val authority = WeakReference(original)
        assertTrue(canResumeErosion(authority, original))
        assertFalse(canResumeErosion(authority, Any()))
        authority.clear()
        assertFalse(canResumeErosion(authority, original))
    }
}
