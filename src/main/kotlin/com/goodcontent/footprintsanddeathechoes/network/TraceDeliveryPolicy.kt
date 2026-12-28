package com.goodcontent.footprintsanddeathechoes.network

internal enum class StreamSend { DELIVERED, WAIT, UNENCODABLE }

internal class TraceWorkTurn {
    private var preferTiles = true
    fun tilesFirst(metadataPending: Boolean, tilesPending: Boolean): Boolean =
        tilesPending && (!metadataPending || preferTiles)

    // A player who did not get the shared budget keeps their place, even if the server rotates players.
    fun charged(tilesFirst: Boolean) { preferTiles = !tilesFirst }
}

internal fun <T> leavingTraceTiles(wanted: Set<T>, pendingEvictions: Set<T>, vararg remembered: Set<T>): Set<T> =
    remembered.asSequence().flatMap { it.asSequence() }.filter { it !in wanted && it !in pendingEvictions }.toSet()

/** Retry failures independently of a fresh sweep; an unavailable item cannot keep a sweep open. */
internal class TraceTileRetryQueue<K> {
    private val delayed = mutableMapOf<K, Long>()
    private val due = java.util.TreeMap<Long, LinkedHashSet<K>>()
    private var preferRetry = false
    private fun remove(tile: K) {
        val tick = delayed.remove(tile) ?: return
        due[tick]?.let { if (it.remove(tile) && it.isEmpty()) due.remove(tick) }
    }
    fun retain(wanted: Set<K>) { delayed.keys.filterNot { it in wanted }.forEach(::remove) }
    fun waiting(tile: K) = delayed.containsKey(tile)

    fun defer(tile: K, tick: Long) {
        if (delayed.putIfAbsent(tile, tick) == null) due.getOrPut(tick) { linkedSetOf() }.add(tile)
    }

    fun hasDue(now: Long) = due.firstEntry()?.key?.let { it <= now } == true
    fun next(ordinary: ArrayDeque<K>, now: Long): K? {
        if (ordinary.isEmpty() || (preferRetry && hasDue(now))) {
            preferRetry = false
            return takeDue(now)
        }
        preferRetry = true
        return ordinary.removeFirst()
    }

    private fun takeDue(now: Long): K? {
        val first = due.firstEntry()?.takeIf { it.key <= now } ?: return null
        val tile = first.value.first()
        remove(tile)
        return tile
    }
}

internal const val TRACE_PAGE_RESERVATION_BYTES = 208L * 1024L
internal fun traceMetadataReservation(radius: Int, notes: Int): Long =
    (2L * radius + 1L) * (2L * radius + 1L) * 64L + notes * 1024L

internal fun traceMetadataCapacity(radius: Int, requested: Int, pinLimit: Long): Int {
    val available = pinLimit - TRACE_PAGE_RESERVATION_BYTES - traceMetadataReservation(radius, 0)
    return if (available < 1024L) 0 else minOf(requested.toLong(), available / 1024L).toInt()
}

internal fun metadataBlockedTooLong(now: Long, since: Long?, anchorMoved: Boolean): Boolean =
    since != null && now - since >= (if (anchorMoved) 20L else 120L)
