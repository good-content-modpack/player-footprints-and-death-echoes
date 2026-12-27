package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.server.TraceVisualFixtureGuard
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class VisualFixtureGuardTest {
    @TempDir lateinit var directory: Path

    @Test fun onlyExactPreparedAttemptWorldCanAuthorizeMutations() {
        val run = directory.resolve("visual-validation/attempt-aBcDe12345/run")
        val world = Files.createDirectories(run.resolve("saves/Traces Visual"))
        val marker = world.resolve(".traces-disposable-fixture")
        val receipt = "traces-visual-fixture-v1\nattempt-aBcDe12345\n"
        val other = Files.createDirectories(directory.resolve("personal/Traces Visual"))
        val personalState = Files.writeString(other.resolve("level.dat"), "prior-world-state")
        Files.writeString(other.resolve(marker.fileName), receipt)
        assertFalse(TraceVisualFixtureGuard.owns(world, null))
        assertFalse(TraceVisualFixtureGuard.owns(world, run.toString()))
        Files.writeString(marker, receipt + "different receipt tail")
        assertFalse(TraceVisualFixtureGuard.owns(world, run.toString()))
        Files.writeString(marker, receipt)
        assertTrue(TraceVisualFixtureGuard.owns(world, run.toString()))
        assertFalse(TraceVisualFixtureGuard.owns(other, run.toString()))
        assertFalse(TraceVisualFixtureGuard.owns(world, run.resolve("../run").toString()))
        Files.delete(marker)
        Files.createSymbolicLink(marker, other.resolve(marker.fileName))
        assertFalse(TraceVisualFixtureGuard.owns(world, run.toString()))
        assertEquals("prior-world-state", Files.readString(personalState))
    }
}
