package com.goodcontent.footprintsanddeathechoes

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelResource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.UUID

/** Nonshipping mutation gate. Java flags alone never authorize seeding or op. */
internal object ObservationFixtureGuard {
    fun allows(level: ServerLevel): Boolean {
        val server = level.server
        if (!server.isDedicatedServer || server.usesAuthentication() || server.localIp != "127.0.0.1" ||
            level.dimension() != Level.OVERWORLD || !java.lang.Boolean.getBoolean("traces.observationFixture") ||
            System.getenv("TRACES_OBSERVATION_RESTART") == "true") return false
        val worldName = if (java.lang.Boolean.getBoolean("traces.observationTwoClients")) "world" else "observation-fixture"
        return owns(System.getProperty("traces.observationFixtureRoot"), Path.of("").toAbsolutePath(),
            server.getWorldPath(LevelResource.ROOT), worldName, server.port)
    }

    fun owns(configuredRoot: String?, cwd: Path, world: Path, worldName: String, port: Int): Boolean {
        if (configuredRoot.isNullOrBlank() || port !in 1..65535 || worldName !in setOf("world", "observation-fixture")) return false
        return try {
            val root = Path.of(configuredRoot)
            val attempt = root.parent ?: return false
            val owner = attempt.fileName?.toString() ?: return false
            if (!root.isAbsolute || root.normalize() != root || root.fileName.toString() != "native" ||
                attempt.parent?.endsWith(Path.of("build", "qualification", "attempts")) != true ||
                UUID.fromString(owner).toString() != owner || root.toRealPath() != root) return false
            val serverDir = root.resolve("server")
            val expectedWorld = serverDir.resolve(worldName)
            if (cwd != serverDir || cwd.toRealPath() != serverDir || world.toAbsolutePath().normalize() != expectedWorld ||
                world.toRealPath() != expectedWorld || !Files.isDirectory(world, LinkOption.NOFOLLOW_LINKS)) return false
            val marker = serverDir.resolve(".traces-observation-fixture")
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false
            val receipt = "traces-observation-v1\n$owner\n$worldName\n$port\n".toByteArray(Charsets.UTF_8)
            Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(receipt.size + 1).contentEquals(receipt) }
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
