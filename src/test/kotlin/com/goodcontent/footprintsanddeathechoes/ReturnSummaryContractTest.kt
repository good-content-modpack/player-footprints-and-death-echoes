package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.api.ReturnSummary
import com.goodcontent.footprintsanddeathechoes.api.ReturnSummaryApi
import com.goodcontent.footprintsanddeathechoes.api.ReturnSummaryResult
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReturnSummaryContractTest {
    @Test fun malformedHistoryIsNotAZeroTickBaseline() {
        val key = "minecraft:overworld"
        val raw = CompoundTag()
        assertNull(ReturnSummaryApi.cutoff(raw, key))
        raw.putString(key, "0")
        assertNull(ReturnSummaryApi.cutoff(raw, key))
        raw.putInt(key, 50)
        assertNull(ReturnSummaryApi.cutoff(raw, key))
        raw.putLong(key, -1)
        assertNull(ReturnSummaryApi.cutoff(raw, key))
        raw.putLong(key, 0)
        assertEquals(0L, ReturnSummaryApi.cutoff(raw, key))
    }

    @Test fun coldReadsRemainPendingUntilAQualifiedRetry() {
        val planned = ReturnSummary(1, 2, 0, 0)
        assertEquals(ReturnSummaryResult.Pending, ReturnSummaryApi.readSummary { throw TraceReadUnavailableException(ShardRead.Loading) })
        assertEquals(ReturnSummaryResult.Unavailable, ReturnSummaryApi.readSummary {
            throw TraceReadUnavailableException(ShardRead.Corrupt("unit input"))
        })
        assertEquals(ReturnSummaryResult.Ready(planned), ReturnSummaryApi.readSummary { planned })
        assertEquals(ReturnSummaryResult.Ready(ReturnSummary(0, 0, 0, 0)), ReturnSummaryApi.readSummary { ReturnSummary(0, 0, 0, 0) })
    }
    @Test fun reportsOnlyPositiveEvidence() {
        assertFalse(ReturnSummary(0, 0, 0, 0).hasChanges())
        assertTrue(ReturnSummary(1, 0, 0, 0).hasChanges())
        assertTrue(ReturnSummary(0, 1, 1, 1).hasChanges())
    }
}
