package com.goodcontent.footprintsanddeathechoes.logic

internal fun <T : Any> canResumeErosion(authority: java.lang.ref.WeakReference<T>, current: T): Boolean =
    authority.get() === current

/** Visits each member at most once per pass, including failed loaded-chunk lookups. */
internal class LoadedErosionSweep<K>(order: Comparator<K>) {
    private val loaded = java.util.TreeSet(order)
    private var last: K? = null
    fun add(key: K) { loaded.add(key) }
    fun remove(key: K) { loaded.remove(key) }

    fun run(allowance: Int, maximumChunks: Int, inspect: (K, Int) -> Int): Int {
        var visited = 0
        repeat(minOf(maximumChunks, loaded.size)) {
            if (visited >= allowance || loaded.isEmpty()) return visited
            val key = last?.let(loaded::higher) ?: loaded.first()
            last = key
            visited++ // Admission precedes any lookup, including stale entries.
            val remaining = allowance - visited
            val records = inspect(key, remaining)
            check(records in 0..remaining)
            visited += records
        }
        return visited
    }
}
