package com.goodcontent.footprintsanddeathechoes.client

import net.minecraft.Util
import net.minecraft.client.Minecraft

/** Fade only world traces and their labels. Never draw over the world or the HUD. */
object TraceSightOverlayRenderer {
    private var animation = TraceSightOverlayTransition()
    private var lastLoggedTarget: Boolean? = null

    fun updateTarget(active: Boolean, nowMillis: Long = Util.getMillis()) {
        animation = animation.retarget(active, nowMillis)
        if (lastLoggedTarget != active && java.lang.Boolean.getBoolean("traces.visualValidation")) {
            lastLoggedTarget = active
            val mc = Minecraft.getInstance()
            TracesClientLog.LOGGER.info(
                "TRACES_SIGHT_OVERLAY_TARGET active={} screenOpen={}", active, mc.screen != null,
            )
        }
    }

    fun visibility(nowMillis: Long = Util.getMillis()): Float {
        val mc = Minecraft.getInstance()
        val active = TracesClientState.overlayEnabled && mc.level != null && mc.player != null && (mc.screen == null || mc.screen is TraceLayerScreen)
        updateTarget(active, nowMillis)
        return animation.valueAt(nowMillis)
    }
}
