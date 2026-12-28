package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.domain.TraceSupport
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.domain.TraceTeam
import com.goodcontent.footprintsanddeathechoes.domain.validWorldPoint
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.channels.FileChannel
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.zip.CRC32

private const val MAGIC = 0x54524143
private const val MAJOR = 3
private const val LIVE_MAJOR = 4
private const val MINOR = 0
private const val MIGRATABLE_MAJOR = 2

private const val FOOT_BLOCK = 1
private const val ANNOTATION_BLOCK = 2
private const val SEEN_BLOCK = 3
private const val VERSION_BLOCK = 4
private const val TILE_REVISION_BLOCK = 5
private const val NOTE_RECEIPT_BLOCK = 6
private const val MAX_NOTE_RECEIPTS = 500_000

private const val FOOTER_BYTES = 12
private const val HEADER_EXTRA_INTS = 8
private const val HEADER_HEADER_BYTES = 2 + 2 + (HEADER_EXTRA_INTS * 4)
private const val MAGIC_BYTES = 4
private const val MAX_SHARD_BYTES = 64L * 1024L * 1024L
private const val MAX_FOOT_TRACES = 500_000
private const val MAX_ANNOTATIONS = 16_384
private const val MAX_SEEN_STATES = 1_000_000
private const val MAX_TILE_REVISIONS = 256
private const val MIN_RECORD_BYTES = 32
private const val TILE_REVISION_BYTES = 16

object TraceSerializer {
    private val log = LoggerFactory.getLogger(TraceSerializer::class.java)

    class UnsupportedShardVersionException(message: String) : IllegalArgumentException(message)

    @Synchronized
    fun read(path: Path): TraceShardState {
        if (TraceArchive.hasManifest(path)) {
            val snapshot = TraceArchive.readLatest(path)
            val live = snapshot.payload.size >= 6 &&
                (ByteBuffer.wrap(snapshot.payload).getShort(4).toInt() and 0xffff) == LIVE_MAJOR
            return parse(snapshot.payload, path, liveOnly = live).also { it.setArchiveRevision(snapshot.revision) }
        }
        if (!TraceArchive.regularFileExists(path)) return recoverBackup(path) ?: TraceShardState()
        return try {
            parse(readFlatBytes(path), path)
        } catch (unsupported: UnsupportedShardVersionException) {
            throw unsupported
        } catch (error: IllegalArgumentException) {
            log.warn("Failed parsing shard {}: {}", path, error.toString())
            // If a backup is present but cannot be recovered, keep both files for retry.
            recoverBackup(path, primaryCorrupt = true) ?: run {
                quarantineCorrupt(path)
                TraceShardState()
            }
        }
    }

    private fun parse(all: ByteArray, path: Path, liveOnly: Boolean = false): TraceShardState {
        val state = TraceShardState()
        require(all.size <= MAX_SHARD_BYTES) { "oversized shard: ${all.size} bytes" }
        if (all.size < MAGIC_BYTES + FOOTER_BYTES) {
            throw IllegalArgumentException("truncated shard")
        }

        val bodyLen = all.size - FOOTER_BYTES
        val footer = ByteBuffer.wrap(all)
        val footerOffset = all.size - FOOTER_BYTES
        val footerCount = footer.getInt(footerOffset)
        val expectedCrc = footer.getLong(footerOffset + 4)
        try {
            // A future save need not use this version's CRC/footer layout. Never
            // classify an identified unsupported schema as corrupt based on our layout.
            if (footer.getInt(0) == MAGIC) requireSupportedMajor(footer.getShort(MAGIC_BYTES).toInt() and 0xffff, liveOnly)
            val crc = CRC32().also { it.update(all, 0, bodyLen) }
            if (footerCount < 0 || footerCount > MAX_FOOT_TRACES + MAX_ANNOTATIONS + MAX_SEEN_STATES || expectedCrc != crc.value) {
                throw IllegalArgumentException("CRC mismatch: footerCount=$footerCount expectedCrc=$expectedCrc actualCrc=${crc.value}")
            }

            DataInputStream(ByteArrayInputStream(all, 0, bodyLen)).use { input ->
                if (input.readInt() != MAGIC) throw IllegalArgumentException("unexpected magic")
                val major = input.readUnsignedShort()
                val minor = input.readUnsignedShort()
                requireSupportedMajor(major, liveOnly)
                repeat(HEADER_EXTRA_INTS) { input.readInt() }
                log.debug(
                    "Parsing shard {}: footerCount={} major={} minor={} bytes={}",
                    path,
                    footerCount,
                    major,
                    minor,
                    bodyLen,
                )

                if (minor > MINOR) {
                    // future minor versions: try best-effort parse of known blocks
                }

                var observedRecords = 0
                val seenBlocks = HashSet<Int>()
                while (input.available() > 0) {
                    val type = input.readUnsignedByte()
                    require(seenBlocks.add(type)) { "duplicate shard block type $type" }
                    log.debug("Shard {} next block type {}", path, type)
                    when (type) {
                        FOOT_BLOCK -> {
                            val count = input.readInt()
                            requireCount("foot trace", count, MAX_FOOT_TRACES, input)
                            observedRecords += count
                            if (major == MIGRATABLE_MAJOR) {
                                repeat(count) { readFootTraceV2(input) }
                            } else {
                                repeat(count) { state.addLoadedFootTrace(readFootTraceV3(input)) }
                            }
                        }
                        ANNOTATION_BLOCK -> {
                            val count = input.readInt()
                            requireCount("annotation", count, MAX_ANNOTATIONS, input)
                            observedRecords += count
                            repeat(count) { state.addLoadedAnnotation(readAnnotation(input, major == LIVE_MAJOR)) }
                        }
                        SEEN_BLOCK -> {
                            val count = input.readInt()
                            requireCount("seen-state", count, MAX_SEEN_STATES, input)
                            observedRecords += count
                            repeat(count) { readSeenState(input).let {
                                require(state.seenStates.add(it)) { "duplicate seen-state identity" }
                                state.indexSeen(it)
                            } }
                        }
                        NOTE_RECEIPT_BLOCK -> {
                            require(major == LIVE_MAJOR) { "note receipts require v4" }
                            val count = input.readInt()
                            require(count in 0..MAX_NOTE_RECEIPTS && count <= input.available() / 32) { "invalid note receipt count" }
                            repeat(count) {
                                val id = UUID(input.readLong(), input.readLong())
                                val request = UUID(input.readLong(), input.readLong())
                                require(state.noteReceipts.putIfAbsent(id, request) == null) { "duplicate note receipt" }
                            }
                        }
                        VERSION_BLOCK -> {
                            input.readInt()
                        }
                        TILE_REVISION_BLOCK -> {
                            require(major == MAJOR || major == LIVE_MAJOR) { "tile revisions are not valid in shard version $major" }
                            val count = input.readInt()
                            require(count in 0..MAX_TILE_REVISIONS) { "tile revision count $count exceeds limit $MAX_TILE_REVISIONS" }
                            require(count <= input.available() / TILE_REVISION_BYTES) { "tile revision count $count exceeds remaining shard bytes" }
                            val revisions = LinkedHashMap<TraceTileId, Long>(count)
                            repeat(count) {
                                val chunkX = input.readInt()
                                val chunkZ = input.readInt()
                                val revision = input.readLong()
                                require(revision in 1 until Long.MAX_VALUE) { "invalid tile revision $revision" }
                                val tile = TraceTileId(chunkX, chunkZ)
                                require(revisions.put(tile, revision) == null) { "duplicate tile revision for $tile" }
                            }
                            state.replaceLoadedTileRevisions(revisions)
                        }
                        else -> {
                            throw IllegalArgumentException("unknown block type $type")
                        }
                    }
                }
                require(observedRecords == footerCount) {
                    "footer record count $footerCount does not match $observedRecords"
                }
                require((major != MAJOR && major != LIVE_MAJOR) || TILE_REVISION_BLOCK in seenBlocks) { "missing tile revision block" }
                if (major == MIGRATABLE_MAJOR) state.markDirty()
            }
            return state
        } catch (unsupported: UnsupportedShardVersionException) {
            throw unsupported
        } catch (error: Exception) {
            throw IllegalArgumentException("invalid shard $path: ${error.message}", error)
        }
    }

    private fun requireSupportedMajor(major: Int, liveOnly: Boolean) {
        if ((liveOnly && major != LIVE_MAJOR) || (!liveOnly && major != MAJOR && major != MIGRATABLE_MAJOR)) {
            throw UnsupportedShardVersionException("unsupported shard version $major for ${if (liveOnly) "live v4" else "legacy fixture"} reader")
        }
    }

    internal fun encodeV3(state: TraceShardState, bounds: Pair<BlockPos, BlockPos>): ByteArray =
        encode(state.persistenceSnapshot(), bounds, MAJOR)

    internal fun encodeV4(state: TraceShardState, bounds: Pair<BlockPos, BlockPos>): ByteArray = encodeV4(state.persistenceSnapshot(), bounds)

    internal fun encodeV4(snapshot: TracePersistenceSnapshot, bounds: Pair<BlockPos, BlockPos>,
                          byteLimit: Int = MAX_SHARD_BYTES.toInt()): ByteArray = encode(snapshot, bounds, LIVE_MAJOR, byteLimit)

    internal fun decodeV4(bytes: ByteArray, label: Path): TraceShardState = parse(bytes, label, liveOnly = true)

    private fun encode(state: TracePersistenceSnapshot, bounds: Pair<BlockPos, BlockPos>, major: Int,
                       byteLimit: Int = MAX_SHARD_BYTES.toInt()): ByteArray {
        require(state.footTraces.size <= MAX_FOOT_TRACES && state.annotations.size <= MAX_ANNOTATIONS &&
            state.seenStates.size <= MAX_SEEN_STATES && state.tileRevisions.size <= MAX_TILE_REVISIONS) {
            "shard record counts exceed the codec safety envelope"
        }
        val payload = BoundedShardBytes(byteLimit)
        DataOutputStream(payload).use { out ->
            out.writeInt(MAGIC)
            out.writeShort(major)
            out.writeShort(MINOR)
            out.writeInt(bounds.first.x)
            out.writeInt(bounds.first.y)
            out.writeInt(bounds.first.z)
            out.writeInt(bounds.second.x)
            out.writeInt(bounds.second.y)
            out.writeInt(bounds.second.z)
            out.writeInt(0)
            out.writeInt(0)

            out.writeByte(FOOT_BLOCK)
            out.writeInt(state.footTraces.size)
            state.footTraces.forEach { writeFootTrace(out, it) }

            out.writeByte(TILE_REVISION_BLOCK)
            val tileRevisions = state.tileRevisions
            out.writeInt(tileRevisions.size)
            tileRevisions.forEach { (tile, revision) ->
                require(revision in 1 until Long.MAX_VALUE) { "invalid tile revision $revision" }
                out.writeInt(tile.chunkX)
                out.writeInt(tile.chunkZ)
                out.writeLong(revision)
            }

            out.writeByte(ANNOTATION_BLOCK)
            out.writeInt(state.annotations.size)
            state.annotations.forEach { writeAnnotation(out, it, major == LIVE_MAJOR) }

            out.writeByte(SEEN_BLOCK)
            out.writeInt(state.seenStates.size)
            state.seenStates.forEach { writeSeenState(out, it) }
            if (major == LIVE_MAJOR) {
                require(state.noteReceipts.size <= MAX_NOTE_RECEIPTS) { "too many note receipts" }
                out.writeByte(NOTE_RECEIPT_BLOCK)
                out.writeInt(state.noteReceipts.size)
                state.noteReceipts.forEach { (id, request) ->
                    out.writeLong(id.mostSignificantBits); out.writeLong(id.leastSignificantBits)
                    out.writeLong(request.mostSignificantBits); out.writeLong(request.leastSignificantBits)
                }
            }
            out.writeByte(VERSION_BLOCK)
            out.writeInt(1)
        }

        return payload.finish(state.footTraces.size + state.annotations.size + state.seenStates.size)
    }

    /** Emits one bounded body and appends its footer in place before the only final copy. */
    private class BoundedShardBytes(private val limit: Int) : OutputStream() {
        init { require(limit in FOOTER_BYTES..MAX_SHARD_BYTES.toInt()) { "invalid shard byte limit" } }
        private var bytes = ByteArray(minOf(limit, 4096))
        private var size = 0

        private fun reserve(count: Int) {
            require(count <= limit - FOOTER_BYTES - size) { "oversized encoded shard" }
            val needed = size + count + FOOTER_BYTES
            if (needed > bytes.size) bytes = bytes.copyOf(minOf(limit, maxOf(needed, bytes.size * 2)))
        }

        override fun write(value: Int) {
            reserve(1)
            bytes[size++] = value.toByte()
        }

        override fun write(source: ByteArray, offset: Int, length: Int) {
            java.util.Objects.checkFromIndexSize(offset, length, source.size)
            reserve(length)
            source.copyInto(bytes, size, offset, offset + length)
            size += length
        }

        fun finish(records: Int): ByteArray {
            val crc = CRC32().also { it.update(bytes, 0, size) }
            ByteBuffer.wrap(bytes).putInt(size, records).putLong(size + Int.SIZE_BYTES, crc.value)
            return if (size + FOOTER_BYTES == bytes.size) bytes else bytes.copyOf(size + FOOTER_BYTES)
        }
    }

    @Synchronized
    fun write(path: Path, state: TraceShardState, bounds: Pair<BlockPos, BlockPos>) {
        require(!TraceArchive.hasManifest(path)) { "Flat-file writer cannot replace segmented trace authority" }
        val bytes = encodeV3(state, bounds)
        val previous = if (TraceArchive.regularFileExists(path)) readFlatBytes(path).also { parse(it, path) } else null
        Files.createDirectories(path.parent)
        val temp = tempPath(path)
        writeDurable(temp, bytes)
        parse(readFlatBytes(temp), temp)
        if (previous != null) {
            val backupTemp = backupTempPath(path)
            writeDurable(backupTemp, previous)
            parse(readFlatBytes(backupTemp), backupTemp)
            moveReplacing(backupTemp, backupPath(path))
            forceDirectory(path.parent)
        }
        moveReplacing(temp, path)
        forceDirectory(path.parent)
    }

    internal fun decodeV3(bytes: ByteArray, label: Path): TraceShardState = parse(bytes, label)

    private fun recoverBackup(path: Path, primaryCorrupt: Boolean = false): TraceShardState? {
        val backup = backupPath(path)
        if (!TraceArchive.regularFileExists(backup)) return null
        val bytes = readFlatBytes(backup)
        val recovered = parse(bytes, backup)
        // Restoration failure is not corruption of the verified backup. Preserve
        // it, propagate the operational failure, and allow backup-only retry.
        val temp = tempPath(path)
        writeDurable(temp, bytes)
        parse(readFlatBytes(temp), temp)
        if (primaryCorrupt) quarantineCorrupt(path)
        moveReplacing(temp, path)
        forceDirectory(path.parent)
        return recovered
    }

    private fun readFlatBytes(path: Path): ByteArray {
        val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isRegularFile) throw java.io.IOException("Trace shard is not a regular file: $path")
        require(attrs.size() <= MAX_SHARD_BYTES) { "Oversized trace shard: $path" }
        return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_SHARD_BYTES.toInt() + 1) }
            .also { require(it.size <= MAX_SHARD_BYTES) { "Oversized trace shard: $path" } }
    }

    private fun writeDurable(path: Path, bytes: ByteArray) {
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { channel ->
            var buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
    }

    private fun moveReplacing(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun forceDirectory(directory: Path) {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Not every filesystem permits opening directories. File contents were already forced.
        }
    }

    private fun tempPath(path: Path) = path.resolveSibling(".${path.fileName}.tmp")
    private fun backupPath(path: Path) = path.resolveSibling("${path.fileName}.bak")
    private fun backupTempPath(path: Path) = path.resolveSibling(".${path.fileName}.bak.tmp")

    private fun quarantineCorrupt(path: Path) {
        Files.move(path, path.resolveSibling("${path.fileName}.corrupt.${System.currentTimeMillis()}.${UUID.randomUUID()}"))
    }

    internal fun writeJournalFootTrace(output: DataOutputStream, trace: FootTrace) = writeFootTrace(output, trace)

    internal fun readJournalFootTrace(input: DataInputStream): FootTrace = readFootTraceV3(input)

    internal fun writeJournalAnnotation(output: DataOutputStream, annotation: TraceAnnotation) = writeAnnotation(output, annotation)

    internal fun readJournalAnnotation(input: DataInputStream): TraceAnnotation = readAnnotation(input)

    internal fun writeJournalSeenState(output: DataOutputStream, state: SeenStateRecord) = writeSeenState(output, state)

    internal fun readJournalSeenState(input: DataInputStream): SeenStateRecord = readSeenState(input)

    internal fun validFootTrace(trace: FootTrace): Boolean =
        trace.levelKey.length <= 256 && validWorldPoint(trace.x, trace.y, trace.z) && trace.facingYaw.isFinite() &&
            trace.strength.isFinite() && trace.strength >= 0f &&
            (trace.kind != TraceKind.FOOTPRINT || trace.support != null) &&
            (trace.support?.let { validBlockPos(it.position) && it.blockId.toString().length <= 256 } ?: true)

    private fun writeFootTrace(output: DataOutputStream, trace: FootTrace) {
        require(validFootTrace(trace)) { "trace cannot be safely represented in the archive" }
        output.writeUTF(trace.id.toString())
        output.writeUTF(trace.levelKey)
        output.writeDouble(trace.x)
        output.writeDouble(trace.y)
        output.writeDouble(trace.z)
        output.writeFloat(trace.facingYaw)
        output.writeByte(trace.movementClass.ordinal)
        output.writeFloat(trace.strength)
        output.writeLong(trace.sequenceId.mostSignificantBits)
        output.writeLong(trace.sequenceId.leastSignificantBits)
        output.writeInt(trace.sequenceIndex)
        output.writeLong(trace.createdAt)
        output.writeLong(trace.sequenceEpoch)
        output.writeBoolean(trace.surviving)
        output.writeLong(trace.sourcePlayerInternal.mostSignificantBits)
        output.writeLong(trace.sourcePlayerInternal.leastSignificantBits)
        output.writeByte(trace.kind.serializedId)
        output.writeBoolean(trace.support != null)
        trace.support?.let { support ->
            output.writeInt(support.position.x)
            output.writeInt(support.position.y)
            output.writeInt(support.position.z)
            output.writeUTF(support.blockId.toString())
        }
    }

    private fun writeAnnotation(output: DataOutputStream, annotation: TraceAnnotation, live: Boolean = false) {
        require(annotation.text.length <= 256 && annotation.icon.length <= 64 && annotation.team.id.length <= 64 &&
            annotation.revision >= 0 && validBlockPos(annotation.position) && validBlockPos(annotation.targetBlock)) {
            "annotation cannot be safely represented in the archive"
        }
        output.writeUTF(annotation.id.toString())
        output.writeUTF(annotation.text)
        output.writeUTF(annotation.icon)
        output.writeInt(annotation.color)
        output.writeInt(annotation.position.x)
        output.writeInt(annotation.position.y)
        output.writeInt(annotation.position.z)
        output.writeInt(annotation.targetBlock.x)
        output.writeInt(annotation.targetBlock.y)
        output.writeInt(annotation.targetBlock.z)
        output.writeUTF(annotation.team.id)
        output.writeInt(annotation.revision)
        output.writeLong(annotation.createdByInternal.mostSignificantBits)
        output.writeLong(annotation.createdByInternal.leastSignificantBits)
        if (live) {
            val echo = annotation.encodedEcho
            output.writeInt(echo?.size ?: 0)
            if (echo != null) {
                require(echo.size in 1..com.goodcontent.footprintsanddeathechoes.domain.AnnotationEchoRecord.MAX_ENCODED_BYTES)
                output.write(echo)
            }
        }
    }

    private fun writeSeenState(output: DataOutputStream, state: SeenStateRecord) {
        require(state.highestRevision >= 0) { "negative seen-state revision" }
        output.writeLong(state.annotationId.mostSignificantBits)
        output.writeLong(state.annotationId.leastSignificantBits)
        output.writeLong(state.playerId.mostSignificantBits)
        output.writeLong(state.playerId.leastSignificantBits)
        output.writeInt(state.highestRevision)
    }

    private fun readFootTraceV2(input: DataInputStream): FootTrace = readFootTraceBase(input)

    private fun readFootTraceV3(input: DataInputStream): FootTrace {
        val trace = readFootTraceBase(input)
        val kind = TraceKind.fromSerializedId(input.readUnsignedByte())
        val support = if (input.readBoolean()) {
            val position = readBlockPos(input, "trace support")
            val blockIdText = readUtf(input, 256, "support block id")
            val blockId = ResourceLocation.tryParse(blockIdText)
                ?: throw IllegalArgumentException("invalid support block id '$blockIdText'")
            TraceSupport(position, blockId)
        } else {
            null
        }
        require(kind != TraceKind.FOOTPRINT || support != null) { "footprint trace has no supporting block" }
        return trace.copy(kind = kind, support = support)
    }

    private fun readFootTraceBase(input: DataInputStream): FootTrace {
        val id = UUID.fromString(readUtf(input, 36, "trace id"))
        val levelKey = readUtf(input, 256, "level key")
        val x = input.readDouble()
        val y = input.readDouble()
        val z = input.readDouble()
        val facingYaw = input.readFloat()
        require(validWorldPoint(x, y, z) && facingYaw.isFinite()) { "invalid trace geometry" }
        val movementOrdinal = input.readUnsignedByte()
        require(movementOrdinal in MovementClass.values().indices) { "invalid movement class" }
        val movement = MovementClass.values()[movementOrdinal]
        val strength = input.readFloat()
        require(strength.isFinite() && strength >= 0f) { "invalid trace strength" }
        val sequence = UUID(input.readLong(), input.readLong())
        val sequenceIndex = input.readInt()
        val createdAt = input.readLong()
        val epoch = input.readLong()
        val surviving = input.readBoolean()
        val player = UUID(input.readLong(), input.readLong())
        return FootTrace(id, levelKey, x, y, z, facingYaw, movement, strength, sequence, sequenceIndex, createdAt, epoch, surviving, player)
    }

    private fun validBlockPos(position: BlockPos): Boolean =
        position.x in -30_000_001..30_000_001 && position.z in -30_000_001..30_000_001 && position.y in -2048..2048

    private fun readBlockPos(input: DataInputStream, label: String): BlockPos {
        val position = BlockPos(input.readInt(), input.readInt(), input.readInt())
        require(validBlockPos(position)) { "$label exceeds world bounds" }
        return position
    }

    private fun readAnnotation(input: DataInputStream, live: Boolean = false): TraceAnnotation {
        val id = UUID.fromString(readUtf(input, 36, "annotation id"))
        val text = readUtf(input, 256, "annotation text")
        val icon = readUtf(input, 64, "annotation icon")
        val color = input.readInt()
        val position = readBlockPos(input, "annotation position")
        val target = readBlockPos(input, "annotation target")
        val team = TraceTeam(readUtf(input, 64, "annotation team"))
        val revision = input.readInt()
        require(revision >= 0) { "negative annotation revision" }
        val creator = UUID(input.readLong(), input.readLong())
        val echo = if (live) {
            val size = input.readInt()
            require(size in 0..com.goodcontent.footprintsanddeathechoes.domain.AnnotationEchoRecord.MAX_ENCODED_BYTES && size <= input.available()) {
                "invalid annotation echo length $size"
            }
            if (size == 0) null else ByteArray(size).also(input::readFully)
        } else null
        return TraceAnnotation(id, text, icon, color, position, target, team, revision, creator, echo)
    }

    private fun readSeenState(input: DataInputStream): SeenStateRecord {
        val annotation = UUID(input.readLong(), input.readLong())
        val player = UUID(input.readLong(), input.readLong())
        val revision = input.readInt()
        require(revision >= 0) { "negative seen-state revision" }
        return SeenStateRecord(annotation, player, revision)
    }

    private fun requireCount(label: String, count: Int, maximum: Int, input: DataInputStream) {
        require(count in 0..maximum) { "$label count $count exceeds limit $maximum" }
        require(count <= input.available() / MIN_RECORD_BYTES) { "$label count $count exceeds remaining shard bytes" }
    }

    private fun readUtf(input: DataInputStream, maximum: Int, label: String): String {
        val value = input.readUTF()
        require(value.length <= maximum) { "$label exceeds $maximum characters" }
        return value
    }
}
