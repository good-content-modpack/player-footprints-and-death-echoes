package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceBuildResult
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import com.goodcontent.footprintsanddeathechoes.util.Geometry
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.phys.Vec3
import com.mojang.logging.LogUtils
import java.util.UUID
import java.lang.ref.WeakReference

/** Queries only publish completed snapshots. Server ticks own ALL route work and XP observations. */
class GuidanceService(
    private val storage: TraceStorageManager,
    private val progress: GuidanceProgressTracker = GuidanceProgressTracker(),
) {
    private val log = LogUtils.getLogger()
    private data class Pin(val authority: WeakReference<TraceShardState>?, val guidanceRevision: Long, val archiveRevision: Long)
    private data class Completed(val center: Vec3, val pins: Map<Pair<Int, Int>, Pin>, val result: GuidanceBuildResult)
    private data class Tile(val x: Int, val z: Int)
    private data class ProbedTile(val region: Pair<Int, Int>, val authority: WeakReference<TraceShardState>)
    private class Source(val center: Vec3, val min: BlockPos, val max: BlockPos) {
        val pins = linkedMapOf<Pair<Int, Int>, Pin>()
        val tiles = buildList {
            for (x in (min.x shr 4)..(max.x shr 4)) for (z in (min.z shr 4)..(max.z shr 4)) add(Tile(x, z))
        }
        val builder = GuidanceRouteWork(center)
        var tileIndex = 0
        var probe: ProbedTile? = null
        var traceOrdinal = 0L
        var noteOrdinal = 0L
        var notesPhase = false
        var collected = false
        var tooDense = false
        var traceCount = 0
        var noteCount = 0
    }
    private class Session {
        var active: Source? = null
        var completed: Completed? = null
        var visible: GuidanceBuildResult? = null
        var follow: GuidanceFollowCursor? = null
        var lastBuildTick = -1
        var retryAfterTick = 0
        var lastFollowTick = 0
        val cadence = GuidanceCadence()
        val motion = GuidanceMotion()
    }
    private val sessions = mutableMapOf<UUID, Session>()
    private var rotation = 0

    fun query(player: ServerPlayer, radiusBlocks: Int = RADIUS_BLOCKS): GuidanceBuildResult {
        if (radiusBlocks != RADIUS_BLOCKS) return NOT_READY
        val session = sessions[player.uuid] ?: return NOT_READY
        val source = session.completed ?: return NOT_READY
        if (source.center.distanceTo(player.position()) > RADIUS_BLOCKS || !pinsValid(source.pins)) return NOT_READY
        return source.result
    }

    /** Fair slices across players; caller provides the remaining *server-wide* 4096-visit budget. */
    fun tick(level: ServerLevel, players: List<ServerPlayer>, tick: Int, budget: Int): Int {
        if (budget <= 0 || players.isEmpty()) return 0
        val ordered = players.sortedBy { it.uuid.toString() }
        var remaining = budget
        var processed = 0
        while (remaining > 0 && processed < ordered.size) {
            val player = ordered[(rotation + processed) % ordered.size]
            val session = sessions.getOrPut(player.uuid) { Session() }
            val slice = minOf(remaining, PLAYER_SLICE)
            val used = advance(level, player, session, tick, slice)
            remaining -= used
            processed++
        }
        rotation = (rotation + processed) % ordered.size
        return budget - remaining
    }

    internal fun recordMotion(player: ServerPlayer) {
        val session = sessions.getOrPut(player.uuid) { Session() }
        if (session.motion.moved(player.position())) {
            session.active = null; session.completed = null; session.visible = null; session.follow = null
            progress.resetMovement(player.uuid)
        }
    }

    private fun advance(level: ServerLevel, player: ServerPlayer, session: Session, tick: Int, budget: Int): Int {
        var remaining = budget
        val completed = session.completed
        if (completed != null && (completed.center.distanceTo(player.position()) > RADIUS_BLOCKS || !pinsValid(completed.pins))) {
            session.completed = null; session.visible = null; session.follow = null
        }
        if (session.cadence.due(tick)) {
            val follow = session.follow
            if (follow == null) session.cadence.serviced(tick)
            else {
                val slice = follow.step(player.position(), tick, remaining)
                val observed = slice.observed
                if (observed != null) {
                    award(player, observed, observed.tick - session.lastFollowTick)
                    session.lastFollowTick = observed.tick
                    session.cadence.serviced(tick)
                }
                remaining -= slice.visits
            }
            val needsBuild = session.completed == null ||
                session.completed!!.center.distanceTo(player.position()) >= REBUILD_DISTANCE ||
                session.completed!!.result.routes.isEmpty() && tick - session.lastBuildTick >= EMPTY_RETRY_TICKS
            if (session.active == null && needsBuild && session.lastBuildTick != tick && tick >= session.retryAfterTick) {
                session.active = source(level, player.position())
                session.lastBuildTick = tick
            }
        }
        val active = session.active ?: return budget - remaining
        if (!pinsValid(active.pins, active.probe) || active.center.distanceTo(player.position()) > MAX_SNAPSHOT_MOVEMENT) {
            session.active = null
            return budget - remaining
        }
        if (remaining <= 0) return budget
        if (!active.collected) {
            val spent = collect(player, active, remaining)
            remaining -= spent
        }
        if (active.tooDense) {
            // A local archive may contain millions of records. Never retain an unbounded
            // per-player graph or award from a deliberately incomplete selection.
            session.active = null; session.completed = null; session.visible = null; session.follow = null
            session.retryAfterTick = tick + 100
            return budget - remaining
        }
        if (active.collected && remaining > 0) remaining -= active.builder.step(remaining)
        val result = active.builder.result
        if (result != null) {
            session.active = null
            if (pinsValid(active.pins) && active.center.distanceTo(player.position()) <= MAX_SNAPSHOT_MOVEMENT) {
                session.completed = Completed(active.center, active.pins.toMap(), result)
                session.visible = result
                session.follow = result.routes.firstOrNull()?.let { route ->
                    val remaining = requireNotNull(active.builder.routeDistance(route.targetAnnotationId))
                    progress.seed(player.uuid, player.position(), route, remaining)
                    session.lastFollowTick = tick
                    session.cadence.serviced(tick)
                    GuidanceFollowCursor(route, remaining)
                }
            }
        }
        return budget - remaining
    }

    /** Both tile probes and examined records consume visits; unknown archive reads pause, not erase. */
    private fun collect(player: ServerPlayer, source: Source, budget: Int): Int {
        var visited = 0
        while (visited < budget && source.tileIndex < source.tiles.size) {
            val tile = source.tiles[source.tileIndex]
            val alreadyProbed = source.probe
            val state: TraceShardState
            if (alreadyProbed != null) {
                // The exact partial-tile incarnation was revalidated at slice entry.
                state = alreadyProbed.authority.get() ?: return visited
            } else {
                val region = Geometry.worldToShard(BlockPos(tile.x shl 4, 0, tile.z shl 4))
                visited++
                state = when (val read = storage.guidanceShard(region.first, region.second)) {
                    is ShardRead.Present -> read.value
                    ShardRead.Absent -> {
                        val prior = source.pins.putIfAbsent(region, Pin(null, 0, 0))
                        if (prior?.authority != null) return visited
                        source.tileIndex++
                        continue
                    }
                    else -> return visited
                }
                val authority = WeakReference(state)
                val prior = source.pins.putIfAbsent(region, Pin(authority, state.guidanceRevision(), state.archiveRevision()))
                if (prior != null && !pinMatches(prior, state)) return visited
                source.probe = ProbedTile(region, authority)
                if (visited == budget) return visited
            }
            if (!source.notesPhase) {
                val next = state.nextTraceInTile(tile.x, tile.z, source.traceOrdinal)
                if (next != null) {
                    visited++
                    source.traceOrdinal = next.first
                    val t = next.second
                    if (!GuidanceRouteWork.eligible(t)) continue
                    val p = t.blockPos
                    if (p.x in source.min.x..source.max.x && p.y in source.min.y..source.max.y &&
                        p.z in source.min.z..source.max.z) {
                        if (source.traceCount == MAX_INPUT_TRACES) { source.tooDense = true; return visited }
                        source.builder.addTrace(t); source.traceCount++
                    }
                    continue
                }
                source.notesPhase = true
            }
            val next = state.nextAnnotationInTile(tile.x, tile.z, source.noteOrdinal)
            if (next != null) {
                visited++
                val note = next.second
                val p = note.position
                if (p.x in source.min.x..source.max.x && p.y in source.min.y..source.max.y &&
                    p.z in source.min.z..source.max.z && note.team == GLOBAL_TEAM && note.createdByInternal != player.uuid) {
                    if (note.revision > state.seenRevision(player.uuid, note.id)) {
                        if (source.noteCount == MAX_INPUT_NOTES) { source.tooDense = true; return visited }
                        source.builder.addAnnotation(note); source.noteCount++
                    }
                }
                source.noteOrdinal = next.first
            } else {
                source.tileIndex++
                source.probe = null
                source.traceOrdinal = 0; source.noteOrdinal = 0; source.notesPhase = false
            }
        }
        if (source.tileIndex == source.tiles.size) source.collected = true
        return visited
    }

    private fun pinsValid(pins: Map<Pair<Int, Int>, Pin>, partial: ProbedTile? = null): Boolean {
        for ((region, pin) in pins) {
            if (partial?.region == region) continue
            when (val read = storage.guidanceShard(region.first, region.second)) {
                is ShardRead.Present -> if (!pinMatches(pin, read.value)) return false
                ShardRead.Absent -> if (pin.authority != null) return false
                else -> return false
            }
        }
        if (partial == null) return true
        val read = storage.guidanceShard(partial.region.first, partial.region.second)
        return read is ShardRead.Present && partial.authority.get() === read.value &&
            pinMatches(pins.getValue(partial.region), read.value)
    }

    private fun pinMatches(pin: Pin, state: TraceShardState): Boolean =
        if (pin.authority?.get() === state) state.guidanceRevision() == pin.guidanceRevision
        else state.archiveRevision() == pin.archiveRevision && state.guidanceRevision() == 0L

    private fun award(player: ServerPlayer, observed: GuidanceFollowCursor.Observed, elapsedTicks: Int) {
        val route = observed.route
        val reward = progress.observeRemaining(player.uuid, observed.position, route, observed.remaining, elapsedTicks)
        if (reward.experience > 0) {
            player.giveExperiencePoints(reward.experience)
            log.info("TRACES_GUIDANCE_XP player={} annotation={} revision={} awarded={} advancedDistance={}",
                player.gameProfile.name, route.targetAnnotationId, route.targetRevision, reward.experience, reward.advancedDistance)
        }
    }

    private fun source(level: ServerLevel, position: Vec3): Source {
        val radius = RADIUS_BLOCKS
        val center = BlockPos.containing(position)
        return Source(position, BlockPos(center.x - radius, level.minBuildHeight, center.z - radius),
            BlockPos(center.x + radius, level.maxBuildHeight - 1, center.z + radius))
    }

    fun resetPlayerObservation(player: ServerPlayer) { sessions.remove(player.uuid); progress.resetMovement(player.uuid) }

    companion object {
        const val RADIUS_BLOCKS = 72
        const val MAX_VISITS_PER_SERVER_TICK = 4096
        const val CADENCE_TICKS = 20
        private const val PLAYER_SLICE = 256
        private const val MAX_INPUT_TRACES = 65_536
        private const val MAX_INPUT_NOTES = 1_024
        private const val MAX_SNAPSHOT_MOVEMENT = 8.0
        private const val REBUILD_DISTANCE = 16.0
        private const val EMPTY_RETRY_TICKS = 100
        private val NOT_READY = GuidanceBuildResult(0, emptyList(), true)
    }
}
