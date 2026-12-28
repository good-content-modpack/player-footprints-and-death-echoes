package com.goodcontent.footprintsanddeathechoes.logic

/** Server-thread work only. Retry observes each queued event at most once per pass. */
internal class PendingFluidWash<T>(private val limit: Int) {
    enum class Result { COMPLETE, UNAVAILABLE }
    private data class Entry<T>(val at: Long, val payload: T)
    private val queue = ArrayDeque<Entry<T>>()

    fun offer(at: Long, payload: T): Boolean {
        if (queue.size >= limit) return false
        queue.addLast(Entry(at, payload))
        return true
    }

    data class Slice(val attempts: Int, val expired: Int)

    fun tick(now: Long, attempts: Int, retryTicks: Long, apply: (Long, T) -> Result): Slice {
        var expired = 0
        val visits = minOf(attempts, queue.size).coerceAtLeast(0)
        repeat(visits) {
            val entry = queue.removeFirst()
            if (now - entry.at !in 0L..retryTicks) expired++
            else if (apply(entry.at, entry.payload) == Result.UNAVAILABLE) queue.addLast(entry)
        }
        return Slice(visits, expired)
    }
}
