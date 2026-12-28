package com.goodcontent.footprintsanddeathechoes.client

/** Reuse resolved geometry while source rows and the periodically sampled terrain are unchanged. */
internal class ObservedTerrainGeometry<T, G>(private val interval: Long = 5L) {
    private var source: List<T>? = null
    private var geometry: G? = null
    private var terrain = 0L
    private var sampledAt = Long.MIN_VALUE

    fun get(rows: List<T>, now: Long, fingerprint: () -> Long, resolve: () -> G): G {
        val changed = source != rows
        if (changed || now < sampledAt || sampledAt == Long.MIN_VALUE || now - sampledAt >= interval) {
            val next = fingerprint()
            if (changed || next != terrain || geometry == null) geometry = resolve()
            source = rows.toList()
            terrain = next
            sampledAt = now
        }
        return checkNotNull(geometry)
    }
}
