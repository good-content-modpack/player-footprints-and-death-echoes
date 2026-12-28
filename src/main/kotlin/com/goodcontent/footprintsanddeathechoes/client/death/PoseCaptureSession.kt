package com.goodcontent.footprintsanddeathechoes.client.death

import com.goodcontent.footprintsanddeathechoes.echo.RollingPoseBuffer

/** Client-thread state; identity is the actual connection, level and player instance, not profile UUID. */
internal class PoseCaptureSession<T : Any>(private val capacity: Int, private val callbackError: (RuntimeException) -> Unit) {
    private class Owner(val connection: Any, val level: Any, val player: Any)
    private class Selection<T>(val startedAt: Long, val frames: MutableList<T>, val done: (List<T>) -> Unit, val fail: (Throwable) -> Unit) {
        var clientTicks = 0
    }
    private var owner: Owner? = null
    private var alive = false
    private var deathConsumed = false
    private var lastSample = Long.MIN_VALUE
    private var lastFrame: T? = null
    private var attemptTick = Long.MIN_VALUE
    private var attempts = 0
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
            clearFrames()
            interruptSelection()
        } else if (!this.alive) {
            // Keep the previous-life rolling evidence until the server confirms or the actor is replaced.
            interruptSelection()
        }
        return present
    }

    fun advanceClock(gameTime: Long) {
        if (lastSample != Long.MIN_VALUE && (gameTime < lastSample || gameTime - lastSample >= capacity)) {
            clearFrames()
            if (selected?.frames?.isNotEmpty() == true) interruptSelection("gesture capture lost its sampling window")
        }
        val pending = selected ?: return
        if (gameTime < pending.startedAt || gameTime - pending.startedAt >= capacity + 20L) {
            interruptSelection("gesture capture did not receive enough render samples before its deadline")
        }
    }

    fun tick(gameTime: Long) {
        advanceClock(gameTime)
        val pending = selected ?: return
        if (++pending.clientTicks >= capacity + 20) interruptSelection("gesture capture timed out waiting for rendered poses")
    }

    fun sample(gameTime: Long, capture: () -> T?) {
        advanceClock(gameTime)
        if (!alive || gameTime == lastSample) return
        if (gameTime != attemptTick) { attemptTick = gameTime; attempts = 0 }
        if (attempts >= 2) return
        attempts++
        val frame = capture() ?: return
        val previous = lastFrame
        val missing = if (previous != null) (gameTime - lastSample - 1L).coerceIn(0L, capacity.toLong()).toInt() else 0
        if (previous != null) repeat(missing) { rolling.add(previous) }
        rolling.add(frame)
        lastSample = gameTime
        lastFrame = frame
        val pending = selected ?: return
        if (previous != null && pending.frames.isNotEmpty()) {
            repeat(minOf(missing, capacity - pending.frames.size)) { pending.frames += previous }
        }
        if (pending.frames.size < capacity) pending.frames += frame
        if (pending.frames.size == capacity) {
            selected = null
            notify { pending.done(pending.frames.toList()) }
        }
    }

    fun beginSelection(gameTime: Long, done: (List<T>) -> Unit, failed: (Throwable) -> Unit, start: () -> Unit = {}) {
        require(alive && owner != null) { "gesture capture requires a living connected player" }
        require(selected == null) { "another gesture capture is already running" }
        val reserved = Selection(gameTime, mutableListOf(), done, failed)
        selected = reserved
        var started = false
        try {
            start()
            started = true
        } finally {
            if (!started && selected === reserved) selected = null
        }
    }

    fun consumeDeath(): List<T> {
        val snapshot = rolling.snapshot()
        clearFrames()
        deathConsumed = true
        alive = false
        interruptSelection()
        return snapshot
    }

    fun snapshot(): List<T> = rolling.snapshot()
    val size: Int get() = rolling.size

    private fun clearFrames() {
        rolling.clear()
        lastSample = Long.MIN_VALUE
        lastFrame = null
        attemptTick = Long.MIN_VALUE
        attempts = 0
    }

    private fun interruptSelection(reason: String = "gesture capture was interrupted by death or a changed session") {
        val pending = selected ?: return
        selected = null
        notify { pending.fail(IllegalStateException(reason)) }
    }

    private inline fun notify(run: () -> Unit) {
        try { run() } catch (error: RuntimeException) { callbackError(error) }
    }
}
