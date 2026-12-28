package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import java.util.TreeMap
import java.util.UUID

internal val summaryTileOrder = compareBy<TraceTileId>({ it.chunkX }, { it.chunkZ })
internal data class SummaryRowPosition(val tile: TraceTileId, val ordinal: Long) : Comparable<SummaryRowPosition> {
    override fun compareTo(other: SummaryRowPosition): Int = summaryTileOrder.compare(tile, other.tile).let {
        if (it != 0) it else ordinal.compareTo(other.ordinal)
    }
}

/** One row or one skipped post-horizon tile costs a visit. Never keeps a mutable iterator between ticks. */
internal fun nextSummaryRow(tiles: TreeMap<TraceTileId, TreeMap<Long, UUID>>, after: SummaryRowPosition?,
                            horizon: Long): Pair<SummaryRowPosition, UUID?>? {
    if (after != null) {
        val same = tiles[after.tile]?.higherEntry(after.ordinal)
        if (same != null && same.key <= horizon) return SummaryRowPosition(after.tile, same.key) to same.value
    }
    val next = (if (after == null) tiles.firstEntry() else tiles.higherEntry(after.tile)) ?: return null
    val first = next.value.firstEntry() ?: error("Empty summary tile index")
    return if (first.key <= horizon) SummaryRowPosition(next.key, first.key) to first.value
    else SummaryRowPosition(next.key, Long.MAX_VALUE) to null
}

internal interface SummaryMutationObserver {
    fun trace(trace: FootTrace, position: SummaryRowPosition, sign: Int)
    fun note(note: TraceAnnotation, position: SummaryRowPosition, sign: Int)
}
