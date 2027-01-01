package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import java.util.UUID

/** Archive-wide compact summaries. All iteration and contribution changes have a server-tick budget. */
internal class TraceSummaryIndex(private val includeLegacyMetrics: Boolean = true) {
    private class HeightStrength(var total: Double = 0.0, var count: Long = 0)
    private class Summary(
        var generation: Long, var archiveRevision: Long,
        var survivingStrength: Double = 0.0, var survivingCount: Long = 0,
        val strengths: MutableMap<Float, Long> = mutableMapOf(),
        val heights: java.util.TreeMap<Int, HeightStrength> = java.util.TreeMap(),
        val echoOwners: MutableMap<UUID, Int> = mutableMapOf(),
        val noteIds: MutableSet<UUID> = linkedSetOf(),
    ) {
        fun trace(trace: FootTrace, sign: Int) {
            if (!trace.surviving || CampaignSource.of(trace.sourcePlayerInternal) != null) return
            survivingStrength += sign * trace.strength.toDouble()
            survivingCount += sign
            strengths.adjust(trace.strength, sign.toLong())
            val y = trace.blockPos.y
            val height = heights.getOrPut(y) { HeightStrength() }
            height.total += sign * trace.strength.toDouble()
            height.count += sign
            if (height.count == 0L) heights.remove(y)
        }
        fun note(note: TraceAnnotation?, sign: Int) {
            if (note != null) {
                if (note.hasEcho) echoOwners.adjust(note.createdByInternal, sign)
                if (sign > 0) noteIds.add(note.id) else noteIds.remove(note.id)
            }
        }
    }
    private enum class Phase { READ_TRACES, READ_NOTES, REMOVE_STRENGTHS, REMOVE_OWNERS, REMOVE_IDS,
        ADD_STRENGTHS, ADD_OWNERS, ADD_IDS, RECONCILE }
    private sealed interface Delta {
        data class Trace(val row: FootTrace, val sign: Int) : Delta
        data class Note(val row: TraceAnnotation, val sign: Int) : Delta
    }
    private inner class Work(val id: TraceShardId, val state: TraceShardState) : SummaryMutationObserver {
        val next = Summary(state.currentGeneration(), state.archiveRevision())
        val horizons = state.summaryHorizons()
        var tracePosition: SummaryRowPosition? = null
        var notePosition: SummaryRowPosition? = null
        var phase = if (includeLegacyMetrics) Phase.READ_TRACES else Phase.READ_NOTES
        var entries: Iterator<Map.Entry<*, *>>? = null
        var ids: Iterator<UUID>? = null
        val deltas = ArrayDeque<Delta>()
        var invalidated = false
        init { state.attachSummaryObserver(this) }

        override fun trace(trace: FootTrace, position: SummaryRowPosition, sign: Int) {
            if (!includeLegacyMetrics || invalidated || !trace.surviving) return
            if (phase > Phase.READ_NOTES) defer(Delta.Trace(trace, sign))
            else if (phase == Phase.READ_NOTES || position.ordinal > horizons.first || tracePosition?.let { position <= it } == true)
                next.trace(trace, sign)
        }
        override fun note(note: TraceAnnotation, position: SummaryRowPosition, sign: Int) {
            if (invalidated) return
            if (phase > Phase.READ_NOTES) defer(Delta.Note(note, sign))
            else if (position.ordinal > horizons.second || notePosition?.let { position <= it } == true)
                next.note(note, sign)
        }
        private fun defer(delta: Delta) {
            if (deltas.size == MAX_RECONCILIATION) {
                invalidated = true // never advertise readiness for a merge which lost any deltas
                deltas.clear()
            } else deltas.addLast(delta)
        }
    }
    private companion object { const val MAX_RECONCILIATION = 4096 }
    private val known = linkedSetOf<TraceShardId>()
    private val pending = linkedSetOf<TraceShardId>()
    private val summaries = mutableMapOf<TraceShardId, Summary>()
    private var work: Work? = null
    private var totalStrength = 0.0
    private var totalCount = 0L
    private val strengths = StrengthRankTree()
    private val owners = mutableMapOf<UUID, Int>()
    private val noteShards = mutableMapOf<UUID, TraceShardId>()

    val workingId: TraceShardId? get() = work?.id
    fun schedule(id: TraceShardId) {
        known.add(id)
        if (work?.id != id) pending.add(id) // active work observes its own live mutations exactly
    }
    private fun observes(id: TraceShardId, state: TraceShardState): Boolean {
        val current = work?.takeIf { it.id == id } ?: return false
        if (current.state !== state) current.invalidated = true
        return true
    }
    fun acceptLoaded(id: TraceShardId, state: TraceShardState) {
        known.add(id)
        if (observes(id, state)) return
        val cached = summaries[id]
        if (cached == null || cached.generation != state.currentGeneration() ||
            cached.archiveRevision != state.archiveRevision()) pending.add(id)
    }
    fun ready(): Boolean = pending.isEmpty() && work == null && summaries.size == known.size
    fun echoCount(owner: UUID): Int? = if (ready()) owners[owner] ?: 0 else null
    fun noteShard(id: UUID): TraceShardId? = if (ready()) noteShards[id] else null
    /** Positive hits in completed shards are usable before unrelated regions finish scanning. */
    fun knownNoteShard(id: UUID): TraceShardId? = noteShards[id]?.takeIf { it !in pending && it != work?.id }
    fun serverStrength(): Float? = if (ready()) totalStrength.toFloat() else null
    fun regionalStrength(id: TraceShardId, current: TraceShardState?, minY: Int, maxY: Int): Float? {
        if (id in pending || id == work?.id) return null
        val summary = summaries[id] ?: return null
        if (current != null && (summary.generation != current.currentGeneration() ||
                summary.archiveRevision != current.archiveRevision())) return null
        return summary.heights.subMap(minY, true, maxY, true).values.sumOf { it.total }.toFloat().coerceAtLeast(0f)
    }
    fun percentile(value: Float): Float? {
        if (!ready()) return null
        if (totalCount == 0L) return 0f
        val rank = strengths.countAtMost(value)
        return (rank.toDouble() / totalCount.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    /** A hot loaded shard remains queryable without re-reading the world after each capture or rain factor. */
    fun traceChanged(id: TraceShardId, before: Long, state: TraceShardState, old: FootTrace?, next: FootTrace?) {
        if (observes(id, state)) return
        val cached = summaries[id]
        if (cached == null || cached.generation != before) { schedule(id); return }
        if (includeLegacyMetrics) {
            old?.let { cached.trace(it, -1); adjustGlobalTrace(it, -1) }
            next?.let { cached.trace(it, 1); adjustGlobalTrace(it, 1) }
        }
        cached.generation = state.currentGeneration()
        cached.archiveRevision = state.archiveRevision()
    }

    fun noteChanged(id: TraceShardId, before: Long, state: TraceShardState, old: TraceAnnotation?, next: TraceAnnotation?) {
        if (observes(id, state)) return
        val cached = summaries[id]
        if (cached == null || cached.generation != before) { schedule(id); return }
        old?.let { cached.note(it, -1); adjustGlobalOwner(it, -1); noteShards.remove(it.id, id) }
        next?.let { cached.note(it, 1); adjustGlobalOwner(it, 1); noteShards[it.id] = id }
        cached.generation = state.currentGeneration()
        cached.archiveRevision = state.archiveRevision()
    }

    fun nonAggregateChanged(id: TraceShardId, before: Long, state: TraceShardState) {
        if (observes(id, state)) return
        val cached = summaries[id]
        if (cached == null || cached.generation != before) { schedule(id); return }
        cached.generation = state.currentGeneration()
        cached.archiveRevision = state.archiveRevision()
    }

    /** At most [budget] archive records or summary entries per invocation; unknown reads stay pending. */
    fun tick(read: (TraceShardId) -> ShardRead<TraceShardState>, budget: Int = 4096): Int {
        var remaining = budget.coerceAtLeast(0)
        var unavailableAttempts = 0
        while (remaining > 0) {
            if (work == null) {
                val id = pending.firstOrNull() ?: break
                remaining-- // A missing or unavailable shard still costs a catalog/read visit.
                pending.remove(id)
                when (val result = read(id)) {
                    is ShardRead.Present -> work = Work(id, result.value)
                    ShardRead.Absent -> work = Work(id, TraceShardState())
                    else -> {
                        pending.add(id)
                        if (++unavailableAttempts >= minOf(4, pending.size)) break
                        continue
                    }
                }
            }
            if (remaining == 0) break // The read itself used the final visit; resume records next slice.
            val current = requireNotNull(work)
            if (current.invalidated && current.phase <= Phase.READ_NOTES) {
                current.state.detachSummaryObserver(current)
                work = null
                pending.add(current.id)
                continue
            }
            when (current.phase) {
                Phase.READ_TRACES -> {
                    val item = current.state.nextSummaryTrace(current.tracePosition, current.horizons.first)
                    if (item == null) current.phase = Phase.READ_NOTES
                    else {
                        current.tracePosition = item.first
                        item.second?.let { current.next.trace(it, 1) }
                        remaining--
                    }
                }
                Phase.READ_NOTES -> {
                    val item = current.state.nextSummaryNote(current.notePosition, current.horizons.second)
                    if (item != null) {
                        current.notePosition = item.first
                        item.second?.let { current.next.note(it, 1) }
                        remaining--
                    } else {
                        current.phase = Phase.REMOVE_STRENGTHS
                        current.entries = summaries[current.id]?.strengths?.entries?.iterator()
                        summaries[current.id]?.let { totalStrength -= it.survivingStrength; totalCount -= it.survivingCount }
                    }
                }
                Phase.REMOVE_STRENGTHS -> if (current.entries?.hasNext() == true) {
                    val entry = current.entries!!.next()
                    @Suppress("UNCHECKED_CAST")
                    strengths.adjust(entry.key as Float, -(entry.value as Long)); remaining--
                } else { current.phase = Phase.REMOVE_OWNERS; current.entries = summaries[current.id]?.echoOwners?.entries?.iterator() }
                Phase.REMOVE_OWNERS -> if (current.entries?.hasNext() == true) {
                    val entry = current.entries!!.next()
                    owners.adjust(entry.key as UUID, -(entry.value as Int)); remaining--
                } else { current.phase = Phase.REMOVE_IDS; current.ids = summaries[current.id]?.noteIds?.iterator() }
                Phase.REMOVE_IDS -> if (current.ids?.hasNext() == true) {
                    noteShards.remove(current.ids!!.next(), current.id); remaining--
                } else {
                    current.phase = Phase.ADD_STRENGTHS
                    current.entries = current.next.strengths.entries.iterator()
                    totalStrength += current.next.survivingStrength
                    totalCount += current.next.survivingCount
                }
                Phase.ADD_STRENGTHS -> if (current.entries?.hasNext() == true) {
                    val entry = current.entries!!.next()
                    strengths.adjust(entry.key as Float, entry.value as Long); remaining--
                } else { current.phase = Phase.ADD_OWNERS; current.entries = current.next.echoOwners.entries.iterator() }
                Phase.ADD_OWNERS -> if (current.entries?.hasNext() == true) {
                    val entry = current.entries!!.next()
                    owners.adjust(entry.key as UUID, entry.value as Int); remaining--
                } else { current.phase = Phase.ADD_IDS; current.ids = current.next.noteIds.iterator() }
                Phase.ADD_IDS -> if (current.ids?.hasNext() == true) {
                    noteShards[current.ids!!.next()] = current.id; remaining--
                } else current.phase = Phase.RECONCILE
                Phase.RECONCILE -> {
                    when (val delta = current.deltas.removeFirstOrNull()) {
                        is Delta.Trace -> {
                            current.next.trace(delta.row, delta.sign); adjustGlobalTrace(delta.row, delta.sign); remaining--
                        }
                        is Delta.Note -> {
                            current.next.note(delta.row, delta.sign); adjustGlobalOwner(delta.row, delta.sign); remaining--
                            if (delta.sign > 0) noteShards[delta.row.id] = current.id else noteShards.remove(delta.row.id, current.id)
                        }
                        null -> {
                            current.state.detachSummaryObserver(current)
                            summaries[current.id] = current.next
                            work = null
                            if (current.invalidated) schedule(current.id)
                            else {
                                current.next.generation = current.state.currentGeneration()
                                current.next.archiveRevision = current.state.archiveRevision()
                                pending.remove(current.id)
                            }
                        }
                    }
                }
            }
        }
        return budget.coerceAtLeast(0) - remaining
    }

    private fun adjustGlobalTrace(trace: FootTrace, sign: Int) {
        if (!trace.surviving || CampaignSource.of(trace.sourcePlayerInternal) != null) return
        totalStrength += sign * trace.strength.toDouble()
        totalCount += sign
        strengths.adjust(trace.strength, sign.toLong())
    }
    private fun adjustGlobalOwner(note: TraceAnnotation, sign: Int) {
        if (note.hasEcho) owners.adjust(note.createdByInternal, sign)
    }
}

private fun <K> MutableMap<K, Long>.adjust(key: K, delta: Long) {
    val count = (this[key] ?: 0L) + delta
    if (count == 0L) remove(key) else this[key] = count
}
private fun <K> MutableMap<K, Int>.adjust(key: K, delta: Int) {
    val count = (this[key] ?: 0) + delta
    if (count == 0) remove(key) else this[key] = count
}
