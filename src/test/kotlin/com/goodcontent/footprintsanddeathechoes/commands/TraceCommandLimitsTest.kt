package com.goodcontent.footprintsanddeathechoes.commands

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.item.runTrafficProbe
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class TraceCommandLimitsTest {
    @Test fun commandsSampleFullBuildColumnsWithoutDependingOnPlayerHeight() {
        val (min, max) = traceColumnBounds(BlockPos(20, -20, 30), 24, -64, 320)
        assertEquals(BlockPos(-4, -64, 6), min)
        assertEquals(BlockPos(44, 319, 54), max)
        assertEquals(min to max, traceColumnBounds(BlockPos(20, 300, 30), 24, -64, 320))
    }

    @Test fun brigadierReportsUnknownAndUnavailableDifferentlyFromAnInspectionSuccess() {
        var lookup: (UUID) -> com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation? = { null }
        val failures = mutableListOf<String>()
        val reports = mutableListOf<String>()
        val dispatcher = com.mojang.brigadier.CommandDispatcher<Unit>()
        dispatcher.register(com.mojang.brigadier.builder.LiteralArgumentBuilder.literal<Unit>("inspect").then(
            com.mojang.brigadier.builder.RequiredArgumentBuilder.argument<Unit, String>("id", com.mojang.brigadier.arguments.StringArgumentType.word())
                .executes { executeAnnotationLookup(it.getArgument("id", String::class.java), lookup, reports::add, failures::add) }))
        val id = UUID(1, 1)
        assertEquals(0, dispatcher.execute("inspect invalid", Unit))
        assertEquals(0, dispatcher.execute("inspect $id", Unit))
        assertEquals("annotation not found", failures.last())
        lookup = { throw TraceReadUnavailableException(ShardRead.Loading) }
        assertEquals(0, dispatcher.execute("inspect $id", Unit))
        assertTrue(failures.last().contains("try again"))
        lookup = { com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation(it, "note", "", 0, BlockPos.ZERO,
            BlockPos.ZERO, com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM, 1, id) }
        assertEquals(1, dispatcher.execute("inspect $id", Unit))
        assertTrue(reports.single().contains("revision=1"))
    }

    @Test fun fixtureFailuresStayExplicitAndUnexpectedFaultsStillSurface() {
        val failures = mutableListOf<String>()
        assertEquals(0, runTraceFixtureCommand(failures::add) {
            throw com.goodcontent.footprintsanddeathechoes.server.TraceFixturePrecondition("No death pool")
        })
        assertEquals(listOf("No death pool"), failures)
        assertThrows(IllegalStateException::class.java) { runTraceFixtureCommand(failures::add) { error("unexpected") } }
        var channel: Boolean? = null
        val report = "Full report " + "long metrics ".repeat(30)
        com.goodcontent.footprintsanddeathechoes.item.deliverTrafficProbeReport(report) { message, actionBar ->
            assertEquals(report, message.string)
            channel = actionBar
        }
        assertEquals(false, channel)
    }
    @Test fun fixtureFlagsNeverAuthorizeObserversAndExportRequiresRecognizedOperatorRequest() {
        assertFalse(traceFixtureCommandAllowed(true, false, false))
        assertFalse(traceFixtureCommandAllowed(false, false, true))
        assertFalse(traceFixtureCommandAllowed(false, true, false))
        assertTrue(traceFixtureCommandAllowed(true, false, true))
        assertTrue(traceFixtureCommandAllowed(true, true, false))
        assertNull(traceExportFormat("csv", false))
        assertNull(traceExportFormat("invalid", true))
        assertEquals(TraceExportFormat.CSV, traceExportFormat("CSV", true))
        val gate = TraceExportCooldown()
        val actor = UUID.randomUUID()
        assertTrue(gate.admit(actor, 10))
        assertFalse(gate.admit(actor, 109))
        assertTrue(gate.admit(UUID.randomUUID(), 109))
        assertTrue(gate.admit(actor, 110))
    }

    private fun trace(index: Int, pos: BlockPos) = FootTrace(UUID(0, index.toLong()), "minecraft:overworld", pos, MovementClass.WALK,
        1f, UUID(0, 400), index, 1, 0, true, UUID(0, 401), TraceKind.DEPARTURE)

    @Test fun exportBoundsRowsAndVisitsBeforeFormattingWithoutInventingAnEmptyArchive() {
        val at = BlockPos(1, 64, 1)
        val state = TraceShardState().apply { repeat(200) { addFootTrace(trace(it, at)) } }
        val dense = sampleTraceExport(BlockPos(0, 0, 0), BlockPos(15, 128, 15), { _, _ -> ShardRead.Present(state) })
        assertTrue(dense.truncated)
        assertEquals(128, dense.rows.size)
        assertTrue(formatTraceExport(dense, TraceExportFormat.CSV).toByteArray().size < 16 * 1024)
        assertTrue(formatTraceExport(dense, TraceExportFormat.JSON).contains("\"traceCount\":128"))
        val filtered = sampleTraceExport(BlockPos(0, 0, 0), BlockPos(15, 50, 15), { _, _ -> ShardRead.Present(state) }, recordLimit = 3)
        assertEquals(TraceExportSample(emptyList(), true), filtered)
        assertThrows(TraceReadUnavailableException::class.java) {
            sampleTraceExport(at, at, { _, _ -> ShardRead.Loading })
        }
    }

    @Test fun sharedProbeCooldownChargesAnUnavailableAttemptBeforeRepeats() {
        var remaining = 0
        val cooling = { remaining > 0 }
        val charge: (Int) -> Unit = { remaining = it }
        var reads = 0
        runTrafficProbe(cooling, charge) {
            val result = com.goodcontent.footprintsanddeathechoes.item.trafficProbeReport {
                reads++
                throw TraceReadUnavailableException(ShardRead.Loading)
            }
            assertTrue(result.contains("archive unavailable"))
        }
        repeat(19) { remaining--; runTrafficProbe(cooling, charge) { fail("repeat before cooldown") } }
        remaining--
        runTrafficProbe(cooling, charge) { reads++ }
        assertEquals(2, reads)
    }
}
