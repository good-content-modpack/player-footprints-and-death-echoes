package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import net.minecraft.core.BlockPos
import java.util.TreeMap
import java.util.UUID

/** DataOutput.writeUTF's modified UTF-8 length, including its two-byte prefix. */
private fun modifiedUtfSize(text: String): Long = 2L + text.sumOf { char ->
    when { char.code == 0 -> 2L; char.code <= 0x7f -> 1L; char.code <= 0x7ff -> 2L; else -> 3L }
}
internal fun traceStorageBytes(trace: FootTrace): Long =
    88L + modifiedUtfSize(trace.id.toString()) + modifiedUtfSize(trace.levelKey) +
        (trace.support?.let { 12L + modifiedUtfSize(it.blockId.toString()) } ?: 0L)

internal fun annotationStorageBytes(note: TraceAnnotation): Long =
    76L + modifiedUtfSize(note.id.toString()) + modifiedUtfSize(note.text) + modifiedUtfSize(note.icon) +
        modifiedUtfSize(note.team.id) + (note.encodedEcho?.size ?: 0).toLong()

// At most one shard-width in any direction, keeping synchronous shard admission bounded.
internal fun requireErosionRadius(radius: Int) { require(radius in 0..256) { "erosion radius must be between 0 and 256 blocks" } }

internal fun requireErosionFactor(factor: Double) {
    require(factor in 0.0..1.0) { "erosion factor must be finite and between zero and one" }
}

internal data class TracePersistenceSnapshot(
    val footTraces: List<FootTrace>, val annotations: List<TraceAnnotation>, val seenStates: List<SeenStateRecord>,
    val tileRevisions: Map<TraceTileId, Long>, val noteReceipts: Map<UUID, UUID>,
    val generation: Long, val archiveRevision: Long,
) {
    fun withNote(id: UUID, replacement: TraceAnnotation?, request: UUID, revision: Long): TracePersistenceSnapshot =
        copy(annotations = buildList {
            annotations.filterTo(this) { it.id != id }
            replacement?.let(::add)
        }, seenStates = if (replacement != null) seenStates else seenStates.filter { it.annotationId != id },
            noteReceipts = LinkedHashMap(noteReceipts).apply { put(id, request) }, archiveRevision = revision)
}

class TraceShardState {
    internal val footTraces: TraceRecordSet = TraceRecordSet()
    /** Incrementally maintained encoded-record admission estimate; never walk history per capture. */
    internal var estimatedFootBytes: Long = 0
        private set
    internal var estimatedNoteBytes: Long = 0
        private set
    internal val annotations: AnnotationRecordSet = AnnotationRecordSet()
    internal val seenStates: SeenRecordSet = SeenRecordSet()
    /** Last published mutation identity per note, including deleted notes. */
    internal val noteReceipts: MutableMap<UUID, UUID> = linkedMapOf()
    private val tileRevisions: MutableMap<TraceTileId, Long> = mutableMapOf()
    private val tracesByTile: MutableMap<TraceTileId, LinkedHashMap<UUID, FootTrace>> = mutableMapOf()
    private val livingTraceCounts: MutableMap<TraceTileId, Int> = mutableMapOf()
    private val traceOrdinalById: MutableMap<UUID, Long> = mutableMapOf()
    private val traceIdsByTileOrdinal = TreeMap<TraceTileId, TreeMap<Long, UUID>>(summaryTileOrder)
    private var nextTraceOrdinal = 1L
    /** Rebuildable temporal candidates; spatial bounds remain an exact final filter. */
    private val tracesByCreatedAt: NavigableTraceIndex = NavigableTraceIndex()
    private val tracesById: MutableMap<UUID, FootTrace> = mutableMapOf()
    private val tracesBySupport: MutableMap<BlockPos, MutableSet<UUID>> = mutableMapOf()
    private val tracesByPosition: MutableMap<BlockPos, MutableSet<UUID>> = mutableMapOf()
    private val annotationsById: MutableMap<UUID, TraceAnnotation> = mutableMapOf()
    private val annotationsByTile: MutableMap<TraceTileId, LinkedHashMap<UUID, TraceAnnotation>> = mutableMapOf()
    private val noteOrdinalById: MutableMap<UUID, Long> = mutableMapOf()
    private val noteIdsByTileOrdinal = TreeMap<TraceTileId, TreeMap<Long, UUID>>(summaryTileOrder)
    private var nextNoteOrdinal = 1L
    private val seenByAnnotation: MutableMap<UUID, MutableSet<Pair<UUID, UUID>>> = mutableMapOf()
    @Volatile
    var dirty: Boolean = false
        private set
    private var generation: Long = 0
    private var nextTileRevision: Long = 1
    private val changes = FieldChanges()
    private val dirtyFields = linkedMapOf<UUID, Long>()
    private var fullSaveAt = 0L
    private var durableRevision = -1L
    private var patches = 0

    internal fun delta(tile: TraceTileId, from: Long): List<FootTrace>? =
        changes.since(tile, from)?.map { tracesById[it] ?: return null }

    internal fun loadedBase(revision: Long, depth: Int) {
        durableRevision = revision; patches = depth
        dirtyFields.clear(); fullSaveAt = 0
    }

    internal fun patch(): FieldPatch? {
        if (durableRevision < 0 || fullSaveAt != 0L || patches >= MAX_FIELD_PATCHES ||
            dirtyFields.size !in 1..MAX_PATCH_ROWS) return null
        return FieldPatch(durableRevision, archiveRevision, generation,
            dirtyFields.keys.associateWith { tracesById[it] }, tileRevisions.toMap())
    }

    internal fun published(revision: Long, through: Long, patch: Boolean) {
        durableRevision = revision
        patches = if (patch) patches + 1 else 0
        if (fullSaveAt <= through) fullSaveAt = 0
        dirtyFields.entries.removeIf { it.value <= through }
        clearDirtyIfUnchanged(through)
    }
    private var archiveRevision: Long = 0
    /** Path-invalidating revision. Additive captures and non-erasing rain retain valid routes. */
    private var guidanceRevision: Long = 0
    private var annotationRevision: Long = 0
    private var summaryObserver: SummaryMutationObserver? = null

    @Synchronized internal fun attachSummaryObserver(observer: SummaryMutationObserver) {
        check(summaryObserver == null) { "Concurrent summary work for one shard" }
        summaryObserver = observer
    }
    @Synchronized internal fun detachSummaryObserver(observer: SummaryMutationObserver) {
        if (summaryObserver === observer) summaryObserver = null
    }

    @Synchronized internal fun summaryHorizons(): Pair<Long, Long> = nextTraceOrdinal - 1L to nextNoteOrdinal - 1L
    @Synchronized internal fun nextSummaryTrace(after: SummaryRowPosition?, horizon: Long): Pair<SummaryRowPosition, FootTrace?>? =
        nextSummaryRow(traceIdsByTileOrdinal, after, horizon)?.let { (pos, id) -> pos to id?.let { requireNotNull(tracesById[it]) } }
    @Synchronized internal fun nextSummaryNote(after: SummaryRowPosition?, horizon: Long): Pair<SummaryRowPosition, TraceAnnotation?>? =
        nextSummaryRow(noteIdsByTileOrdinal, after, horizon)?.let { (pos, id) -> pos to id?.let { requireNotNull(annotationsById[it]) } }

    @Synchronized
    fun markDirty() {
        fullSaveAt = generation + 1
        generation++
        archiveRevision++
        dirty = true
    }

    @Synchronized
    fun snapshot(): Pair<TraceShardState, Long> {
        val copy = TraceShardState()
        copy.footTraces.addAll(footTraces)
        copy.estimatedFootBytes = estimatedFootBytes
        copy.estimatedNoteBytes = estimatedNoteBytes
        // Annotation positions are immutable and echo bytes are defensively copied at ingress/egress.
        copy.annotations.addAll(annotations)
        copy.seenStates.addAll(seenStates)
        copy.noteReceipts.putAll(noteReceipts)
        copy.footTraces.forEach(copy::indexTrace)
        copy.annotations.forEach(copy::indexAnnotation)
        copy.seenStates.forEach(copy::indexSeen)
        copy.tileRevisions.putAll(tileRevisions)
        copy.nextTileRevision = nextTileRevision
        copy.archiveRevision = archiveRevision
        copy.guidanceRevision = guidanceRevision
        copy.annotationRevision = annotationRevision
        return copy to generation
    }

    /** Only data needed by the codec; no live query or ordinal indexes are built or shared. */
    @Synchronized
    internal fun persistenceSnapshot(): TracePersistenceSnapshot = TracePersistenceSnapshot(
        footTraces.toList(), annotations.toList(), seenStates.toList(), tileRevisions.toMap(), noteReceipts.toMap(),
        generation, archiveRevision,
    )

    @Synchronized
    internal fun archiveRevision(): Long = archiveRevision

    @Synchronized
    internal fun setArchiveRevision(revision: Long) {
        require(revision >= 0) { "negative archive revision" }
        archiveRevision = revision
    }

    @Synchronized
    fun clearDirtyIfUnchanged(snapshotGeneration: Long) {
        if (generation == snapshotGeneration) dirty = false
    }

    @Synchronized
    internal fun currentGeneration(): Long = generation

    @Synchronized
    internal fun guidanceRevision(): Long = guidanceRevision

    @Synchronized
    internal fun invalidateGuidance() { guidanceRevision++ }

    @Synchronized
    internal fun annotationRevision(): Long = annotationRevision

    @Synchronized
    internal fun invalidateAnnotationViews() { annotationRevision++; invalidateGuidance() }

    @Synchronized
    fun footTracesSnapshot(): List<FootTrace> = footTraces.toList()

    @Synchronized
    internal fun containsFootTrace(id: UUID): Boolean = footTraces.byId(id) != null

    @Synchronized
    internal fun traceById(id: UUID): FootTrace? = tracesById[id]

    @Synchronized
    internal fun addLoadedFootTrace(trace: FootTrace) {
        require(!containsFootTrace(trace.id)) { "duplicate trace ID in archive" }
        footTraces += trace
        estimatedFootBytes += traceStorageBytes(trace)
        indexTrace(trace)
        tileRevisions.putIfAbsent(TraceTileId.containing(trace.blockPos), nextTileRevision++)
    }

    @Synchronized
    internal fun addLoadedAnnotation(annotation: TraceAnnotation) {
        require(annotation.id !in annotationsById) { "duplicate note ID in archive" }
        annotations += annotation
        estimatedNoteBytes += annotationStorageBytes(annotation)
        indexAnnotation(annotation)
    }

    @Synchronized
    internal fun replaceLoadedTileRevisions(revisions: Map<TraceTileId, Long>) {
        tileRevisions.clear()
        tileRevisions.putAll(revisions)
        nextTileRevision = (revisions.values.maxOrNull() ?: 0L) + 1L
    }

    @Synchronized
    internal fun tileRevisionsSnapshot(): Map<TraceTileId, Long> = tileRevisions.toMap()

    @Synchronized
    internal fun tileRevisionCount(): Int = tileRevisions.size

    @Synchronized
    fun addFootTrace(trace: FootTrace) {
        require(trace.kind != TraceKind.FOOTPRINT || trace.support != null) { "footprint trace has no supporting block" }
        require(!containsFootTrace(trace.id)) { "duplicate trace ID" }
        check(canAdvanceTiles(1)) { "trace tile revision exhausted" }
        footTraces += trace
        estimatedFootBytes += traceStorageBytes(trace)
        indexTrace(trace)
        markTraceTilesDirty(setOf(TraceTileId.containing(trace.blockPos)), trace.id)
    }

    internal fun replaceField(old: FootTrace, next: FootTrace) {
        check(old.id == next.id && tracesById[old.id] === old && canAdvanceTiles(1))
        val tile = TraceTileId.containing(next.blockPos)
        check(tile == TraceTileId.containing(old.blockPos))
        footTraces.replace(next)
        estimatedFootBytes += traceStorageBytes(next) - traceStorageBytes(old)
        replaceIndexedTrace(old, next)
        markTraceTilesDirty(setOf(tile), next.id)
    }

    internal fun applyPatch(patch: FieldPatch) {
        for ((id, row) in patch.rows) {
            tracesById[id]?.let { old ->
                footTraces.remove(old); removeIndexedTrace(old); estimatedFootBytes -= traceStorageBytes(old)
            }
            if (row != null) addLoadedFootTrace(row)
        }
        replaceLoadedTileRevisions(patch.tiles)
        setArchiveRevision(patch.revision)
    }

    /** Atomically inserts a capture unless its stable ID is already present. */
    @Synchronized
    internal fun addFootTraceIfAbsent(trace: FootTrace): Boolean {
        if (tracesById.containsKey(trace.id) || !canAdvanceTiles(1)) return false
        addFootTrace(trace)
        return true
    }

    @Synchronized
    internal fun canAdvanceTiles(count: Int): Boolean = count.toLong() <= Long.MAX_VALUE - nextTileRevision

    @Synchronized
    fun tileRevision(chunkX: Int, chunkZ: Int): Long = tileRevisions[TraceTileId(chunkX, chunkZ)] ?: 0L

    @Synchronized
    internal fun livingTraceTileCount(chunkX: Int, chunkZ: Int): Int = livingTraceCounts[TraceTileId(chunkX, chunkZ)] ?: 0

    @Synchronized
    fun queryTraceTile(chunkX: Int, chunkZ: Int): List<FootTrace> {
        val tile = TraceTileId(chunkX, chunkZ)
        return tracesByTile[tile]?.values.orEmpty().filter { it.surviving }
    }

    @Synchronized
    fun traceTileSnapshot(chunkX: Int, chunkZ: Int): TraceTileSnapshot = TraceTileSnapshot(
        TraceTileId(chunkX, chunkZ),
        tileRevision(chunkX, chunkZ),
        queryTraceTile(chunkX, chunkZ),
    )

    @Synchronized
    fun annotationsSnapshot(): List<TraceAnnotation> = annotations.toList()

    @Synchronized
    internal fun seenStatesSnapshot(): List<SeenStateRecord> = seenStates.toList()

    @Synchronized
    internal fun seenRevision(player: UUID, annotation: UUID): Int = seenStates.byKey(annotation, player)?.highestRevision ?: 0

    @Synchronized
    internal fun indexSeen(record: SeenStateRecord) {
        seenByAnnotation.getOrPut(record.annotationId) { linkedSetOf() }.add(record.annotationId to record.playerId)
    }

    @Synchronized
    internal fun removeSeenForAnnotation(id: UUID) {
        seenByAnnotation.remove(id)?.forEach { (_, player) ->
            seenStates.byKey(id, player)?.let(seenStates::remove)
        }
    }

    @Synchronized
    internal fun footTraceCursor(): Iterator<FootTrace> = footTraces.iterator()

    @Synchronized
    internal fun annotationCursor(): Iterator<TraceAnnotation> = annotations.iterator()

    /** Stable resumable tile cursor: O(log(tile records)) even after a physical erasure. */
    @Synchronized
    internal fun nextTraceInTile(chunkX: Int, chunkZ: Int, afterOrdinal: Long): Pair<Long, FootTrace>? {
        val entry = traceIdsByTileOrdinal[TraceTileId(chunkX, chunkZ)]?.higherEntry(afterOrdinal) ?: return null
        return entry.key to requireNotNull(tracesById[entry.value])
    }

    @Synchronized
    internal fun annotationTileCount(chunkX: Int, chunkZ: Int): Int = annotationsByTile[TraceTileId(chunkX, chunkZ)]?.size ?: 0

    @Synchronized
    internal fun nextAnnotationInTile(chunkX: Int, chunkZ: Int, afterOrdinal: Long): Pair<Long, TraceAnnotation>? {
        val entry = noteIdsByTileOrdinal[TraceTileId(chunkX, chunkZ)]?.higherEntry(afterOrdinal) ?: return null
        return entry.key to requireNotNull(annotationsById[entry.value])
    }

    @Synchronized
    fun counts(): Triple<Int, Int, Int> = Triple(footTraces.size, annotations.size, seenStates.size)

    @Synchronized
    fun nearbyFootTraces(boundsMin: BlockPos, boundsMax: BlockPos): List<FootTrace> {
        return tracesInTiles(boundsMin, boundsMax).filter { t ->
            val p = t.blockPos
            p.x in boundsMin.x..boundsMax.x && p.y in boundsMin.y..boundsMax.y && p.z in boundsMin.z..boundsMax.z && t.surviving
        }
    }

    /**
     * Returns traces newer than [createdAfter] using the per-shard temporal index.
     * The tile index is deliberately not used here because the temporal candidate
     * set is smaller for return summaries; exact spatial and surviving checks stay
     * identical to [nearbyFootTraces].
     */
    @Synchronized
    fun nearbyFootTracesAfter(boundsMin: BlockPos, boundsMax: BlockPos, createdAfter: Long): List<FootTrace> {
        return tracesByCreatedAt.after(createdAfter).filter { t ->
            val p = t.blockPos
            p.x in boundsMin.x..boundsMax.x && p.y in boundsMin.y..boundsMax.y &&
                p.z in boundsMin.z..boundsMax.z && t.surviving
        }
    }

    @Synchronized
    fun nearbyAnnotations(boundsMin: BlockPos, boundsMax: BlockPos): List<TraceAnnotation> {
        return annotationsInTiles(boundsMin, boundsMax).filter { a ->
            val p = a.position
            p.x in boundsMin.x..boundsMax.x && p.y in boundsMin.y..boundsMax.y && p.z in boundsMin.z..boundsMax.z && a.team == GLOBAL_TEAM
        }
    }

    @Synchronized
    fun removeAtPosition(position: BlockPos): Int = eraseRecords(tracesByPosition[position].orEmpty().mapNotNull(tracesById::get))

    @Synchronized
    fun removeBySupport(position: BlockPos): Int = eraseRecords(tracesBySupport[position].orEmpty().mapNotNull(tracesById::get))

    @Synchronized
    internal fun washBefore(position: BlockPos, eventTime: Long): Boolean {
        val affected = tracesByPosition[position].orEmpty() + tracesBySupport[position].orEmpty()
        val matches = affected.mapNotNull(tracesById::get).filter { it.createdAt < eventTime }
        // Same-tick records are ambiguous. Never erase a newer or possibly newer footprint.
        return matches.isEmpty() || eraseRecords(matches) == matches.size
    }

    @Synchronized
    internal fun removeTraceById(id: UUID): Int = eraseRecords(listOfNotNull(tracesById[id]))

    @Synchronized
    fun pruneInvalidSupports(chunkX: Int, chunkZ: Int, isValid: (com.goodcontent.footprintsanddeathechoes.domain.TraceSupport) -> Boolean): Int =
        eraseRecords(tracesByTile[TraceTileId(chunkX, chunkZ)]?.values.orEmpty().filter { trace ->
            trace.support?.let { !isValid(it) } == true
        })

    @Synchronized
    fun removeFootTraces(boundsMin: BlockPos, boundsMax: BlockPos): Int =
        eraseRecords(tracesInTiles(boundsMin, boundsMax).filter { trace ->
            val pos = trace.blockPos
            pos.x in boundsMin.x..boundsMax.x && pos.y in boundsMin.y..boundsMax.y && pos.z in boundsMin.z..boundsMax.z
        })

    @Synchronized
    fun updateWeakness(position: BlockPos, radius: Int, factor: Double) {
        requireErosionFactor(factor)
        requireErosionRadius(radius)
        val candidates = tracesInTiles(position.offset(-radius, 0, -radius), position.offset(radius, 0, radius))
        val multiplier = factor.toFloat()
        val radiusSquared = radius.toLong() * radius
        val changes = candidates.filter { trace ->
            val p = trace.blockPos
            val dx = p.x.toLong() - position.x
            val dz = p.z.toLong() - position.z
            val next = trace.strength * multiplier
            dx * dx + dz * dz <= radiusSquared && (next <= 0.04f || next != trace.strength)
        }
        val changedTiles = changes.mapTo(mutableSetOf()) { TraceTileId.containing(it.blockPos) }
        if (!canAdvanceTiles(changedTiles.size)) return
        var erased = false
        for (trace in changes) {
            dirtyFields[trace.id] = generation + 1
            val next = trace.strength * multiplier
            if (next <= 0.04f) {
                if (footTraces.remove(trace)) {
                    removeIndexedTrace(trace)
                    estimatedFootBytes -= traceStorageBytes(trace)
                    erased = true
                }
            } else {
                val updated = trace.copy(strength = next)
                footTraces.replace(updated)
                replaceIndexedTrace(trace, updated)
            }
        }
        if (erased) invalidateGuidance()
        if (changedTiles.isNotEmpty()) markTraceTilesDirty(changedTiles)
    }

    @Synchronized
    fun updateTraceWeakness(traceId: java.util.UUID, factor: Double): Boolean {
        requireErosionFactor(factor)
        val trace = footTraces.byId(traceId)?.takeIf { it.surviving } ?: return false
        if (!canAdvanceTiles(1)) return false
        val next = trace.strength * factor.toFloat()
        if (next <= 0.04f) {
            footTraces.remove(trace)
            removeIndexedTrace(trace)
            estimatedFootBytes -= traceStorageBytes(trace)
            invalidateGuidance()
        } else {
            if (next == trace.strength) return false
            val updated = trace.copy(strength = next)
            footTraces.replace(updated)
            replaceIndexedTrace(trace, updated)
        }
        markTraceTilesDirty(setOf(TraceTileId.containing(trace.blockPos)), trace.id)
        return true
    }

    @Synchronized
    fun annotationById(id: java.util.UUID): TraceAnnotation? = annotationsById[id]

    @Synchronized
    internal fun applyPublishedAnnotation(id: UUID, replacement: TraceAnnotation?, requestId: UUID) {
        applyNoteContent(id, replacement, requestId)
        markDirty()
    }

    /** Advance the logical generation, but keep the published revision clean if nothing else changed. */
    @Synchronized
    internal fun applyCommittedAnnotation(id: UUID, replacement: TraceAnnotation?, requestId: UUID,
                                          capturedGeneration: Long, publishedRevision: Long) {
        val sameGeneration = generation == capturedGeneration
        applyNoteContent(id, replacement, requestId)
        loadedBase(publishedRevision, 0)
        if (sameGeneration) {
            generation++
            archiveRevision = publishedRevision
            dirty = false
        } else {
            archiveRevision = maxOf(archiveRevision, publishedRevision)
            markDirty()
        }
    }

    private fun applyNoteContent(id: UUID, replacement: TraceAnnotation?, requestId: UUID) {
        val old = annotationsById[id]
        val ordinal = noteOrdinalById[id]
        if (old != null) {
            estimatedNoteBytes -= annotationStorageBytes(old)
            annotations.remove(old)
            removeIndexedAnnotation(old)
        }
        if (replacement != null) {
            val inserted = replacement.copy()
            annotations.add(inserted)
            estimatedNoteBytes += annotationStorageBytes(inserted)
            if (ordinal != null) noteOrdinalById[id] = ordinal
            indexAnnotation(inserted)
        } else {
            removeSeenForAnnotation(id)
        }
        noteReceipts[id] = requestId
        invalidateAnnotationViews()
    }

    @Synchronized
    fun putAnnotation(annotation: TraceAnnotation) {
        require(annotation.id !in annotationsById) { "duplicate note ID" }
        annotations.add(annotation)
        estimatedNoteBytes += annotationStorageBytes(annotation)
        indexAnnotation(annotation)
        invalidateAnnotationViews()
        markDirty()
    }

    @Synchronized
    fun putAnnotationIfAbsent(annotation: TraceAnnotation): Boolean {
        val existing = annotationsById[annotation.id]
        if (existing != null) return existing == annotation
        annotations.add(annotation)
        estimatedNoteBytes += annotationStorageBytes(annotation)
        indexAnnotation(annotation)
        invalidateAnnotationViews()
        markDirty()
        return true
    }

    @Synchronized
    fun removeAnnotation(id: java.util.UUID): Boolean {
        val removed = annotationsById[id] ?: return false
        annotations.remove(removed)
        estimatedNoteBytes -= annotationStorageBytes(removed)
        removeIndexedAnnotation(removed)
        removeSeenForAnnotation(id)
        invalidateAnnotationViews()
        markDirty()
        return true
    }

    @Synchronized
    fun updateAnnotation(id: java.util.UUID, text: String?, icon: String?, color: Int?): TraceAnnotation? {
        val current = annotationsById[id] ?: return null
        val updated = current.copy(
            text = text ?: current.text,
            icon = icon ?: current.icon,
            color = color ?: current.color,
            revision = current.revision + 1,
        )
        annotations.replace(updated)
        estimatedNoteBytes += annotationStorageBytes(updated) - annotationStorageBytes(current)
        replaceIndexedAnnotation(current, updated)
        invalidateGuidance()
        markDirty()
        return updated
    }

    /** Replaces an annotation with its already revisioned outage-overlay value. */
    @Synchronized
    internal fun replaceAnnotation(annotation: TraceAnnotation): Boolean {
        val current = annotationsById[annotation.id] ?: return false
        require(annotation.position == current.position && annotation.targetBlock == current.targetBlock
            && annotation.createdByInternal == current.createdByInternal && annotation.team == current.team) {
            "annotation edit cannot change identity, location, owner, or team"
        }
        if (annotation == current) return true
        if (annotation.revision <= current.revision) return false
        annotations.replace(annotation)
        estimatedNoteBytes += annotationStorageBytes(annotation) - annotationStorageBytes(current)
        replaceIndexedAnnotation(current, annotation)
        invalidateGuidance()
        markDirty()
        return true
    }

    private fun eraseRecords(matches: Collection<FootTrace>): Int {
        if (matches.isEmpty()) return 0
        val tiles = matches.mapTo(mutableSetOf()) { TraceTileId.containing(it.blockPos) }
        if (!canAdvanceTiles(tiles.size)) return 0
        val removed = matches.filter { footTraces.remove(it) }
        if (removed.isEmpty()) return 0
        removed.forEach { dirtyFields[it.id] = generation + 1; removeIndexedTrace(it); estimatedFootBytes -= traceStorageBytes(it) }
        invalidateGuidance()
        markTraceTilesDirty(tiles)
        return removed.size
    }

    private fun tracesInTiles(boundsMin: BlockPos, boundsMax: BlockPos): List<FootTrace> = buildList {
        for (chunkX in Math.floorDiv(boundsMin.x, 16)..Math.floorDiv(boundsMax.x, 16)) {
            for (chunkZ in Math.floorDiv(boundsMin.z, 16)..Math.floorDiv(boundsMax.z, 16)) {
                addAll(tracesByTile[TraceTileId(chunkX, chunkZ)]?.values.orEmpty())
            }
        }
    }

    private fun annotationsInTiles(boundsMin: BlockPos, boundsMax: BlockPos): List<TraceAnnotation> = buildList {
        for (chunkX in Math.floorDiv(boundsMin.x, 16)..Math.floorDiv(boundsMax.x, 16)) {
            for (chunkZ in Math.floorDiv(boundsMin.z, 16)..Math.floorDiv(boundsMax.z, 16)) {
                addAll(annotationsByTile[TraceTileId(chunkX, chunkZ)]?.values.orEmpty())
            }
        }
    }

    private fun indexTrace(trace: FootTrace) {
        val tile = TraceTileId.containing(trace.blockPos)
        tracesByTile.getOrPut(tile) { linkedMapOf() }[trace.id] = trace
        if (trace.surviving) livingTraceCounts[tile] = (livingTraceCounts[tile] ?: 0) + 1
        val ordinal = traceOrdinalById.getOrPut(trace.id) { nextTraceOrdinal++ }
        traceIdsByTileOrdinal.getOrPut(tile) { TreeMap() }[ordinal] = trace.id
        tracesByCreatedAt.add(trace)
        tracesById[trace.id] = trace
        tracesByPosition.getOrPut(trace.blockPos) { linkedSetOf() }.add(trace.id)
        trace.support?.let { tracesBySupport.getOrPut(it.position) { linkedSetOf() }.add(trace.id) }
        summaryObserver?.trace(trace, SummaryRowPosition(tile, ordinal), 1)
    }

    private fun indexAnnotation(annotation: TraceAnnotation) {
        val tile = TraceTileId.containing(annotation.position)
        annotationsByTile.getOrPut(tile) { linkedMapOf() }[annotation.id] = annotation
        val ordinal = noteOrdinalById.getOrPut(annotation.id) { nextNoteOrdinal++ }
        noteIdsByTileOrdinal.getOrPut(tile) { TreeMap() }[ordinal] = annotation.id
        annotationsById[annotation.id] = annotation
        summaryObserver?.note(annotation, SummaryRowPosition(tile, ordinal), 1)
    }

    private fun replaceIndexedAnnotation(old: TraceAnnotation, updated: TraceAnnotation) {
        val ordinal = noteOrdinalById[old.id]
        removeIndexedAnnotation(old)
        if (ordinal != null) noteOrdinalById[updated.id] = ordinal
        indexAnnotation(updated)
    }

    private fun removeIndexedAnnotation(annotation: TraceAnnotation) {
        annotationsById.remove(annotation.id)
        val tile = TraceTileId.containing(annotation.position)
        noteOrdinalById.remove(annotation.id)?.let { ordinal ->
            noteIdsByTileOrdinal[tile]?.let { it.remove(ordinal); if (it.isEmpty()) noteIdsByTileOrdinal.remove(tile) }
            summaryObserver?.note(annotation, SummaryRowPosition(tile, ordinal), -1)
        }
        annotationsByTile[tile]?.let { indexed ->
            indexed.remove(annotation.id, annotation)
            if (indexed.isEmpty()) annotationsByTile.remove(tile)
        }
    }

    private fun replaceIndexedTrace(old: FootTrace, updated: FootTrace) {
        val ordinal = traceOrdinalById[old.id]
        removeIndexedTrace(old)
        if (ordinal != null) traceOrdinalById[updated.id] = ordinal
        indexTrace(updated)
    }

    private fun removeIndexedTrace(trace: FootTrace) {
        val tile = TraceTileId.containing(trace.blockPos)
        tracesByTile[tile]?.let { indexed ->
            if (indexed.remove(trace.id, trace) && trace.surviving) {
                val remaining = (livingTraceCounts[tile] ?: 1) - 1
                if (remaining == 0) livingTraceCounts.remove(tile) else livingTraceCounts[tile] = remaining
            }
            if (indexed.isEmpty()) tracesByTile.remove(tile)
        }
        tracesByCreatedAt.remove(trace)
        tracesById.remove(trace.id)
        traceOrdinalById.remove(trace.id)?.let { ordinal ->
            traceIdsByTileOrdinal[tile]?.let { it.remove(ordinal); if (it.isEmpty()) traceIdsByTileOrdinal.remove(tile) }
            summaryObserver?.trace(trace, SummaryRowPosition(tile, ordinal), -1)
        }
        tracesByPosition[trace.blockPos]?.let { it.remove(trace.id); if (it.isEmpty()) tracesByPosition.remove(trace.blockPos) }
        trace.support?.let { support -> tracesBySupport[support.position]?.let { ids ->
            ids.remove(trace.id); if (ids.isEmpty()) tracesBySupport.remove(support.position)
        } }
    }

    private class NavigableTraceIndex {
        private val byCreatedAt = TreeMap<Long, LinkedHashMap<UUID, FootTrace>>()

        fun add(trace: FootTrace) {
            byCreatedAt.getOrPut(trace.createdAt) { linkedMapOf() }[trace.id] = trace
        }

        fun remove(trace: FootTrace) {
            byCreatedAt[trace.createdAt]?.let { bucket ->
                bucket.remove(trace.id)
                if (bucket.isEmpty()) byCreatedAt.remove(trace.createdAt)
            }
        }

        fun after(createdAfter: Long): List<FootTrace> = buildList {
            byCreatedAt.tailMap(createdAfter, false).values.forEach { addAll(it.values) }
        }
    }

    private fun markTraceTilesDirty(tiles: Set<TraceTileId>, id: UUID? = null) {
        if (tiles.isEmpty()) return
        generation++; archiveRevision++; dirty = true
        if (id != null) dirtyFields[id] = generation
        tiles.forEach { tile ->
            val previous = tileRevisions.put(tile, nextTileRevision++) ?: 0L
            changes.record(tile, previous, id?.takeIf { tracesById[it]?.surviving == true })
        }
    }
}
