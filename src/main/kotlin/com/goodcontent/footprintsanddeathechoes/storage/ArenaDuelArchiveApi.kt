package com.goodcontent.footprintsanddeathechoes.storage

import net.minecraft.server.MinecraftServer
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
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/** Persistent, append-only arena duel traces used by integrations such as Arena Challenges. */
object ArenaDuelArchiveApi {
    private const val ROOT = "data/footprints_and_death_echoes/arena_duels"
    private const val NAME_WIDTH = 20
    private const val MAX_CACHED_ARCHIVES = 64
    private val log = org.slf4j.LoggerFactory.getLogger(ArenaDuelArchiveApi::class.java)
    private data class Stamp(val key: Any?, val modified: FileTime, val created: FileTime)
    private data class Index(val stamp: Stamp, val next: Int, val localized: Map<Int, Path>)
    private val indices = LinkedHashMap<Path, Index>(16, .75f, true)

    @JvmStatic
    @Synchronized
    fun append(level: ServerLevel, arenaId: String, encodedTrace: ByteArray): Int {
        require(arenaId.isNotBlank()) { "arena id must not be blank" }
        require(encodedTrace.isNotEmpty()) { "arena trace must not be empty" }
        return appendAt(directory(level, arenaId), encodedTrace)
    }

    @Synchronized
    internal fun appendAt(rawDirectory: Path, encodedTrace: ByteArray, beforeInstall: () -> Unit = {},
                          onDiscovery: () -> Unit = {}): Int {
        require(encodedTrace.isNotEmpty()) { "arena trace must not be empty" }
        val directory = rawDirectory.toAbsolutePath().normalize()
        Files.createDirectories(directory)
        val archive = index(directory, onDiscovery) ?: throw IOException("Arena duel archive disappeared")
        TraceArchive.forceDirectory(directory)
        val index = archive.next
        if (index == Int.MAX_VALUE) throw IOException("Arena duel archive ID space is exhausted")
        val target = directory.resolve(filename(index))
        val temporary = Files.createTempFile(directory, ".arena-duel-", ".pending")
        var failure: Throwable? = null
        var cleaned = false
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
                val data = ByteBuffer.wrap(encodedTrace)
                while (data.hasRemaining()) channel.write(data)
                channel.force(true)
            }
            // Atomic move's treatment of an existing destination is provider-specific;
            // a completed file is instead published atomically without clobbering any ID.
            beforeInstall()
            Files.createLink(target, temporary)
            TraceArchive.forceDirectory(directory)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            indices.remove(directory)
            try { Files.deleteIfExists(temporary); cleaned = true }
            catch (cleanup: Exception) {
                failure?.addSuppressed(cleanup)
                log.warn("Could not remove owned arena duel temporary file {}", temporary, cleanup)
            }
        }
        // Advance only after publication and the directory barrier; if cleanup or a
        // later stamp read fails, rediscover instead of masking an already durable append.
        if (cleaned) {
            try { stamp(directory)?.let { saveIndex(directory, Index(it, index + 1, archive.localized)) } }
            catch (error: Exception) { log.debug("Arena duel index will be rediscovered: {}", directory, error) }
        }
        return index
    }

    /** Exclusive upper bound on replay IDs. For a sparse archive, get() may return null for a slot. */
    @JvmStatic
    fun count(level: ServerLevel, arenaId: String): Int = slotCount(directory(level, arenaId))

    @Synchronized
    internal fun slotCount(directory: Path, onDiscovery: () -> Unit = {}): Int =
        index(directory.toAbsolutePath().normalize(), onDiscovery)?.next ?: 0

    @JvmStatic
    fun get(level: ServerLevel, arenaId: String, index: Int): ByteArray? = getAt(directory(level, arenaId), index)

    @Synchronized
    internal fun getAt(rawDirectory: Path, id: Int): ByteArray? {
        if (id < 0) return null
        val directory = rawDirectory.toAbsolutePath().normalize()
        val archive = index(directory) ?: return null
        if (id >= archive.next) return null
        val path = archive.localized[id] ?: directory.resolve(filename(id))
        if (!TraceArchive.regularFileExists(path)) return null
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readAllBytes() }
    }

    @Synchronized
    internal fun retire(server: MinecraftServer) = invalidate(server.getWorldPath(LevelResource.ROOT).resolve(ROOT))

    @Synchronized
    internal fun invalidate(root: Path) {
        val normalized = root.toAbsolutePath().normalize()
        indices.keys.removeIf { it.startsWith(normalized) }
    }

    private fun filename(index: Int): String = index.toString().padStart(NAME_WIDTH, '0') + ".nbt"

    private fun stamp(directory: Path): Stamp? {
        val attributes = try { Files.readAttributes(directory, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return null }
        if (!attributes.isDirectory) throw IOException("Arena duel archive is not a directory: $directory")
        return Stamp(attributes.fileKey(), attributes.lastModifiedTime(), attributes.creationTime())
    }

    private fun saveIndex(directory: Path, index: Index) {
        // Localized aliases require a fresh uniqueness check: an externally restored
        // canonical twin can appear within the provider's timestamp granularity.
        if (index.stamp.key == null || index.localized.isNotEmpty()) return
        indices[directory] = index
        if (indices.size > MAX_CACHED_ARCHIVES) indices.remove(indices.keys.first())
    }

    private fun index(directory: Path, onDiscovery: () -> Unit = {}): Index? {
        val before = stamp(directory)
        if (before == null) { indices.remove(directory); return null }
        indices[directory]?.takeIf { it.stamp == before }?.let { return it }
        indices.remove(directory)
        onDiscovery()
        val slots = mutableMapOf<Int, Path>()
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
                if (slots.putIfAbsent(index, file) != null) throw IOException("Ambiguous arena duel archive index $index")
            }
        }
        if (before != stamp(directory)) throw IOException("Arena duel archive changed during discovery: $directory")
        return Index(before, (slots.keys.maxOrNull() ?: -1) + 1, slots.filter { (id, path) -> path.fileName.toString() != filename(id) })
            .also { saveIndex(directory, it) }
    }

    private fun directory(level: ServerLevel, arenaId: String): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest(arenaId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val dimension = level.dimension().location()
        return level.server.getWorldPath(LevelResource.ROOT).resolve(ROOT)
            .resolve(dimension.namespace).resolve(dimension.path).resolve(digest)
    }
}
