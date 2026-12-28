package com.goodcontent.footprintsanddeathechoes.logic

import com.goodcontent.footprintsanddeathechoes.dto.GuidanceRouteDto
import net.minecraft.world.phys.Vec3
import kotlin.math.sqrt

/** A budget-sliced observation must use one position and one tick throughout. */
internal class GuidanceFollowCursor(val route: GuidanceRouteDto, private var remaining: Double) {
    private data class Sample(val position: Vec3, val tick: Int)
    data class Observed(val position: Vec3, val tick: Int, val remaining: Double, val route: GuidanceRouteDto)
    data class Slice(val visits: Int, val observed: Observed?)
    private var active: Sample? = null
    private var index = 0

    fun step(position: Vec3, tick: Int, budget: Int): Slice {
        if (budget <= 0) return Slice(0, null)
        val sample = active ?: Sample(position, tick).also { active = it }
        val path = route.path
        var visits = 0
        var missed = false
        while (visits < budget && index < path.lastIndex) {
            val from = path[index]
            val to = path[index + 1]
            visits++
            val reach = GuidanceProgressTracker.ROUTE_REACH
            if (sample.position.distanceToSqr(to.x, to.y, to.z) > reach * reach) {
                missed = true
                break
            }
            val dx = from.x - to.x; val dy = from.y - to.y; val dz = from.z - to.z
            remaining = (remaining - sqrt(dx * dx + dy * dy + dz * dz)).coerceAtLeast(0.0)
            index++
        }
        if (!missed && index < path.lastIndex) return Slice(visits, null)
        active = null
        return Slice(visits, Observed(sample.position, sample.tick, remaining, route.copy(path = path.subList(index, path.size))))
    }
}
