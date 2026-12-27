package com.goodcontent.footprintsanddeathechoes.client.death

import com.goodcontent.footprintsanddeathechoes.echo.RollingPoseBuffer

/** Client-thread state; identity is the actual connection, level and player instance, not profile UUID. */
internal class PoseCaptureSession<T>(private val capacity: Int, private val callbackError: (RuntimeException) -> Unit) {
    private class Owner(val connection: Any, val level: Any, val player: Any)
    private class Selection<T>(val frames: MutableList<T>, val done: (List<T>) -> Unit, val fail: (Throwable) -> Unit)
    private var owner: Owner? = null
    private var alive = false
    private var deathConsumed = false
    private var lastSample = Long.MIN_VALUE
    private val rolling = RollingPoseBuffer<T>(capacity)
    private var selected: Selection<T>? = null

    fun observe(connection: Any?, level: Any?, player: Any?, alive: Boolean): Boolean {
        val current = owner
        val present = connection != null && level != null && player != null
        val same = if (present) current?.connection === connection && current?.level === level && current?.player === player else current == null
        if (!same) deathConsumed = false
        this.alive = present && alive && !deathConsumed
        if (!same) {
            owner = if (present) Owner(checkNotNull(connection), checkNotNull(level), checkNotNull(player)) else null
            rolling.clear()
            lastSample = Long.MIN_VALUE
            interruptSelection()
        } else if (!this.alive) {
            // Keep the previous-life rolling evidence until the server confirms or the actor is replaced.
            interruptSelection()
        }
        return present
    }

    fun sample(gameTime: Long, capture: () -> T?) {
        if (!alive || gameTime == lastSample) return
        lastSample = gameTime
        val frame = capture() ?: return
        rolling.add(frame)
        val pending = selected ?: return
        pending.frames += frame
        if (pending.frames.size == capacity) {
            selected = null
            notify { pending.done(pending.frames.toList()) }
        }
    }

    fun beginSelection(done: (List<T>) -> Unit, failed: (Throwable) -> Unit) {
        require(alive && owner != null) { "gesture capture requires a living connected player" }
        require(selected == null) { "another gesture capture is already running" }
        selected = Selection(mutableListOf(), done, failed)
    }

    fun consumeDeath(): List<T> {
        val snapshot = rolling.snapshot()
        rolling.clear()
        deathConsumed = true
        alive = false
        interruptSelection()
        return snapshot
    }

    fun snapshot(): List<T> = rolling.snapshot()
    val size: Int get() = rolling.size

    private fun interruptSelection() {
        val pending = selected ?: return
        selected = null
        notify { pending.fail(IllegalStateException("gesture capture was interrupted by death or a changed session")) }
    }

    private inline fun notify(run: () -> Unit) {
        try { run() } catch (error: RuntimeException) { callbackError(error) }
    }
}
