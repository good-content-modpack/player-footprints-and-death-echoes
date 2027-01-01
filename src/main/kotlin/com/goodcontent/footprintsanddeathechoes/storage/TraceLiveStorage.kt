package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.domain.TraceSupport
import com.goodcontent.footprintsanddeathechoes.util.Geometry
import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.storage.LevelResource
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** A read is never represented by an empty shard unless absence was established. */
sealed interface ShardRead<out T> {
    data class Present<T>(val value: T) : ShardRead<T>
    data object Absent : ShardRead<Nothing>
    data object Loading : ShardRead<Nothing>
    data class Unavailable(val detail: String) : ShardRead<Nothing>
    data class Corrupt(val detail: String) : ShardRead<Nothing>
    data class Unsupported(val detail: String) : ShardRead<Nothing>
}

class TraceReadUnavailableException(val status: ShardRead<*>) : IllegalStateException("Trace archive is not ready: $status")

/** Acquire each pin before any later load can evict that authority; unwind on every exit. */
internal fun <K, P : Any, T> withPinnedTraceAuthorities(
    keys: Iterable<K>, pin: (K) -> P?, finish: (K, P) -> Unit, action: (List<P>) -> T,
): T? {
    val pinned = mutableListOf<Pair<K, P>>()
    try {
        for (key in keys) pinned += key to (pin(key) ?: return null)
        return action(pinned.map { it.second })
    } finally {
        for ((key, value) in pinned.asReversed()) finish(key, value)
    }
}

internal data class LocatedTraceNote(val shard: TraceShardId, val state: TraceShardState, val note: TraceAnnotation)

internal fun resolveTraceNote(
    id: UUID, candidate: TraceShardId?, catalog: MutableMap<UUID, TraceShardId>,
    read: (TraceShardId) -> TraceShardState?,
): LocatedTraceNote? {
    val shard = candidate ?: return null
    val state = read(shard) // Unknown/read failures must not become absence or invalidate the catalog.
    val note = state?.annotationById(id)
    if (state == null || note == null) {
        catalog.remove(id, shard)
        return null
    }
    val (x, z) = Geometry.worldToShard(note.position)
    if (x != shard.regionX || z != shard.regionZ) throw TraceReadUnavailableException(ShardRead.Corrupt("Note $id is outside its indexed shard"))
    catalog[id] = shard
    return LocatedTraceNote(shard, state, note)
}

private const val SNAPSHOT_COPY_BYTES_PER_TICK = 64L * 1024 * 1024 // at least one maximum-size shard

/** Soft CPU estimate (encoded bytes) shared across dimensions, separate from queued and dirty ownership. */
internal class SnapshotCopyWindow(private val limit: Long = SNAPSHOT_COPY_BYTES_PER_TICK) {
    private var tick = Int.MIN_VALUE
    private var remaining = limit
    fun charge(now: Int, bytes: Long): Boolean {
        if (now != tick) { tick = now; remaining = limit }
        if (bytes <= 0 || bytes > remaining) return false
        remaining -= bytes
        return true
    }
}

/** Shared by ALL dimensions of a server; workers receive only immutable bytes and paths. */
class TraceIoCoordinator(private val queueByteLimit: () -> Long = { 128L * 1024L * 1024L }) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { job ->
        Thread(job, "better-traces-archive-io").apply { isDaemon = true }
    }
    private val budget = TraceAuthorityBudget()
    private val snapshotCopies = SnapshotCopyWindow()
    @Synchronized internal fun chargeSnapshot(tick: Int, bytes: Long): Boolean = snapshotCopies.charge(tick, bytes)
    private val stagedExtra = mutableMapOf<TraceShardId, Long>()
    @Synchronized fun reserve(bytes: Int, maxCount: Int, maxBytes: Long): Boolean =
        budget.reserveQueue(bytes, maxCount, maxBytes)
    @Synchronized fun reserveNote(bytes: Int, maxCount: Int, maxBytes: Long): Boolean =
        budget.reserveQueue(bytes, maxCount, maxBytes, note = true)
    @Synchronized fun release(bytes: Int) = budget.releaseQueue(bytes)
    @Synchronized fun releaseNote(bytes: Int) = budget.releaseQueue(bytes, note = true)
    @Synchronized fun releaseReconciliationRead(bytes: Int) = budget.releaseBorrowedRead(bytes)
    @Synchronized fun reserveDirty(id: TraceShardId, projected: Long, count: Int, bytes: Long): Boolean =
        budget.reserveDirty(id, projected + (stagedExtra[id] ?: 0L), count, bytes)
    @Synchronized fun stageExtra(id: TraceShardId, bytes: Long) { check(id !in stagedExtra); stagedExtra[id] = bytes }
    @Synchronized fun finishStage(id: TraceShardId) { stagedExtra.remove(id) }
    @Synchronized fun previousDirty(id: TraceShardId): Long? = budget.previousDirty(id)
    @Synchronized fun restoreDirty(id: TraceShardId, prior: Long?) = budget.restoreDirty(id, prior)
    @Synchronized fun releaseDirty(id: TraceShardId) = budget.releaseDirty(id)
    @Synchronized fun dirtyBacklog(): Pair<Int, Long> = budget.dirtySnapshot()
    fun <T> submit(task: Callable<T>): Future<T> = executor.submit(task) // caller already reserved bytes
    /** Reserve through server-thread consumption, not merely until the worker finishes. */
    fun <T> submitRead(maxCount: Int, resultReservation: Int, task: Callable<T>): Future<T>? {
        if (!reserve(resultReservation, maxCount, queueByteLimit())) return null
        return try { executor.submit(task) }
        catch (error: Exception) { release(resultReservation); throw error }
    }
    /** Borrow the completed note writer's count slot; even saveQueueMax=1 can reconcile. */
    fun <T> submitReconciliationRead(resultReservation: Int, task: Callable<T>): Future<T>? {
        val accepted = synchronized(this) { budget.borrowNoteRead(resultReservation, queueByteLimit()) }
        if (!accepted) return null
        return try { executor.submit(task) }
        catch (error: Exception) { releaseReconciliationRead(resultReservation); throw error }
    }
    fun shutdown(timeoutMs: Long = 30_000L): Boolean {
        executor.shutdown()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        var interrupted = Thread.interrupted()
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return executor.isTerminated
                try { return executor.awaitTermination(remaining, TimeUnit.NANOSECONDS) }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
    @Synchronized fun backlog(): Pair<Int, Long> = budget.queueSnapshot()
}

/** This schema has no production migration path; old populated roots are left untouched. */
internal object LiveTraceRoot {
    private const val SCHEMA = "player-footprints-and-death-echoes-v4\n"
    private val SHARD = Regex("r\\.(-?\\d+)\\.(-?\\d+)\\.traces(?:\\.manifest(?:\\.bak)?)?")

    fun open(root: Path, dimension: ResourceLocation): Set<Pair<Int, Int>> = open(root, dimension, TraceArchive::forceDirectory)

    internal fun open(root: Path, dimension: ResourceLocation, preflight: (Path) -> Unit): Set<Pair<Int, Int>> {
        val oldDimension = root.parent.resolve("traces").resolve(dimension.namespace).resolve(dimension.path)
        if (directoryExists(oldDimension) && Files.list(oldDimension).use { it.findAny().isPresent }) {
            throw UnsupportedRootException("Legacy trace data at $oldDimension; explicit recovery is required")
        }
        val marker = root.resolve("schema")
        val hasRoot = directoryExists(root)
        if (TraceArchive.regularFileExists(marker)) {
            val expected = SCHEMA.toByteArray(Charsets.UTF_8)
            val observed = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(expected.size + 1) }
            if (!observed.contentEquals(expected)) throw UnsupportedRootException("Unsupported trace root schema: $marker")
            // Confirm the opened authority even after an interrupted initial schema publication.
            preflight(root)
        } else {
            if (hasRoot && Files.list(root).use { it.findAny().isPresent }) {
                throw UnsupportedRootException("Populated trace root without v4 schema: $root")
            }
            Files.createDirectories(root)
            preflight(root)
            FileChannel.open(marker, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { out ->
                val buffer = ByteBuffer.wrap(SCHEMA.toByteArray(Charsets.UTF_8))
                while (buffer.hasRemaining()) out.write(buffer)
                out.force(true)
            }
            TraceArchive.forceDirectory(root)
        }
        val directory = root.resolve(dimension.namespace).resolve(dimension.path)
        if (!directoryExists(directory)) return emptySet()
        val discovered = linkedSetOf<Pair<Int, Int>>()
        Files.list(directory).use { stream ->
            stream.forEach { path ->
                val name = path.fileName.toString()
                val match = SHARD.matchEntire(name)
                if (match != null) {
                    val x = match.groupValues[1].toIntOrNull() ?: throw UnsupportedRootException("Invalid shard coordinate: $path")
                    val z = match.groupValues[2].toIntOrNull() ?: throw UnsupportedRootException("Invalid shard coordinate: $path")
                    discovered += x to z
                    if (discovered.size > 100_000) throw UnsupportedRootException("Too many trace shard manifests in $directory")
                } else if (name.startsWith("r.") && (name.endsWith(".traces") || ".manifest" in name)) {
                    throw UnsupportedRootException("Unrecognized shard file $path")
                }
            }
        }
        return discovered
    }

    private fun directoryExists(path: Path): Boolean {
        val attributes = try { Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return false }
        if (!attributes.isDirectory) throw UnsupportedRootException("Trace root path is not a directory: $path")
        return true
    }
}

internal class UnsupportedRootException(message: String) : IllegalStateException(message)

internal object LiveShardReader {
    fun read(path: Path): ShardRead<TraceShardState> = try {
        if (!TraceArchive.hasManifest(path)) {
            if (TraceArchive.regularFileExists(path)) ShardRead.Unsupported("Unversioned legacy shard $path") else ShardRead.Absent
        } else {
            val snapshot = TraceArchive.readLatest(path)
            val state = snapshot.restore(TraceSerializer.decodeV4(snapshot.payload, path))
            ShardRead.Present(state)
        }
    } catch (error: TraceSerializer.UnsupportedShardVersionException) {
        ShardRead.Unsupported("$path: ${error.message}")
    } catch (error: TraceArchive.UnsupportedArchiveVersion) {
        ShardRead.Unsupported("$path: ${error.message}")
    } catch (error: java.io.IOException) {
        ShardRead.Unavailable("$path: ${error.message}")
    } catch (error: Exception) {
        ShardRead.Corrupt("$path: ${error.message}")
    }
}

/** Server-thread authority; I/O tasks may read/write only immutable archive values. */
class TraceStorageManager(
    private val level: ServerLevel,
    private val config: TracesConfig.Common,
    private val io: TraceIoCoordinator = TraceIoCoordinator(),
    private val ownsIo: Boolean = true,
) {
    companion object {
        internal fun dimensionRoot(worldRoot: Path, dimension: ResourceLocation): Path =
            worldRoot.toAbsolutePath().normalize().resolve("data/footprints_and_death_echoes")
                .resolve(dimension.namespace).resolve(dimension.path)
        private const val READ_SLOT_BYTES = 64 * 1024 * 1024 // worst-case encoded shard; retained until consumed
        private const val DISCOVERY_SLOT_BYTES = 8 * 1024 * 1024
    }
    private val log = LoggerFactory.getLogger(TraceStorageManager::class.java)
    private val MAX_PENDING_BYTES: Long get() = config.saveQueueBytes.get().toLong()
    private val worldRoot = level.server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize()
    private val root = worldRoot.resolve("data/footprints_and_death_echoes")
    private val dimension = level.dimension().location()
    private val dimensionName = dimension.toString()
    private val directory = dimensionRoot(worldRoot, dimension)
    private val loaded = LinkedHashMap<TraceShardId, TraceShardState>(16, 0.75f, true)
    private val reads = linkedMapOf<TraceShardId, Future<ShardRead<TraceShardState>>>()
    private val discovered = TraceShardCatalog()
    private val summaries = TraceSummaryIndex(includeLegacyMetrics = false)
    private var discovery: Future<Set<Pair<Int, Int>>>? = null
    private var discoveryIds: Iterator<Pair<Int, Int>>? = null
    private var lastDiscoverySliceTick = -1L
    private var discoveryComplete = false
    private var nextDiscoveryTick = 0L
    private val writes = linkedMapOf<TraceShardId, PendingWrite>()
    private val notes = linkedMapOf<UUID, PendingNote>()
    private val annotationOwners = linkedMapOf<Pair<UUID, BlockPos>, UUID>()
    private val annotationIds = linkedMapOf<UUID, TraceShardId>()
    private var annotationSelectionEpoch = 0L
    fun annotationSelectionEpoch(): Long = annotationSelectionEpoch
    private val unavailable = linkedMapOf<TraceShardId, ShardRead<Nothing>>()
    private val failedWrites = linkedSetOf<TraceShardId>()
    /** Sticky: an unexpected higher revision must never be overwritten by local authority. */
    private val conflicts = linkedSetOf<TraceShardId>()
    private var closed = false
    private var paused = false
    private var rejectedCaptures = 0L
    private var rejectedAnnotations = 0L
    private var omittedIncidental = 0L
    private var failure: String? = null
    private var ticks = 0L
    private var nextShutdownPollNanos = 0L

    private data class PendingWrite(
        val revision: Long, val generation: Long, val size: Int,
        val future: Future<Boolean>, val patch: Boolean = false,
    )
    private data class PendingNote(
        val id: UUID, val shard: TraceShardId, val requestId: UUID,
        val next: TraceAnnotation?, val previous: TraceAnnotation?, val expectedRevision: Int?,
        val size: Int, var future: Future<NoteWriteOutcome>, val publishedRevision: Long,
        val capturedGeneration: Long,
        val completion: (NoteMutationResult) -> Unit,
        var payload: ByteArray? = null,
        var reconciliation: Future<ShardRead<TraceShardState>>? = null,
        var indeterminateReported: Boolean = false,
        var retryAtTick: Long = 0L,
        var nextRecoveryTick: Long = 0L,
    )

    private sealed interface NoteWriteOutcome {
        data class Attempted(val payload: ByteArray, val durable: Boolean) : NoteWriteOutcome
        data class NotPublished(val error: Exception) : NoteWriteOutcome
    }

    private fun idFor(position: BlockPos): TraceShardId {
        val (x, z) = Geometry.worldToShard(position)
        return TraceShardId(dimensionName, x, z)
    }
    private fun idForChunk(x: Int, z: Int) = idFor(BlockPos(x shl 4, 0, z shl 4))
    private fun path(id: TraceShardId) = directory.resolve("r.${id.regionX}.${id.regionZ}.traces")

    /** Poll on the server thread; never wait on a future while handling a player or query. */
    private fun ready(): ShardRead<Nothing>? {
        failure?.let { return ShardRead.Unsupported(it) }
        if (discoveryComplete) return null
        if (ticks < nextDiscoveryTick) return ShardRead.Unavailable("Trace root retry pending")
        val task = discovery ?: run {
            val rootPath = root
            val dimensionId = dimension
            io.submitRead(config.saveQueueMax.get(), DISCOVERY_SLOT_BYTES, Callable { LiveTraceRoot.open(rootPath, dimensionId) })
                ?.also { discovery = it } ?: return ShardRead.Loading
        }
        if (!task.isDone) return ShardRead.Loading
        try {
            val iterator = discoveryIds ?: task.get().iterator().also { discoveryIds = it }
            val serverTick = level.server.tickCount.toLong()
            if (lastDiscoverySliceTick == serverTick) return ShardRead.Loading
            lastDiscoverySliceTick = serverTick
            repeat(4096) {
                if (!iterator.hasNext()) return@repeat
                val (x, z) = iterator.next()
                val id = TraceShardId(dimensionName, x, z)
                discovered += id
                summaries.schedule(id)
            }
            if (iterator.hasNext()) return ShardRead.Loading
            discoveryIds = null
            discovery = null
            io.release(DISCOVERY_SLOT_BYTES)
            discoveryComplete = true
            return null
        } catch (error: Exception) {
            discovery = null
            discoveryIds = null
            io.release(DISCOVERY_SLOT_BYTES)
            val cause = error.cause ?: error
            if (cause is UnsupportedRootException) {
                failure = "Trace root rejected: ${cause.message}"
                paused = true
                return ShardRead.Unsupported(requireNotNull(failure))
            }
            paused = true
            nextDiscoveryTick = ticks + 1L
            return ShardRead.Unavailable("Trace root I/O unavailable: ${cause.message}")
        }
    }
    private fun shard(id: TraceShardId): ShardRead<TraceShardState> {
        ready()?.let { return it }
        if (id in conflicts) return ShardRead.Unavailable("conflicting published revision for $id; manual recovery required")
        loaded[id]?.let { return ShardRead.Present(it) }
        unavailable[id]?.let { return it }
        if (id !in discovered && id !in reads) return ShardRead.Absent
        val read = reads[id]
        if (read == null) {
            val archivePath = path(id)
            io.submitRead(config.saveQueueMax.get(), READ_SLOT_BYTES, Callable { LiveShardReader.read(archivePath) })?.let { reads[id] = it }
            return ShardRead.Loading
        }
        if (!read.isDone) return ShardRead.Loading
        reads.remove(id)
        val result = try { read.get() } catch (error: Exception) {
            ShardRead.Unavailable("$id: ${error.cause?.message ?: error.message}")
        } finally { io.release(READ_SLOT_BYTES) }
        return when (result) {
            is ShardRead.Present -> admitPresentShard(loaded, id, result.value, ::makeRoom, summaries::acceptLoaded)
                ?: ShardRead.Unavailable("dirty shard cache is pinned").also { paused = true }
            ShardRead.Absent -> {
                if (id in discovered) {
                    val missing = ShardRead.Corrupt("Discovered shard $id has no valid manifest")
                    unavailable[id] = missing; paused = true; missing
                } else ShardRead.Absent
            }
            ShardRead.Loading -> ShardRead.Loading
            is ShardRead.Unavailable, is ShardRead.Corrupt, is ShardRead.Unsupported -> {
                @Suppress("UNCHECKED_CAST") val error = result as ShardRead<Nothing>
                unavailable[id] = error; paused = true; error
            }
        }
    }
    private fun readable(id: TraceShardId): TraceShardState? = when (val result = shard(id)) {
        is ShardRead.Present -> result.value
        ShardRead.Absent -> null
        else -> throw TraceReadUnavailableException(result)
    }
    private fun materialized(id: TraceShardId): TraceShardState? {
        readable(id)?.let { return it }
        if (!makeRoom(id)) { paused = true; return null }
        // Read-only absence does not occupy cache or summary capacity. A real mutation
        // will schedule its summary using the normal callbacks.
        return TraceShardState().also { loaded[id] = it }
    }
    private fun makeRoom(id: TraceShardId): Boolean {
        if (id in loaded) return true
        if (loaded.size < config.shardCacheSize.get()) return true
        val evict = loaded.entries.firstOrNull { (key, state) -> !state.dirty && key != summaries.workingId &&
            io.previousDirty(key) == null && key !in writes && notes.values.none { it.shard == key } }
            ?: return false
        loaded.remove(evict.key)
        // IDs are a compact catalog, not part of the shard LRU; preserve exact lookups after eviction.
        return true
    }
    /** Internal server-thread maintenance cursor; absence is safe, unknown archives are not. */
    fun maintenanceTile(x: Int, z: Int): ShardRead<TraceShardState> {
        ready()?.let { return it }
        val id = idForChunk(x, z)
        if (id !in discovered && id !in loaded) return ShardRead.Absent
        return shard(id)
    }

    /** Selected-note seen lookup uses its already-known tile, never an archive-wide ID search. */
    fun seenRevisionAt(player: UUID, annotation: UUID, chunkX: Int, chunkZ: Int): Int =
        when (val read = maintenanceTile(chunkX, chunkZ)) {
            is ShardRead.Present -> {
                if (read.value.annotationById(annotation) == null)
                    throw TraceReadUnavailableException(ShardRead.Loading)
                read.value.seenRevision(player, annotation)
            }
            ShardRead.Absent -> throw TraceReadUnavailableException(ShardRead.Loading)
            else -> throw TraceReadUnavailableException(read)
        }

    fun guidanceShard(regionX: Int, regionZ: Int): ShardRead<TraceShardState> =
        shard(TraceShardId(dimensionName, regionX, regionZ))

    fun readTile(x: Int, z: Int): ShardRead<TraceTileSnapshot> = when (val result = shard(idForChunk(x, z))) {
        is ShardRead.Present -> ShardRead.Present(result.value.traceTileSnapshot(x, z))
        ShardRead.Absent -> ShardRead.Absent
        else -> result as ShardRead<Nothing>
    }
    fun traceTileSnapshot(x: Int, z: Int): TraceTileSnapshot = when (val result = readTile(x, z)) {
        is ShardRead.Present -> result.value
        ShardRead.Absent -> TraceTileSnapshot(TraceTileId(x, z), 0L, emptyList())
        else -> throw TraceReadUnavailableException(result)
    }
    fun tileRevision(x: Int, z: Int) = traceTileSnapshot(x, z).revision
    fun pendingBlockCleanupCount(x: Int, z: Int): Int = 0
    fun queryTraceTile(x: Int, z: Int) = traceTileSnapshot(x, z).traces

    // Tile subscribers see all evidence; player traffic, discovery and return queries do not count campaigns.
    fun queryTraces(min: BlockPos, max: BlockPos): List<FootTrace> = query(min, max) { it.nearbyFootTraces(min, max) }
        .filter { com.goodcontent.footprintsanddeathechoes.domain.CampaignSource.of(it.sourcePlayerInternal) == null }
    fun queryTracesAfter(min: BlockPos, max: BlockPos, after: Long): List<FootTrace> =
        query(min, max) { it.nearbyFootTracesAfter(min, max, after) }
            .filter { com.goodcontent.footprintsanddeathechoes.domain.CampaignSource.of(it.sourcePlayerInternal) == null }
    fun queryAnnotations(min: BlockPos, max: BlockPos): List<TraceAnnotation> =
        query(min, max) { it.nearbyAnnotations(min, max) }
    private fun <T> query(min: BlockPos, max: BlockPos, select: (TraceShardState) -> List<T>): List<T> {
        val (minX, minZ) = Geometry.worldToShard(min)
        val (maxX, maxZ) = Geometry.worldToShard(max)
        val result = ArrayList<T>()
        for (x in minX..maxX) for (z in minZ..maxZ) {
            when (val read = shard(TraceShardId(dimensionName, x, z))) {
                is ShardRead.Present -> result.addAll(select(read.value))
                ShardRead.Absent -> Unit
                else -> throw TraceReadUnavailableException(read)
            }
        }
        return result
    }

    private fun mayMutate(id: TraceShardId): TraceShardState? {
        if (closed || paused || failure != null || id in conflicts || io.backlog().first >= config.saveQueueMax.get()) return null
        val state = try { materialized(id) } catch (_: TraceReadUnavailableException) { return null }
        // Leave room for the reserved note revision and a later merged snapshot, without wrapping the archive counter.
        return state?.takeIf { it.archiveRevision() < Long.MAX_VALUE - 2L }
    }
    fun addFootTrace(trace: FootTrace): Boolean = storeTrace(trace, false)
    internal fun deposit(trace: FootTrace): Boolean = storeTrace(trace, true)

    private fun storeTrace(incoming: FootTrace, field: Boolean): Boolean {
        require(incoming.levelKey == dimensionName)
        val id = idFor(incoming.blockPos)
        val state = mayMutate(id)
        val old = if (field) state?.traceById(incoming.id) else null
        val trace = if (field) com.goodcontent.footprintsanddeathechoes.domain.TrailField.merge(old, incoming) else incoming
        if (old === trace) return true
        if (!TraceSerializer.validFootTrace(trace)) {
            rejectedCaptures++
            omittedIncidental++
            return false
        }
        val addedBytes = if (old == null) traceStorageBytes(trace) + 21L else
            (traceStorageBytes(trace) - traceStorageBytes(old)).coerceAtLeast(0L)
        if (state == null || !state.canAdvanceTiles(1) || (old == null && state.counts().first >= 500_000) ||
            estimatedBytes(state) + addedBytes > 64L * 1024 * 1024 ||
            !io.reserveDirty(id, estimatedBytes(state) + addedBytes, config.saveQueueMax.get(), MAX_PENDING_BYTES)) {
            rejectedCaptures++
            omittedIncidental++
            // A capture rejection must never undo an existing disk-failure pause.
            paused = pauseAfterRejectedCapture(paused, state != null)
            return false
        }
        val before = state.currentGeneration()
        if (old == null) state.addFootTrace(trace) else state.replaceField(old, trace)
        summaries.traceChanged(id, before, state, old, trace)
        // Shrink conservative reservation only after the mutation is safely pinned.
        io.reserveDirty(id, estimatedBytes(state), config.saveQueueMax.get(), MAX_PENDING_BYTES)
        return true // memory accepted; crash can lose the unflushed footprint
    }
    private fun estimatedBytes(state: TraceShardState): Long {
        val (foot, annotations, seen) = state.counts()
        return 1024L + state.estimatedFootBytes + state.estimatedNoteBytes + 64L * seen +
            16L * state.tileRevisionCount() + 32L * state.noteReceipts.size +
            5L * (foot + annotations + seen)
    }
    private fun mutateFoot(id: TraceShardId, action: (TraceShardState) -> Int): Int {
        val state = mayMutate(id) ?: return 0
        val prior = io.previousDirty(id)
        if (!io.reserveDirty(id, estimatedBytes(state), config.saveQueueMax.get(), MAX_PENDING_BYTES)) { paused = true; return 0 }
        return try {
            val before = state.currentGeneration()
            action(state).also {
                if (state.currentGeneration() != before) summaries.schedule(id)
                if (state.dirty) io.reserveDirty(id, estimatedBytes(state), config.saveQueueMax.get(), MAX_PENDING_BYTES)
                else io.restoreDirty(id, prior)
            }
        } catch (error: Exception) { if (!state.dirty) io.restoreDirty(id, prior); throw error }
    }
    internal fun washBefore(pos: BlockPos, eventTime: Long): Boolean {
        val id = idFor(pos)
        if (shard(id) == ShardRead.Absent) return true
        val pin = pinFoot(id) ?: return false
        return try {
            pin.state.washBefore(pos, eventTime).also {
                if (pin.state.currentGeneration() != pin.generation) summaries.schedule(id)
            }
        } finally { finishFootPin(id, pin) }
    }

    fun removeByPosition(pos: BlockPos) { mutateFoot(idFor(pos)) { it.removeAtPosition(pos) } }
    fun removeBySupport(pos: BlockPos): Int = mutateFoot(idFor(pos)) { it.removeBySupport(pos) }
    fun removeTraceById(id: UUID, pos: BlockPos): Boolean = mutateFoot(idFor(pos)) { it.removeTraceById(id) } != 0
    fun pruneInvalidSupports(x: Int, z: Int, isValid: (TraceSupport) -> Boolean): Int =
        mutateFoot(idForChunk(x, z)) { it.pruneInvalidSupports(x, z) { support ->
            !shouldPruneInvalidSupport(support, { p -> level.chunkSource.getChunkNow(p.x shr 4, p.z shr 4) != null }, isValid)
        } }
    private data class FootPin(val id: TraceShardId, val state: TraceShardState, val prior: Long?, val generation: Long)

    private fun pinFoot(id: TraceShardId): FootPin? {
        val state = mayMutate(id) ?: return null
        val prior = io.previousDirty(id)
        if (!io.reserveDirty(id, estimatedBytes(state), config.saveQueueMax.get(), MAX_PENDING_BYTES)) {
            paused = true
            return null
        }
        return FootPin(id, state, prior, state.currentGeneration())
    }

    private fun finishFootPin(id: TraceShardId, pin: FootPin) {
        if (pin.state.currentGeneration() == pin.generation) {
            io.restoreDirty(id, pin.prior)
        } else {
            // A live edit keeps its pin for the normal flush. Shrink the conservative charge if possible.
            io.reserveDirty(id, estimatedBytes(pin.state), config.saveQueueMax.get(), MAX_PENDING_BYTES)
        }
    }

    private fun footShardIds(min: BlockPos, max: BlockPos): Sequence<TraceShardId> {
        val (minX, minZ) = Geometry.worldToShard(min)
        val (maxX, maxZ) = Geometry.worldToShard(max)
        return (minX..maxX).asSequence().flatMap { x -> (minZ..maxZ).asSequence().map { z -> TraceShardId(dimensionName, x, z) } }
    }

    fun removeFootTraces(min: BlockPos, max: BlockPos): Int =
        withPinnedTraceAuthorities(footShardIds(min, max).asIterable(), ::pinFoot, ::finishFootPin) { pins ->
            pins.sumOf { pin ->
                pin.state.removeFootTraces(min, max).also {
                    if (pin.state.currentGeneration() != pin.generation) summaries.schedule(pin.id)
                }
            }
        } ?: 0

    fun weakenAround(pos: BlockPos, radius: Int, factor: Double) {
        requireErosionFactor(factor)
        requireErosionRadius(radius)
        val min = pos.offset(-radius, 0, -radius)
        val max = pos.offset(radius, 0, radius)
        withPinnedTraceAuthorities(footShardIds(min, max).asIterable(), ::pinFoot, ::finishFootPin) { pins ->
            pins.forEach { pin ->
                pin.state.updateWeakness(pos, radius, factor)
                if (pin.state.currentGeneration() != pin.generation) summaries.schedule(pin.id)
            }
        }
    }

    fun weakenFootprint(id: UUID, pos: BlockPos, factor: Double): Boolean {
        requireErosionFactor(factor)
        val shardId = idFor(pos)
        return withPinnedTraceAuthorities(listOf(shardId), ::pinFoot, ::finishFootPin) { pins ->
            val pin = pins.single()
            val priorTrace = pin.state.traceById(id)
            pin.state.updateTraceWeakness(id, factor).also { changed ->
                if (changed) summaries.traceChanged(shardId, pin.generation, pin.state, priorTrace, pin.state.traceById(id))
            }
        } ?: false
    }

    /** Archive summaries progress on each server tick, independently of the 20-tick flush cadence. */
    fun tickSummaries(budget: Int = 4096): Int {
        if (budget <= 0 || ready() != null) return 0
        return summaries.tick({ id -> guidanceShard(id.regionX, id.regionZ) }, budget)
    }

    fun echoOwnerCount(owner: UUID): Int? =
        if (ready() != null || unavailable.isNotEmpty() || conflicts.isNotEmpty()) null else summaries.echoCount(owner)

    fun regionalSurvivingStrength(position: BlockPos, minY: Int, maxY: Int): Float {
        ready()?.let { throw TraceReadUnavailableException(it) }
        val id = idFor(position)
        unavailable[id]?.let { throw TraceReadUnavailableException(it) }
        if (id in conflicts) throw TraceReadUnavailableException(ShardRead.Loading)
        if (id !in discovered && id !in loaded) return 0f
        return summaries.regionalStrength(id, loaded[id], minY, maxY) ?: throw TraceReadUnavailableException(ShardRead.Loading)
    }

    fun serverSurvivingStrength(): Float? =
        if (ready() != null || unavailable.isNotEmpty() || conflicts.isNotEmpty()) null else summaries.serverStrength()

    fun serverPercentile(strength: Float): Float? =
        if (ready() != null || unavailable.isNotEmpty() || conflicts.isNotEmpty()) null else summaries.percentile(strength)

    fun allStorageShards(): Sequence<TraceShardState> = loaded.values.toList().asSequence()
    fun allLivingFootTraces(): List<FootTrace> = loaded.values.flatMap { it.footTracesSnapshot().filter(FootTrace::surviving) }
    fun shardIdsWithLivingTraces(radiusLimit: Int = 64): List<TraceShardId> =
        loaded.filterValues { state -> state.footTracesSnapshot().any(FootTrace::surviving) }.keys.toList()
    fun allSurvivingFootTraces(levelKey: String): List<FootTrace> {
        ready()?.let { throw TraceReadUnavailableException(it) }
        return discovered.candidates(loaded.keys).sortedWith(compareBy({ it.regionX }, { it.regionZ }))
            .flatMap { readable(it)?.footTracesSnapshot().orEmpty().filter { t -> t.levelKey == levelKey && t.surviving } }
    }
    fun allAnnotations(): List<TraceAnnotation> {
        ready()?.let { throw TraceReadUnavailableException(it) }
        return discovered.candidates(loaded.keys).sortedWith(compareBy({ it.regionX }, { it.regionZ }))
            .flatMap { readable(it)?.annotationsSnapshot().orEmpty() }
    }
    private fun resolveNoteAuthority(id: UUID): LocatedTraceNote? {
        ready()?.let { throw TraceReadUnavailableException(it) }
        val cached = annotationIds[id]
        val known = summaries.knownNoteShard(id)
        resolveTraceNote(id, cached, annotationIds, ::readable)?.let { return it }
        if (known != cached) resolveTraceNote(id, known, annotationIds, ::readable)?.let { return it }
        if (unavailable.isNotEmpty() || conflicts.isNotEmpty() || !summaries.ready())
            throw TraceReadUnavailableException(ShardRead.Loading)
        val complete = summaries.noteShard(id)?.takeIf { it != cached && it != known }
        return resolveTraceNote(id, complete, annotationIds, ::readable)
    }

    fun annotationById(id: UUID): TraceAnnotation? = resolveNoteAuthority(id)?.note
    fun annotationEcho(id: UUID): com.goodcontent.footprintsanddeathechoes.domain.AnnotationEchoRecord? =
        annotationById(id)?.let { a -> a.encodedEcho?.let { bytes ->
            com.goodcontent.footprintsanddeathechoes.domain.AnnotationEchoRecord(a.id, a.revision, a.createdByInternal, bytes.copyOf())
        } }
    fun getSeen(player: UUID, annotation: UUID): Int =
        resolveNoteAuthority(annotation)?.state?.seenRevision(player, annotation) ?: 0

    fun setSeen(player: UUID, annotation: UUID, revision: Int): Boolean {
        if (closed || revision < 0) return false
        val located = resolveNoteAuthority(annotation) ?: return false
        if (located.state.seenRevision(player, annotation) >= revision) return true
        val id = located.shard
        val state = mayMutate(id) ?: return false
        if (state.annotationById(annotation) == null) return false
        if (state.seenRevision(player, annotation) >= revision) return true
        val prior = io.previousDirty(id)
        if (!io.reserveDirty(id, estimatedBytes(state) + 69L, config.saveQueueMax.get(), MAX_PENDING_BYTES)) {
            paused = true; return false
        }
        val before = state.currentGeneration()
        synchronized(state) {
            val existing = state.seenStates.byKey(annotation, player)
            if (existing != null) {
                if (revision > existing.highestRevision) {
                    state.seenStates.replace(SeenStateRecord(annotation, player, revision))
                    state.invalidateAnnotationViews(); state.markDirty()
                }
            } else if (state.seenStates.size < 1_000_000 && estimatedBytes(state) + 69L <= 64L * 1024 * 1024) {
                val added = SeenStateRecord(annotation, player, revision)
                state.seenStates += added; state.indexSeen(added)
                state.invalidateAnnotationViews(); state.markDirty()
            } else paused = true
        }
        if (state.currentGeneration() != before) summaries.nonAggregateChanged(id, before, state)
        if (state.dirty) io.reserveDirty(id, estimatedBytes(state), config.saveQueueMax.get(), MAX_PENDING_BYTES)
        else io.restoreDirty(id, prior)
        return state.seenRevision(player, annotation) >= revision
    }

    /** Disposable scenes can wait before submitting; ordinary editor writes still report BUSY. */
    internal fun publicationPending(position: BlockPos): Boolean {
        val id = idFor(position)
        return id in writes || notes.values.any { it.shard == id }
    }

    /** Gate2 replaces sync command callers with this completion API. No sync ACK can claim durability. */
    fun stageNote(
        requestId: UUID, id: UUID, expectedRevision: Int?, replacement: TraceAnnotation?,
        completion: (NoteMutationResult) -> Unit,
    ): NoteMutationResult {
        if (closed || paused || failure != null) return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE)
        val shardId = try {
            replacement?.let { idFor(it.position) } ?: resolveNoteAuthority(id)?.shard
        } catch (_: TraceReadUnavailableException) { return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE) }
            ?: return NoteMutationResult.Rejected(NoteRejectReason.NOT_FOUND)
        if (notes.containsKey(id) || notes.values.any { it.requestId == requestId } ||
            !canStageShard(notes.values.map { it.shard }, shardId, shardId in writes))
            return NoteMutationResult.Rejected(NoteRejectReason.BUSY)
        val state = mayMutate(shardId) ?: return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE)
        val prior = state.annotationById(id)
        if (prior?.revision != expectedRevision) return NoteMutationResult.Rejected(NoteRejectReason.REVISION_CONFLICT)
        if (prior == null && replacement == null) return NoteMutationResult.Rejected(NoteRejectReason.NOT_FOUND)
        if (replacement != null) {
            if (replacement.id != id || replacement.revision != (prior?.revision ?: 0) + 1 ||
                (prior != null && (prior.position != replacement.position || prior.targetBlock != replacement.targetBlock ||
                    prior.createdByInternal != replacement.createdByInternal || prior.team != replacement.team)))
                return NoteMutationResult.Rejected(NoteRejectReason.INVALID_INPUT)
            try {
                com.goodcontent.footprintsanddeathechoes.domain.AnnotationComponents.validate(
                    replacement.text, replacement.icon, replacement.color, replacement.encodedEcho != null)
                if (!replacement.sameEchoAs(prior)) {
                    replacement.encodedEcho?.let { com.goodcontent.footprintsanddeathechoes.logic.AnnotationEchoValidation.decode(it) }
                }
            } catch (_: IllegalArgumentException) { return NoteMutationResult.Rejected(NoteRejectReason.INVALID_INPUT) }
            val targetKey = replacement.createdByInternal to replacement.targetBlock
            val conflicting = try {
                queryAnnotations(replacement.position, replacement.position).any {
                    it.id != id && it.createdByInternal == replacement.createdByInternal && it.targetBlock == replacement.targetBlock
                }
            } catch (_: TraceReadUnavailableException) { return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE) }
            if (annotationOwners.containsKey(targetKey) || conflicting) return NoteMutationResult.Rejected(NoteRejectReason.TARGET_BUSY)
            annotationOwners[targetKey] = id
        }
        if (replacement != null && prior == null && state.counts().second >= 16_384) {
            annotationOwners.remove(replacement.createdByInternal to replacement.targetBlock)
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_CAPACITY)
        }
        if (id !in state.noteReceipts && state.noteReceipts.size >= 500_000) {
            replacement?.let { annotationOwners.remove(it.createdByInternal to it.targetBlock) }
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_CAPACITY)
        }
        val originalDirty = io.previousDirty(shardId)
        val projected = estimatedBytes(state) + (replacement?.let(::annotationStorageBytes) ?: 0L) -
            (prior?.let(::annotationStorageBytes) ?: 0L) +
            (if (replacement != null) 5L else 0L) - (if (prior != null) 5L else 0L) +
            (if (id !in state.noteReceipts) 32L else 0L)
        val estimate = maxOf(projected, estimatedBytes(state))
        fun undo() {
            io.restoreDirty(shardId, originalDirty)
            replacement?.let { annotationOwners.remove(it.createdByInternal to it.targetBlock) }
        }
        if (estimate > 64L * 1024L * 1024L ||
            !io.reserveDirty(shardId, estimate, config.saveQueueMax.get(), MAX_PENDING_BYTES)) {
            replacement?.let { annotationOwners.remove(it.createdByInternal to it.targetBlock) }
            paused = true; rejectedAnnotations++
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_CAPACITY)
        }
        val reserved = estimate.toInt()
        if (!io.reserveNote(reserved, config.saveQueueMax.get(), MAX_PENDING_BYTES)) {
            undo(); paused = true; rejectedAnnotations++
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_CAPACITY)
        }
        if (state.archiveRevision() >= Long.MAX_VALUE - 2L) {
            io.releaseNote(reserved); undo()
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_CAPACITY)
        }
        val publishRevision = state.archiveRevision() + 2L
        if (!io.chargeSnapshot(level.server.tickCount, estimate)) {
            io.releaseNote(reserved); undo()
            return NoteMutationResult.Rejected(NoteRejectReason.BUSY)
        }
        val snapshot = try { state.persistenceSnapshot() } catch (error: Exception) {
            io.releaseNote(reserved); undo(); paused = true
            log.error("Trace note snapshot failed: {}", shardId, error)
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE)
        }
        val next = replacement?.copy()
        val archivePath = path(shardId)
        val bounds = Geometry.shardToBounds(shardId.regionX, shardId.regionZ)
        val future = try {
            io.submit(Callable {
                val payload = try {
                    val staged = snapshot.withNote(id, next, requestId, publishRevision)
                    TraceSerializer.encodeV4(staged, bounds, reserved)
                } catch (error: Exception) { return@Callable NoteWriteOutcome.NotPublished(error) }
                publishNote(archivePath, payload, publishRevision)
            })
        } catch (error: Exception) {
            io.releaseNote(reserved); undo(); paused = true
            return NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE)
        }
        notes[id] = PendingNote(id, shardId, requestId, next, prior, expectedRevision,
            reserved, future, publishRevision, snapshot.generation, completion)
        io.stageExtra(shardId, maxOf(0L, projected - estimatedBytes(state)))
        return NoteMutationResult.Pending(requestId)
    }
    private fun publishNote(path: Path, payload: ByteArray, revision: Long): NoteWriteOutcome.Attempted =
        NoteWriteOutcome.Attempted(payload, try { TraceArchive.publish(path, payload, revision) }
        catch (error: Exception) { log.warn("Trace note publication unconfirmed: {}", path, error); false })

    private fun completeNote(note: PendingNote) {
        if (!note.future.isDone) return
        when (val outcome = try { note.future.get() } catch (_: Exception) { null }) {
            is NoteWriteOutcome.NotPublished -> {
                log.error("Trace note could not be encoded before publication: {}", note.shard, outcome.error)
                resolveNote(note, NoteMutationResult.Rejected(NoteRejectReason.INVALID_INPUT))
                return
            }
            is NoteWriteOutcome.Attempted -> {
                note.payload = outcome.payload
                if (outcome.durable) {
                    resolveNote(note, NoteMutationResult.Committed(note.requestId, note.next, note.id, note.next?.revision ?: note.expectedRevision ?: 0))
                    return
                }
            }
            null -> Unit // Unknown worker failure; never pretend publication did not occur.
        }
        if (note.retryAtTick == 0L) note.retryAtTick = ticks + 1L
        if (mayStartNoteRecovery(note.reconciliation != null, ticks, note.nextRecoveryTick)) {
            // Failed reads, missing heads and double poll in one flush may not spin I/O every server tick.
            note.nextRecoveryTick = ticks + 1L
            val archivePath = path(note.shard)
            val noteId = note.id
            val request = note.requestId
            val proposed = note.publishedRevision
            note.reconciliation = try {
                io.submitReconciliationRead(READ_SLOT_BYTES, Callable {
                    val observed = LiveShardReader.read(archivePath)
                    if (observed is ShardRead.Present && observed.value.archiveRevision() == proposed &&
                        observed.value.noteReceipts[noteId] == request) {
                        try {
                            if (!TraceArchive.confirmDurable(archivePath, proposed))
                                ShardRead.Unavailable("publication changed during durability verification")
                            else observed
                        } catch (error: Exception) { ShardRead.Unavailable("directory durability unconfirmed: ${error.message}") }
                    } else observed
                })
            } catch (_: java.util.concurrent.RejectedExecutionException) { null }
        }
        val reconciliation = note.reconciliation
        if (reconciliation == null) {
            paused = true
            if (!note.indeterminateReported) {
                note.indeterminateReported = true
                note.completion(NoteMutationResult.Indeterminate(note.requestId))
            }
            return
        }
        if (reconciliation.isDone) {
            val read = try { reconciliation.get() } catch (_: Exception) { ShardRead.Unavailable("read failed") }
                .also { io.releaseReconciliationRead(READ_SLOT_BYTES) }
            note.reconciliation = null
            when (classifyNoteRecovery(read, note.id, note.requestId, note.publishedRevision, note.shard in discovered)) {
                NoteRecoveryDecision.COMMITTED -> {
                    resolveNote(note, NoteMutationResult.Committed(note.requestId, note.next, note.id, note.next?.revision ?: note.expectedRevision ?: 0)); return
                }
                NoteRecoveryDecision.CONFLICT -> {
                    // A different published head cannot prove this request was never durable earlier.
                    resolveNote(note, NoteMutationResult.Indeterminate(note.requestId, terminal = true)); return
                }
                NoteRecoveryDecision.RETRY_EXACT -> if (ticks >= note.retryAtTick) {
                    // This is the SAME immutable snapshot, request ID and revision; never allocate a new note identity.
                    val archivePath = path(note.shard)
                    val payload = note.payload
                    val revision = note.publishedRevision
                    if (payload != null) try {
                        note.future = io.submit(Callable { publishNote(archivePath, payload, revision) })
                        note.retryAtTick = ticks + 1L
                        return
                    } catch (_: java.util.concurrent.RejectedExecutionException) { /* unresolved; keep authority pinned */ }
                }
                NoteRecoveryDecision.INDETERMINATE -> Unit
            }
        }
        paused = true
        if (!note.indeterminateReported) {
            note.indeterminateReported = true
            note.completion(NoteMutationResult.Indeterminate(note.requestId))
        }
    }
    private fun resolveNote(note: PendingNote, result: NoteMutationResult) {
        io.finishStage(note.shard)
        if (result is NoteMutationResult.Committed) {
            annotationSelectionEpoch++
            discovered.published(note.shard)
            loaded[note.shard]?.let { state ->
                val before = state.currentGeneration()
                state.applyCommittedAnnotation(note.id, note.next, note.requestId, note.capturedGeneration, note.publishedRevision)
                summaries.noteChanged(note.shard, before, state, note.previous, note.next)
            }
            if (note.next != null) annotationIds[note.id] = note.shard else annotationIds.remove(note.id)
        } else if (result is NoteMutationResult.Indeterminate) {
            // Unexpected revision requires explicit recovery, never blind rewrite.
            paused = true
            conflicts.add(note.shard)
        }
        notes.remove(note.id)
        val live = loaded[note.shard]
        if (live?.dirty == true) {
            if (!io.reserveDirty(note.shard, estimatedBytes(live), config.saveQueueMax.get(), MAX_PENDING_BYTES)) paused = true
        } else io.releaseDirty(note.shard)
        note.next?.let { annotationOwners.remove(it.createdByInternal to it.targetBlock) }
        io.releaseNote(note.size)
        note.completion(result)
    }
    private fun flushDirty() {
        val staged = notes.values.mapTo(HashSet()) { it.shard }
        for ((id, state) in loaded) {
            if (!shouldSubmitLatestSnapshot(state.dirty, id in writes, id in staged, id in conflicts)) continue
            val estimate = estimatedBytes(state)
            if (estimate > SNAPSHOT_COPY_BYTES_PER_TICK) { paused = true; continue }
            val reserved = estimate.toInt()
            if (!io.reserve(reserved, config.saveQueueMax.get(), MAX_PENDING_BYTES)) {
                paused = true
                continue
            }
            if (!closed && !io.chargeSnapshot(level.server.tickCount, estimate)) {
                io.release(reserved)
                break // yield the next shard intact; dirty authority is still reserved
            }
            flush(id, state, reserved)
        }
    }
    private fun flush(id: TraceShardId, state: TraceShardState, reserved: Int) {
        // Reserve the conservative checkpoint cost (validation may need the previous head).
        val delta = state.patch()
        if (delta != null) {
            val archivePath = path(id)
            try {
                val write = io.submit(Callable { TraceArchive.append(archivePath, delta) })
                writes[id] = PendingWrite(delta.revision, delta.generation, reserved, write, patch = true)
            } catch (error: Exception) {
                io.release(reserved); paused = true; log.error("Trace patch failed: {}", id, error)
            }
            return
        }
        val snapshot = try { state.persistenceSnapshot() } catch (error: Exception) {
            io.release(reserved); paused = true; log.error("Trace snapshot failed: {}", id, error); return
        }
        val archivePath = path(id)
        val bounds = Geometry.shardToBounds(id.regionX, id.regionZ)
        val future = try {
            io.submit(Callable {
                // Encoding and publication consume only detached records, never live state or indexes.
                val bytes = TraceSerializer.encodeV4(snapshot, bounds, reserved)
                TraceArchive.publish(archivePath, bytes, snapshot.archiveRevision)
            })
        } catch (error: Exception) {
            io.release(reserved); paused = true; return
        }
        writes[id] = PendingWrite(snapshot.archiveRevision, snapshot.generation, reserved, future)
    }
    private fun completeWrites() {
        for ((id, pending) in writes.toList()) {
            if (!pending.future.isDone) continue
            val saved = try { pending.future.get() } catch (error: Exception) {
                log.warn("Trace archive write failed: {}", id, error); null
            }
            when (saved) {
                true -> {
                    discovered.published(id)
                    loaded[id]?.let { state ->
                        state.published(pending.revision, pending.generation, pending.patch)
                    }
                    if (loaded[id]?.dirty != true) io.releaseDirty(id)
                    failedWrites.remove(id)
                }
                false -> {
                    log.warn("Trace archive snapshot conflict: shard={} requestedRevision={}", id, pending.revision)
                    paused = true; conflicts.add(id)
                }
                null -> { paused = true; failedWrites.add(id) }
            }
            writes.remove(id)
            io.release(pending.size)
        }
    }
    /** Deliver finished immutable I/O on every server tick; never hold UI ACK for the 20-tick retry cadence. */
    fun pollCompletions() {
        completeWrites()
        notes.values.toList().forEach(::completeNote)
    }

    /** One retry window each 20 ticks; never discard the accepted dirty authority on outage. */
    fun tickFlush() {
        ticks++
        // Discovery cannot own dirty shards until its cursor reaches the end. During
        // shutdown, consume any completed result directly and do not submit more probes
        // or wait for a Minecraft tick that can no longer advance the cursor.
        if (closed && !discoveryComplete) {
            if (discovery?.isDone == true) {
                discovery = null
                discoveryIds = null
                io.release(DISCOVERY_SLOT_BYTES)
            }
            return
        }
        ready() // recover discovery or retry transient startup I/O on this 20-tick cadence only
        reads.keys.toList().forEach { id -> if (reads[id]?.isDone == true && id !in unavailable) shard(id) }
        pollCompletions()
        if (paused) {
            unavailable.keys.toList().forEach { id ->
                if (id !in reads) {
                    val archivePath = path(id)
                    try { io.submitRead(config.saveQueueMax.get(), READ_SLOT_BYTES, Callable { LiveShardReader.read(archivePath) })?.let { reads[id] = it } }
                    catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
                val task = reads[id] ?: return@forEach
                if (task.isDone) {
                    reads.remove(id)
                    val result = try { task.get() } catch (_: Exception) { ShardRead.Unavailable("retry read failed") }
                    io.release(READ_SLOT_BYTES)
                    when (result) {
                        is ShardRead.Present -> {
                            // Use the same capacity and bounded summary path as a first read. If
                            // all entries are pinned, keep the retry frontier and never evict authority.
                            if (admitPresentShard(loaded, id, result.value, ::makeRoom, summaries::acceptLoaded) != null) unavailable.remove(id)
                        }
                        ShardRead.Absent -> if (id !in discovered) unavailable.remove(id)
                        else -> Unit
                    }
                }
            }
            notes.values.toList().forEach(::completeNote)
            // Resolve accepted dirty authority before reopening mutation admission.
            flushDirty()
            if (failure == null && canReopenAdmission(conflicts.size, unavailable.size, failedWrites.size,
                    notes.size, writes.size, loaded.values.count { it.dirty }, io.backlog().first < config.saveQueueMax.get()))
                paused = false
            return
        }
        flushDirty()
    }
    internal fun outageFrontier(): StorageOutageFrontier = StorageOutageFrontier(
        rejectedCaptures, rejectedAnnotations, unavailable.keys + conflicts + failedWrites,
        writeAdmissionPaused = paused,
    )
    fun omittedCaptures(): Long = omittedIncidental
    fun stopAdmission() { closed = true }
    /** Called on the server thread until clean or deadline, before the sole worker shuts down. */
    fun drainShutdownStep(): Boolean {
        check(closed) { "stop admission before draining" }
        val now = System.nanoTime()
        if (now >= nextShutdownPollNanos) {
            nextShutdownPollNanos = now + TimeUnit.SECONDS.toNanos(1)
            tickFlush()
        }
        return writes.isEmpty() && notes.isEmpty() && reads.isEmpty() && discovery == null &&
            loaded.values.none { it.dirty } && io.dirtyBacklog().first == 0
    }
    fun close() {
        if (closed) return
        stopAdmission()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        if (!drainArchiveBeforeShutdown(deadline) { drainShutdownStep() }) {
            log.error("Timed out submitting standalone Traces dirty authority before shutdown")
        }
        if (ownsIo) {
            val remaining = TimeUnit.NANOSECONDS.toMillis((deadline - System.nanoTime()).coerceAtLeast(0))
            if (!io.shutdown(remaining)) log.error("Timed out draining standalone Traces archive I/O")
            finishShutdown()
        }
        if (writes.isNotEmpty() || notes.isNotEmpty() || loaded.values.any { it.dirty })
            log.error("Trace shutdown has unresolved authority: dimension={} dirty={} writes={} notes={}",
                dimensionName, loaded.values.count { it.dirty }, writes.size, notes.size)
    }
    internal fun finishShutdown() {
        completeWrites()
        notes.values.toList().forEach(::completeNote)
        reads.entries.toList().forEach { (id, task) ->
            if (task.isDone) {
                reads.remove(id)
                io.release(READ_SLOT_BYTES)
            }
        }
        if (discovery?.isDone == true) {
            discovery = null
            io.release(DISCOVERY_SLOT_BYTES)
        }
        if (writes.isNotEmpty() || notes.isNotEmpty() || reads.isNotEmpty() || loaded.values.any { it.dirty })
            log.error("Trace archive shutdown unresolved: dimension={} dirty={} writes={} notes={} reads={} conflicts={}",
                dimensionName, loaded.values.count { it.dirty }, writes.size, notes.size, reads.size, conflicts)
    }
}

enum class NoteRejectReason { STORAGE_UNAVAILABLE, STORAGE_CAPACITY, NOT_FOUND, BUSY, TARGET_BUSY, REVISION_CONFLICT, INVALID_INPUT, PERMISSION, OUT_OF_REACH }

sealed interface NoteMutationResult {
    data class Pending(val requestId: UUID) : NoteMutationResult
    data class Committed(val requestId: UUID, val annotation: TraceAnnotation?,
                         val annotationId: UUID? = annotation?.id, val revision: Int = annotation?.revision ?: 0) : NoteMutationResult
    data class Rejected(val reason: NoteRejectReason) : NoteMutationResult
    data class Indeterminate(val requestId: UUID, val terminal: Boolean = false) : NoteMutationResult
}
