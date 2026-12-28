package com.goodcontent.footprintsanddeathechoes.logic

import net.minecraft.world.phys.Vec3

/** A due observation stays due until it was actually serviced by an admitted work slice. */
internal class GuidanceCadence {
    private var next: Int? = null
    fun due(tick: Int): Boolean = next?.let { tick - it >= 0 } ?: true
    fun serviced(tick: Int) { next = tick + GuidanceService.CADENCE_TICKS }
}

internal class GuidanceMotion {
    private var last: Vec3? = null
    fun moved(position: Vec3): Boolean {
        val discontinuity = last?.distanceTo(position)?.let { it > GuidanceProgressTracker.MAX_OBSERVATION_MOVEMENT } == true
        last = position
        return discontinuity
    }
}
