// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import java.io.*
import java.util.UUID

/** Only a contiguous run of upserts may be sent as a delta. Deletion, bulk change,
 * restart or a slow subscriber safely falls back to paged replacement. */
internal class FieldChanges {
    private val recent = mutableMapOf<TraceTileId, ArrayDeque<Pair<Long, UUID>>>()
    fun record(tile: TraceTileId, before: Long, id: UUID?) {
        if (id == null) { recent.remove(tile); return }
        val rows = recent.getOrPut(tile) { ArrayDeque() }
        if (rows.size == 64) rows.removeFirst()
        rows.addLast(before to id)
    }
    fun since(tile: TraceTileId, from: Long): Set<UUID>? {
        val rows = recent[tile] ?: return null
        val start = rows.indexOfFirst { it.first == from }
        if (start < 0) return null
        return (start until rows.size).mapTo(linkedSetOf()) { rows[it].second }
    }
}

internal const val MAX_FIELD_PATCHES = 64
internal const val MAX_PATCH_ROWS = 4096

/** The archive frame supplies checksums, revision ordering and the atomic commit point. */
internal data class FieldPatch(val base: Long, val revision: Long, val generation: Long,
    val rows: Map<UUID, FootTrace?>, val tiles: Map<TraceTileId, Long>) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeLong(base); out.writeInt(rows.size)
            for ((id, row) in rows) {
                out.writeBoolean(row != null)
                if (row == null) { out.writeLong(id.mostSignificantBits); out.writeLong(id.leastSignificantBits) }
                else TraceSerializer.writeJournalFootTrace(out, row)
            }
            out.writeInt(tiles.size)
            for ((tile, value) in tiles) {
                out.writeInt(tile.chunkX); out.writeInt(tile.chunkZ); out.writeLong(value)
            }
        }
        return bytes.toByteArray()
    }
    companion object {
        private const val MAGIC = 0x54465031 // TFP1
        fun decode(bytes: ByteArray, previous: Long, revision: Long): FieldPatch {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            require(input.readInt() == MAGIC && input.readLong() == previous && revision > previous)
            val rows = linkedMapOf<UUID, FootTrace?>()
            repeat(input.readInt().also { require(it in 1..MAX_PATCH_ROWS) }) {
                val row = if (input.readBoolean()) TraceSerializer.readJournalFootTrace(input) else null
                val id = row?.id ?: UUID(input.readLong(), input.readLong())
                require(id !in rows)
                rows[id] = row
            }
            val tiles = mutableMapOf<TraceTileId, Long>()
            repeat(input.readInt().also { require(it in 1..256) }) {
                val tile = TraceTileId(input.readInt(), input.readInt())
                val stamp = input.readLong()
                require(stamp in 1 until Long.MAX_VALUE && tiles.put(tile, stamp) == null)
            }
            require(input.available() == 0)
            return FieldPatch(previous, revision, 0, rows, tiles)
        }
    }
}
