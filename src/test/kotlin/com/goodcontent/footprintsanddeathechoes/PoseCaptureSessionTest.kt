package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.death.PoseCaptureSession
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PoseCaptureSessionTest {
    @Test fun logoutWithoutRenderCannotCarryPoseOrSelectedGestureIntoSameProfileReconnect() {
        val session = PoseCaptureSession<Int>(2) { fail(it) }
        val connection = Any()
        val level = Any()
        val actor = Any()
        var failures = 0
        session.observe(connection, level, actor, true)
        session.beginSelection({ fail("old capture completed") }, { failures++ })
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
        session.beginSelection({ fail("death completed a selected gesture") }, { failures++ })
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
        session.beginSelection({ fail("selected gesture crossed worlds") }, {
            session.beginSelection({ frames = it }, { fail("replacement interrupted") })
        })
        session.sample(1) { 100 }
        session.observe(connection, Any(), actor, true)
        session.sample(1) { 4 }
        session.sample(2) { 5 }
        assertEquals(listOf(4, 5), frames)
    }
}
