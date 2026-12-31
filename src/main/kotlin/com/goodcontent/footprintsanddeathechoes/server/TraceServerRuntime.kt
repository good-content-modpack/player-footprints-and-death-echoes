package com.goodcontent.footprintsanddeathechoes.server

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import com.goodcontent.footprintsanddeathechoes.logic.AnnotationService
import com.goodcontent.footprintsanddeathechoes.logic.CaptureService
import com.goodcontent.footprintsanddeathechoes.logic.ErosionService
import com.goodcontent.footprintsanddeathechoes.logic.GuidanceService
import com.goodcontent.footprintsanddeathechoes.domain.validWorldPoint
import com.goodcontent.footprintsanddeathechoes.storage.NoteMutationResult
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import com.goodcontent.footprintsanddeathechoes.storage.TraceStorageManager
import com.goodcontent.footprintsanddeathechoes.storage.drainArchiveBeforeShutdown
import com.goodcontent.footprintsanddeathechoes.storage.StorageOutageFrontier
import com.goodcontent.footprintsanddeathechoes.storage.StorageOutageStatus
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID
import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.mojang.logging.LogUtils
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.Vec3
import com.goodcontent.footprintsanddeathechoes.domain.BloodPoolRecord
import com.goodcontent.footprintsanddeathechoes.domain.DeathEchoRecord
import com.goodcontent.footprintsanddeathechoes.logic.DeathEchoValidation
import com.goodcontent.footprintsanddeathechoes.network.DeathCaptureRequestPacket
import com.goodcontent.footprintsanddeathechoes.network.DeathEchoSubmitPacket
import com.goodcontent.footprintsanddeathechoes.network.TracesNetwork
import com.goodcontent.footprintsanddeathechoes.storage.DeathTraceSavedData
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import com.goodcontent.footprintsanddeathechoes.logic.TraceSupportResolver
import com.goodcontent.footprintsanddeathechoes.trace.TraceEpisodes

internal class TraceFixturePrecondition(message: String) : IllegalStateException(message)
private inline fun fixtureCheck(ok: Boolean, reason: () -> String) { if (!ok) throw TraceFixturePrecondition(reason()) }

internal fun traceScheduleStart(tick: Int, dimensions: Int): Int = if (dimensions == 0) 0 else Math.floorMod(tick, dimensions)

class TraceServerRuntime(val server: MinecraftServer) {
    private val log = LogUtils.getLogger()
    private val storages = ConcurrentHashMap<String, TraceStorageManager>()
    private val captureServices = ConcurrentHashMap<String, CaptureService>()
    private val campaigns = mutableMapOf<String, CampaignCapture>()
    internal fun campaign(level: ServerLevel) = campaigns.getOrPut(levelKey(level)) { CampaignCapture() }
    private val annotationServices = ConcurrentHashMap<String, AnnotationService>()
    private val erosionServices = ConcurrentHashMap<String, ErosionService>()
    private val guidanceServices = ConcurrentHashMap<String, GuidanceService>()
    private val tickCounter = AtomicInteger()
    private val capturedCounter = java.util.concurrent.atomic.AtomicLong()
    private val pendingDeathCaptures = ConcurrentHashMap<UUID, PendingDeathCapture>()
    private val reportedDeathStoreOutages = mutableSetOf<String>()
    private val lastPlayerLocations = ConcurrentHashMap<UUID, PlayerLocation>()
    private val visualSeed = VisualFixtureAdmission<ServerPlayer>(200)
    private var visualTransitionBusy = false
    private val visualAuthor = UUID.nameUUIDFromBytes("traces-visual-author-v11".toByteArray())
    private val visualConnected = UUID.nameUUIDFromBytes("traces-visual-connected-v10".toByteArray())
    private val visualDisconnected = UUID.nameUUIDFromBytes("traces-visual-disconnected-v10".toByteArray())
    /** One immutable archive I/O worker for every dimension in this server. */
    private val archiveIo = com.goodcontent.footprintsanddeathechoes.storage.TraceIoCoordinator { TracesConfig.common.saveQueueBytes.get().toLong() }
    private var stopping = false

    private val config = TracesConfig.common

    private fun levelKey(level: ServerLevel) = level.dimension().location().toString()

    fun storage(level: ServerLevel): TraceStorageManager {
        check(!stopping) { "Trace server storage is stopping" }
        return storages.getOrPut(levelKey(level)) { TraceStorageManager(level, config, archiveIo, ownsIo = false) }
    }

    fun capture(level: ServerLevel): CaptureService =
        captureServices.getOrPut(levelKey(level)) { CaptureService(level, storage(level), config) }

    fun annotations(level: ServerLevel): AnnotationService =
        annotationServices.getOrPut(levelKey(level)) { AnnotationService(storage(level)) }

    fun erosion(level: ServerLevel): ErosionService =
        erosionServices.getOrPut(levelKey(level)) { ErosionService(storage(level), config) }

    fun guidance(level: ServerLevel): GuidanceService =
        guidanceServices.getOrPut(levelKey(level)) { GuidanceService(storage(level)) }

    fun onServerTick() {
        val tick = tickCounter.incrementAndGet()
        // Completion delivery is independent of slower persistence/recovery scheduling.
        storages.values.forEach { it.pollCompletions() }
        val levels = server.allLevels.toList().sortedBy { levelKey(it) }
        val start = traceScheduleStart(tick, levels.size)
        var aggregateVisits = 4096
        for (index in levels.indices) {
            val level = levels[(index + start) % levels.size]
            campaigns[levelKey(level)]?.flush(storage(level), level.gameTime)
            aggregateVisits -= storages[levelKey(level)]?.tickSummaries(aggregateVisits) ?: 0
        }
        var erosionVisits = ErosionService.MAX_RECORDS_PER_TICK
        for (index in levels.indices) {
            val level = levels[(index + start) % levels.size]
            erosionVisits -= erosion(level).tick(level, tick, erosionVisits)
        }
        // One global visit allowance across dimensions and players; rotate the first level.
        var guidanceVisits = GuidanceService.MAX_VISITS_PER_SERVER_TICK
        for (index in levels.indices) {
            val level = levels[(index + start) % levels.size]
            guidanceVisits -= guidance(level).tick(level, level.players(), tick, guidanceVisits)
            if (guidanceVisits <= 0) break
        }
        visualSeed.poll(tick, ::ownsVisualPlayer, ::visualSeedReady,
            { log.error("TRACES_VISUAL_SEED_FAILED archive unavailable before bounded deadline") }, { player ->
                try { seedReadyVisualFixture(player.serverLevel(), player) }
                catch (error: Exception) { log.error("TRACES_VISUAL_SEED_FAILED", error) }
            })
        if (tick % 20 == 0) {
            pendingDeathCaptures.entries.removeIf { it.value.expired(server.tickCount) }
        }
    }

    fun storageCount(): Int = storages.size

    fun storageOutageStatus(): String {
        val frontiers = storages.values.map { it.outageFrontier() }
        val combined = StorageOutageFrontier(
            rejectedCaptures = frontiers.sumOf { it.rejectedCaptures },
            rejectedAnnotations = frontiers.sumOf { it.rejectedAnnotations },
            affectedShards = frontiers.flatMapTo(LinkedHashSet()) { it.affectedShards },
            writeAdmissionPaused = frontiers.any { it.writeAdmissionPaused },
        )
        return StorageOutageStatus.format(combined)
    }

    fun onPlayerTeleportIntent(player: ServerPlayer, from: Vec3, target: Vec3) {
        captureServices[levelKey(player.serverLevel())]?.observeTeleport(player, from, target)
    }

    fun onPlayerTick(player: ServerPlayer) {
        guidance(player.serverLevel()).recordMotion(player)
        val emitted=capture(player.serverLevel()).onPlayerTick(player)
        capturedCounter.addAndGet(emitted.toLong())
        if(emitted>0)TraceEpisodes.traceCommitted(player)
        TraceEpisodes.checkReturn(player,storage(player.serverLevel()))
        remember(player)
    }

    fun capturedCount(): Long = capturedCounter.get()

    fun preparePlayerCaptureFixture(level: ServerLevel, player: ServerPlayer) {
        check(TraceVisualFixtureGuard.allows(level) && !visualTransitionBusy) { "Capture preparation requires an idle owned visual fixture" }
        val min = BlockPos(-20, level.minBuildHeight, -24)
        val max = BlockPos(20, level.maxBuildHeight - 1, 24)
        val store = storage(level)
        store.queryAnnotations(min, max) // verify every affected shard before touching the scene or actor
        visualPrior(store, visualConnected); visualPrior(store, visualDisconnected)
        buildVisualScene(level)
        val removed = store.removeFootTraces(min, max)
        stageVisualDeletion(store, visualConnected)
        stageVisualDeletion(store, visualDisconnected)
        capture(level).onDimensionTeleport(player)
        capturedCounter.set(0)
        player.teleportTo(level, 0.5, 101.0, 4.5, 0.0f, 25.0f)
        log.info("TRACES_PLAYER_CAPTURE_PREPARED removed={} start=0.5,101,4.5 yaw=0 pitch=25", removed)
    }

    fun setPlayerCaptureYaw(level: ServerLevel, player: ServerPlayer, yaw: Float) {
        check(yaw.isFinite() && yaw in -180f..180f) { "capture yaw is invalid" }
        player.teleportTo(level, player.x, player.y, player.z, yaw, 25f)
        log.info("TRACES_PLAYER_CAPTURE_YAW yaw={} position={},{},{}", yaw, player.x, player.y, player.z)
    }

    fun verifyPlayerCaptureFixture(level: ServerLevel, player: ServerPlayer) {
        val traces = storage(level).queryTraces(
            BlockPos(-20, level.minBuildHeight, -24), BlockPos(20, level.maxBuildHeight - 1, 24),
        ).filter { it.sourcePlayerInternal == player.uuid }
        val sequence = traces.groupBy { it.sequenceId }.values.maxByOrNull { it.size }
            ?.sortedBy { it.sequenceIndex }.orEmpty()
        fixtureCheck(sequence.size >= 6) { "Player capture produced only ${sequence.size} footprints; record a longer sample" }
        val pairs = sequence.zipWithNext()
        val spacings = pairs.map { (a, b) -> kotlin.math.hypot(b.x - a.x, b.z - a.z) }
        val backwardPairs = pairs.count { (a, b) ->
            val yaw = Math.toRadians(b.facingYaw.toDouble())
            val facingX = -kotlin.math.sin(yaw)
            val facingZ = kotlin.math.cos(yaw)
            (b.x - a.x) * facingX + (b.z - a.z) * facingZ < -0.05
        }
        val diagonalPairs = pairs.count { (a, b) ->
            kotlin.math.abs(b.x - a.x) > 0.05 && kotlin.math.abs(b.z - a.z) > 0.05
        }
        val distinctYaws = sequence.map { kotlin.math.round(it.facingYaw * 10f) / 10f }.distinct()
        val nonOrthogonalYaws = distinctYaws.filter { yaw ->
            val remainder = kotlin.math.abs(yaw % 90f)
            remainder > 1f && kotlin.math.abs(remainder - 90f) > 1f
        }
        log.info(
            "TRACES_PLAYER_CAPTURE_MEASURED captured={} sequence={} backwardPairs={} diagonalPairs={} yaws={} nonOrthogonalYaws={} minSpacing={} maxSpacing={}",
            capturedCounter.get(), sequence.size, backwardPairs, diagonalPairs, distinctYaws, nonOrthogonalYaws, spacings.min(), spacings.max(),
        )
        fixtureCheck(backwardPairs > 0) { "player capture has no backward movement" }
        fixtureCheck(diagonalPairs > 0) { "player capture has no diagonal movement" }
        fixtureCheck(distinctYaws.size >= 4 && nonOrthogonalYaws.size >= 3) { "player capture did not preserve precise yaw: $distinctYaws" }
        fixtureCheck(spacings.all { it in 0.60..0.752 }) { "player capture spacing drifted: $spacings" }
        log.info(
            "TRACES_PLAYER_CAPTURE_VERIFIED captured={} sequence={} backwardPairs={} diagonalPairs={} yaws={} nonOrthogonalYaws={} minSpacing={} maxSpacing={}",
            capturedCounter.get(), sequence.size, backwardPairs, diagonalPairs, distinctYaws, nonOrthogonalYaws, spacings.min(), spacings.max(),
        )
    }

    fun onChunkLoaded(level: ServerLevel, x: Int, z: Int) { erosion(level).onChunkLoaded(x, z) }

    fun onChunkUnloaded(level: ServerLevel, x: Int, z: Int) { erosionServices[levelKey(level)]?.onChunkUnloaded(x, z) }

    fun onFluidPlaced(level: ServerLevel, pos: BlockPos, expected: net.minecraft.world.level.block.state.BlockState) {
        erosion(level).onFluidPlacement(pos, expected, level.gameTime)
    }

    fun onPlayerLogin(player: ServerPlayer) {
        addLifecycleMarker(player.serverLevel(), player, TraceKind.ARRIVAL, player.position(), player.yRot)
        remember(player)
    }

    fun onPlayerLogout(player: ServerPlayer) {
        visualSeed.cancel(player)
        addLifecycleMarker(player.serverLevel(), player, TraceKind.DEPARTURE, player.position(), player.yRot)
        val prior = lastPlayerLocations.remove(player.uuid)
        pendingDeathCaptures.entries.removeIf { it.value.playerId == player.uuid }
        clearPlayerTransition(player, prior?.dimension)
    }

    fun onPlayerRespawn(player: ServerPlayer) {
        clearPlayerTransition(player, lastPlayerLocations[player.uuid]?.dimension)
        addLifecycleMarker(player.serverLevel(), player, TraceKind.ARRIVAL, player.position(), player.yRot)
        remember(player)
    }

    fun onPlayerChangedDimension(player: ServerPlayer, from: ResourceKey<Level>) {
        val prior = lastPlayerLocations[player.uuid]
        val source = from.location().toString()
        clearPlayerTransition(player, source, prior?.dimension)
        val oldLevel = server.getLevel(from)
        if (oldLevel != null && prior?.dimension == source) {
            addLifecycleMarker(oldLevel, player, TraceKind.DEPARTURE, prior.position, prior.yaw)
        }
        addLifecycleMarker(player.serverLevel(), player, TraceKind.ARRIVAL, player.position(), player.yRot)
        remember(player)
    }

    private fun clearPlayerTransition(player: ServerPlayer, vararg previousKeys: String?) {
        (previousKeys.filterNotNull() + levelKey(player.serverLevel())).distinct().forEach { key ->
            captureServices[key]?.onDimensionTeleport(player)
            guidanceServices[key]?.resetPlayerObservation(player)
        }
    }

    private fun remember(player: ServerPlayer) {
        lastPlayerLocations[player.uuid] = PlayerLocation(
            player.serverLevel().dimension().location().toString(),
            player.position(),
            player.yRot.takeIf { it.isFinite() } ?: 0f,
        )
    }

    private fun addLifecycleMarker(
        level: ServerLevel,
        player: ServerPlayer,
        kind: TraceKind,
        position: Vec3,
        yaw: Float,
    ) {
        if (!validWorldPoint(position.x, position.y, position.z)) return
        val surface = TraceSupportResolver.resolve(level, position, LIFECYCLE_SUPPORT_DEPTH)
        val rendered = surface?.position ?: position.add(0.0, 0.012, 0.0)
        if (!validWorldPoint(rendered.x, rendered.y, rendered.z)) return
        val sequence = UUID.randomUUID()
        if (!storage(level).addFootTrace(
            FootTrace(
                id = UUID.randomUUID(),
                levelKey = level.dimension().location().toString(),
                x = rendered.x,
                y = rendered.y,
                z = rendered.z,
                facingYaw = yaw.takeIf { it.isFinite() } ?: 0f,
                movementClass = MovementClass.WALK,
                strength = 1.0f,
                sequenceId = sequence,
                sequenceIndex = 0,
                createdAt = level.gameTime,
                sequenceEpoch = level.gameTime,
                surviving = true,
                sourcePlayerInternal = player.uuid,
                kind = kind,
                support = surface?.support,
            ),
        )) {
            // Lifecycle hooks must not turn a transient storage outage into a server event failure.
            log.warn("Omitted {} lifecycle marker for {} because trace storage is backpressured", kind, player.scoreboardName)
        }
    }

    fun onPlayerDeath(player: ServerPlayer, cause: String) {
        val level = player.serverLevel()
        val death = player.position()
        pendingDeathCaptures.entries.removeIf { it.value.playerId == player.uuid }
        if (!validWorldPoint(death.x, death.y, death.z) || level.gameTime < 0) return
        val levelId = level.dimension().location().toString()
        val echoPosition = death
        val echoCreatedAt = level.gameTime
        val poolPosition = TraceSupportResolver.resolve(level, death, LIFECYCLE_SUPPORT_DEPTH)?.position
            ?: death.add(0.0, 0.012, 0.0)
        if (!validWorldPoint(poolPosition.x, poolPosition.y, poolPosition.z)) return
        val data = availableDeathTraces(level) ?: return
        val pool = BloodPoolRecord(
            id = UUID.randomUUID(),
            ownerId = player.uuid,
            ownerName = player.scoreboardName.take(16),
            x = poolPosition.x,
            y = poolPosition.y,
            z = poolPosition.z,
            createdAt = level.gameTime,
            cause = cause.take(64),
        )
        data.addPool(pool, config.maxBloodPools.get())

        val nonce = UUID.randomUUID()
        pendingDeathCaptures[nonce] = PendingDeathCapture(
            playerId = player.uuid,
            dimension = levelId,
            bloodPoolId = pool.id,
            echoPosition = echoPosition,
            createdAt = echoCreatedAt,
            captureTick = server.tickCount,
        )
        TracesNetwork.requestDeathEcho(
            player,
            DeathCaptureRequestPacket(nonce, echoPosition.x, echoPosition.y, echoPosition.z),
        )
        log.info(
            "TRACES_DEATH_POOL player={} pool={} cause={} position={},{},{}",
            player.scoreboardName, pool.id, pool.cause, pool.x, pool.y, pool.z,
        )
    }

    fun acceptDeathEcho(player: ServerPlayer, packet: DeathEchoSubmitPacket): DeathEchoRecord {
        val (data, echo, evidence) = validateAndConsumeCapture(pendingDeathCaptures, packet.nonce) { pending ->
            require(pending.playerId == player.uuid && server.playerList.getPlayer(player.uuid) === player) {
                "death echo request belongs to another player session"
            }
            pending.requireFresh(server.tickCount)
            val clip = DeathEchoValidation.decodeSubmission(packet.encodedClip)
            val level = server.allLevels.firstOrNull { it.dimension().location().toString() == pending.dimension }
                ?: throw IllegalStateException("death echo dimension is no longer loaded")
            val record = DeathEchoRecord(
                id = UUID.randomUUID(),
                bloodPoolId = pending.bloodPoolId,
                ownerId = player.uuid,
                ownerName = player.scoreboardName.take(16),
                x = pending.echoPosition.x,
                y = pending.echoPosition.y,
                z = pending.echoPosition.z,
                createdAt = pending.createdAt,
                encodedClip = packet.encodedClip.copyOf(),
            )
            val store = deathTraces(level)
            store.requireEchoAdmission(record)
            Triple(store, record, clip.frames.size to pending.dimension)
        }
        data.addEcho(echo, config.maxDeathEchoes.get(), config.maxDeathEchoesPerPlayer.get())
        log.info(
            "TRACES_DEATH_ECHO_ACCEPTED player={} echo={} frames={} bytes={} dimension={}",
            player.scoreboardName, echo.id, evidence.first, echo.encodedClip.size, evidence.second,
        )
        return echo
    }

    fun deathTraces(level: ServerLevel): DeathTraceSavedData = DeathTraceSavedData.get(level)

    internal fun availableDeathTraces(level: ServerLevel): DeathTraceSavedData? {
        val key = levelKey(level)
        return try {
            deathTraces(level).also { reportedDeathStoreOutages.remove(key) }
        } catch (error: TraceReadUnavailableException) {
            if (reportedDeathStoreOutages.add(key)) log.warn("Death-trace store in {} is unavailable and will not be overwritten: {}", key, error.message)
            null
        }
    }

    fun prepareDeathTraceView(level: ServerLevel, player: ServerPlayer) {
        val latest = DeathTraceSavedData.get(level).poolsWithin(
            -30_000_001.0, 30_000_001.0, -30_000_001.0, 30_000_001.0,
        ).maxByOrNull { it.createdAt } ?: throw TraceFixturePrecondition("No death pool exists in this disposable fixture yet")
        player.teleportTo(level, latest.x, latest.y + 0.02, latest.z - 8.0, 0f, 25f)
        log.info("TRACES_DEATH_VIEW pool={} camera={},{},{} yaw=0 pitch=25", latest.id, latest.x, latest.y + 0.02, latest.z - 8.0)
    }

    fun seedVisualFixture(level: ServerLevel, player: ServerPlayer) {
        check(level === player.serverLevel() && ownsVisualPlayer(player)) { "Visual seeding requires an owned disposable visual fixture" }
        visualSeed.schedule(player, tickCounter.get())
    }

    private fun ownsVisualPlayer(player: ServerPlayer): Boolean = !stopping &&
        server.playerList.getPlayer(player.uuid) === player && TraceVisualFixtureGuard.allows(player.serverLevel())

    private fun visualSeedReady(player: ServerPlayer): Boolean {
        if (visualTransitionBusy) return false
        val store = storage(player.serverLevel())
        return try {
            store.queryAnnotations(BlockPos(-20, 100, -20), BlockPos(20, 104, 20))
            visualPrior(store, visualDisconnected)
            true
        } catch (_: TraceReadUnavailableException) { false }
        catch (error: IllegalStateException) {
            visualSeed.cancel(player)
            log.error("TRACES_VISUAL_SEED_FAILED conflicting note ownership", error)
            false
        }
    }

    private fun seedReadyVisualFixture(level: ServerLevel, player: ServerPlayer) {
        log.info("TRACES_VISUAL_SERVER_CONFIG devFixture={} maxDistance={} queue={} cache={}",
            config.devVisualFixture.get(), config.maxRenderDistance.get(), config.saveQueueMax.get(), config.shardCacheSize.get())
        val store = storage(level)
        val prior = visualPrior(store, visualDisconnected)
        buildVisualScene(level)
        player.teleportTo(level, 0.5, 101.0, -7.5, 0.0f, 25.0f)
        if (prior != null) {
            val fixtureAnnotations = store.queryAnnotations(BlockPos(-20, 0, -20), BlockPos(20, 255, 20)).size
            log.info(
                "TRACES_VISUAL_FIXTURE traces=persisted annotation={} nearbyAnnotations={} camera=0.5,101,-7.5 yaw=0 pitch=25",
                visualDisconnected,
                fixtureAnnotations,
            )
            return
        }

        val sequence = UUID.nameUUIDFromBytes("traces-visual-route-v12".toByteArray())
        val points = buildList<Pair<Vec3, Float>> {
            var x = -1.5
            var z = -3.0
            add(Vec3(x, 101.0, z) to 180f)
            repeat(4) {
                z += 0.75
                add(Vec3(x, 101.0, z) to 180f)
            }
            val diagonalStep = 0.75 / kotlin.math.sqrt(2.0)
            repeat(8) {
                x += diagonalStep
                z += diagonalStep
                add(Vec3(x, 101.0, z) to 135f)
            }
            repeat(6) {
                z += 0.75
                add(Vec3(x, 101.0, z) to 0f)
            }
        }
        var acceptedTraces = 0
        points.forEachIndexed { index, (pos, facingYaw) ->
            val surface = TraceSupportResolver.resolve(level, pos, LIFECYCLE_SUPPORT_DEPTH)
                ?: throw IllegalStateException("visual trace fixture has no supporting block at $pos")
            if (store.addFootTrace(
                FootTrace(
                    id = UUID.nameUUIDFromBytes("traces-visual-v12-$index".toByteArray()),
                    levelKey = level.dimension().location().toString(),
                    x = surface.position.x,
                    y = surface.position.y,
                    z = surface.position.z,
                    facingYaw = facingYaw,
                    movementClass = MovementClass.WALK,
                    strength = 1.0f,
                    sequenceId = sequence,
                    sequenceIndex = index,
                    createdAt = level.gameTime,
                    sequenceEpoch = level.gameTime,
                    surviving = true,
                    sourcePlayerInternal = player.uuid,
                    support = surface.support,
                ),
            )) acceptedTraces++
        }
        if (acceptedTraces != points.size) {
            log.error("TRACES_VISUAL_SEED_FAILED omitted {} trace(s) because trace storage is backpressured", points.size - acceptedTraces)
            return
        }
        val note = visualNote(visualDisconnected, prior)
        visualTransitionBusy = true
        commitVisualFixtureTransition(note, null, { ownsVisualPlayer(player) },
            { done -> store.stageNote(UUID.randomUUID(), note.id, prior?.revision, note, done) },
            { _, _ -> error("initial fixture seed does not retire a note") }) { success ->
            visualTransitionBusy = false
            if (success) log.info("TRACES_VISUAL_FIXTURE traces={} spacing=0.75 annotation={} revision={}",
                acceptedTraces, note.id, note.revision)
            else log.error("TRACES_VISUAL_SEED_FAILED initial note did not commit")
        }
    }

    fun disconnectVisualFixture(level: ServerLevel, player: ServerPlayer) =
        transitionVisualFixture(level, player, visualDisconnected, visualConnected)

    fun occludeVisualFixture(level: ServerLevel) {
        check(TraceVisualFixtureGuard.allows(level)) { "Occluder needs an owned disposable visual fixture" }
        for (x in -1..1) {
            for (y in 101..103) {
                level.setBlockAndUpdate(BlockPos(x, y, 1), Blocks.STONE.defaultBlockState())
            }
        }
        log.info("TRACES_VISUAL_OCCLUDER x=-1..1 y=101..103 z=1")
    }

    fun connectVisualFixture(level: ServerLevel, player: ServerPlayer) =
        transitionVisualFixture(level, player, visualConnected, visualDisconnected)

    private fun visualPosition(id: UUID) = when (id) {
        visualConnected -> BlockPos(3, 101, 9)
        visualDisconnected -> BlockPos(-6, 101, 8)
        else -> error("Unknown visual fixture note")
    }

    private fun visualPrior(store: TraceStorageManager, id: UUID): TraceAnnotation? {
        val pos = visualPosition(id)
        val current = when (val read = store.maintenanceTile(pos.x shr 4, pos.z shr 4)) {
            ShardRead.Absent -> null
            is ShardRead.Present -> read.value.annotationById(id)
            else -> throw TraceReadUnavailableException(read)
        }
        check(current == null || (current.position == pos && current.targetBlock == pos.below() &&
            current.createdByInternal == visualAuthor && current.team == GLOBAL_TEAM)) { "Fixture note conflicts with existing authority" }
        return current
    }

    private fun visualNote(id: UUID, prior: TraceAnnotation?): TraceAnnotation {
        val pos = visualPosition(id)
        return TraceAnnotation(id = id, text = if (id == visualConnected) "Trail workshop" else "Unlinked note", icon = "pin",
            color = 0xF2B84B, position = pos, targetBlock = pos.below(), team = GLOBAL_TEAM,
            revision = nextFixtureRevision(prior), createdByInternal = visualAuthor, encodedEcho = makeVisualAnnotationEcho())
    }

    private fun transitionVisualFixture(level: ServerLevel, player: ServerPlayer, keep: UUID, remove: UUID) {
        check(level === player.serverLevel() && ownsVisualPlayer(player)) { "Transition requires an owned disposable visual fixture" }
        if (visualTransitionBusy) { log.warn("TRACES_VISUAL_TRANSITION_REFUSED publication already active"); return }
        val store = storage(level)
        val prior: TraceAnnotation?
        val old: TraceAnnotation?
        val proposed: TraceAnnotation
        try {
            prior = visualPrior(store, keep)
            old = visualPrior(store, remove)
            proposed = visualNote(keep, prior)
        } catch (error: Exception) {
            log.warn("TRACES_VISUAL_TRANSITION_REFUSED", error)
            return
        }
        visualTransitionBusy = true
        commitVisualFixtureTransition(proposed, old, { ownsVisualPlayer(player) && player.serverLevel() === level },
            { done -> store.stageNote(UUID.randomUUID(), keep, prior?.revision, proposed, done) },
            { retired, done -> store.stageNote(UUID.randomUUID(), retired.id, retired.revision, null, done) }) { success ->
            visualTransitionBusy = false
            if (!success) log.error("TRACES_VISUAL_TRANSITION_FAILED note={}", keep)
            else if (keep == visualConnected) log.info("TRACES_VISUAL_CONNECTED annotation={} revision={}", keep, proposed.revision)
            else log.info("TRACES_VISUAL_DISCONNECTED annotation={} revision={}", keep, proposed.revision)
        }
    }

    private fun stageVisualDeletion(store: TraceStorageManager, id: UUID) {
        val prior = visualPrior(store, id)
        if (prior != null) store.stageNote(UUID.randomUUID(), id, prior.revision, null) { result ->
            log.info("Visual fixture deletion {} publication: {}", id, result)
        }
    }

    private fun makeVisualAnnotationEcho(): ByteArray {
        val pivots = listOf(
            0f to 0f, 0f to 0f, 0f to 0f, 0f to 0f,
            5f to 2f, 5f to 2f, -5f to 2f, -5f to 2f,
            1.9f to 12f, 1.9f to 12f, -1.9f to 12f, -1.9f to 12f,
        )
        val frames = (0 until 60).map { index ->
            val phase = index.toFloat() / 59f
            val wave = kotlin.math.sin(phase * Math.PI * 4.0).toFloat()
            val channels = FloatArray(com.goodcontent.footprintsanddeathechoes.echo.EchoClip.BONE_CHANNEL_COUNT)
            pivots.forEachIndexed { part, (x, y) ->
                val offset = part * com.goodcontent.footprintsanddeathechoes.echo.EchoClip.CHANNELS_PER_BONE
                channels[offset] = x; channels[offset + 1] = y
                channels[offset + 6] = 1f; channels[offset + 7] = 1f; channels[offset + 8] = 1f
            }
            channels[6 * 9 + 3] = -1.1f + wave * 0.5f
            channels[4 * 9 + 3] = 0.3f - wave * 0.4f
            channels[8 * 9 + 3] = wave * 0.45f
            channels[10 * 9 + 3] = -wave * 0.45f
            com.goodcontent.footprintsanddeathechoes.echo.EchoFrame(
                com.goodcontent.footprintsanddeathechoes.echo.EchoRoot(phase * 0.8f, 0f, 0f, 0f, wave * 0.12f), channels,
            )
        }
        val encoded = com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec.encodeQuantized(
            com.goodcontent.footprintsanddeathechoes.echo.EchoClip(
                com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding.BONE,
                com.goodcontent.footprintsanddeathechoes.echo.EchoClip.SAMPLE_RATE,
                intArrayOf(),
                frames,
            ),
        )
        return encoded
    }

    private fun buildVisualScene(level: ServerLevel) {
        level.setWeatherParameters(12000, 0, false, false)
        level.setDayTime(6000L)
        for (x in -9..9) {
            for (z in -24..16) {
                for (y in 101..128) level.setBlockAndUpdate(BlockPos(x, y, z), Blocks.AIR.defaultBlockState())
                val surface = when {
                    x >= 2 -> Blocks.SMOOTH_STONE
                    z >= 9 -> Blocks.MOSS_BLOCK
                    else -> Blocks.GRASS_BLOCK
                }
                level.setBlockAndUpdate(BlockPos(x, 100, z), surface.defaultBlockState())
            }
        }
        for (z in 2..11) {
            for (y in 101..103) {
                level.setBlockAndUpdate(BlockPos(-9, y, z), Blocks.OAK_LEAVES.defaultBlockState())
                level.setBlockAndUpdate(BlockPos(9, y, z), Blocks.OAK_LEAVES.defaultBlockState())
            }
        }
        listOf(BlockPos(-8, 100, -4), BlockPos(8, 100, -4), BlockPos(-8, 100, 14), BlockPos(8, 100, 14)).forEach {
            level.setBlockAndUpdate(it, Blocks.SEA_LANTERN.defaultBlockState())
        }
    }

    fun close() {
        if (stopping) return
        // Finish admitting an approach spread over several ticks before closing shard admission.
        val draining = server.allLevels.mapNotNull { level ->
            campaigns[levelKey(level)]?.let { Triple(it, storage(level), level.gameTime) }
        }
        if (draining.isNotEmpty() && !drainArchiveBeforeShutdown(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)) {
                draining.map { (capture, store, time) -> store.pollCompletions(); capture.flush(store, time) }.all { it }
            }) log.warn("Some incidental campaign marks could not be admitted before shutdown")
        campaigns.clear()
        stopping = true
        val active = storages.values.toList()
        active.forEach { it.stopAdmission() }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)
        if (!drainArchiveBeforeShutdown(deadline) { active.map { it.drainShutdownStep() }.all { it } }) {
            log.error("Timed out submitting Traces dirty authority before shutdown")
        }
        val remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis((deadline - System.nanoTime()).coerceAtLeast(0L))
        if (!archiveIo.shutdown(remaining)) log.error("Timed out draining shared Traces archive I/O; unresolved authority remains pinned")
        active.forEach { it.finishShutdown() }
    }

    internal data class PendingDeathCapture(
        val playerId: UUID,
        val dimension: String,
        val bloodPoolId: UUID,
        val echoPosition: Vec3,
        val createdAt: Long,
        val captureTick: Int,
    ) {
        // Both cleanup and admission use elapsed ticks modulo 2^32, never an absolute signed deadline.
        fun expired(now: Int): Boolean = (now - captureTick).toUInt() > DEATH_CAPTURE_TIMEOUT_TICKS.toUInt()

        fun requireFresh(now: Int) = require(!expired(now)) { "death echo request expired" }
    }

    private data class PlayerLocation(
        val dimension: String,
        val position: Vec3,
        val yaw: Float,
    )

    companion object {
        private const val DEATH_CAPTURE_TIMEOUT_TICKS = 100
        private const val LIFECYCLE_SUPPORT_DEPTH = 8
    }
}
