package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceBuildResult
import com.goodcontent.footprintsanddeathechoes.dto.GuidancePointDto
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto
import net.minecraft.world.phys.Vec3
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/** Incremental canonical route graph. Every examined trace, edge, candidate, and result consumes a visit. */
internal class GuidanceRouteWork(private val player: Vec3) {
    private val sequences = TreeMap<UUID, TreeMap<Int, FootTrace>>(compareBy(UUID::toString))
    private val annotations = TreeMap<UUID, TraceAnnotation>(compareBy(UUID::toString))
    private val runs = mutableListOf<Run>()
    private val cells = mutableMapOf<Cell, MutableList<Anchor>>()
    private enum class Phase { BUILD, INDEX, MINIMUM_ENDS, SEARCH, SELECT_ENDS, RESULTS, PATH, DONE }
    private var phase = Phase.BUILD
    private var sequenceIterator: Iterator<Map.Entry<UUID, TreeMap<Int, FootTrace>>>? = null
    private var traceIterator: Iterator<FootTrace>? = null
    private var currentRun: Run? = null
    private var indexedRun = 0
    private var anchorIndex = 0
    private var annotationIterator: Iterator<TraceAnnotation>? = null
    private var note: TraceAnnotation? = null
    private var cellKeys: List<Cell> = emptyList()
    private var cellIndex = 0
    private var anchorIterator: Iterator<Anchor>? = null
    private var endMinimums = mutableMapOf<Run, Double>()
    private var ends = mutableMapOf<Run, End>()
    private var endIterator: Iterator<Map.Entry<Run, End>>? = null
    private var best: Candidate? = null
    private val ranked = TreeSet<Candidate>(compareBy<Candidate> { it.distance }.thenBy { it.note.id.toString() })
    private var rankedIterator: Iterator<Candidate>? = null
    private val accepted = mutableListOf<GuidanceRouteDto>()
    private var acceptedPoints = 0
    private val distances = mutableMapOf<String, Double>()
    fun routeDistance(annotationId: String): Double? = distances[annotationId]
    private var pendingPath: Candidate? = null
    private val pathPoints = mutableListOf<GuidancePointDto>()
    var result: GuidanceBuildResult? = null
        private set

    companion object {
        fun eligible(trace: FootTrace) = trace.surviving &&
            com.goodcontent.footprintsanddeathechoes.domain.CampaignSource.of(trace.sourcePlayerInternal) == null
    }

    fun addTrace(trace: FootTrace) {
        if (!eligible(trace)) return
        val seq = sequences.getOrPut(trace.sequenceId) { TreeMap() }
        val old = seq[trace.sequenceIndex]
        if (old == null || trace.id < old.id) seq[trace.sequenceIndex] = trace
    }
    fun addAnnotation(note: TraceAnnotation) { annotations[note.id] = note }

    /** Returns actual visits, never more than [budget]. Call again on the next server tick. */
    fun step(budget: Int): Int {
        var remaining = budget.coerceAtLeast(0)
        while (remaining > 0 && phase != Phase.DONE) {
            when (phase) {
                Phase.BUILD -> {
                    if (sequenceIterator == null) sequenceIterator = sequences.entries.iterator()
                    if (traceIterator?.hasNext() != true) {
                        if (sequenceIterator!!.hasNext()) {
                            traceIterator = sequenceIterator!!.next().value.values.iterator()
                            currentRun = null
                            continue
                        }
                        phase = Phase.INDEX
                        continue
                    }
                    val trace = traceIterator!!.next()
                    val prior = currentRun?.traces?.lastOrNull()
                    if (prior == null || trace.sequenceIndex != prior.sequenceIndex + 1 ||
                        squared(trace.x - prior.x, trace.y - prior.y, trace.z - prior.z) > 25.0) {
                        currentRun = Run(trace.sequenceId, runs.size).also { runs.add(it) }
                    }
                    val run = requireNotNull(currentRun)
                    val index = run.traces.size
                    run.traces.add(trace)
                    val distance = if (prior != null && index > 0)
                        sqrt(squared(trace.x - prior.x, trace.y - prior.y, trace.z - prior.z)) else 0.0
                    run.prefix.add((run.prefix.lastOrNull() ?: 0.0) + distance)
                    val dx = trace.x - player.x; val dy = trace.y - player.y; val dz = trace.z - player.z
                    val startDistance = squared(dx, dy, dz)
                    if (startDistance <= 25.0) run.startDistance = minOf(run.startDistance, startDistance)
                    remaining--
                }
                Phase.INDEX -> {
                    if (indexedRun == runs.size) {
                        annotationIterator = annotations.values.iterator()
                        phase = Phase.MINIMUM_ENDS
                        continue
                    }
                    val run = runs[indexedRun]
                    if (run.traces.size < 2 || !run.startDistance.isFinite()) {
                        indexedRun++
                        remaining-- // bounded even when every run is ineligible
                        continue
                    }
                    val trace = run.traces[anchorIndex]
                    val distance = squared(trace.x - player.x, trace.y - player.y, trace.z - player.z)
                    if (distance <= 25.0 && abs(distance - run.startDistance) < GuidanceEngine.ATTACHMENT_EPSILON) run.starts.add(anchorIndex)
                    cells.getOrPut(cell(trace.x, trace.y, trace.z)) { mutableListOf() }.add(Anchor(run, anchorIndex, trace))
                    if (++anchorIndex == run.traces.size) { indexedRun++; anchorIndex = 0 }
                    remaining--
                }
                Phase.MINIMUM_ENDS, Phase.SEARCH -> {
                    if (note == null) {
                        if (annotationIterator?.hasNext() != true) {
                            rankedIterator = ranked.iterator(); phase = Phase.RESULTS; continue
                        }
                        note = annotationIterator!!.next()
                        val p = requireNotNull(note).position
                        cellKeys = nearbyCells(p.x + 0.5, p.y.toDouble(), p.z + 0.5)
                        cellIndex = 0; anchorIterator = null; endIterator = null; best = null
                        endMinimums = mutableMapOf(); ends = mutableMapOf()
                        remaining--
                        continue
                    }
                    if (anchorIterator?.hasNext() != true) {
                        if (cellIndex == cellKeys.size) {
                            if (phase == Phase.MINIMUM_ENDS) {
                                phase = Phase.SEARCH; cellIndex = 0; anchorIterator = null
                            } else {
                                endIterator = ends.entries.iterator(); phase = Phase.SELECT_ENDS
                            }
                            continue
                        }
                        anchorIterator = cells[cellKeys[cellIndex++]].orEmpty().iterator()
                        continue
                    }
                    val anchor = anchorIterator!!.next()
                    remaining--
                    val run = anchor.run
                    val p = requireNotNull(note).position
                    val d = squared(anchor.trace.x - (p.x + 0.5), anchor.trace.y - p.y, anchor.trace.z - (p.z + 0.5))
                    if (d > 25.0) continue
                    if (phase == Phase.MINIMUM_ENDS) {
                        // An identical attachment still defines the minimum even if it cannot form a route.
                        endMinimums[run] = minOf(endMinimums[run] ?: Double.POSITIVE_INFINITY, d)
                        continue
                    }
                    val minimum = endMinimums[run] ?: continue
                    if (minimum > 25.0 || abs(d - minimum) >= GuidanceEngine.ATTACHMENT_EPSILON) continue
                    val choice = closestStart(run, anchor.index) ?: continue
                    val old = ends[run]
                    if (old == null || choice.distance < old.pathDistance || choice.distance == old.pathDistance &&
                        (choice.start < old.start || choice.start == old.start && anchor.index < old.end)) {
                        ends[run] = End(choice.distance, choice.start, anchor.index)
                    }
                }
                Phase.SELECT_ENDS -> {
                    if (endIterator?.hasNext() != true) {
                        best?.let(ranked::add)
                        note = null; phase = Phase.MINIMUM_ENDS; continue
                    }
                    val (run, end) = endIterator!!.next()
                    remaining--
                    val candidate = Candidate(requireNotNull(note), run, end.start, end.end, end.pathDistance)
                    val previous = best
                    if (previous == null || candidate.distance < previous.distance ||
                        candidate.distance == previous.distance &&
                        (run.sequenceId.toString() < previous.run.sequenceId.toString() ||
                            run.sequenceId == previous.run.sequenceId && run.ordinal < previous.run.ordinal)) best = candidate
                }
                Phase.RESULTS -> {
                    if (rankedIterator?.hasNext() != true) {
                        result = GuidanceBuildResult(ranked.size, accepted.toList(), accepted.size != ranked.size)
                        phase = Phase.DONE; continue
                    }
                    val candidate = rankedIterator!!.next()
                    remaining--
                    val count = abs(candidate.start - candidate.end) + 1
                    if (accepted.size >= GuidanceEngine.MAX_ROUTES || acceptedPoints + count > GuidanceEngine.MAX_TOTAL_POINTS) continue
                    pendingPath = candidate
                    pathPoints.clear()
                    phase = Phase.PATH
                }
                Phase.PATH -> {
                    val candidate = requireNotNull(pendingPath)
                    val index = candidate.start + pathPoints.size * if (candidate.start < candidate.end) 1 else -1
                    val trace = candidate.run.traces[index]
                    pathPoints.add(GuidancePointDto(trace.x, trace.y, trace.z))
                    remaining--
                    if (pathPoints.size == abs(candidate.start - candidate.end) + 1) {
                        accepted.add(GuidanceRouteDto(candidate.note.id.toString(), candidate.note.revision, pathPoints.toList()))
                        distances[candidate.note.id.toString()] = candidate.distance
                        acceptedPoints += pathPoints.size
                        pendingPath = null
                        phase = Phase.RESULTS
                    }
                }
                Phase.DONE -> Unit
            }
        }
        return budget.coerceAtLeast(0) - remaining
    }

    private data class Cell(val x: Int, val y: Int, val z: Int)
    private class Run(val sequenceId: UUID, val ordinal: Int) {
        val traces = mutableListOf<FootTrace>()
        val prefix = mutableListOf<Double>()
        var startDistance = Double.POSITIVE_INFINITY
        val starts = mutableListOf<Int>()
    }
    private data class Anchor(val run: Run, val index: Int, val trace: FootTrace)
    private data class Start(val start: Int, val distance: Double)
    private data class End(val pathDistance: Double, val start: Int, val end: Int)
    private data class Candidate(val note: TraceAnnotation, val run: Run, val start: Int, val end: Int, val distance: Double)

    private fun closestStart(run: Run, end: Int): Start? {
        val i = run.starts.binarySearch(end)
        val point = if (i >= 0) i else -(i + 1)
        val target = run.prefix[end]
        val left = if (point == 0) null else {
            val prefix = run.prefix[run.starts[point - 1]]
            var low = 0; var high = point - 1
            // Equal-prefix starts are indistinguishable by length; the lowest index wins.
            while (low < high) {
                val mid = (low + high) ushr 1
                if (run.prefix[run.starts[mid]] < prefix) low = mid + 1 else high = mid
            }
            Start(run.starts[low], target - prefix)
        }
        val rightIndex = point + if (i >= 0) 1 else 0
        val right = run.starts.getOrNull(rightIndex)?.let { Start(it, run.prefix[it] - target) }
        return if (left != null && (right == null || left.distance <= right.distance)) left else right
    }
    private fun cell(x: Double, y: Double, z: Double) = Cell(floor(x / 5.0).toInt(), floor(y / 5.0).toInt(), floor(z / 5.0).toInt())
    private fun nearbyCells(x: Double, y: Double, z: Double): List<Cell> {
        val origin = cell(x, y, z)
        return buildList { for (dx in -1..1) for (dy in -1..1) for (dz in -1..1)
            add(Cell(origin.x + dx, origin.y + dy, origin.z + dz)) }
    }
    private fun squared(x: Double, y: Double, z: Double) = x * x + y * y + z * z
}
