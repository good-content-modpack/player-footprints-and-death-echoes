package com.goodcontent.footprintsanddeathechoes

import java.io.File
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// GameTest is a separate compilation. Its executable fake-scheduler controls run
// inside note_03; guard their wiring and the independent wall deadline here.
class DuplicateNotePollSourceTest {
    private val probe = File("src/gametest/kotlin/com/goodcontent/footprintsanddeathechoes/TraceGametestProbe.kt").readText()

    @Test fun duplicateProbeRetainsNativeControlsAndManagerHandoff() {
        val owner = probe.substringAfter("fun annotationOwnershipAndRevisionAreEnforced(").substringBefore("@GameTest")
        assertTrue(owner.contains("verifyDuplicatePollOwnership()"))
        assertTrue(owner.contains("onceOnServerThread(storage::close)"))
        assertTrue(owner.contains("ArchivePoll(helper, storage, close)"))
        assertTrue(owner.contains("checkDuplicate(close, pacing::nextTick"))
        assertTrue(owner.contains("finally { close() }"))
        assertTrue(probe.contains("ArchivePoll(helper, storage) {}"), "runtime traffic storage must remain borrowed")
    }

    @Test fun deadlineRemainsIndependentOfPollExhaustion() {
        val pacing = probe.substringAfter("private class ArchivePoll(").substringBefore("private fun awaitNote(")
        assertTrue(pacing.contains("helper.runAfterDelay(1L)"))
        assertTrue(pacing.contains("System.nanoTime() - started > 9_000_000_000L"))
        assertTrue(pacing.contains("finally { onTimeout() }"))
        assertTrue(pacing.contains("helper.fail(\"archive poll exceeded nine seconds:"))
    }
}
