package com.goodcontent.footprintsanddeathechoes.client

/** The server's seen revision confirms delivery; a send alone cannot suppress transient retries forever. */
internal class ViewedRetryGate<K> {
    private data class Attempt(val count: Int, val at: Long)
    private val attempts = mutableMapOf<K, Attempt>()
    private var windowStart = Long.MIN_VALUE
    private var windowSends = 0

    fun admit(key: K, now: Long): Boolean {
        val previous = attempts[key]
        if (previous != null && (previous.count >= 3 || now - previous.at in 0L until 1_000L)) return false
        if (previous == null && attempts.size >= 4096) return false
        if (windowStart == Long.MIN_VALUE || now - windowStart !in 0L until 100L) {
            windowStart = now
            windowSends = 0
        }
        if (windowSends >= 8) return false
        windowSends++
        attempts[key] = Attempt((previous?.count ?: 0) + 1, now)
        return true
    }

    fun sent(key: K): Boolean = key in attempts
    fun suppresses(key: K, now: Long): Boolean = attempts[key]?.let { now - it.at in 0L until 1_000L } == true
    fun hasAttempts() = attempts.isNotEmpty()
    fun releaseOutside(nearby: Set<K>, now: Long) {
        attempts.entries.removeIf { (key, attempt) -> key !in nearby && now - attempt.at >= 1_000L }
    }
    fun retainUnseen(visible: Set<K>) { attempts.keys.retainAll(visible) }
    fun clear() { attempts.clear(); windowStart = Long.MIN_VALUE; windowSends = 0 }
}
