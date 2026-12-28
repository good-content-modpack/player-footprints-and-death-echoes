package com.goodcontent.footprintsanddeathechoes.client

import java.util.UUID

/** Owner-thread LRU; fallback is not a successful offline skin lookup. */
internal class TraceSkinCache<T : Any>(private val capacity: Int = 256, private val retryMillis: Long = 15_000L) {
    private class Entry<T>(val requestedAt: Long, val fallback: T, var resolved: T? = null)
    init { require(capacity > 0 && retryMillis > 0) }
    private val values = LinkedHashMap<UUID, Entry<T>>(capacity)

    fun getOrRequest(id: UUID, fallback: T, now: Long = System.nanoTime() / 1_000_000L,
                     live: T? = null, request: ((T) -> Unit) -> Unit): T {
        if (live != null) return live
        val prior = values.remove(id)
        if (prior != null) values[id] = prior // Promote an actual access, not an obsolete callback.
        prior?.resolved?.let { return it }
        if (prior != null && now - prior.requestedAt < retryMillis) return prior.fallback
        if (prior == null && values.size >= capacity) values.remove(values.keys.first())
        val pending = Entry(now, fallback)
        values[id] = pending
        request { resolved ->
            // An eviction, retry, or lifecycle reset invalidates only this request identity.
            if (values[id] === pending) pending.resolved = resolved
        }
        return pending.resolved ?: pending.fallback
    }

    fun clear() { values.clear() }
}
