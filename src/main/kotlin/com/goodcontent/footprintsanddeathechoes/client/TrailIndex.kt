// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.domain.*
import com.goodcontent.footprintsanddeathechoes.dto.*
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import java.util.UUID

internal fun VisibleTraceDto.isPlayerField() = kind == TraceKind.FOOTPRINT && support != null &&
    owner != null && CampaignSource.of(owner.id) == null

private data class Slot(val pos: BlockPos, val owner: UUID?, val kind: TraceKind)
private fun VisibleTraceDto.slot(): Slot {
    val id = owner?.id
    val actor = when (CampaignSource.of(id)) {
        null, CampaignSource.MEMBER -> id
        else -> CampaignSource.STEP.idFor(requireNotNull(CampaignSource.forceOf(id)))
    }
    return Slot(support?.position ?: BlockPos.containing(x, y, z), actor, kind)
}

internal fun mergeFieldRows(old: List<VisibleTraceDto>, patch: List<VisibleTraceDto>): List<VisibleTraceDto> {
    val changes = patch.associateBy { it.slot() }
    return buildList {
        old.filterTo(this) { it.slot() !in changes }
        addAll(changes.values)
    }
}

internal data class FieldSection(val x: Int, val y: Int, val z: Int) {
    val tile get() = TraceTileKey(x, z)
    companion object {
        fun of(pos: BlockPos) = FieldSection(pos.x shr 4, pos.y shr 4, pos.z shr 4)
    }
}

/** Only packet publication mutates this index. Observation never builds or walks render meshes. */
internal object TrailIndex {
    private class Tile(rows: List<VisibleTraceDto>) {
        val fields = rows.filter { it.isPlayerField() }.groupBy { it.support!!.position }
        val sections = fields.keys.mapTo(hashSetOf(), FieldSection::of)
        val byOwner = rows.filter { it.owner != null && it.kind == TraceKind.FOOTPRINT }
            .groupBy { it.owner!!.id }
    }
    private val tiles = mutableMapOf<TraceTileKey, Tile>()
    private val dirty = linkedSetOf<FieldSection>()
    var epoch = 0L
        private set
    fun clear() { tiles.clear(); dirty.clear(); epoch++ }
    fun replace(key: TraceTileKey, rows: List<VisibleTraceDto>) {
        val old = tiles.remove(key)
        val next = if (rows.isEmpty()) null else Tile(rows).also { tiles[key] = it }
        if (old?.fields == next?.fields) return
        val changed = (old?.fields.orEmpty().keys + next?.fields.orEmpty().keys).filter {
            old?.fields?.get(it) != next?.fields?.get(it)
        }
        for (p in changed) {
            for (x in (p.x - 5 shr 4)..(p.x + 5 shr 4)) for (z in (p.z - 5 shr 4)..(p.z + 5 shr 4))
                for (y in (p.y - 5 shr 4)..(p.y + 5 shr 4)) {
                    val s = FieldSection(x,y,z)
                    if (s == FieldSection.of(p) || s in tiles[s.tile]?.sections.orEmpty()) dirty.add(s)
                }
        }
    }
    fun terrain(x: Int, z: Int) {
        for (i in x-1..x+1) for (j in z-1..z+1) tiles[TraceTileKey(i,j)]?.sections?.let(dirty::addAll)
    }
    fun rebuild() { tiles.values.forEach { dirty.addAll(it.sections) } }
    fun takeDirty(): FieldSection? = dirty.firstOrNull()?.also { dirty.remove(it) }
    fun pending(s: FieldSection) = s in dirty
    fun retry(s: FieldSection) { dirty.add(s) }
    fun local(s: FieldSection, visitor: (BlockPos, List<VisibleTraceDto>) -> Unit) {
        if (s !in tiles[s.tile]?.sections.orEmpty()) return
        for (x in s.x-1..s.x+1) for (z in s.z-1..s.z+1) {
            val tile = tiles[TraceTileKey(x,z)] ?: continue
            for ((p,rows) in tile.fields) if (p.x-s.x*16 in -5..20 && p.z-s.z*16 in -5..20 &&
                p.y-s.y*16 in -5..20) visitor(p, rows)
        }
    }
    fun owners(): List<TraceOwner> = tiles.values.flatMap { tile -> tile.byOwner.values.map { it.first().owner!! } }
        .filter { CampaignSource.of(it.id) == null }.distinctBy { it.id }.sortedBy { it.name ?: it.id.toString() }

    fun count(origin: Vec3, viewer: UUID): Int {
        val owners = hashSetOf<UUID>()
        for ((key,tile) in tiles) {
            val dx = (origin.x - key.chunkX*16).coerceIn(0.0,16.0) + key.chunkX*16 - origin.x
            val dz = (origin.z - key.chunkZ*16).coerceIn(0.0,16.0) + key.chunkZ*16 - origin.z
            if (dx*dx + dz*dz > 128.0*128) continue
            for ((id,rows) in tile.byOwner) if (id !in owners && CampaignSource.of(id) == null && TraceLayers.footprint(id,viewer) &&
                rows.any { origin.distanceToSqr(it.x,it.y,it.z) <= 128.0*128 }) owners.add(id)
        }
        return owners.size
    }
    fun nearby(origin: Vec3, viewer: UUID, visit: (VisibleTraceDto) -> Unit) {
        val p = BlockPos.containing(origin)
        for (x in (p.x-13 shr 4)..(p.x+13 shr 4)) for (z in (p.z-13 shr 4)..(p.z+13 shr 4)) {
            val tile = tiles[TraceTileKey(x,z)] ?: continue
            for ((id,rows) in tile.byOwner) {
                if (id == viewer || !TraceLayers.footprint(id,viewer)) continue
                var best: VisibleTraceDto? = null; var distance = Double.POSITIVE_INFINITY
                for (row in rows) {
                    val d = origin.distanceToSqr(row.x,row.y,row.z)
                    if (d < distance && d <= 160.0 && kotlin.math.abs(origin.y-row.y) <= 4.0) { best = row; distance = d }
                }
                best?.let(visit)
            }
        }
    }
}
