package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.dto.GuidancePointDto
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import kotlin.math.sqrt
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class GuidanceAdmissionTest {
    @Test fun campaignEvidenceCannotBuildGuidanceOrEarnRouteCredit() {
        val actor = UUID(3, 1)
        val note = TraceAnnotation(UUID(3, 2), "note", "", 0, BlockPos(8, 64, 0), BlockPos(8, 63, 0), GLOBAL_TEAM, 1, actor)
        fun route(owner: UUID): GuidanceRouteWork {
            val work = GuidanceRouteWork(Vec3(0.0, 64.0, 0.0))
            for (i in 0..2) work.addTrace(FootTrace(UUID(0, i.toLong()), "minecraft:overworld", BlockPos(4 * i, 64, 0),
                MovementClass.WALK, 1f, UUID(1, 3), i, 1, 0, true, owner))
            work.addAnnotation(note)
            work.step(1000)
            return work
        }
        assertEquals(1, route(actor).result!!.routes.size)
        for (source in com.goodcontent.footprintsanddeathechoes.domain.CampaignSource.entries) {
            val work = route(source.id)
            assertTrue(work.result!!.routes.isEmpty())
            assertNull(work.routeDistance(note.id.toString()))
        }
    }

    @Test fun cadenceNeverDependsOnAnExactSharedAdmissionTick() {
        val cadence = GuidanceCadence()
        assertTrue(cadence.due(3)); cadence.serviced(3)
        assertFalse(cadence.due(22))
        assertTrue(cadence.due(23)) // not admitted in this level's slice
        assertTrue(cadence.due(38)) // still due when this level is visited
        cadence.serviced(38)
        assertFalse(cadence.due(40))
        assertTrue(cadence.due(62))
    }

    @Test fun continuousMotionIsNotAJumpEvenAfterManyMissedSolverSlices() {
        val observation = GuidanceMotion()
        repeat(120) { tick -> assertFalse(observation.moved(Vec3(tick.toDouble(), 64.0, 0.0))) }
        assertTrue(observation.moved(Vec3(190.0, 64.0, 0.0)))
        assertFalse(observation.moved(Vec3(191.0, 64.0, 0.0)))
    }

    @Test fun unreachableRunsAreNeverRescannedForEveryDenseNote() {
        val work = GuidanceRouteWork(Vec3(0.0, 64.0, 0.0))
        val actor = UUID(9, 1)
        fun trace(id: Long, seq: UUID, order: Int, pos: net.minecraft.core.BlockPos) =
            com.goodcontent.footprintsanddeathechoes.domain.FootTrace(UUID(0, id), "minecraft:overworld", pos,
                com.goodcontent.footprintsanddeathechoes.domain.MovementClass.WALK, 1f, seq, order, 1, 0, true, actor,
                com.goodcontent.footprintsanddeathechoes.domain.TraceKind.DEPARTURE)
        val dense = net.minecraft.core.BlockPos(31, 64, 31)
        repeat(2000) { index -> work.addTrace(trace(index.toLong(), UUID(1, index.toLong()), 0, dense)) }
        val eligible = UUID(2, 1)
        work.addTrace(trace(3000, eligible, 0, net.minecraft.core.BlockPos(0, 64, 0)))
        work.addTrace(trace(3001, eligible, 1, net.minecraft.core.BlockPos(4, 64, 0)))
        work.addTrace(trace(3002, eligible, 2, net.minecraft.core.BlockPos(8, 64, 0)))
        fun note(index: Long, at: net.minecraft.core.BlockPos) = com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation(
            UUID(3, index), "note", "", 0, at, at.below(), com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM, 1, actor)
        repeat(90) { index -> work.addAnnotation(note(index.toLong(), dense)) }
        val reachable = note(100L, net.minecraft.core.BlockPos(8, 64, 0))
        work.addAnnotation(reachable)
        repeat(70) { if (work.result == null) assertTrue(work.step(64) <= 64) }
        assertNotNull(work.result, "work fits the linear budget despite many nearby unreachable traces")
        assertEquals(listOf(reachable.id.toString()), work.result!!.routes.map { it.targetAnnotationId })
    }

    @Test fun revisionSupersessionKeepsOneFrontierAndRetiredRevisionCannotAward() {
        val tracker = GuidanceProgressTracker()
        val player = UUID(0, 1); val other = UUID(0, 2)
        val points = listOf(GuidancePointDto(0.0, 64.0, 0.0), GuidancePointDto(4.0, 64.0, 0.0))
        fun route(revision: Int) = GuidanceRouteDto("note", revision, points)
        val start = Vec3(0.0, 64.0, 0.0)
        tracker.seed(other, start, route(1), 4.0)
        for (revision in 1..1000) tracker.seed(player, start, route(revision), 4.0)
        assertEquals(1, tracker.activeFrontiers(player))
        val end = Vec3(4.0, 64.0, 0.0)
        assertEquals(0, tracker.observeRemaining(player, end, route(999).copy(path = points.takeLast(1)), 0.0).experience)
        assertTrue(tracker.observeRemaining(player, end, route(1000).copy(path = points.takeLast(1)), 0.0).experience > 0)
        tracker.resetMovement(player)
        assertEquals(1, tracker.activeFrontiers(player))
        tracker.seed(player, start, route(1000), 4.0)
        assertEquals(0, tracker.observeRemaining(player, end, route(1000).copy(path = points.takeLast(1)), 0.0).experience)
        assertEquals(1, tracker.activeFrontiers(other))
    }

    @Test fun reseedResetsMovementClockButDoesNotAddStationaryDistanceOrLoseFractionalCredit() {
        val tracker = GuidanceProgressTracker()
        val player = UUID(7, 7)
        fun at(x: Double) = Vec3(x, 64.0, 0.0)
        fun route(x: Double) = GuidanceRouteDto("goal", 1, listOf(GuidancePointDto(x, 64.0, 0.0), GuidancePointDto(x + 3, 64.0, 0.0)))
        tracker.seed(player, at(0.0), route(0.0), 10.0)
        assertEquals(0.0, tracker.observeRemaining(player, at(0.0), route(0.0), 9.25).advancedDistance)
        val first = tracker.observeRemaining(player, at(2.25), route(2.25), 7.0)
        assertEquals(0, first.experience)
        assertEquals(2.25, first.advancedDistance)
        tracker.seed(player, at(40.0), route(40.0), 6.5)
        val after = tracker.observeRemaining(player, at(40.75), route(40.75), 5.75, 5)
        assertEquals(0.75, after.advancedDistance)
        assertEquals(1, after.experience)
    }

    @Test fun followBudgetMissCompletesUsingTheOriginalPositionAndTick() {
        val route = GuidanceRouteDto("path", 1, listOf(0.0, 1.5, 4.5).map { GuidancePointDto(it, 64.0, 0.0) })
        val near = Vec3(1.5, 64.0, 0.0)
        val moved = Vec3(4.5, 64.0, 0.0)
        val cursor = GuidanceFollowCursor(route, 4.5)
        assertEquals(1, cursor.step(near, 20, 1).also { assertNull(it.observed) }.visits)
        val completed = cursor.step(moved, 25, 1).observed!!
        assertEquals(near, completed.position)
        assertEquals(20, completed.tick)
        assertEquals(3.0, completed.remaining)
        assertEquals(route.path.drop(1), completed.route.path)
        assertEquals(completed, GuidanceFollowCursor(route, 4.5).step(near, 20, 2).observed)
    }

    @Test fun directAndSlicedRoutesAgreeOnSignBitDuplicateAndPlateauStarts() {
        val center = Vec3(0.5, 64.0, 0.5)
        val note = note(4)
        val first = trace(0, 0.5, id = UUID(Long.MIN_VALUE, 0))
        val conflicting = trace(0, 100.5, id = UUID(0, 0))
        val samePrefix = trace(1, 0.5)
        val end = trace(2, 4.5)
        for (rows in listOf(listOf(first, conflicting, samePrefix, end), listOf(end, samePrefix, conflicting, first))) {
            val result = parity(center, note, rows)
            assertEquals(listOf(0.5, 0.5, 4.5), result.routes.single().path.map { it.x })
        }
    }

    @Test fun identicalNearestEndDoesNotFallBackToFartherTrace() {
        val result = parity(Vec3(0.5, 64.0, 0.5), note(1), listOf(trace(0, 0.5), trace(1, 4.5)))
        assertTrue(result.routes.isEmpty())
    }

    @Test fun trueAttachmentMinimaRejectChainedTiesAndRetainValidStarts() {
        val ends = listOf(trace(0, 9.5), trace(1, 4.5 + sqrt(1.0 + 1.5e-9)),
            trace(2, 4.5, 0.5 + sqrt(1.0 + 0.75e-9)), trace(3, 3.5))
        val endResult = parity(Vec3(9.5, 64.0, 0.5), note(4), ends)
        assertEquals(ends[2].z, endResult.routes.single().path.last().z)
        val starts = listOf(trace(0, 0.5), trace(1, 6.5 - sqrt(1.0 + 1.5e-9)),
            trace(2, 6.5 - sqrt(1.0 + 0.75e-9)), trace(3, 5.5))
        val startResult = parity(Vec3(6.5, 64.0, 0.5), note(0), starts)
        assertEquals(starts[2].x, startResult.routes.single().path.first().x)
    }

    private val owner = UUID(5, 5)
    private val viewer = UUID(6, 6)
    private fun trace(index: Int, x: Double, z: Double = 0.5, id: UUID = UUID(1, index.toLong())) =
        FootTrace(id, "minecraft:overworld", x, 64.0, z, 0f, MovementClass.WALK, 1f, UUID(2, 2), index, 1, 1, true, owner)
    private fun note(x: Int) = TraceAnnotation(UUID(3, x.toLong()), "note", "", 0, BlockPos(x, 64, 0), BlockPos(x, 63, 0), GLOBAL_TEAM, 1, owner)
    private fun parity(player: Vec3, note: TraceAnnotation, rows: List<FootTrace>): com.goodcontent.footprintsanddeathechoes.dto.GuidanceBuildResult {
        val worker = GuidanceRouteWork(player)
        rows.forEach(worker::addTrace)
        worker.addAnnotation(note)
        repeat(1000) { if (worker.result == null) assertTrue(worker.step(1) <= 1) }
        val direct = GuidanceEngine.buildRoutes(rows, listOf(note), viewer, player, { 0 })
        assertEquals(direct, worker.result)
        return direct
    }
}
