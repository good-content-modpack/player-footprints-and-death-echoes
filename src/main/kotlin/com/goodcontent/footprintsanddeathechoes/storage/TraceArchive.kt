package com.goodcontent.footprintsanddeathechoes.storage

import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.UTFDataFormatException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.CRC32

/** One checkpoint plus bounded field patches. A manifest is the sole publication point. */
internal object TraceArchive {
    private const val MANIFEST_MAGIC = 0x54524d46 // TRMF
    private const val SEGMENT_MAGIC = 0x54525347 // TRSG
    private const val GAP_MAGIC = 0x54524750 // TRGP
    private const val VERSION = 1
    private const val MAX_PAYLOAD_BYTES = 64 * 1024 * 1024
    private const val MAX_SEGMENTS = 100_000
    private const val MAX_MANIFEST_BYTES = 64 * 1024 * 1024
    private const val FRAME_OVERHEAD = 4 + 4 + 8 + 8 + 4 + 8
    private const val MAX_SEQUENCE = 999_999_999_999L
    private const val MAX_SEGMENT_CANDIDATES = 64
    private val log = LoggerFactory.getLogger(TraceArchive::class.java)

    internal class UnsupportedArchiveVersion(message: String) : IllegalStateException(message)
    internal class CorruptArchive(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
    internal data class Snapshot(val payload: ByteArray, val revision: Long, val patches: List<FieldPatch> = emptyList()) {
        fun restore(state: TraceShardState): TraceShardState {
            patches.forEach { patch ->
                state.applyPatch(patch)
                require(state.counts().first <= 500_000 && state.estimatedFootBytes <= MAX_PAYLOAD_BYTES)
            }
            state.setArchiveRevision(revision)
            state.loadedBase(revision, patches.size)
            return state
        }
    }
    private data class Entry(val sequence: Long, val file: String, val digest: ByteArray, val revision: Long)
    private data class Manifest(val entries: List<Entry>, val revision: Long)
    private data class Published(val manifest: Manifest, val bytes: ByteArray, val snapshot: Snapshot)

    fun hasManifest(shard: Path): Boolean = regularFileExists(manifestPath(shard)) || regularFileExists(backupPath(shard))

    private fun attributesOrAbsent(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    internal fun regularFileExists(path: Path): Boolean {
        val attributes = attributesOrAbsent(path) ?: return false
        if (!attributes.isRegularFile) throw IOException("Trace archive path is not a regular file: $path")
        return true
    }

    /** Returns false when a delayed older/equal snapshot is superseded by published state. */
    fun publish(shard: Path, payload: ByteArray, revision: Long): Boolean = publish(shard, payload, revision, ::forceDirectory)

    internal fun publish(shard: Path, payload: ByteArray, revision: Long, preflight: (Path) -> Unit): Boolean =
        commit(shard, payload, revision, null, preflight)

    fun append(shard: Path, patch: FieldPatch): Boolean =
        commit(shard, patch.encode(), patch.revision, patch.base, ::forceDirectory)

    @Synchronized
    private fun commit(shard: Path, payload: ByteArray, revision: Long, base: Long?, preflight: (Path) -> Unit): Boolean {
        require(revision >= 0) { "negative archive revision" }
        require(payload.size <= MAX_PAYLOAD_BYTES) { "snapshot exceeds $MAX_PAYLOAD_BYTES bytes" }
        Files.createDirectories(shard.parent)
        // An unsupported provider must fail before creating/replacing any payload or authority.
        preflight(shard.parent)
        val manifestFile = manifestPath(shard)
        val current = if (hasManifest(shard)) resolveLatest(shard) else null
        if (current != null && revision < current.manifest.revision) return false
        if (current != null && revision == current.manifest.revision) {
            val published = current.snapshot.patches.lastOrNull()?.encode() ?: current.snapshot.payload
            if (!published.contentEquals(payload)) return false
            // An exact retry after a rename/fsync error must still cross the durability barrier.
            forceDirectory(shard.parent)
            return true
        }
        if (base != null && (current == null || base != current.manifest.revision ||
                current.manifest.entries.size > MAX_FIELD_PATCHES)) return false
        val backup = backupPath(shard)
        // Only a backup whose ownership we could verify can be rotated and later pruned.
        val previousBackup = if (regularFileExists(backup)) readManifest(shard, backup) else null
        if (previousBackup != null && (current == null || previousBackup.revision > current.manifest.revision)) {
            throw IOException("Trace archive backup revision is ahead of the current authority")
        }

        val entry = stageSegment(shard, current?.manifest?.entries?.last()?.sequence ?: 0L, payload, revision)
        val manifestTemp = tempPath(manifestFile)
        val chain = if (base == null) listOf(entry) else requireNotNull(current).manifest.entries + entry
        stageExact(manifestTemp, encodeManifest(Manifest(chain, revision)))

        // Rotate the verified head into the backup,
        // publish the new head, and only then prune exact entries retired by this rotation.
        if (current != null) {
            val backupTemp = tempPath(backup)
            stageExact(backupTemp, current.bytes)
            atomicMove(backupTemp, backup)
            forceDirectory(shard.parent)
        }
        atomicMove(manifestTemp, manifestFile)
        forceDirectory(shard.parent)
        val retained = current?.manifest?.entries.orEmpty().mapTo(mutableSetOf(entry.file)) { it.file }
        previousBackup?.entries?.forEach { retired ->
            if (retired.file !in retained) {
                try { Files.deleteIfExists(shard.resolveSibling(retired.file)) }
                catch (error: IOException) { log.warn("Could not remove retired trace segment {}", retired.file, error) }
            }
        }
        return true
    }

    /** Re-read and force the manifest directory after an ambiguous rename/fsync outcome. */
    @Synchronized
    fun confirmDurable(shard: Path, revision: Long): Boolean {
        val observed = readLatest(shard)
        if (observed.revision != revision) return false
        forceDirectory(shard.parent)
        return true
    }

    @Synchronized
    fun readLatest(shard: Path): Snapshot = resolveLatest(shard).snapshot

    private fun resolveLatest(shard: Path): Published {
        val primary = manifestPath(shard)
        var primaryFailure: CorruptArchive? = null
        var attemptedRevision = -1L
        if (regularFileExists(primary)) {
            try {
                return readPublished(shard, primary) { attemptedRevision = it }
            } catch (error: CorruptArchive) {
                // Only definite structural corruption can authorize backup recovery.
                // Unsupported schemas and operating-system read failures leave both heads intact.
                primaryFailure = error
                log.warn("Trace archive manifest {} is corrupt; attempting prior manifest", primary, error)
            }
        }
        val backup = backupPath(shard)
        try {
            if (!regularFileExists(backup)) {
                throw primaryFailure ?: IOException("No trace archive manifest for $shard")
            }
            val recovered = readPublished(shard, backup)
            forceDirectory(shard.parent)
            writeGapMarker(shard, recovered.manifest.revision, attemptedRevision)
            val restore = tempPath(primary)
            stageExact(restore, recovered.bytes)
            atomicMove(restore, primary)
            forceDirectory(shard.parent)
            return recovered
        } catch (error: Exception) {
            if (primaryFailure != null && error !== primaryFailure) error.addSuppressed(primaryFailure)
            throw error
        }
    }

    private fun readPublished(shard: Path, manifestFile: Path, onManifest: (Long) -> Unit = {}): Published {
        val raw = readBounded(manifestFile, MAX_MANIFEST_BYTES)
        val manifest = parseManifest(shard, raw)
        onManifest(manifest.revision)
        var checkpoint: ByteArray? = null
        val patches = mutableListOf<FieldPatch>()
        for ((index, entry) in manifest.entries.withIndex()) {
            val segment = shard.resolveSibling(entry.file)
            if (!regularFileExists(segment)) throw CorruptArchive("Missing trace archive segment: ${entry.file}")
            val bytes = readBounded(segment, MAX_PAYLOAD_BYTES + FRAME_OVERHEAD)
            checkKnownVersion(bytes, SEGMENT_MAGIC, "segment")
            if (!MessageDigest.isEqual(sha256(bytes), entry.digest)) throw CorruptArchive("Segment checksum mismatch: ${entry.file}")
            structural("corrupt archive segment ${entry.file}") {
                val frame = decodeFrame(bytes, entry.sequence, entry.revision)
                if (index == 0) checkpoint = frame else {
                    require(index <= MAX_FIELD_PATCHES)
                    patches.add(FieldPatch.decode(frame, manifest.entries[index - 1].revision, entry.revision))
                }
            }
        }
        return Published(manifest, raw, Snapshot(checkNotNull(checkpoint), manifest.revision, patches))
    }

    private fun segmentName(shard: Path, sequence: Long): String =
        "${shard.fileName}.seg.${sequence.toString().padStart(12, '0')}"

    private fun stageSegment(shard: Path, priorSequence: Long, payload: ByteArray, revision: Long): Entry {
        for (step in 1..MAX_SEGMENT_CANDIDATES) {
            val sequence = priorSequence + step
            if (sequence > MAX_SEQUENCE) throw IOException("Trace archive segment sequence exhausted")
            val name = segmentName(shard, sequence)
            val path = shard.resolveSibling(name)
            val attributes = attributesOrAbsent(path)
            if (attributes != null && (!attributes.isRegularFile || attributes.size() != payload.size.toLong() + FRAME_OVERHEAD)) continue
            val bytes = encodeFrame(sequence, revision, payload)
            if (attributes == null) {
                val temp = Files.createTempFile(shard.parent, ".$name.", ".tmp")
                try {
                    stageExact(temp, bytes)
                    // No-clobber publication: a segment found after rollback may be the
                    // only copy of a newer snapshot. Never overwrite it to reuse its ID.
                    Files.createLink(path, temp)
                } finally { Files.deleteIfExists(temp) }
            } else {
                if (!readBounded(path, bytes.size).contentEquals(bytes)) continue
                FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
            }
            forceDirectory(shard.parent)
            return Entry(sequence, name, sha256(bytes), revision)
        }
        throw IOException("No safe trace archive segment slot within $MAX_SEGMENT_CANDIDATES attempts")
    }

    private fun encodeFrame(sequence: Long, revision: Long, payload: ByteArray): ByteArray {
        val frame = ByteBuffer.allocate(payload.size + FRAME_OVERHEAD)
            .putInt(SEGMENT_MAGIC).putInt(VERSION).putLong(sequence).putLong(revision).putInt(payload.size).put(payload)
        val crc = CRC32().also { it.update(frame.array(), 0, frame.position()) }.value
        return frame.putLong(crc).array()
    }

    private fun decodeFrame(bytes: ByteArray, expectedSequence: Long, expectedRevision: Long): ByteArray {
        require(bytes.size >= 4 + 4 + 8 + 8 + 4 + 8) { "truncated segment frame" }
        val bodyLength = bytes.size - java.lang.Long.BYTES
        val expectedCrc = ByteBuffer.wrap(bytes, bodyLength, java.lang.Long.BYTES).long
        val actualCrc = CRC32().also { it.update(bytes, 0, bodyLength) }.value
        require(expectedCrc == actualCrc) { "segment frame CRC mismatch" }
        DataInputStream(ByteArrayInputStream(bytes, 0, bodyLength)).use { input ->
            require(input.readInt() == SEGMENT_MAGIC) { "unexpected segment magic" }
            require(input.readInt() == VERSION) { "unsupported segment version" }
            require(input.readLong() == expectedSequence) { "segment sequence mismatch" }
            require(input.readLong() == expectedRevision) { "segment revision mismatch" }
            val size = input.readInt()
            require(size in 0..MAX_PAYLOAD_BYTES && size == input.available()) { "invalid segment payload length" }
            return ByteArray(size).also(input::readFully)
        }
    }

    private fun encodeManifest(manifest: Manifest): ByteArray {
        val bodyBytes = ByteArrayOutputStream()
        DataOutputStream(bodyBytes).use { out ->
            out.writeInt(MANIFEST_MAGIC)
            out.writeInt(VERSION)
            out.writeLong(manifest.revision)
            out.writeInt(manifest.entries.size)
            manifest.entries.forEach { entry ->
                out.writeLong(entry.sequence)
                out.writeUTF(entry.file)
                out.writeInt(entry.digest.size)
                out.write(entry.digest)
                out.writeLong(entry.revision)
            }
        }
        val body = bodyBytes.toByteArray()
        val crc = CRC32().also { it.update(body) }.value
        return body + ByteBuffer.allocate(java.lang.Long.BYTES).putLong(crc).array()
    }

    private fun parseManifest(shard: Path, bytes: ByteArray): Manifest = structural("corrupt archive manifest for $shard") {
        checkKnownVersion(bytes, MANIFEST_MAGIC, "manifest")
        require(bytes.size in 28..MAX_MANIFEST_BYTES) { "invalid manifest size ${bytes.size}" }
        val bodyLength = bytes.size - java.lang.Long.BYTES
        val expectedCrc = ByteBuffer.wrap(bytes, bodyLength, java.lang.Long.BYTES).long
        require(expectedCrc == CRC32().also { it.update(bytes, 0, bodyLength) }.value) { "manifest CRC mismatch" }
        DataInputStream(ByteArrayInputStream(bytes, 0, bodyLength)).use { input ->
            require(input.readInt() == MANIFEST_MAGIC) { "unexpected manifest magic" }
            require(input.readInt() == VERSION) { "unsupported manifest version" }
            val revision = input.readLong()
            require(revision >= 0) { "negative manifest revision" }
            val count = input.readInt()
            require(count in 1..MAX_SEGMENTS) { "invalid manifest segment count $count" }
            val entries = ArrayList<Entry>(count)
            var priorSequence: Long? = null
            var priorRevision = -1L
            repeat(count) {
                val sequence = input.readLong()
                val file = input.readUTF()
                val digestSize = input.readInt()
                require(digestSize == 32) { "invalid segment SHA-256 length" }
                val digest = ByteArray(digestSize).also(input::readFully)
                val entryRevision = input.readLong()
                require(sequence in 1..MAX_SEQUENCE && (priorSequence == null || sequence == priorSequence + 1L)) {
                    "non-contiguous segment sequence"
                }
                require(entryRevision > priorRevision && entryRevision <= revision) { "invalid segment revision ordering" }
                require(file == segmentName(shard, sequence)) { "segment filename does not match its shard and sequence" }
                entries += Entry(sequence, file, digest, entryRevision)
                priorSequence = sequence
                priorRevision = entryRevision
            }
            require(input.available() == 0) { "trailing manifest bytes" }
            require(entries.last().revision == revision) { "manifest revision has no corresponding segment" }
            Manifest(entries, revision)
        }
    }

    private inline fun <T> structural(message: String, parse: () -> T): T = try { parse() }
    catch (error: IllegalArgumentException) { throw CorruptArchive(message, error) }
    catch (error: EOFException) { throw CorruptArchive(message, error) }
    catch (error: UTFDataFormatException) { throw CorruptArchive(message, error) }

    private fun checkKnownVersion(bytes: ByteArray, magic: Int, kind: String) {
        // Check before using this version's CRC/layout to classify the bytes as corrupt.
        if (bytes.size >= 8) {
            val header = ByteBuffer.wrap(bytes)
            if (header.int == magic && header.int != VERSION) throw UnsupportedArchiveVersion("Unsupported trace archive $kind version")
        }
    }

    private fun readManifest(shard: Path, path: Path): Manifest = parseManifest(shard, readBounded(path, MAX_MANIFEST_BYTES))

    private fun readBounded(path: Path, maxBytes: Int): ByteArray {
        val attributes = attributesOrAbsent(path) ?: throw NoSuchFileException(path.toString())
        if (!attributes.isRegularFile) throw IOException("Trace archive path is not a regular file: $path")
        if (attributes.size() > maxBytes) throw IOException("Trace archive file exceeds $maxBytes bytes: $path")
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) throw IOException("Trace archive file exceeds $maxBytes bytes: $path")
        return bytes
    }

    private fun stageExact(path: Path, bytes: ByteArray) {
        durableWrite(path, bytes)
        if (!readBounded(path, bytes.size).contentEquals(bytes)) throw IOException("Trace archive staging bytes changed: $path")
    }

    private fun durableWrite(path: Path, bytes: ByteArray) {
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    private fun atomicMove(source: Path, target: Path) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    internal fun forceDirectory(path: Path) {
        FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
    }

    private fun writeGapMarker(shard: Path, durableRevision: Long, attemptedRevision: Long) {
        val body = ByteBuffer.allocate(4 + 4 + 8 + 8)
            .putInt(GAP_MAGIC).putInt(VERSION).putLong(durableRevision).putLong(attemptedRevision).array()
        val bytes = body + ByteBuffer.allocate(java.lang.Long.BYTES)
            .putLong(CRC32().also { it.update(body) }.value).array()
        val marker = gapPath(shard)
        val temp = tempPath(marker)
        durableWrite(temp, bytes)
        atomicMove(temp, marker)
        forceDirectory(shard.parent)
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun manifestPath(shard: Path) = shard.resolveSibling("${shard.fileName}.manifest")
    private fun backupPath(shard: Path) = shard.resolveSibling("${shard.fileName}.manifest.bak")
    private fun gapPath(shard: Path) = shard.resolveSibling("${shard.fileName}.gap")
    private fun tempPath(path: Path) = path.resolveSibling(".${path.fileName}.tmp")
}
