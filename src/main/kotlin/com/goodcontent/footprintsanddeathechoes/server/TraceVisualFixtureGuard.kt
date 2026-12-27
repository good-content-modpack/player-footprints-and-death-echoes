package com.goodcontent.footprintsanddeathechoes.server

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.storage.LevelResource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** A visual launch flag by itself cannot authorize destructive fixture commands or login seeding. */
internal object TraceVisualFixtureGuard {
    private val attemptName = Regex("attempt-[A-Za-z0-9]{10}")

    fun allows(level: ServerLevel): Boolean =
        java.lang.Boolean.getBoolean("traces.visualValidation") && level.dimension() == Level.OVERWORLD &&
            owns(level.server.getWorldPath(LevelResource.ROOT), System.getProperty("traces.visualFixtureRun"))

    internal fun owns(world: Path, configuredRun: String?): Boolean {
        if (configuredRun.isNullOrBlank()) return false
        try {
            val run = Path.of(configuredRun)
            val attempt = run.parent ?: return false
            if (!run.isAbsolute || run.normalize() != run || run.fileName.toString() != "run" ||
                !attemptName.matches(attempt.fileName.toString()) || attempt.parent?.fileName?.toString() != "visual-validation" ||
                run.toRealPath() != run) return false
            val expectedWorld = run.resolve("saves/Traces Visual")
            if (world.toAbsolutePath().normalize() != expectedWorld || world.toRealPath() != expectedWorld ||
                !Files.isDirectory(world, LinkOption.NOFOLLOW_LINKS)) return false
            val marker = expectedWorld.resolve(".traces-disposable-fixture")
            if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false
            val receipt = "traces-visual-fixture-v1\n${attempt.fileName}\n".toByteArray(Charsets.UTF_8)
            return Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS).use {
                it.readNBytes(receipt.size + 1).contentEquals(receipt)
            }
        } catch (_: IOException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
    }
}
