package com.goodcontent.footprintsanddeathechoes.network

import com.goodcontent.footprintsanddeathechoes.TracesMod
import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.dto.TraceOwner
import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.PlayerTrailColors
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import org.slf4j.LoggerFactory
import java.util.UUID

internal data class TileCoordinate(val chunkX: Int, val chunkZ: Int)

internal fun traceTileNeedsPublication(lastWire: Long?, lastStorage: Long?, storage: Long, notifiedUnavailable: Boolean): Boolean =
    notifiedUnavailable || lastWire == null || lastStorage != storage

internal fun issueTraceTileWireRevision(previousIssued: Long?, lastStorage: Long?, storage: Long): Long {
    val revision = nextTraceTileWireRevision(previousIssued, lastStorage, storage, null, 0)
    // The payload may be unchanged, but a recovery page must supersede the
    // retained stale tile rather than be mistaken for a duplicate packet.
    return if (previousIssued != null && revision <= previousIssued && previousIssued < Long.MAX_VALUE)
        previousIssued + 1L else revision
}

internal fun <T> rotatedRoundRobin(players: List<T>, start: Int): List<T> =
    if (players.isEmpty()) emptyList() else players.indices.map { players[(start + it) % players.size] }

/** Precomputed offsets avoid re-sorting a full subscription radius on each five-tick refresh. */
internal fun nearestTileOffsets(radius: Int): List<TileCoordinate> {
    require(radius in 2..32)
    return buildList {
        for (x in -radius..radius) for (z in -radius..radius) add(TileCoordinate(x, z))
    }.sortedWith(compareBy<TileCoordinate> {
            it.chunkX.toLong() * it.chunkX.toLong() + it.chunkZ.toLong() * it.chunkZ.toLong()
        }.thenBy { it.chunkX }.thenBy { it.chunkZ })
}

internal class ServerTraceSubscription(
    val connection: ServerPlayer,
    val dimension: String,
    val radius: Int,
    val generation: Long,
    val loginGameTime: Long,
) {
    val sentRevisions = mutableMapOf<TileCoordinate, Long>()
    val sentStorageRevisions = mutableMapOf<TileCoordinate, Long>()
    val issuedRevisions = mutableMapOf<TileCoordinate, Long>()
    val unavailableNotified = mutableSetOf<TileCoordinate>()
    val wanted = mutableSetOf<TileCoordinate>()
    val queued = ArrayDeque<TileCoordinate>()
    val evictions = ArrayDeque<TileCoordinate>()
    val pendingEvictions = mutableSetOf<TileCoordinate>()
    var transfer: TraceTileTransfer? = null
    var centerX = Int.MIN_VALUE
    var centerZ = Int.MIN_VALUE
    var lastResponseTick = Long.MIN_VALUE
    var announced = false
    val turn = TraceWorkTurn()
    val retries = TraceTileRetryQueue<TileCoordinate>()
    val deathEchoes = EchoDeliveryQueue<DeathEchoKey>(32, automatic = true)
    val noteEchoes = EchoDeliveryQueue<NoteEchoKey>(32, automatic = false)
    var preferEcho = false
    var preferDeathEcho = true
    var refreshPending = false
    var metadataBlockedSince: Long? = null
    var metadataRetryAt = Long.MIN_VALUE
    var metadataSelection: TraceMetadataSelection? = null
    val metadataVisible = mutableListOf<VisibleAnnotationDto>()
    var metadataReadyToPublish = false
}

internal class TraceTileTransfer(
    val tile: TileCoordinate, val storageRevision: Long, val wireRevision: Long,
    val totalRecords: Int, val pageCount: Int, val startedTick: Long,
    val stateIdentity: java.lang.ref.WeakReference<TraceShardState>?,
    val changes: List<FootTrace>? = null,
    val base: Long? = null,
) {
    var pageIndex = 0
    var afterOrdinal = 0L
    val page = mutableListOf<VisibleTraceDto>()
    val owners = mutableMapOf<UUID, TraceOwner>()
}

/** One revisitable tile cursor per connection; never retains a whole shard or full-tile copy. */
internal class TraceServerStream(
    private val send: (ServerPlayer, Any) -> Unit,
    private val metadata: (ServerPlayer, Int, ServerTraceSubscription, List<VisibleAnnotationDto>, net.minecraft.core.BlockPos) -> Unit,
) {
    private val log = LoggerFactory.getLogger(TraceServerStream::class.java)
    private var nextNoteReadWarning = Long.MIN_VALUE
    private val subscriptions = mutableMapOf<UUID, ServerTraceSubscription>()
    private val pending = mutableMapOf<UUID, Int>()
    private val logins = mutableMapOf<UUID, Long>()
    private val offsetCache = mutableMapOf<Int, List<TileCoordinate>>()
    private val budget = TraceStreamBudget()
    private var nextGeneration = 1L
    private var rotation = 0
    private var unavailableReads = 0L
    private var revisionRestarts = 0L
    private var sentPages = 0L
    private var sendFailures = 0L
    private var metadataInvalidations = 0L
    private var currentTick = 0L
    private var trailColors: PlayerTrailColors? = null
    private var colorLoadFailed = false

    fun subscription(playerId: UUID): ServerTraceSubscription? = subscriptions[playerId]
    fun login(player: ServerPlayer) {
        unsubscribe(player.uuid)
        budget.forget(player.uuid)
        logins[player.uuid] = player.serverLevel().gameTime
        if (trailColors == null && !colorLoadFailed) {
            try {
                trailColors = PlayerTrailColors.get(player.server)
            } catch (error: TraceReadUnavailableException) {
                colorLoadFailed = true
                log.error("Cannot load player trail colors; leaving saved assignments untouched and using UUID hues until restart", error)
            }
        }
        if (CampaignSource.of(player.uuid) == null) trailColors?.assign(player.uuid)
    }
    fun logout(player: ServerPlayer) {
        if (subscriptions[player.uuid]?.connection?.let { it !== player } == true) return
        unsubscribe(player.uuid); budget.forget(player.uuid); logins.remove(player.uuid)
    }
    fun changedDimension(player: ServerPlayer) { unsubscribe(player.uuid) }
    fun clear() {
        subscriptions.keys.toList().forEach(::unsubscribe)
        logins.keys.forEach(budget::forget)
        pending.clear(); logins.clear()
        trailColors = null; colorLoadFailed = false
    }
    private fun unsubscribe(id: UUID) {
        subscriptions.remove(id)?.let { sub ->
            if (sub.transfer != null) budget.releasePinned(id, TRACE_PAGE_RESERVATION_BYTES)
            sub.metadataSelection?.let { budget.releasePinned(id, it.reservedBytes) }
        }
        pending.remove(id)
    }
    fun request(player: ServerPlayer, radius: Int) { pending[player.uuid] = radius }

    fun tick(server: MinecraftServer) {
        val tick = server.tickCount.toLong()
        currentTick = tick
        val config = TracesConfig.common
        budget.beginTick(tick, TraceStreamLimits(
            tilesPerPlayerTick = config.traceTilesPerPlayerTick.get(),
            tilesServerTick = config.traceTilesServerTick.get(),
            recordsPerPlayerWindow = config.traceRecordsPerPlayerWindow.get(),
            recordsServerTick = config.traceRecordsServerTick.get(),
            bytesPerPlayerWindow = config.traceBytesPerPlayerWindow.get(),
            bytesServerTick = config.traceBytesServerTick.get(),
            pinnedPerPlayer = config.tracePinnedBytesPerPlayer.get().toLong(),
            pinnedServer = config.tracePinnedBytesServer.get().toLong(),
        ))
        val players = server.playerList.players.sortedBy { it.uuid.toString() }
        if (players.isEmpty()) return
        for (player in rotatedRoundRobin(players, rotation)) {
            val id = player.uuid
            val radius = pending[id]
            var sub = subscriptions[id]
            if (sub != null && (sub.connection !== player || sub.dimension != player.serverLevel().dimension().location().toString())) {
                unsubscribe(id)
                sub = null
            }
            if (radius != null && (sub == null || sub.radius != radius)) {
                unsubscribe(id)
                pending[id] = radius
                sub = ServerTraceSubscription(player, player.serverLevel().dimension().location().toString(), radius,
                    nextGeneration++, logins.getOrPut(id) { player.serverLevel().gameTime })
                subscriptions[id] = sub
            }
            val active = sub ?: continue
            if (!active.announced) {
                val start = TraceSubscriptionStartPacket(active.generation, active.dimension, active.loginGameTime)
                active.announced = sendMeasured(player, start, id) == StreamSend.DELIVERED
                if (!active.announced) continue
            }
            val level = player.serverLevel()
            val storage = TracesMod.getRuntime(server).storage(level)
            refreshTiles(active, player.chunkPosition().x, player.chunkPosition().z)
            val echoFirst = active.preferEcho && pumpEcho(player, storage, active)
            if (echoFirst) active.preferEcho = false
            val metadataPending = pending[id] != null && tick >= active.metadataRetryAt
            val tilesFirst = active.turn.tilesFirst(metadataPending, active.transfer != null || active.queued.isNotEmpty() ||
                active.evictions.isNotEmpty() || active.retries.hasDue(tick))
            val before = budget.examinedTiles + budget.examinedRecords
            if (tilesFirst) pump(player, level, storage, active)
            else if (metadataPending) pumpMetadata(player, storage, active)
            if (budget.examinedTiles + budget.examinedRecords != before) active.turn.charged(tilesFirst)
            if (!tilesFirst) pump(player, level, storage, active)
            else if (metadataPending) pumpMetadata(player, storage, active)
            if (!echoFirst) {
                active.preferEcho = budget.examinedTiles + budget.examinedRecords != before
                if (!active.preferEcho) pumpEcho(player, storage, active)
            }
        }
        rotation = (rotation + 1) % players.size
        if (tick % 200L == 0L && com.goodcontent.footprintsanddeathechoes.diagnostics.RuntimeDiagnostics.LOG.enabled("network")) {
            log.info("TRACES_STREAM examinedTiles={} examinedRecords={} actualEncodedBytes={} pages={} pinnedBytes={} " +
                "tileSaturated={} recordSaturated={} byteSaturated={} pinSaturated={} notReady={} restarted={} metadataInvalidated={} sendFailures={} oldestTransferTicks={} oldestMetadataTicks={}",
                budget.examinedTiles, budget.examinedRecords, budget.encodedBytes, sentPages, budget.pinnedBytes(),
                budget.saturatedTiles, budget.saturatedRecords, budget.saturatedBytes, budget.saturatedPinned,
                unavailableReads, revisionRestarts, metadataInvalidations, sendFailures,
                subscriptions.values.mapNotNull { it.transfer?.startedTick }.minOrNull()?.let { tick - it } ?: 0,
                subscriptions.values.mapNotNull { sub ->
                    sub.metadataSelection?.takeIf { pending[sub.connection.uuid] != null }?.pendingSinceTick
                }.minOrNull()?.let { tick - it } ?: 0)
        }
    }

    fun requestNoteEcho(player: ServerPlayer, packet: AnnotationEchoRequestPacket) {
        val sub = subscriptions[player.uuid] ?: return
        if (sub.connection !== player || player.server.playerList.getPlayer(player.uuid) !== player ||
            sub.generation != packet.generation || sub.dimension != packet.dimension ||
            player.serverLevel().dimension().location().toString() != packet.dimension) return
        sub.noteEchoes.offer(NoteEchoKey(packet.annotationId, packet.echoRevision))
    }

    private fun pumpEcho(player: ServerPlayer, storage: TraceStorageManager, sub: ServerTraceSubscription): Boolean {
        val death = sub.deathEchoes.next(currentTick)
        val note = sub.noteEchoes.next(currentTick)
        if (death == null && note == null || !budget.inspectRecord(player.uuid)) return false
        if (death != null && (note == null || sub.preferDeathEcho)) {
            sub.preferDeathEcho = false
            val record = TracesMod.getRuntime(player.server).availableDeathTraces(player.serverLevel())
                ?.echoById(death.id, death.createdAt)
            if (record == null) sub.deathEchoes.complete(death)
            else when (sendMeasured(player, DeathEchoClipPacket(sub.generation, sub.dimension,
                death.id, death.createdAt, record.encodedClip), player.uuid)) {
                StreamSend.DELIVERED, StreamSend.UNENCODABLE -> sub.deathEchoes.complete(death)
                StreamSend.WAIT -> sub.deathEchoes.retry(death, currentTick + 5L)
            }
            return true
        }
        requireNotNull(note)
        sub.preferDeathEcho = true
        val observed = readNoteEcho({ storage.annotationById(UUID.fromString(note.id)) }) { unexpected ->
            if (currentTick >= nextNoteReadWarning) {
                nextNoteReadWarning = currentTick + 200L
                log.warn("Unexpected note echo read failure for {} in {}: {}", note.id, sub.dimension,
                    unexpected.javaClass.simpleName)
            }
        }
        if (observed == NoteEchoRead.Loading) {
            sub.noteEchoes.retry(note, currentTick + 20L)
            return true
        }
        val retryable = observed == NoteEchoRead.Unavailable
        val current = if (observed is NoteEchoRead.Observed) observed.value else null
        val available = current?.takeIf { it.revision == note.revision &&
            it.team == com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM &&
            player.distanceToSqr(it.position.x + 0.5, it.position.y + 0.5, it.position.z + 0.5) <= 1024.0 * 1024.0 }
        when (sendMeasured(player, AnnotationEchoResponsePacket(note.id, note.revision, available?.encodedEcho,
            sub.generation, sub.dimension, retryable), player.uuid)) {
            StreamSend.DELIVERED -> if (retryable) sub.noteEchoes.release(note) else sub.noteEchoes.complete(note)
            StreamSend.UNENCODABLE -> sub.noteEchoes.complete(note)
            StreamSend.WAIT -> sub.noteEchoes.retry(note, currentTick + 5L)
        }
        return true
    }

    private fun pumpMetadata(player: ServerPlayer, storage: TraceStorageManager, sub: ServerTraceSubscription) {
        val id = player.uuid
        if (sub.lastResponseTick != Long.MIN_VALUE && currentTick - sub.lastResponseTick < REQUEST_INTERVAL_TICKS) return
        val previous = sub.metadataSelection
        if (previous != null && metadataBlockedTooLong(currentTick, sub.metadataBlockedSince,
                previous.anchor != player.blockPosition())) {
            dropMetadata(sub)
            sub.metadataRetryAt = currentTick + 20L
            return
        }
        if (!prepareMetadata(player, storage, sub)) return
        val selection = requireNotNull(sub.metadataSelection)
        if (!mapMetadata(player, storage, sub)) return
        sub.metadataBlockedSince = null
        if (!sub.metadataReadyToPublish) {
            // Revalidate every tile after mapping seen flags, before publishing.
            selection.beginValidation(currentTick)
            sub.metadataReadyToPublish = true
            return
        }
        try {
            metadata(player, sub.radius, sub, sub.metadataVisible.toList(), selection.anchor)
        } catch (error: Exception) {
            unavailableReads++
            if (unavailableReads == 1L || unavailableReads % 200L == 0L)
                log.warn("Trace metadata delivery failed for {}: {}", id, error.message, error)
            sub.metadataRetryAt = currentTick + 20L
            dropMetadata(sub)
            return
        }
        sub.lastResponseTick = currentTick
        sub.metadataVisible.clear()
        sub.metadataReadyToPublish = false
        if (selection.anchor == player.blockPosition()) pending.remove(id) else dropMetadata(sub)
        refreshTiles(sub, player.chunkPosition().x, player.chunkPosition().z, force = true)
    }

    private fun dropMetadata(sub: ServerTraceSubscription) {
        sub.metadataSelection?.let { budget.releasePinned(sub.connection.uuid, it.reservedBytes) }
        sub.metadataSelection = null
        sub.metadataVisible.clear()
        sub.metadataReadyToPublish = false
        sub.metadataBlockedSince = null
    }

    private fun prepareMetadata(player: ServerPlayer, storage: TraceStorageManager,
                                sub: ServerTraceSubscription): Boolean {
        val epoch = storage.annotationSelectionEpoch()
        val targets = emptySet<String>()
        val config = TracesConfig.common
        val capacity = traceMetadataCapacity(sub.radius, config.maxPayloadAnnotations.get(),
            minOf(config.tracePinnedBytesPerPlayer.get(), config.tracePinnedBytesServer.get()).toLong())
        if (capacity == 0) { dropMetadata(sub); return false }
        val previous = sub.metadataSelection
        // A moving player finishes one coherent old snapshot before starting the next center.
        // Repeated requests at that center never reset an in-progress cursor.
        if (previous != null && (previous.epoch != epoch || previous.targets != targets || previous.capacity != capacity)) {
            dropMetadata(sub)
            metadataInvalidations++
        }
        if (sub.metadataSelection == null) {
            val level = player.serverLevel()
            val reserved = traceMetadataReservation(sub.radius, capacity)
            if (!budget.reservePinned(player.uuid, reserved, if (sub.transfer == null) TRACE_PAGE_RESERVATION_BYTES else 0L)) return false
            val work = try {
                TraceMetadataSelection(player.blockPosition(), sub.radius, epoch, targets, capacity,
                    level.minBuildHeight, level.maxBuildHeight - 1, currentTick)
            } catch (error: Exception) {
                budget.releasePinned(player.uuid, reserved)
                throw error
            }
            sub.metadataSelection = work
            sub.metadataReadyToPublish = false
        }
        val work = requireNotNull(sub.metadataSelection)
        if (work.complete) return true
        val before = work.progressStamp
        if (!work.advance(storage, budget, player.uuid)) {
            if (work.progressStamp != before) sub.metadataBlockedSince = null
            if (work.invalidated) {
                dropMetadata(sub)
                metadataInvalidations++
            }
            if (work.unavailable) {
                unavailableReads++
                if (sub.metadataBlockedSince == null) sub.metadataBlockedSince = currentTick
            }
            return false
        }
        sub.metadataBlockedSince = null
        return true
    }

    private fun mapMetadata(player: ServerPlayer, storage: TraceStorageManager,
                            sub: ServerTraceSubscription): Boolean {
        val work = requireNotNull(sub.metadataSelection)
        if (storage.annotationSelectionEpoch() != work.epoch) return false
        val selected = work.selected()
        while (sub.metadataVisible.size < selected.size) {
            if (!budget.inspectTile(player.uuid) || !budget.inspectRecord(player.uuid)) return false
            val note = selected[sub.metadataVisible.size]
            val seen = try { storage.seenRevisionAt(player.uuid, note.id,
                Math.floorDiv(note.position.x, 16), Math.floorDiv(note.position.z, 16)) >= note.revision }
            catch (_: com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException) {
                unavailableReads++
                if (sub.metadataBlockedSince == null) sub.metadataBlockedSince = currentTick
                return false
            }
            sub.metadataVisible.add(VisibleAnnotationDto(
                id = note.id.toString(), text = note.text, icon = note.icon, color = note.color,
                x = note.position.x, y = note.position.y, z = note.position.z,
                team = com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM.id,
                revision = note.revision, seen = seen,
                canEdit = note.owner == player.uuid || player.hasPermissions(2),
                hasEcho = note.hasEcho, echoRevision = if (note.hasEcho) note.revision else 0,
            ))
        }
        return storage.annotationSelectionEpoch() == work.epoch
    }

    private fun refreshTiles(sub: ServerTraceSubscription, x: Int, z: Int, force: Boolean = false) {
        if (force) sub.refreshPending = true
        if (sub.centerX == x && sub.centerZ == z &&
            (!sub.refreshPending || sub.queued.isNotEmpty() || sub.transfer != null || sub.evictions.isNotEmpty())) return
        sub.refreshPending = false
        sub.centerX = x; sub.centerZ = z
        val desired = linkedSetOf<TileCoordinate>()
        offsetCache.getOrPut(sub.radius) { nearestTileOffsets(sub.radius) }.forEach { offset ->
            desired.add(TileCoordinate(x + offset.chunkX, z + offset.chunkZ))
        }
        val leaving = leavingTraceTiles(desired, sub.pendingEvictions, sub.sentRevisions.keys,
            sub.issuedRevisions.keys, sub.unavailableNotified)
            .sortedWith(compareBy<TileCoordinate> { it.chunkX }.thenBy { it.chunkZ })
        sub.retries.retain(desired)
        sub.evictions.removeAll { tile ->
            if (tile in desired) { sub.pendingEvictions.remove(tile); true } else false
        }
        leaving.forEach { tile ->
            sub.sentRevisions.remove(tile)
            sub.sentStorageRevisions.remove(tile)
            // Retain the last issued wire revision until the eviction packet is delivered.
            // A quick leave/re-enter must not roll back a revision the client still holds.
            sub.unavailableNotified.remove(tile)
            sub.evictions.addLast(tile)
            sub.pendingEvictions.add(tile)
        }
        sub.wanted.clear(); sub.wanted.addAll(desired)
        if (sub.transfer?.let { it.tile !in desired } == true) cancelTransfer(sub)
        sub.queued.clear()
        desired.filterNot(sub.retries::waiting).forEach(sub.queued::addLast)
    }

    private fun pump(player: ServerPlayer, level: ServerLevel, storage: TraceStorageManager, sub: ServerTraceSubscription) {
        val id = player.uuid
        while (sub.evictions.isNotEmpty()) {
            val batch = mutableListOf<TraceTileCoordinate>()
            for (tile in sub.evictions.take(64)) {
                if (!budget.inspectTile(id)) break
                batch.add(TraceTileCoordinate(tile.chunkX, tile.chunkZ))
            }
            if (batch.isEmpty()) return
            val packet = TraceTileEvictPacket(sub.generation, sub.dimension, batch)
            if (sendMeasured(player, packet, id) != StreamSend.DELIVERED) return
            repeat(batch.size) {
                val removed = sub.evictions.removeFirst()
                sub.pendingEvictions.remove(removed)
                sub.issuedRevisions.remove(removed)
            }
        }
        while (sub.transfer != null || sub.queued.isNotEmpty() || sub.retries.hasDue(currentTick)) {
            if (!budget.inspectTile(id)) return
            var transfer = sub.transfer
            if (transfer == null) {
                val tile = sub.retries.next(sub.queued, currentTick) ?: break
                if (tile !in sub.wanted) continue
                when (val read = storage.maintenanceTile(tile.chunkX, tile.chunkZ)) {
                    ShardRead.Absent -> {
                        if (!traceTileNeedsPublication(sub.sentRevisions[tile], sub.sentStorageRevisions[tile], 0L,
                                tile in sub.unavailableNotified)) continue
                        transfer = startTransfer(sub, tile, null, 0L, id) ?: return
                    }
                    is ShardRead.Present -> {
                        val revision = read.value.tileRevision(tile.chunkX, tile.chunkZ)
                        if (!traceTileNeedsPublication(sub.sentRevisions[tile], sub.sentStorageRevisions[tile], revision,
                                tile in sub.unavailableNotified)) continue
                        transfer = startTransfer(sub, tile, read.value, revision, id) ?: return
                    }
                    else -> { deferTile(player, sub, tile, 20L); continue }
                }
            }
            val active = requireNotNull(transfer)
            val tile = active.tile
            when (val read = storage.maintenanceTile(tile.chunkX, tile.chunkZ)) {
                ShardRead.Absent -> {
                    if (active.storageRevision != 0L || active.totalRecords != 0) {
                        restart(sub, tile); continue
                    }
                    if (!sendPage(player, sub, active, id)) return
                }
                is ShardRead.Present -> {
                    val current = read.value.tileRevision(tile.chunkX, tile.chunkZ)
                    if (active.stateIdentity?.get() !== read.value || current != active.storageRevision ||
                        (active.changes == null && read.value.livingTraceTileCount(tile.chunkX, tile.chunkZ) != active.totalRecords)) {
                        restart(sub, tile); continue
                    }
                    if (!fillPage(player, level, sub, active, read.value, id)) return
                }
                else -> {
                    cancelTransfer(sub)
                    deferTile(player, sub, tile, 20L)
                    continue
                }
            }
        }
    }

    private fun startTransfer(sub: ServerTraceSubscription, tile: TileCoordinate, state: TraceShardState?,
                              revision: Long, id: UUID): TraceTileTransfer? {
        if (!budget.reservePinned(id, TRACE_PAGE_RESERVATION_BYTES)) {
            sub.queued.addFirst(tile)
            return null
        }
        val previous = sub.sentStorageRevisions[tile]
        val changes = if (state != null && previous != null && tile !in sub.unavailableNotified &&
            sub.sentRevisions[tile] == sub.issuedRevisions[tile]) state.delta(
                com.goodcontent.footprintsanddeathechoes.storage.TraceTileId(tile.chunkX, tile.chunkZ), previous) else null
        val count = changes?.size ?: state?.livingTraceTileCount(tile.chunkX, tile.chunkZ) ?: 0
        val issued = issueTraceTileWireRevision(sub.issuedRevisions[tile], sub.sentStorageRevisions[tile], revision)
        sub.issuedRevisions[tile] = issued
        return TraceTileTransfer(tile, revision, issued, count, maxOf(1, (count + MAX_TRACE_TILE_PAGE_RECORDS - 1) / MAX_TRACE_TILE_PAGE_RECORDS),
            currentTick, state?.let { java.lang.ref.WeakReference(it) }, changes, changes?.let { sub.sentRevisions[tile] })
            .also { sub.transfer = it }
    }

    private fun fillPage(player: ServerPlayer, level: ServerLevel, sub: ServerTraceSubscription,
                         transfer: TraceTileTransfer, state: TraceShardState, id: UUID): Boolean {
        val target = minOf(MAX_TRACE_TILE_PAGE_RECORDS, transfer.totalRecords - transfer.pageIndex * MAX_TRACE_TILE_PAGE_RECORDS)
        while (transfer.page.size < target) {
            if (!budget.inspectRecord(id)) return false
            val trace = transfer.changes?.get(transfer.page.size) ?: run {
                val next = state.nextTraceInTile(transfer.tile.chunkX, transfer.tile.chunkZ, transfer.afterOrdinal)
                if (next == null) { restart(sub, transfer.tile); return true }
                transfer.afterOrdinal = next.first
                next.second
            }
            if (!trace.surviving) continue
            val owner = transfer.owners.getOrPut(trace.sourcePlayerInternal) {
                if (CampaignSource.of(trace.sourcePlayerInternal) != null) return@getOrPut TraceOwner(trace.sourcePlayerInternal)
                val name = (level.server.playerList.getPlayer(trace.sourcePlayerInternal)?.gameProfile?.name
                    ?: level.server.profileCache?.get(trace.sourcePlayerInternal)?.orElse(null)?.name)
                    ?.takeIf { it.matches(OWNER_NAME) }
                TraceOwner(trace.sourcePlayerInternal, name, trailColors?.assign(trace.sourcePlayerInternal) ?: 0)
            }
            transfer.page.add(visibleTrace(trace).copy(owner = owner))
        }
        return sendPage(player, sub, transfer, id)
    }

    private fun sendPage(player: ServerPlayer, sub: ServerTraceSubscription, transfer: TraceTileTransfer, id: UUID): Boolean {
        val packet = TraceTileSnapshotPacket(sub.generation, sub.dimension, transfer.tile.chunkX, transfer.tile.chunkZ,
            transfer.wireRevision, transfer.pageIndex, transfer.pageCount, transfer.page.toList(), transfer.base)
        when (sendMeasured(player, packet, id)) {
            StreamSend.WAIT -> {
                // Requeue a failed head rather than retaining the only cursor indefinitely.
                // Ordinary saturation keeps its exact next page for the next slice.
                if (currentTick - transfer.startedTick < 120L) return false
                cancelTransfer(sub)
                deferTile(player, sub, transfer.tile, 40L)
                return true
            }
            StreamSend.UNENCODABLE -> {
                cancelTransfer(sub)
                deferTile(player, sub, transfer.tile, 120L)
                return true
            }
            StreamSend.DELIVERED -> Unit
        }
        sentPages++
        transfer.pageIndex++
        transfer.page.clear(); transfer.owners.clear()
        if (transfer.pageIndex == transfer.pageCount) {
            sub.sentRevisions[transfer.tile] = transfer.wireRevision
            sub.sentStorageRevisions[transfer.tile] = transfer.storageRevision
            sub.unavailableNotified.remove(transfer.tile)
            cancelTransfer(sub)
        }
        return true
    }

    private fun deferTile(player: ServerPlayer, sub: ServerTraceSubscription, tile: TileCoordinate, delay: Long) {
        signalUnavailable(player, sub, tile)
        sub.retries.defer(tile, currentTick + delay)
    }
    private fun signalUnavailable(player: ServerPlayer, sub: ServerTraceSubscription, tile: TileCoordinate) {
        unavailableReads++
        if (!sub.unavailableNotified.add(tile)) return
        val packet = TraceTileUnavailablePacket(sub.generation, sub.dimension, tile.chunkX, tile.chunkZ)
        if (sendMeasured(player, packet, player.uuid) != StreamSend.DELIVERED) sub.unavailableNotified.remove(tile)
    }
    private fun restart(sub: ServerTraceSubscription, tile: TileCoordinate) {
        revisionRestarts++
        cancelTransfer(sub)
        sub.queued.addFirst(tile)
    }
    private fun cancelTransfer(sub: ServerTraceSubscription) {
        if (sub.transfer != null) budget.releasePinned(sub.connection.uuid, TRACE_PAGE_RESERVATION_BYTES)
        sub.transfer = null
    }
    private fun sendMeasured(player: ServerPlayer, packet: Any, id: UUID): StreamSend {
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        val bytes = try {
            runCatching {
                when (packet) {
                    is TraceTileSnapshotPacket -> packet.encode(buffer)
                    is TraceTileEvictPacket -> packet.encode(buffer)
                    is TraceTileUnavailablePacket -> packet.encode(buffer)
                    is TraceSubscriptionStartPacket -> packet.encode(buffer)
                    is DeathEchoClipPacket -> packet.encode(buffer)
                    is AnnotationEchoResponsePacket -> packet.encode(buffer)
                    else -> error("unexpected trace stream packet")
                }
                buffer.readableBytes()
            }.onFailure {
                sendFailures++
                if (sendFailures == 1L || sendFailures % 200L == 0L)
                    log.warn("Trace tile encoding failed for {}: {}", id, it.message)
            }.getOrNull()
        } finally { buffer.release() }
        if (bytes == null || !budget.packetFits(bytes)) return StreamSend.UNENCODABLE
        if (!budget.canEncode(id, bytes)) return StreamSend.WAIT
        val delivered = runCatching { send(player, packet) }.onFailure {
            sendFailures++
            if (sendFailures == 1L || sendFailures % 200L == 0L)
                log.warn("Trace tile delivery failed for {}: {}", id, it.message)
        }.isSuccess
        return if (delivered) StreamSend.DELIVERED else StreamSend.WAIT
    }
    private fun visibleTrace(trace: FootTrace) = VisibleTraceDto(
        id = "", sequenceId = "", movementClass = trace.movementClass,
        x = trace.x, y = trace.y, z = trace.z, facingYaw = trace.facingYaw,
        strength = trace.strength, sequenceIndex = trace.sequenceIndex,
        kind = trace.kind, createdAt = trace.createdAt, support = trace.support,
    )
    private companion object {
        const val REQUEST_INTERVAL_TICKS = 5L
        val OWNER_NAME = Regex("[A-Za-z0-9_]{1,16}")
    }
}
