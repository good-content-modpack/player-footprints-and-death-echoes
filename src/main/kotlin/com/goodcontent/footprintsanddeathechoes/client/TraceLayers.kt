package com.goodcontent.footprintsanddeathechoes.client

import java.util.UUID
import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource

internal enum class TraceLayer { SELF, OTHERS, PILLAGERS, DEATHS, NOTES, GUIDANCE }

/** Presentation only: changing a layer must not delete received history or alter subscriptions. */
internal object TraceLayers {
    private val hidden = mutableSetOf<TraceLayer>()
    fun restore(names: String) {
        hidden.clear()
        val selected = names.split(',').map { it.trim() }.toSet()
        TraceLayer.values().filterTo(hidden) { it.name in selected }
    }
    fun stored() = TraceLayer.values().filter(hidden::contains).joinToString(",") { it.name }
    fun shown(layer: TraceLayer) = layer !in hidden
    fun toggle(layer: TraceLayer) { if (!hidden.remove(layer)) hidden.add(layer) }
    fun footprint(owner: UUID?, viewer: UUID, own: Boolean = false) = shown(when {
        CampaignSource.of(owner) != null -> TraceLayer.PILLAGERS
        owner == viewer || own -> TraceLayer.SELF
        else -> TraceLayer.OTHERS
    })
}

/** Hold takes ownership of the press, whether sight started on or off. */
internal class RevealGesture {
    enum class Action { NONE, TOGGLE, LAYERS }
    private var pressedAt: Long? = null
    private var consumed = false

    fun reset() { pressedAt = null; consumed = false }

    fun update(allowed: Boolean, clicked: Boolean, down: Boolean, now: Long): Action {
        if (!allowed || consumed) {
            pressedAt = null
            consumed = down
            return Action.NONE
        }
        if (clicked && pressedAt == null) pressedAt = now
        val start = pressedAt ?: return Action.NONE
        if (!down) { reset(); return Action.TOGGLE }
        if (now - start < 300L) return Action.NONE
        consumed = true
        return Action.LAYERS
    }
}
