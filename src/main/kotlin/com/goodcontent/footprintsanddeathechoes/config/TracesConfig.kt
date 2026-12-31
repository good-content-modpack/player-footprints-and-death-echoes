package com.goodcontent.footprintsanddeathechoes.config

import net.minecraftforge.common.ForgeConfigSpec

object TracesConfig {
    private val serverBuilder = ForgeConfigSpec.Builder()
    val common: Common = Common(serverBuilder)
    val serverSpec: ForgeConfigSpec = serverBuilder.build()

    private val clientBuilder = ForgeConfigSpec.Builder()
    val client: Client = Client(clientBuilder)
    val clientSpec: ForgeConfigSpec = clientBuilder.build()

    class Common(builder: ForgeConfigSpec.Builder) {
        val campaignApproaches = builder.comment("Record shared incursion approaches and member footprints in Trace Sight.")
            .define("campaignApproaches", true)
        val saveQueueMax = builder.defineInRange("saveQueueMax", 64, 1, 4096)
        val saveQueueBytes = builder.comment("Server-wide queued archive bytes. The 128 MiB minimum fits a full shard and a reconciliation read.")
            .defineInRange("saveQueueBytes", 128 * 1024 * 1024,
                com.goodcontent.footprintsanddeathechoes.storage.TraceAuthorityBudget.MIN_QUEUE_BYTES.toInt(), 512 * 1024 * 1024)
        val traceTilesPerPlayerTick = builder.comment("Provisional examined trace tiles per player per server tick.")
            .defineInRange("traceTilesPerPlayerTick", 64, 1, 512)
        val traceTilesServerTick = builder.defineInRange("traceTilesServerTick", 512, 1, 4096)
        val traceRecordsPerPlayerWindow = builder.comment("Provisional examined records per player per five server ticks.")
            .defineInRange("traceRecordsPerPlayerWindow", 4096, 64, 65_536)
        val traceRecordsServerTick = builder.defineInRange("traceRecordsServerTick", 4096, 64, 65_536)
        val traceBytesPerPlayerWindow = builder.comment("Provisional ACTUAL encoded trace bytes per player per five server ticks.")
            .defineInRange("traceBytesPerPlayerWindow", 512 * 1024, 512 * 1024, 8 * 1024 * 1024)
        val traceBytesServerTick = builder.defineInRange("traceBytesServerTick", 1024 * 1024, 1024 * 1024, 16 * 1024 * 1024)
        val tracePinnedBytesPerPlayer = builder.defineInRange("tracePinnedBytesPerPlayer", 8 * 1024 * 1024, 512 * 1024, 64 * 1024 * 1024)
        val tracePinnedBytesServer = builder.defineInRange("tracePinnedBytesServer", 64 * 1024 * 1024, 8 * 1024 * 1024, 256 * 1024 * 1024)
        val shardCacheSize = builder.defineInRange("shardCacheSize", 128, 16, 2048)
        val referenceDensity = builder.comment("Obsolete. Server density no longer changes client footprint opacity.").defineInRange("referenceDensity", 8.0, 1.0, 64.0)
        val minVisibleAlpha = builder.comment("Obsolete. The server does not set the client's mark alpha.").defineInRange("minVisibleAlpha", 0.07, 0.0, 1.0)
        val maxRenderDistance = builder.comment("Maximum trace subscription radius the server accepts, in chunks.")
            .defineInRange("maxRenderDistance", 32, 2, 32)
        val rainExposureFactor = builder.defineInRange("rainExposureFactor", 0.91, 0.01, 1.0)
        val devVisualFixture = builder.define("devVisualFixture", false)
        val maxPayloadAnnotations = builder.defineInRange("maxPayloadAnnotations", 256, 16, 4096)
        val maxBloodPools = builder.defineInRange("maxBloodPoolsPerDimension", 512, 16, 4096)
        val maxDeathEchoes = builder.defineInRange("maxDeathEchoesPerDimension", 128, 8, 1024)
        val maxDeathEchoesPerPlayer = builder.defineInRange("maxDeathEchoesPerPlayer", 8, 1, 64)
        val maxPayloadBloodPools = builder.defineInRange("maxPayloadBloodPools", 64, 1, 256)
        val maxPayloadDeathEchoes = builder.defineInRange("maxPayloadDeathEchoes", 8, 1, 32)
    }

    class Client(builder: ForgeConfigSpec.Builder) {
        val enableRevealDefault = builder.define("revealByDefault", false)
        val hiddenLayers = builder.comment("Trace Sight layers hidden locally, as comma-separated layer names.")
            .define("hiddenLayers", "")
        val guidanceStrengthFloor = builder.comment("Obsolete. Connected server route geometry has no client strength floor.").defineInRange("guidanceStrengthFloor", 0.03, 0.0, 1.0)
        val referenceDensity = builder.comment("Obsolete. Footprints use fixed-opacity recency and surface treatment.").defineInRange("referenceDensity", 8.0, 1.0, 64.0)
        val minVisibleAlpha = builder.comment("Obsolete. Footprints use fixed alpha before overlay visibility is applied.").defineInRange("minVisibleAlpha", 0.07, 0.0, 1.0)
        val maxRenderDistance = builder.comment("Requested trace sight radius in chunks; the server applies its own cap.")
            .defineInRange("maxRenderDistance", 16, 2, 32)
        val recencyWindowMinutes = builder.comment("Minutes on either side of login for campaign colors. Player colors are fixed.")
            .defineInRange("recencyWindowMinutes", 20, 1, 240)
        val guidancePulseSpeed = builder.comment("Animated guidance speed, relative to the default 0.08.").defineInRange("guidancePulseSpeed", 0.08, 0.01, 1.0)
        val annotationLabelDistance = builder.comment("Maximum text label distance in blocks; icons use the trace sight radius.").defineInRange("annotationLabelDistance", 18, 4, 64)
        val visualDiagnostics = builder.define("visualDiagnostics", false)
    }
}
