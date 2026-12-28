package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import org.slf4j.LoggerFactory

/** Round-robin loaded-chunk maintenance. Neither the archive cache nor a world scan is a chunk registry. */
class ErosionService(
    private val storage: TraceStorageManager,
    private val config: TracesConfig.Common,
) {
    private data class Cursor(var ordinal: Long, val authority: java.lang.ref.WeakReference<TraceShardState>, val rainPass: Boolean)
    private val loadedChunks = LoadedErosionSweep(compareBy<Long>({ BlockPos.getX(it) }, { BlockPos.getZ(it) }))
    private val cursors = mutableMapOf<Long, Cursor>()
    private val nextRainTick = mutableMapOf<Long, Long>()
    private class FluidEvent(val position: BlockPos, val expected: BlockState, var confirmed: Boolean = false)
    private val fluidEvents = PendingFluidWash<FluidEvent>(256)
    private var skippedFluidEvents = 0L
    private var nextFluidWarning = 0L

    fun onChunkLoaded(x: Int, z: Int) {
        val key = BlockPos.asLong(x, 0, z)
        loadedChunks.add(key)
    }

    fun onChunkUnloaded(x: Int, z: Int) {
        val key = BlockPos.asLong(x, 0, z)
        loadedChunks.remove(key)
        cursors.remove(key)
        nextRainTick.remove(key)
        // The next sorted successor is resolved on demand; no stale queue entry survives.
    }

    fun tick(level: ServerLevel, tick: Int, budget: Int = MAX_RECORDS_PER_TICK): Int {
        val now = level.gameTime
        val fluid = fluidEvents.tick(now, minOf(8, budget), 600L) process@{ at, event ->
            if (!event.confirmed) {
                val pos = event.position
                val chunk = level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4)
                if (now - at > 2) {
                    skippedFluidEvents++
                    return@process PendingFluidWash.Result.COMPLETE
                }
                if (chunk == null) return@process PendingFluidWash.Result.UNAVAILABLE
                if (chunk.getBlockState(pos) != event.expected) return@process PendingFluidWash.Result.COMPLETE
                event.confirmed = true
            }
            if (storage.washBefore(event.position, at)) PendingFluidWash.Result.COMPLETE else PendingFluidWash.Result.UNAVAILABLE
        }
        skippedFluidEvents += fluid.expired
        if (skippedFluidEvents != 0L && now >= nextFluidWarning) {
            LOG.warn("Footprint fluid cleanup skipped {} event(s) due to archive unavailability or queue limit", skippedFluidEvents)
            skippedFluidEvents = 0
            nextFluidWarning = now + 200L
        }
        val visited = loadedChunks.run(budget - fluid.attempts, MAX_CHUNKS_PER_TICK) { key, allowance ->
            var records = 0
            val chunkX = BlockPos.getX(key)
            val chunkZ = BlockPos.getZ(key)
            val chunk = level.chunkSource.getChunkNow(chunkX, chunkZ)
            if (chunk == null) {
                onChunkUnloaded(chunkX, chunkZ)
                return@run 0
            }
            when (val read = storage.maintenanceTile(chunkX, chunkZ)) {
                is ShardRead.Present -> {
                    var cursor = cursors[key]
                    if (cursor == null || !canResumeErosion(cursor.authority, read.value)) {
                        val reloaded = cursor != null
                        // An evicted/reloaded authority has a new ordinal index. Never replay a
                        // partially eroded rain pass on unknown bytes; resume next interval.
                        val rain = cursor == null && tick.toLong() >= (nextRainTick[key] ?: tick.toLong() + RAIN_INTERVAL) &&
                            level.getRainLevel(0.0f) > 0f
                        cursor = Cursor(0L, java.lang.ref.WeakReference(read.value), rain)
                        cursors[key] = cursor
                        if (key !in nextRainTick || reloaded) nextRainTick[key] = tick.toLong() + RAIN_INTERVAL
                    }
                    while (records < allowance && records < RECORDS_PER_CHUNK_SLICE) {
                        val next = read.value.nextTraceInTile(chunkX, chunkZ, cursor.ordinal)
                        if (next == null) {
                            cursors.remove(key)
                            if (cursor.rainPass) nextRainTick[key] = tick.toLong() + RAIN_INTERVAL
                            break
                        }
                        cursor.ordinal = next.first
                        val trace = next.second
                        records++
                        val fluidPos = trace.blockPos
                        val cover = chunk.getFluidState(fluidPos)
                        if (!cover.isEmpty && trace.y < fluidPos.y + cover.getHeight(level, fluidPos)) {
                            storage.removeTraceById(trace.id, fluidPos)
                            continue
                        }
                        val support = trace.support
                        if (support != null) {
                            val supportChunk = level.chunkSource.getChunkNow(support.position.x shr 4, support.position.z shr 4)
                            if (supportChunk != null) {
                                val state = supportChunk.getBlockState(support.position)
                                if (state.isAir || BuiltInRegistries.BLOCK.getKey(state.block) != support.blockId) {
                                    storage.removeTraceById(trace.id, trace.blockPos)
                                    continue
                                }
                            }
                        }
                        if (cursor.rainPass && trace.surviving && level.chunkSource.getChunkNow(trace.blockPos.x shr 4, trace.blockPos.z shr 4) != null &&
                            level.canSeeSky(trace.blockPos) && level.isRainingAt(trace.blockPos)) {
                            storage.weakenFootprint(trace.id, trace.blockPos, config.rainExposureFactor.get())
                        }
                    }
                }
                ShardRead.Absent -> { cursors.remove(key); nextRainTick[key] = tick.toLong() + RAIN_INTERVAL }
                // Unknown archive bytes cannot authorize pruning or become an empty tile.
                ShardRead.Loading, is ShardRead.Unavailable, is ShardRead.Corrupt, is ShardRead.Unsupported -> Unit
            }
            records
        }
        if (tick % 20 == 0) storage.tickFlush()
        return visited + fluid.attempts
    }

    fun onFluidPlacement(blockPos: BlockPos, expected: BlockState, gameTime: Long) {
        // Only the block created by the fluid event is eligible. Flow over unchanged ground
        // is observed separately during the loaded sweep, not guessed from a 3×3 area.
        if (!fluidEvents.offer(gameTime, FluidEvent(blockPos.immutable(), expected))) skippedFluidEvents++
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(ErosionService::class.java)
        internal const val MAX_RECORDS_PER_TICK = 4096
        private const val RECORDS_PER_CHUNK_SLICE = 128
        private const val MAX_CHUNKS_PER_TICK = 64
        private const val RAIN_INTERVAL = 80L
    }
}
