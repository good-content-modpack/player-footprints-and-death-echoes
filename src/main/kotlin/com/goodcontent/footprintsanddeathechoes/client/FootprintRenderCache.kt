package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import com.goodcontent.footprintsanddeathechoes.logic.visibleSnow
import net.minecraft.world.phys.Vec3
import java.util.UUID
import net.minecraft.world.level.Level
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.block.Block
import net.minecraft.world.phys.AABB
import kotlin.math.floor

data class CachedFootprint(val mark: TraceVisualMark, val quads: List<SurfaceQuad>, val bounds: AABB,
                           val chevron: CampaignDecal? = null)
data class FootprintCellKey(val x: Int, val z: Int) : Comparable<FootprintCellKey> {
    override fun compareTo(other: FootprintCellKey): Int = compareValuesBy(this, other, FootprintCellKey::x, FootprintCellKey::z)
}
data class CachedFootprintCell(val key: FootprintCellKey, val bounds: AABB, val footprints: List<CachedFootprint>)
data class FootprintRenderData(val cells: List<CachedFootprintCell> = emptyList(), val sourceCount: Int = 0)

/**
 * Stable 64x64-block render cells using one canonical footprint primitive.
 *
 * The cache key deliberately ignores payload ordering: server distance sorting must not invalidate geometry or
 * produce the old clear/rebuild flicker. Tile snapshots can change only affected cells through [invalidateCell].
 */
object FootprintRenderCache {
    internal const val CELL_SIZE_BLOCKS = 64

    private var levelIdentity: Level? = null
    private var contentRevision: Long = Long.MIN_VALUE
    private var loginTime: Long = Long.MIN_VALUE
    private var recencyWindow: Long = Long.MIN_VALUE
    private var data = FootprintRenderData()
    private val cells = mutableMapOf<FootprintCellKey, CachedFootprintCell>()
    private val invalidatedCells = DirtyRenderCells<FootprintCellKey>(4096)
    private class TerrainWatch(val positions: List<BlockPos>, val signatures: LongArray, var cursor: Int = 0)
    private val watchedCells = linkedMapOf<FootprintCellKey, TerrainWatch>()
    private var terrainCheckedAt = Long.MIN_VALUE
    private var observedLevel: Level? = null
    private val observationCells = LinkedHashMap<FootprintCellKey, ObservedTerrainGeometry<VisibleTraceDto, List<CachedFootprint>>>(32, 0.75f, true)
    var terrainRevision: Long = 0L
        private set

    fun renderData(level: Level, traces: List<VisibleTraceDto>, revision: Long,
                   local: (FootprintCellKey) -> List<VisibleTraceDto> = { key -> traces.filter { cellKey(it.x, it.z) == key } }): FootprintRenderData =
        renderData(level, { traces }, revision, local)

    fun renderData(level: Level, all: () -> List<VisibleTraceDto>, revision: Long,
                   local: (FootprintCellKey) -> List<VisibleTraceDto>): FootprintRenderData {
        val session = TracesClientState.sessionLoginGameTime
        val window = com.goodcontent.footprintsanddeathechoes.config.TracesConfig.client.recencyWindowMinutes.get().toLong()
        if (levelIdentity === level) refreshTerrain(level)
        if (levelIdentity !== level || loginTime != session || recencyWindow != window || invalidatedCells.requiresFull ||
            revision != contentRevision && invalidatedCells.isEmpty()) {
            rebuildAll(level, all())
        } else if (!invalidatedCells.isEmpty()) rebuildInvalidated(level, local)
        contentRevision = revision
        loginTime = session
        recencyWindow = window
        return data
    }

    internal const val OWNER_RADIUS = 128

    internal fun loadedOwners(level: Level, origin: Vec3, viewer: UUID): Int? {
        if (levelIdentity !== level) return null
        // Include a margin for the lateral offset between a trace anchor and its rendered bounds.
        val reach = OWNER_RADIUS + 1.0
        val nearby = data.cells.asSequence().filter { it.bounds.distanceToSqr(origin) <= reach * reach }
            .flatMap { it.footprints.asSequence() }.map { it.mark.trace }
        return countOwners(nearby, origin, viewer)
    }

    internal fun countOwners(traces: Sequence<VisibleTraceDto>, origin: Vec3, viewer: UUID): Int {
        val owners = hashSetOf<UUID>()
        for (trace in traces) {
            val id = trace.owner?.id ?: continue
            if (trace.kind != TraceKind.FOOTPRINT || id in owners || CampaignSource.of(id) != null) continue
            if (origin.distanceToSqr(trace.x, trace.y, trace.z) <= OWNER_RADIUS * OWNER_RADIUS &&
                TraceLayers.footprint(id, viewer, trace.own)) owners.add(id)
        }
        return owners.size
    }

    fun invalidateCell(chunkX: Int, chunkZ: Int) {
        invalidatedCells.mark(FootprintCellKey(Math.floorDiv(chunkX, 4), Math.floorDiv(chunkZ, 4)))
    }

    fun invalidateTerrainCell(chunkX: Int, chunkZ: Int) {
        TrailIndex.terrain(chunkX, chunkZ)
        invalidateCell(chunkX, chunkZ)
        observationCells.remove(FootprintCellKey(Math.floorDiv(chunkX, 4), Math.floorDiv(chunkZ, 4)))
        terrainRevision++
    }

    fun clear() {
        data = FootprintRenderData()
        contentRevision = Long.MIN_VALUE
        loginTime = Long.MIN_VALUE
        recencyWindow = Long.MIN_VALUE
        cells.clear()
        watchedCells.clear()
        terrainCheckedAt = Long.MIN_VALUE
        observedLevel = null
        observationCells.clear()
        invalidatedCells.clear()
        terrainRevision++
        levelIdentity = null
    }

    private fun rebuildAll(level: Level, traces: List<VisibleTraceDto>) {
        val started = System.nanoTime()
        levelIdentity = level
        invalidatedCells.clear()
        cells.clear()
        watchedCells.clear()
        terrainCheckedAt = level.gameTime
        traces.groupBy { cellKey(it.x, it.z) }.forEach { (key, rows) -> trackTerrain(key, level, rows) }
        val resolved = resolve(level, traces)
        resolved.groupBy { footprint -> cellKey(footprint.mark.trace.x, footprint.mark.trace.z) }
            .forEach { (key, footprints) -> cells[key] = CachedFootprintCell(key, combinedBounds(footprints), footprints) }
        publish(started)
    }

    private fun rebuildInvalidated(level: Level, local: (FootprintCellKey) -> List<VisibleTraceDto>) {
        val started = System.nanoTime()
        val dirty = invalidatedCells.drain()
        dirty.forEach { key ->
            val rows = local(key).filterNot { it.isPlayerField() }
            trackTerrain(key, level, rows)
            val resolved = resolve(level, rows)
            if (resolved.isEmpty()) cells.remove(key)
            else cells[key] = CachedFootprintCell(key, combinedBounds(resolved), resolved)
        }
        publish(started)
    }

    internal fun localFootprints(level: Level, traces: List<VisibleTraceDto>): List<CachedFootprint> {
        if (observedLevel !== level) { observationCells.clear(); observedLevel = level }
        if (traces.isEmpty()) return emptyList()
        return traces.asSequence().filter { it.strength > 0f }.groupBy { cellKey(it.x, it.z) }.flatMap { (key, rows) ->
            val state = observationCells.getOrPut(key) {
                if (observationCells.size >= 32) observationCells.remove(observationCells.keys.first())
                ObservedTerrainGeometry()
            }
            state.get(rows, level.gameTime, { terrainFingerprint(level, rows) }, { resolve(level, rows) })
        }
    }

    private fun trackTerrain(key: FootprintCellKey, level: Level, traces: List<VisibleTraceDto>) {
        val supports = traces.mapNotNullTo(linkedSetOf()) { it.support?.position }.toList()
        if (supports.isEmpty()) watchedCells.remove(key)
        else watchedCells[key] = TerrainWatch(supports, LongArray(supports.size) { supportSignature(level, supports[it]) })
    }

    private fun refreshTerrain(level: Level) {
        if (terrainCheckedAt == level.gameTime) return
        terrainCheckedAt = level.gameTime
        repeat(minOf(2, watchedCells.size)) {
            val key = watchedCells.keys.first()
            val watch = checkNotNull(watchedCells.remove(key))
            var changed = false
            repeat(minOf(64, watch.positions.size)) {
                val index = watch.cursor
                watch.cursor = (index + 1) % watch.positions.size
                val next = supportSignature(level, watch.positions[index])
                if (next != watch.signatures[index]) changed = true
            }
            watchedCells[key] = watch
            if (changed) {
                invalidatedCells.mark(key)
                observationCells.remove(key)
                terrainRevision++
            }
        }
    }

    private fun terrainFingerprint(level: Level, traces: List<VisibleTraceDto>): Long =
        traces.mapNotNullTo(linkedSetOf()) { it.support?.position }.fold(0L) { digest, support ->
            (digest xor supportSignature(level, support)) * 1_099_511_628_211L
        }

    private fun supportSignature(level: Level, support: BlockPos): Long {
        var hash = 0L
        fun include(pos: BlockPos) {
            val id = if (level.hasChunkAt(pos)) Block.getId(level.getBlockState(pos)) else -1
            hash = (hash xor pos.asLong()) * 1_099_511_628_211L + id
        }
        include(support)
        for (direction in Direction.entries) include(support.relative(direction))
        // A rotated shoe can straddle a corner, including the diagonally adjacent block.
        for (dx in -1..1 step 2) for (dz in -1..1 step 2) include(support.offset(dx, 0, dz))
        return hash
    }

    private fun resolve(level: Level, traces: List<VisibleTraceDto>): List<CachedFootprint> =
        TraceVisualModel.marks(
            traces,
            1f,
            0f,
            TracesClientRenderer.MAX_RENDERED_FOOTPRINTS,
            TracesClientState.sessionLoginGameTime,
            com.goodcontent.footprintsanddeathechoes.config.TracesConfig.client.recencyWindowMinutes.get().toLong() * 1_200L,
        )
            .mapNotNull { mark ->
                val quad = SurfaceAnchorResolver.footprintQuad(
                    level, mark.trace, mark.angle, mark.lateralOffset, mark.longitudinalOffset,
                    mark.width.toDouble(), mark.length.toDouble(),
                )
                    ?: return@mapNotNull null
                val snow = mark.trace.support?.let { visibleSnow(level, it.position) } ?: 0.0
                val chevron = CampaignDecal.fromArchive(mark.trace, mark.color, snow)
                val quads = if (chevron == null && mark.trace.kind == TraceKind.FOOTPRINT) {
                    val support = mark.trace.support ?: return@mapNotNull null
                    fun clip(piece: SurfaceQuad) = FootprintClipper.clip(piece, support.position.y, mark.trace.y) { pos ->
                        if (!level.hasChunkAt(pos) || visibleSnow(level, pos) != snow) null
                        else level.getBlockState(pos).getCollisionShape(level, pos)
                    }
                    if (CampaignSource.of(mark.trace.owner?.id) == CampaignSource.MEMBER)
                        FootprintClipper.campaignTread(quad).flatMap(::clip) else clip(quad)
                } else listOf(quad)
                if (quads.isEmpty()) return@mapNotNull null
                CachedFootprint(mark, quads, chevron?.bounds ?: bounds(quad), chevron)
            }

    private fun publish(started: Long) {
        val ordered = cells.toSortedMap().values.toList()
        data = FootprintRenderData(ordered, ordered.sumOf { it.footprints.size })
        if (com.goodcontent.footprintsanddeathechoes.config.TracesConfig.client.visualDiagnostics.get()) {
            TracesClientLog.LOGGER.info(
                "TRACES_FOOTPRINT_CACHE source={} cells={} rebuildMicros={}",
                data.sourceCount,
                data.cells.size,
                (System.nanoTime() - started) / 1_000,
            )
        }
    }

    private fun cellKey(x: Double, z: Double): FootprintCellKey = FootprintCellKey(
        floor(x / CELL_SIZE_BLOCKS).toInt(),
        floor(z / CELL_SIZE_BLOCKS).toInt(),
    )

    private fun bounds(quad: SurfaceQuad): AABB {
        val positions = quad.vertices.map { it.position }
        return AABB(
            positions.minOf { it.x }, positions.minOf { it.y } - 0.01, positions.minOf { it.z },
            positions.maxOf { it.x }, positions.maxOf { it.y } + 0.01, positions.maxOf { it.z },
        )
    }

    private fun combinedBounds(footprints: List<CachedFootprint>): AABB = AABB(
        footprints.minOf { it.bounds.minX }, footprints.minOf { it.bounds.minY }, footprints.minOf { it.bounds.minZ },
        footprints.maxOf { it.bounds.maxX }, footprints.maxOf { it.bounds.maxY }, footprints.maxOf { it.bounds.maxZ },
    )
}
