package com.goodcontent.footprintsanddeathechoes

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ObservationFixtureGuardTest {
    @TempDir lateinit var directory: Path

    @Test fun onlyThePreparedDedicatedRunAndExactWorldPassTheMutationGate() {
        val attempt = "00000000-0000-0000-0000-000000000042"
        val root = directory.resolve("build/qualification/attempts/$attempt/native")
        val server = root.resolve("server")
        val world = Files.createDirectories(server.resolve("world"))
        val other = Files.createDirectories(directory.resolve("ordinary/world"))
        val otherState = Files.writeString(other.resolve("level.dat"), "not this fixture")
        val marker = server.resolve(".traces-observation-fixture")
        val receipt = "traces-observation-v1\n$attempt\nworld\n25585\n"
        assertFalse(ObservationFixtureGuard.owns(root.toString(), server, world, "world", 25585))
        Files.writeString(marker, receipt)
        assertTrue(ObservationFixtureGuard.owns(root.toString(), server, world, "world", 25585))
        assertFalse(ObservationFixtureGuard.owns(null, server, world, "world", 25585))
        assertFalse(ObservationFixtureGuard.owns(root.toString(), other.parent, other, "world", 25585))
        assertFalse(ObservationFixtureGuard.owns(root.toString(), server, world, "world", 25586))
        Files.delete(marker)
        val externalMarker = Files.writeString(other.resolve("marker"), receipt)
        Files.createSymbolicLink(marker, externalMarker)
        assertFalse(ObservationFixtureGuard.owns(root.toString(), server, world, "world", 25585))
        assertEquals("not this fixture", Files.readString(otherState))
    }
}
