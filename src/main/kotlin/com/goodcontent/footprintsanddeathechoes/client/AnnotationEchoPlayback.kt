package com.goodcontent.footprintsanddeathechoes.client

import kotlin.random.Random

data class NotePlaybackState(
    var scheduledAt: Long = Long.MAX_VALUE,
    var cooldownUntil: Long = 0,
    var approachArmed: Boolean = true,
    var leftAt: Long = Long.MIN_VALUE,
)

class AnnotationEchoPlayback(private val random: Random = Random.Default) {
    private val states = mutableMapOf<String, NotePlaybackState>()

    fun onSightOpened(ids: Collection<String>, nowMillis: Long) {
        ids.forEach { id ->
            val state = states.getOrPut(id, ::NotePlaybackState)
            if (state.cooldownUntil <= nowMillis && state.scheduledAt == Long.MAX_VALUE) {
                state.scheduledAt = nowMillis + random.nextLong(750, 2_501)
            }
        }
    }

    fun onSightClosed() { states.values.forEach { it.scheduledAt = Long.MAX_VALUE } }

    fun due(id: String, nowMillis: Long, activeCount: Int, alreadyPlaying: Boolean = false): Boolean {
        val state = states[id] ?: return false
        if (alreadyPlaying || activeCount >= MAX_SIMULTANEOUS || state.scheduledAt == Long.MAX_VALUE || nowMillis < state.scheduledAt) return false
        return started(state, nowMillis)
    }

    fun observeOutside(id: String, nowMillis: Long) {
        val state = states[id] ?: return
        if (!state.approachArmed && state.leftAt == Long.MIN_VALUE) state.leftAt = nowMillis
    }

    fun approach(id: String, inside: Boolean, nowMillis: Long, activeCount: Int = 0, alreadyPlaying: Boolean = false): Boolean {
        if (!inside) { observeOutside(id, nowMillis); return false }
        val state = states.getOrPut(id, ::NotePlaybackState)
        if (state.leftAt != Long.MIN_VALUE && nowMillis - state.leftAt >= REARM_MILLIS) state.approachArmed = true
        state.leftAt = Long.MIN_VALUE
        if (!state.approachArmed) return false
        if (alreadyPlaying) { state.approachArmed = false; return false }
        if (activeCount >= MAX_SIMULTANEOUS) return false
        state.approachArmed = false
        return started(state, nowMillis)
    }

    private fun started(state: NotePlaybackState, nowMillis: Long): Boolean {
        state.scheduledAt = Long.MAX_VALUE
        state.cooldownUntil = nowMillis + random.nextLong(25_000, 40_001)
        return true
    }

    fun invalidate(id: String) { states.remove(id) }
    fun retain(ids: Set<String>) { states.keys.retainAll(ids) }

    companion object {
        const val MAX_SIMULTANEOUS = 3
        const val APPROACH_RADIUS = 1.25
        const val MAX_DISTANCE = 18.0
        const val REARM_MILLIS = 10_000L
    }
}
