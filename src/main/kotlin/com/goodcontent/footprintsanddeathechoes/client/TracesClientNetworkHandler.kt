package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.network.TraceQueryResponsePacket

object TracesClientNetworkHandler {
    fun accept(payload: TraceQueryResponsePacket) {
        val client = net.minecraft.client.Minecraft.getInstance()
        if (!client.isSameThread || client.level?.dimension()?.location()?.toString() != payload.dimension) return
        if (!TracesClientState.beginTraceSubscription(
            payload.subscriptionGeneration,
            payload.dimension,
            payload.loginGameTime,
        )) return
        TracesClientState.acceptNetworkPayload(payload)
        if (com.goodcontent.footprintsanddeathechoes.config.TracesConfig.client.visualDiagnostics.get()) {
            TracesClientLog.LOGGER.info(
                "TRACES_VISUAL_READY traces={} annotations={} overlay={}",
                TracesClientState.lastPayloadTraceCount,
                payload.annotations.size,
                TracesClientState.overlayEnabled,
            )
        }
    }
}
