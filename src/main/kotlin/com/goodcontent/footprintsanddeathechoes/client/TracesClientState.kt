package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto
import com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto
import com.goodcontent.footprintsanddeathechoes.network.MAX_TRACE_TILE_PAGE_RECORDS
import com.goodcontent.footprintsanddeathechoes.network.TracesNetwork
import com.goodcontent.footprintsanddeathechoes.dto.VisibleBloodPoolDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleDeathEchoDto
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec

object TracesClientState {
    private val traces = mutableListOf<VisibleTraceDto>()
    private val traceTiles = mutableMapOf<TraceTileKey, CompletedTraceTile>()
    private val pendingTraceTiles = linkedMapOf<TraceTileKey, PendingTraceTile>()
    private var pendingTraceRecords = 0
    private fun discardPending(key: TraceTileKey): PendingTraceTile? = pendingTraceTiles.remove(key)?.also {
        pendingTraceRecords -= it.recordCount
    }
    // Keep the highest revision of discarded work. An old duplicate cannot confirm that lost update.
    private val staleTraceTiles = mutableMapOf<TraceTileKey, Long>()
    private fun discardPendingAsStale(key: TraceTileKey) {
        val discarded = discardPending(key)
        staleTraceTiles[key] = maxOf(staleTraceTiles[key] ?: 0, traceTiles[key]?.revision ?: 0, discarded?.revision ?: 0)
    }
    private var flattenedTraces: List<VisibleTraceDto> = emptyList()
    private var flattenedDirty = true
    private var traceTileMode = false
    private var traceGeneration = Long.MIN_VALUE
    private var traceDimension = ""
    private class CampaignCache(val route: com.goodcontent.footprintsanddeathechoes.network.CampaignApproach,
                                val login: Long, val window: Long) {
        val decals = CampaignDecal.build(route, login, window)
    }
    private var campaign: CampaignCache? = null
    internal fun campaignDecals(dimension: String) = if (dimension == traceDimension) campaign?.decals.orEmpty() else emptyList()
    private val annotations = mutableListOf<VisibleAnnotationDto>()
    private val guidanceRoutes = mutableListOf<GuidanceRouteDto>()
    private var guidanceSnapshot: List<GuidanceRouteDto> = emptyList()
    var guidancePayloadRevision: Long = 0L
        private set
    private val bloodPools = mutableListOf<VisibleBloodPoolDto>()
    private val deathEchoes = mutableListOf<ClientDeathEcho>()
    private val advertisedDeathEchoes = linkedMapOf<Pair<String, Long>, VisibleDeathEchoDto>()
    private val decodedDeathEchoes = linkedMapOf<Pair<String, Long>, ClientDeathEcho>()
    private var reusedDeathClips = 0L
    private var decodedDeathClips = 0L
    private val annotationEchoes = mutableMapOf<Pair<String, Int>, EchoClip>()
    private val requestedAnnotationEchoes = mutableMapOf<Pair<String, Int>, Long>()
    private val refusedAnnotationEchoes = mutableSetOf<Pair<String, Int>>()
    private var annotationEchoRequestAt = Long.MIN_VALUE
    private val activeAnnotationEchoes = mutableMapOf<String, ActiveAnnotationEcho>()
    private val annotationPlayback = AnnotationEchoPlayback()
    private val locallyAcknowledged = ViewedRetryGate<Pair<String, Int>>()

    init { TraceLayers.restore(TracesConfig.client.hiddenLayers.get()) }
    @Volatile
    var overlayEnabled: Boolean = TracesConfig.client.enableRevealDefault.get()
        get() = scouting || field

    internal var scouting = false
        set(value) {
            if (field == value) return
            field = value
            if (!overlayEnabled) annotationPlayback.onSightClosed()
        }

    @Volatile
    var lastUnseenAnnotationCount: Int = 0

    @Volatile
    var lastPayloadTraceCount: Int = 0

    @Volatile
    var lastPayloadAnnotationCount: Int = 0

    @Volatile
    var lastPayloadAtMillis: Long = 0

    @Volatile
    var hasResponse: Boolean = false

    @Volatile
    var footprintPayloadRevision: Long = 0

    @Volatile
    var sessionLoginGameTime: Long = 0L

    var observationEpoch: Long = 0L
        private set
    private var subscriptionConfirmedAt: Long = Long.MIN_VALUE

    fun subscriptionFresh(dimension: String, now: Long = net.minecraft.Util.getMillis()): Boolean =
        traceTileMode && dimension == traceDimension && subscriptionConfirmedAt != Long.MIN_VALUE &&
            now - subscriptionConfirmedAt in 0L..10_000L

    fun tracesForCell(cell: FootprintCellKey): List<VisibleTraceDto> = if (!traceTileMode) {
        traces.filter { Math.floorDiv(kotlin.math.floor(it.x).toInt(), 64) == cell.x &&
            Math.floorDiv(kotlin.math.floor(it.z).toInt(), 64) == cell.z }
    } else buildList {
        for (cx in cell.x * 4..cell.x * 4 + 3) for (cz in cell.z * 4..cell.z * 4 + 3)
            traceTiles[TraceTileKey(cx, cz)]?.traces?.let { addAll(it) }
    }

    fun nearbyTraces(x: Double, z: Double, radius: Double): List<VisibleTraceDto> {
        val minX = kotlin.math.floor((x - radius) / 16).toInt()
        val maxX = kotlin.math.floor((x + radius) / 16).toInt()
        val minZ = kotlin.math.floor((z - radius) / 16).toInt()
        val maxZ = kotlin.math.floor((z + radius) / 16).toInt()
        return buildList {
            for (cx in minX..maxX) for (cz in minZ..maxZ) {
                traceTiles[TraceTileKey(cx, cz)]?.traces?.forEach {
                    if (kotlin.math.abs(it.x - x) <= radius && kotlin.math.abs(it.z - z) <= radius) add(it)
                }
            }
        }
    }

    fun beginTraceSubscription(generation: Long, dimension: String, loginGameTime: Long,
                               nowMillis: Long = net.minecraft.Util.getMillis(), metadataConfirmed: Boolean = true): Boolean {
        if (generation < traceGeneration || (generation == traceGeneration && dimension != traceDimension)) return false
        if (generation > traceGeneration) {
            clearScopedTraceData()
            traceGeneration = generation
        }
        if (metadataConfirmed) subscriptionConfirmedAt = nowMillis
        traceDimension = dimension
        sessionLoginGameTime = loginGameTime
        traceTileMode = true
        return true
    }

    fun acceptTraceTilePage(
        generation: Long,
        dimension: String,
        key: TraceTileKey,
        revision: Long,
        pageIndex: Int,
        pageCount: Int,
        pageTraces: List<VisibleTraceDto>,
    ): Boolean {
        if (pageCount !in 1..MAX_TILE_PAGES || pageIndex !in 0 until pageCount || revision < 0L ||
            pageTraces.size > MAX_TRACE_TILE_PAGE_RECORDS) return false
        if (generation < traceGeneration) return false
        if (generation == traceGeneration && dimension != traceDimension) return false
        if (generation > traceGeneration) {
            beginTraceSubscription(generation, dimension, sessionLoginGameTime)
        }
        if (generation != traceGeneration || dimension != traceDimension) return false
        val current = traceTiles[key]
        var pending = pendingTraceTiles[key]
        if (revision < (current?.revision ?: 0) || revision < (staleTraceTiles[key] ?: 0)) return false
        if (current != null && revision == current.revision) {
            if (pending == null) staleTraceTiles.remove(key)
            return true
        }
        if (pending != null && revision == pending.revision && pageCount != pending.pageCount) return false
        if (pending == null || revision > pending.revision) {
            discardPending(key)
            if (pendingTraceTiles.size >= MAX_PENDING_TILES) discardPendingAsStale(pendingTraceTiles.keys.first())
            pending = PendingTraceTile(revision, pageCount)
            pendingTraceTiles[key] = pending
        } else if (revision < pending.revision) return false
        val delta = pageTraces.size - (pending.pages[pageIndex]?.size ?: 0)
        while (pendingTraceRecords + delta > MAX_PENDING_RECORDS && pendingTraceTiles.size > 1) {
            val victim = pendingTraceTiles.keys.first { it != key }
            discardPendingAsStale(victim)
        }
        if (pending.recordCount + delta > MAX_CLIENT_TILE_RECORDS || pendingTraceRecords + delta > MAX_PENDING_RECORDS) {
            discardPendingAsStale(key)
            return false
        }
        pending.recordCount += delta
        pendingTraceRecords += delta
        pending.pages[pageIndex] = pageTraces.toList()
        if (pending.pages.size != pending.pageCount) return false
        val replacement = (0 until pending.pageCount).flatMap { pending.pages.getValue(it) }
        discardPending(key)
        staleTraceTiles.remove(key)
        val next = CompletedTraceTile(revision, replacement)
        if (current != next) {
            traceTiles[key] = next
            FootprintRenderCache.invalidateCell(key.chunkX, key.chunkZ)
            footprintPayloadRevision++
            flattenedDirty = true
            lastPayloadTraceCount += next.traces.size - (current?.traces?.size ?: 0)
        }
        return true
    }

    fun evictTraceTiles(generation: Long, dimension: String, keys: Collection<TraceTileKey>) {
        if (generation != traceGeneration || dimension != traceDimension || keys.isEmpty()) return
        var changed = false
        keys.forEach { key ->
            discardPending(key)
            staleTraceTiles.remove(key)
            val removed = traceTiles.remove(key)
            if (removed != null) {
                lastPayloadTraceCount -= removed.traces.size
                FootprintRenderCache.invalidateCell(key.chunkX, key.chunkZ)
                changed = true
            }
        }
        if (changed) {
            // Same-subscription eviction changes geometry, not the ownership of a queued hint.
            // Its next proximity scan decides whether nearby evidence still exists.
            footprintPayloadRevision++
            flattenedDirty = true
        }
    }

    fun clearTraceTiles() {
        clearScopedTraceData()
        traceGeneration = Long.MIN_VALUE
    }

    // Portals can change the client level before the first packet for its new subscription.
    // Drop the old contents immediately but retain its generation watermark until logout.
    fun invalidateOtherDimension(dimension: String): Boolean {
        if (traceDimension.isEmpty() || traceDimension == dimension) return false
        clearScopedTraceData()
        return true
    }

    private fun clearScopedTraceData() {
        observationEpoch++
        subscriptionConfirmedAt = Long.MIN_VALUE
        hasResponse = false
        lastPayloadAtMillis = 0L
        traces.clear()
        traceTiles.clear()
        pendingTraceTiles.clear()
        pendingTraceRecords = 0
        staleTraceTiles.clear()
        flattenedTraces = emptyList()
        flattenedDirty = true
        traceTileMode = false
        traceDimension = ""
        campaign = null
        requestedAnnotationEchoes.clear()
        refusedAnnotationEchoes.clear()
        annotationEchoRequestAt = Long.MIN_VALUE
        advertisedDeathEchoes.clear()
        annotationEchoes.clear()
        activeAnnotationEchoes.clear()
        annotationPlayback.retain(emptySet())
        locallyAcknowledged.clear()
        decodedDeathEchoes.clear()
        bloodPools.clear()
        deathEchoes.clear()
        annotations.clear()
        guidanceRoutes.clear()
        guidanceSnapshot = emptyList()
        guidancePayloadRevision++
        sessionLoginGameTime = 0L
        lastPayloadTraceCount = 0
        lastPayloadAnnotationCount = 0
        lastUnseenAnnotationCount = 0
        footprintPayloadRevision++
        FootprintRenderCache.clear()
    }

    fun acceptNetworkPayload(payload: com.goodcontent.footprintsanddeathechoes.network.TraceQueryResponsePacket) {
        if (!traceTileMode || payload.subscriptionGeneration != traceGeneration || payload.dimension != traceDimension) return
        campaign = payload.campaignApproach?.let { approach ->
            val window = com.goodcontent.footprintsanddeathechoes.config.TracesConfig.client.recencyWindowMinutes.get() * 1200L
            campaign?.takeIf { it.login == payload.loginGameTime && it.window == window && it.route == approach }
                ?: CampaignCache(approach, payload.loginGameTime, window)
        }
        if (traces != payload.traces) {
            traces.clear()
            traces.addAll(payload.traces)
            footprintPayloadRevision++
        }
        val advertised = replaceAnnotationMetadata(payload.annotations)
        val now = net.minecraft.Util.getMillis()
        if (annotationEchoRequestAt == Long.MIN_VALUE || now - annotationEchoRequestAt >= 250L) {
            annotationEchoRequestAt = now
            val missing = advertised.asSequence().filter { it !in annotationEchoes && it !in refusedAnnotationEchoes }
            (missing.filter { it !in requestedAnnotationEchoes } + missing.filter {
                (requestedAnnotationEchoes[it]?.let { requested -> now - requested >= 2_000L }) == true
            }).take(4).forEach { key ->
                requestedAnnotationEchoes[key] = now
                TracesNetwork.requestAnnotationEcho(key.first, key.second, traceGeneration, traceDimension)
            }
        }
        locallyAcknowledged.retainUnseen(annotations.asSequence().filterNot { it.seen }.map { it.id to it.revision }.toSet())
        val nextGuidance = payload.guidanceRoutes.filter {
            !locallyAcknowledged.suppresses(it.targetAnnotationId to it.targetRevision, now)
        }
        if (guidanceRoutes != nextGuidance) {
            guidanceRoutes.clear()
            guidanceRoutes.addAll(nextGuidance)
            guidanceSnapshot = nextGuidance
            guidancePayloadRevision++
        }
        bloodPools.clear()
        bloodPools.addAll(payload.bloodPools)
        advertisedDeathEchoes.clear()
        payload.deathEchoes.take(32).forEach { dto -> advertisedDeathEchoes[dto.id to dto.createdAt] = dto }
        decodedDeathEchoes.keys.retainAll(advertisedDeathEchoes.keys)
        advertisedDeathEchoes.forEach { (key, dto) ->
            val old = decodedDeathEchoes[key]
            if (old != null && (dto.encodedClip.isEmpty() || old.dto.encodedClip.contentEquals(dto.encodedClip))) {
                reusedDeathClips++
                decodedDeathEchoes[key] = old.copy(dto = dto.copy(encodedClip = old.dto.encodedClip))
            } else if (dto.encodedClip.isNotEmpty()) {
                decodedDeathEchoes.remove(key)
                decodeDeathEcho(dto)
            }
        }
        refreshDeathEchoes()
        lastUnseenAnnotationCount = annotations.count { !it.seen }
        if (!traceTileMode) lastPayloadTraceCount = traces.size
        lastPayloadAnnotationCount = annotations.size
        lastPayloadAtMillis = System.currentTimeMillis()
        hasResponse = true
        if (TracesConfig.client.visualDiagnostics.get()) {
            TracesClientLog.LOGGER.info(
                "TRACES_MVP_ACCEPTED accepted={} footprints={} notes={}",
                lastPayloadTraceCount + annotations.size, lastPayloadTraceCount, annotations.size,
            )
            TracesClientLog.LOGGER.info("TRACES_ANNOTATION_ECHO_CACHE advertised={} cached={} deathClipDecoded={} deathClipReused={} staleTiles={}",
                advertised.size, annotationEchoes.size, decodedDeathClips, reusedDeathClips, staleTraceTiles.size)
        }
    }

    fun visibleTraces(): List<VisibleTraceDto> = if (traceTileMode) {
        if (flattenedDirty) {
            flattenedTraces = traceTiles.toSortedMap().values.flatMap { it.traces }
            flattenedDirty = false
        }
        flattenedTraces
    } else traces.toList()

    internal fun replaceAnnotationMetadata(replacement: List<VisibleAnnotationDto>): Set<Pair<String, Int>> {
        val advertised = replacement.filter { it.hasEcho }.associate { it.id to it.echoRevision }
        annotations.forEach { previous ->
            if (previous.hasEcho && advertised[previous.id] != previous.echoRevision) {
                activeAnnotationEchoes.remove(previous.id)
                annotationPlayback.invalidate(previous.id)
            }
        }
        annotations.clear()
        annotations.addAll(replacement)
        val keys = advertised.entries.mapTo(HashSet()) { it.key to it.value }
        annotationEchoes.keys.retainAll(keys)
        requestedAnnotationEchoes.keys.retainAll(keys)
        refusedAnnotationEchoes.retainAll(keys)
        annotationPlayback.retain(advertised.keys)
        return keys
    }

    fun traceTileStale(key: TraceTileKey): Boolean = key in staleTraceTiles

    /** Read uncertainty retains the last confirmed tile and discards only incomplete new pages. */
    fun markTraceTileUnavailable(generation: Long, dimension: String, key: TraceTileKey): Boolean {
        if (generation != traceGeneration || dimension != traceDimension) return false
        discardPendingAsStale(key)
        return true
    }
    fun visibleAnnotations(): List<VisibleAnnotationDto> = annotations.toList()
    fun visibleGuidance(): List<GuidanceRouteDto> = guidanceSnapshot
    fun visibleBloodPools(): List<VisibleBloodPoolDto> = bloodPools.toList()
    fun visibleDeathEchoes(): List<ClientDeathEcho> = deathEchoes.toList()

    fun acceptDeathEchoClip(packet: com.goodcontent.footprintsanddeathechoes.network.DeathEchoClipPacket): Boolean {
        if (packet.generation != traceGeneration || packet.dimension != traceDimension) return false
        val key = packet.id to packet.createdAt
        val advertised = advertisedDeathEchoes[key] ?: return false
        if (key in decodedDeathEchoes) return false
        if (!decodeDeathEcho(advertised.copy(encodedClip = packet.bytes))) return false
        refreshDeathEchoes()
        return true
    }

    private fun decodeDeathEcho(dto: VisibleDeathEchoDto): Boolean = runCatching {
        ClientDeathEcho(dto, EchoClipCodec.decodeQuantized(dto.encodedClip).also { it.validateBoneTransforms() })
    }.onSuccess { decoded ->
        decodedDeathClips++
        decodedDeathEchoes[dto.id to dto.createdAt] = decoded
    }.onFailure { TracesClientLog.LOGGER.warn("Rejected malformed visible death echo {}", dto.id, it) }.isSuccess

    private fun refreshDeathEchoes() {
        deathEchoes.clear()
        advertisedDeathEchoes.keys.mapNotNullTo(deathEchoes, decodedDeathEchoes::get)
    }

    fun acceptAnnotationEcho(packet: com.goodcontent.footprintsanddeathechoes.network.AnnotationEchoResponsePacket) {
        if (packet.generation != traceGeneration || packet.dimension != traceDimension ||
            net.minecraft.client.Minecraft.getInstance().level?.dimension()?.location()?.toString() != packet.dimension) return
        val key = packet.annotationId to packet.echoRevision
        if (annotations.none { it.id == packet.annotationId && it.hasEcho && it.echoRevision == packet.echoRevision }) return
        val encoded = packet.encodedClip ?: run {
            if (packet.retryable) requestedAnnotationEchoes[key] = net.minecraft.Util.getMillis()
            else {
                requestedAnnotationEchoes.remove(key)
                refusedAnnotationEchoes.add(key)
            }
            return
        }
        requestedAnnotationEchoes.remove(key)
        val clip = runCatching { com.goodcontent.footprintsanddeathechoes.logic.AnnotationEchoValidation.decode(encoded) }
            .onFailure { TracesClientLog.LOGGER.warn("Rejected malformed annotation echo {} revision {}", packet.annotationId, packet.echoRevision, it) }
            .getOrNull() ?: return
        if (!cacheAdvertisedAnnotationEcho(packet.annotationId, packet.echoRevision, clip)) return
        if (TracesConfig.client.visualDiagnostics.get()) {
            TracesClientLog.LOGGER.info("TRACES_ANNOTATION_ECHO_CACHED annotation={} revision={} frames={}", packet.annotationId, packet.echoRevision, clip.frames.size)
        }
    }

    internal fun cacheAdvertisedAnnotationEcho(id: String, revision: Int, clip: EchoClip): Boolean {
        if (annotations.none { it.id == id && it.hasEcho && it.echoRevision == revision }) return false
        annotationEchoes[id to revision] = clip
        return true
    }

    fun playingAnnotationEchoes(
        playerPosition: net.minecraft.world.phys.Vec3,
        nowMillis: Long,
        traceSightVisible: Boolean = overlayEnabled,
    ): List<ClientAnnotationEcho> {
        val eligible = linkedMapOf<String, Pair<VisibleAnnotationDto, Boolean>>()
        for (annotation in annotations) {
            if (!annotation.hasEcho) continue
            val distance = playerPosition.distanceToSqr(annotation.x + 0.5, annotation.y + 0.5, annotation.z + 0.5)
            val inside = distance <= AnnotationEchoPlayback.APPROACH_RADIUS * AnnotationEchoPlayback.APPROACH_RADIUS
            if (!inside) annotationPlayback.observeOutside(annotation.id, nowMillis)
            if (traceSightVisible && distance <= AnnotationEchoPlayback.MAX_DISTANCE * AnnotationEchoPlayback.MAX_DISTANCE &&
                annotationEchoes.containsKey(annotation.id to annotation.echoRevision)) eligible[annotation.id] = annotation to inside
        }
        if (!traceSightVisible) {
            annotationPlayback.onSightClosed()
            activeAnnotationEchoes.clear()
            return emptyList()
        }
        activeAnnotationEchoes.entries.removeIf { (id, active) ->
            eligible[id]?.first?.echoRevision != active.revision || nowMillis - active.startedAt > (active.clip.durationSeconds * 1000).toLong()
        }
        if (!overlayEnabled) annotationPlayback.onSightClosed() else {
            annotationPlayback.onSightOpened(eligible.keys, nowMillis)
            eligible.forEach { (id, data) ->
                val (annotation, inside) = data
                if (inside && annotationPlayback.approach(id, true, nowMillis, activeAnnotationEchoes.size, id in activeAnnotationEchoes)) {
                    startAnnotationEcho(annotation, nowMillis)
                }
            }
            eligible.forEach { (id, data) ->
                if (annotationPlayback.due(id, nowMillis, activeAnnotationEchoes.size, id in activeAnnotationEchoes)) {
                    startAnnotationEcho(data.first, nowMillis)
                }
            }
        }
        return activeAnnotationEchoes.mapNotNull { (id, active) ->
            eligible[id]?.first?.let { ClientAnnotationEcho(it, active.clip, active.startedAt) }
        }
    }

    private fun startAnnotationEcho(annotation: VisibleAnnotationDto, nowMillis: Long) {
        val clip = annotationEchoes[annotation.id to annotation.echoRevision] ?: return
        activeAnnotationEchoes[annotation.id] = ActiveAnnotationEcho(annotation.echoRevision, clip, nowMillis)
    }

    fun sampledVisibleTraces(limit: Int = 180): List<VisibleTraceDto> {
        return traces.sortedByDescending { it.own }.take(limit.coerceAtLeast(1))
    }

    fun toggleOverlay() {
        if (scouting) return
        overlayEnabled = !overlayEnabled
        if (!overlayEnabled) annotationPlayback.onSightClosed()
    }

    fun hasSeen(annotationId: String, revision: Int): Boolean {
        return annotations.any { it.id == annotationId && it.revision == revision && it.seen }
    }

    internal fun rearmViewedApproaches(position: net.minecraft.world.phys.Vec3) {
        if (!locallyAcknowledged.hasAttempts()) return
        // A mark can stay advertised at distance. Leave its approach with a little hysteresis
        // before re-arming a finite budget, rather than relying on metadata eviction alone.
        val nearby = annotations.asSequence().filter {
            position.distanceToSqr(it.x + 0.5, it.y + 0.5, it.z + 0.5) <= 121.0
        }.map { it.id to it.revision }.toSet()
        locallyAcknowledged.releaseOutside(nearby, net.minecraft.Util.getMillis())
    }

    fun acknowledgeViewed(annotation: VisibleAnnotationDto) {
        if (!traceTileMode || !hasResponse || annotations.none { it.id == annotation.id && it.revision == annotation.revision }) return
        val key = annotation.id to annotation.revision
        if (!locallyAcknowledged.admit(key, net.minecraft.Util.getMillis())) return
        if (guidanceRoutes.removeIf { it.targetAnnotationId == annotation.id && it.targetRevision == annotation.revision }) {
            guidanceSnapshot = guidanceRoutes.toList()
            guidancePayloadRevision++
        }
        TracesNetwork.acknowledgeAnnotations(traceGeneration, traceDimension, listOf(annotation))
    }
}

data class ClientDeathEcho(val dto: VisibleDeathEchoDto, val clip: EchoClip)
data class ClientAnnotationEcho(val dto: VisibleAnnotationDto, val clip: EchoClip, val startedAt: Long)
private data class ActiveAnnotationEcho(val revision: Int, val clip: EchoClip, val startedAt: Long)
data class TraceTileKey(val chunkX: Int, val chunkZ: Int) : Comparable<TraceTileKey> {
    override fun compareTo(other: TraceTileKey): Int = compareValuesBy(this, other, TraceTileKey::chunkX, TraceTileKey::chunkZ)
}
private data class CompletedTraceTile(val revision: Long, val traces: List<VisibleTraceDto>)
private data class PendingTraceTile(
    val revision: Long,
    val pageCount: Int,
    val pages: MutableMap<Int, List<VisibleTraceDto>> = mutableMapOf(),
    var recordCount: Int = 0,
)
private const val MAX_TILE_PAGES = 4_096
private const val MAX_PENDING_TILES = 128
private const val MAX_PENDING_RECORDS = 1_000_000
private const val MAX_CLIENT_TILE_RECORDS = 500_000 // matches the live shard record cap; never erases world records
