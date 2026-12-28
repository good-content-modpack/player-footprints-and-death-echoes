package com.goodcontent.footprintsanddeathechoes.commands

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.server.TraceFixturePrecondition
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import net.minecraft.core.BlockPos
import java.util.Locale
import java.util.UUID

internal enum class TraceExportFormat { JSON, CSV }
internal fun traceExportFormat(value: String, operator: Boolean): TraceExportFormat? = if (operator) when (value.lowercase(Locale.ROOT)) {
    "csv" -> TraceExportFormat.CSV
    "json" -> TraceExportFormat.JSON
    else -> null
} else null

internal fun traceColumnBounds(center: BlockPos, radius: Int, minBuildY: Int, maxBuildY: Int): Pair<BlockPos, BlockPos> {
    require(radius in 0..160 && minBuildY < maxBuildY)
    return BlockPos(center.x - radius, minBuildY, center.z - radius) to
        BlockPos(center.x + radius, maxBuildY - 1, center.z + radius)
}

internal fun executeAnnotationLookup(raw: String, lookup: (UUID) -> TraceAnnotation?, emit: (String) -> Unit,
                                     fail: (String) -> Unit): Int {
    val id = try { UUID.fromString(raw) } catch (_: IllegalArgumentException) {
        fail("annotation id is not a valid uuid")
        return 0
    }
    val note = try { lookup(id) } catch (_: TraceReadUnavailableException) {
        fail("Trace archive unavailable; try again shortly")
        return 0
    }
    if (note == null) { fail("annotation not found"); return 0 }
    emit("annotation ${note.id} revision=${note.revision} text=${note.text}")
    return 1
}

internal fun runTraceFixtureCommand(fail: (String) -> Unit, action: () -> Unit): Int = try {
    action(); 1
} catch (expected: TraceFixturePrecondition) {
    fail(expected.message ?: "Trace fixture is not ready"); 0
} catch (_: TraceReadUnavailableException) {
    fail("Trace fixture archive unavailable; try again shortly"); 0
}

internal fun traceFixtureCommandAllowed(ownedFixture: Boolean, operator: Boolean, localUnpublishedOwner: Boolean): Boolean =
    ownedFixture && (operator || localUnpublishedOwner)

internal class TraceExportCooldown {
    private val until = linkedMapOf<UUID, Long>()
    fun admit(player: UUID, now: Long): Boolean {
        val expired = until.entries.iterator()
        while (expired.hasNext()) {
            if (expired.next().value > now) break
            expired.remove()
        }
        if (player in until || until.size >= 4096) return false
        until[player] = now + 100L
        return true
    }
}

internal data class TraceExportSample(val rows: List<FootTrace>, val truncated: Boolean)
internal fun sampleTraceExport(min: BlockPos, max: BlockPos, read: (Int, Int) -> ShardRead<TraceShardState>,
                               rowLimit: Int = 128, recordLimit: Int = 4096): TraceExportSample {
    require(min.x <= max.x && min.z <= max.z && min.y <= max.y)
    require(max.x.toLong() - min.x <= 320L && max.z.toLong() - min.z <= 320L)
    require(rowLimit in 1..128 && recordLimit in 1..4096)
    val rows = ArrayList<FootTrace>(rowLimit)
    var remaining = recordLimit
    for (x in Math.floorDiv(min.x, 16)..Math.floorDiv(max.x, 16)) for (z in Math.floorDiv(min.z, 16)..Math.floorDiv(max.z, 16)) {
        when (val tile = read(x, z)) {
            ShardRead.Absent -> Unit
            is ShardRead.Present -> {
                var after = 0L
                while (true) {
                    if (remaining == 0) return TraceExportSample(rows, true)
                    val next = tile.value.nextTraceInTile(x, z, after) ?: break
                    remaining--
                    after = next.first
                    val trace = next.second
                    val at = trace.blockPos
                    if (!trace.surviving || at.x !in min.x..max.x || at.y !in min.y..max.y || at.z !in min.z..max.z) continue
                    if (rows.size == rowLimit) return TraceExportSample(rows, true)
                    rows.add(trace)
                }
            }
            else -> throw TraceReadUnavailableException(tile)
        }
    }
    return TraceExportSample(rows, false)
}

internal fun formatTraceExport(sample: TraceExportSample, format: TraceExportFormat): String {
    require(sample.rows.size <= 128)
    return when (format) {
        TraceExportFormat.JSON -> {
            val average = if (sample.rows.isEmpty()) 0.0 else sample.rows.sumOf { it.strength.toDouble() } / sample.rows.size
            "{\"traceCount\":${sample.rows.size},\"avgStrength\":$average,\"truncated\":${sample.truncated}}"
        }
        TraceExportFormat.CSV -> buildString {
            append("id,x,y,z,strength\n")
            for (row in sample.rows) append(row.id).append(',').append(row.blockPos.x).append(',').append(row.blockPos.y)
                .append(',').append(row.blockPos.z).append(',').append(row.strength).append('\n')
        }
    }.also { check(it.toByteArray(Charsets.UTF_8).size <= 16 * 1024) }
}
