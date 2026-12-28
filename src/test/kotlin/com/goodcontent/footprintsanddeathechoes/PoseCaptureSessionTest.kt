package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.death.PoseCaptureSession
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PoseCaptureSessionTest {
    @Test fun skippedRenderTicksAreResampledWithoutExtendingTheGestureDuration() {
        val session = PoseCaptureSession<Int>(5) { fail(it) }
        session.observe(Any(), Any(), Any(), true)
        var captured = emptyList<Int>()
        session.beginSelection(10, { captured = it }, { fail(it) })
        session.sample(10) { 1 }
        session.sample(12) { null }
        session.sample(12) { 2 } // a failed render did not claim this tick
        session.sample(12) { fail("already sampled") }
        session.sample(14) { 3 }
        assertEquals(listOf(1, 1, 2, 2, 3), captured)
        assertEquals(captured, session.snapshot())
    }

    @Test fun poseSelectionReservesBeforeTriggerAndReleasesOnBridgeFailure() {
        val session = PoseCaptureSession<Int>(1) { fail(it) }
        session.observe(Any(), Any(), Any(), true)
        val bridgeFailure = IllegalStateException("bridge failed")
        assertSame(bridgeFailure, assertThrows(IllegalStateException::class.java) {
            session.beginSelection(10, { fail("failed start appeared complete") }, { fail(it) }) { throw bridgeFailure }
        })
        val starts = mutableListOf<String>()
        val frames = mutableListOf<Int>()
        session.beginSelection(11, { frames.addAll(it) }, { fail(it) }) { starts += "first" }
        assertThrows(IllegalArgumentException::class.java) {
            session.beginSelection(11, { fail("busy capture completed") }, { fail(it) }) { starts += "second" }
        }
        session.sample(11) { 7 }
        assertEquals(listOf("first"), starts)
        assertEquals(listOf(7), frames)
    }

    @Test fun noRenderablePoseStillTimesOutWithoutGameTimeAdvancing() {
        val session = PoseCaptureSession<Int>(2) { fail(it) }
        session.observe(Any(), Any(), Any(), true)
        var failed = 0
        session.beginSelection(20, { fail("no poses received") }, { failed++ })
        repeat(21) { session.tick(20) }
        assertEquals(0, failed)
        repeat(4) { session.tick(20) }
        assertEquals(1, failed)
        var frames = emptyList<Int>()
        session.beginSelection(21, { frames = it }, { fail(it) })
        session.sample(21) { 1 }
        session.sample(22) { 2 }
        assertEquals(listOf(1, 2), frames)
    }
    @Test fun logoutWithoutRenderCannotCarryPoseOrSelectedGestureIntoSameProfileReconnect() {
        val session = PoseCaptureSession<Int>(2) { fail(it) }
        val connection = Any()
        val level = Any()
        val actor = Any()
        var failures = 0
        session.observe(connection, level, actor, true)
        session.beginSelection(10, { fail("old capture completed") }, { failures++ })
        session.sample(10) { 1 }
        session.observe(null, null, null, false)
        session.observe(connection, level, actor, true) // Even matching profile/dimension and no intervening render.
        assertEquals(1, failures)
        assertTrue(session.snapshot().isEmpty())
        session.sample(10) { 2 }
        assertEquals(listOf(2), session.snapshot())
    }

    @Test fun deathFailsGestureOnceButConsumesTheRollingPoseSeparately() {
        val session = PoseCaptureSession<Int>(3) { fail(it) }
        val connection = Any()
        val level = Any()
        val actor = Any()
        var failures = 0
        session.observe(connection, level, actor, true)
        session.beginSelection(30, { fail("death completed a selected gesture") }, { failures++ })
        session.sample(30) { 12 }
        session.observe(connection, level, actor, false)
        assertEquals(listOf(12), session.snapshot())
        assertEquals(1, failures)
        assertEquals(listOf(12), session.consumeDeath()) // Already detached even if the caller cannot encode/submit it.
        assertTrue(session.consumeDeath().isEmpty())
        assertEquals(1, failures)
        session.observe(connection, level, Any(), true)
        assertTrue(session.snapshot().isEmpty())
        session.sample(30) { 24 }
        assertEquals(listOf(24), session.snapshot())
    }

    @Test fun changedLevelDetachesTheOldCallbackBeforeAnIndependentNewCapture() {
        val session = PoseCaptureSession<Int>(2) { fail(it) }
        val connection = Any()
        val actor = Any()
        var frames = emptyList<Int>()
        session.observe(connection, Any(), actor, true)
        session.beginSelection(1, { fail("selected gesture crossed worlds") }, {
            session.beginSelection(1, { frames = it }, { fail("replacement interrupted") })
        })
        session.sample(1) { 100 }
        session.observe(connection, Any(), actor, true)
        session.sample(1) { 4 }
        session.sample(2) { 5 }
        assertEquals(listOf(4, 5), frames)
    }
}
