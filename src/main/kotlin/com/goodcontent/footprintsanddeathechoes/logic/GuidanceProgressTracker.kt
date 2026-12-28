package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.dto.GuidancePointDto
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto
import net.minecraft.world.phys.Vec3
import java.util.UUID
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

data class GuidanceProgressResult(val experience: Int, val advancedDistance: Double)

/** Tracks forward route progress so backtracking and repeated queries cannot generate experience. */
class GuidanceProgressTracker {
    private data class Progress(
        val revision: Int,
        var shortestRemaining: Double,
        var uncreditedDistance: Double,
        var lastPosition: Vec3,
        var motionEpoch: Long,
    )
    private class ActorProgress {
        val annotations = mutableMapOf<String, Progress>()
        var motionEpoch = 0L
    }

    private val progress = HashMap<UUID, ActorProgress>()
    private var entries = 0

    private fun frontier(player: UUID, route: GuidanceRouteDto, remaining: Double, position: Vec3): Progress? {
        val actor = progress[player]
        val previous = actor?.annotations?.get(route.targetAnnotationId)
        if (previous != null) {
            if (route.targetRevision < previous.revision) return null // delayed work cannot replay a superseded route
            if (route.targetRevision == previous.revision) return previous
        }
        if (previous == null) {
            // Do not evict earned frontiers and accidentally reopen XP at capacity.
            if (entries >= MAX_FRONTIERS || (actor?.annotations?.size ?: 0) >= MAX_PLAYER_FRONTIERS) return null
            entries++
        }
        val owner = actor ?: ActorProgress().also { progress[player] = it }
        return Progress(route.targetRevision, remaining, 0.0, position, owner.motionEpoch).also {
            owner.annotations[route.targetAnnotationId] = it
        }
    }

    internal fun activeFrontiers(player: UUID): Int = progress[player]?.annotations?.size ?: 0

    fun observe(playerId: UUID, position: Vec3, route: GuidanceRouteDto?): GuidanceProgressResult {
        if (route == null || route.path.size < 2) return GuidanceProgressResult(0, 0.0)
        return observeRemaining(playerId, position, route, pathLength(route.path))
    }

    /** Same reward rules, with an already budgeted route length from the server-tick cursor. */
    fun observeRemaining(playerId: UUID, position: Vec3, route: GuidanceRouteDto, remaining: Double,
                         elapsedTicks: Int = 20): GuidanceProgressResult {
        if (route.path.isEmpty() || !remaining.isFinite() || remaining < 0.0) return GuidanceProgressResult(0, 0.0)
        val state = frontier(playerId, route, remaining, position) ?: return GuidanceProgressResult(0, 0.0)
        val epoch = progress.getValue(playerId).motionEpoch
        val moved = if (state.motionEpoch == epoch) state.lastPosition.distanceTo(position) else 0.0
        state.lastPosition = position
        state.motionEpoch = epoch

        val rawAdvance = (state.shortestRemaining - remaining).coerceAtLeast(0.0)
        state.shortestRemaining = min(state.shortestRemaining, remaining)
        val allowedMovement = MAX_OBSERVATION_MOVEMENT * (elapsedTicks.coerceIn(1, 200) / 20.0)
        if (rawAdvance <= 0.0 || !moved.isFinite() || moved <= 0.0 || moved > allowedMovement || distance(position, route.path.first()) > ROUTE_REACH) {
            return GuidanceProgressResult(0, 0.0)
        }

        // A winding route can shrink much faster than the player moved. Credit only plausible travel.
        val advance = min(rawAdvance, moved)
        state.uncreditedDistance += advance
        val experience = floor(state.uncreditedDistance / BLOCKS_PER_EXPERIENCE).toInt()
        if (experience > 0) state.uncreditedDistance -= experience * BLOCKS_PER_EXPERIENCE
        return GuidanceProgressResult(experience, advance)
    }

    /** A completed route establishes the starting frontier without awarding or consuming movement. */
    fun seed(playerId: UUID, position: Vec3, route: GuidanceRouteDto, remaining: Double) {
        if (route.path.size < 2 || !remaining.isFinite() || remaining < 0.0) return
        val state = frontier(playerId, route, remaining, position) ?: return
        state.lastPosition = position
        state.motionEpoch = progress.getValue(playerId).motionEpoch
        state.shortestRemaining = min(state.shortestRemaining, remaining)
    }

    /** Reset movement only. Earned history stays until the server-owned tracker is retired. */
    fun resetMovement(playerId: UUID) { progress[playerId]?.let { it.motionEpoch++ } }

    companion object {
        const val BLOCKS_PER_EXPERIENCE = 3.0
        const val ROUTE_REACH = 2.0
        const val MAX_OBSERVATION_MOVEMENT = 12.0
        private const val MAX_PLAYER_FRONTIERS = 4096
        private const val MAX_FRONTIERS = 65_536

        internal fun pathLength(path: List<GuidancePointDto>): Double = path.zipWithNext().sumOf { (a, b) ->
            val dx = b.x - a.x
            val dy = b.y - a.y
            val dz = b.z - a.z
            sqrt(dx * dx + dy * dy + dz * dz)
        }

        private fun distance(position: Vec3, point: GuidancePointDto): Double {
            val dx = position.x - point.x
            val dy = position.y - point.y
            val dz = position.z - point.z
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }
}
