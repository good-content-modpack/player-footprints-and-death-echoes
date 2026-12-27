package com.goodcontent.footprintsanddeathechoes.storage

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.storage.LevelResource
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Persistent, append-only arena duel traces used by integrations such as Arena Challenges. */
object ArenaDuelArchiveApi {
    private const val ROOT = "data/footprints_and_death_echoes/arena_duels"
    private const val NAME_WIDTH = 20

    @JvmStatic
    @Synchronized
    fun append(level: ServerLevel, arenaId: String, encodedTrace: ByteArray): Int {
        require(arenaId.isNotBlank()) { "arena id must not be blank" }
        require(encodedTrace.isNotEmpty()) { "arena trace must not be empty" }
        return appendAt(directory(level, arenaId), encodedTrace)
    }

    @Synchronized
    internal fun appendAt(directory: Path, encodedTrace: ByteArray): Int {
        Files.createDirectories(directory)
        val index = slotCount(directory)
        if (index == Int.MAX_VALUE) throw IOException("Arena duel archive ID space is exhausted")
        val target = directory.resolve(filename(index))
        val temporary = Files.createTempFile(directory, ".arena-duel-", ".pending")
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(encodedTrace)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            // Atomic move's treatment of an existing destination is provider-specific;
            // a completed file is instead published atomically without clobbering any ID.
            Files.createLink(target, temporary)
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
            return index
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    /** Exclusive upper bound on replay IDs. For a sparse archive, get() may return null for a slot. */
    @JvmStatic
    fun count(level: ServerLevel, arenaId: String): Int = slotCount(directory(level, arenaId))

    internal fun slotCount(directory: Path): Int = (slots(directory).keys.maxOrNull() ?: -1) + 1

    @JvmStatic
    fun get(level: ServerLevel, arenaId: String, index: Int): ByteArray? = getAt(directory(level, arenaId), index)

    internal fun getAt(directory: Path, index: Int): ByteArray? {
        if (index < 0) return null
        val canonical = directory.resolve(filename(index))
        val path = if (TraceArchive.regularFileExists(canonical)) canonical else slots(directory)[index] ?: return null
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readAllBytes() }
    }

    private fun filename(index: Int): String = index.toString().padStart(NAME_WIDTH, '0') + ".nbt"

    private fun slots(directory: Path): Map<Int, Path> {
        val attributes = try { Files.readAttributes(directory, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return emptyMap() }
        if (!attributes.isDirectory) throw IOException("Arena duel archive is not a directory: $directory")
        val indices = mutableMapOf<Int, Path>()
        Files.list(directory).use { entries ->
            entries.forEach { file ->
                val name = file.fileName.toString()
                if (!name.endsWith(".nbt") || name.length != NAME_WIDTH + 4) return@forEach
                // Previous builds used the JVM default locale for digits. Discover their
                // exact allocated IDs without renaming or reusing the localized files.
                val digits = name.take(NAME_WIDTH).map { Character.digit(it, 10) }
                if (digits.any { it < 0 }) return@forEach
                val index = digits.joinToString("").toIntOrNull()?.takeIf { it < Int.MAX_VALUE }
                    ?: throw IOException("Invalid arena duel archive index: $file")
                if (!TraceArchive.regularFileExists(file)) throw IOException("Arena duel archive changed during discovery: $file")
                if (indices.putIfAbsent(index, file) != null) throw IOException("Ambiguous arena duel archive index $index")
            }
        }
        return indices
    }

    private fun directory(level: ServerLevel, arenaId: String): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest(arenaId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val dimension = level.dimension().location()
        return level.server.getWorldPath(LevelResource.ROOT).resolve(ROOT)
            .resolve(dimension.namespace).resolve(dimension.path).resolve(digest)
    }
}
