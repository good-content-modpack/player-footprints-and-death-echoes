// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.client

import net.minecraft.core.BlockPos
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** Private to this viewer and world. No server address or profile name is written to disk. */
internal class TrailDiscoveries(private val path: Path) {
    private data class Seen(val position: BlockPos, val time: Long)
    private val recent = mutableMapOf<Pair<String,UUID>,MutableList<Seen>>()
    init {
        if (Files.isRegularFile(path)) runCatching {
            Files.newBufferedReader(path).useLines { lines -> lines.forEach { line ->
                val parts=line.split(' ')
                if (parts.size==4) runCatching {
                    add(parts[0], UUID.fromString(parts[1]), BlockPos.of(parts[2].toLong()), parts[3].toLong())
                }
            } }
        }.onFailure { TracesClientLog.LOGGER.warn("Unable to load trace discovery cooldowns",it) }
    }
    private fun add(dimension: String,creator: UUID,p: BlockPos,now: Long) {
        recent.getOrPut(dimension to creator) { mutableListOf() }.add(Seen(p.immutable(),now))
    }
    fun eligible(dimension: String,creator: UUID,p: BlockPos,now: Long): Boolean =
        recent[dimension to creator].orEmpty().none { now-it.time in 0 until HOURS_8 && it.position.distSqr(p)<=128.0*128 }

    fun shown(dimension: String,creator: UUID,p: BlockPos,now: Long) {
        recent.values.forEach { rows -> rows.removeIf { now-it.time !in 0 until HOURS_8 } }
        recent.entries.removeIf { it.value.isEmpty() }
        add(dimension,creator,p,now)
        val lines=recent.flatMap { (key,list) -> list.map { "${key.first} ${key.second} ${it.position.asLong()} ${it.time}" } }
        writes = writes.thenRunAsync {
            runCatching {
                Files.createDirectories(path.parent)
                val temp=Files.createTempFile(path.parent,".discoveries-", ".tmp")
                try { Files.write(temp,lines); Files.move(temp,path,ATOMIC_MOVE,REPLACE_EXISTING) }
                finally { Files.deleteIfExists(temp) }
            }.onFailure { TracesClientLog.LOGGER.warn("Unable to save trace discovery cooldowns",it) }
        }
    }
    companion object {
        const val HOURS_8=8*60*60*1000L
        internal var writes: CompletableFuture<Void> = CompletableFuture.completedFuture(null)
            private set
    }
}
