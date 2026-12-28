package com.goodcontent.footprintsanddeathechoes.client

import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3

internal fun renderRelative(world: Vec3, camera: Vec3): Vec3 = world.subtract(camera)
internal fun renderSeconds(ticks: Long, partialTick: Float): Double = (ticks.toDouble() + partialTick) / 20.0
internal fun guidanceAnimationTime(seconds: Double, speed: Double): Double = seconds * (speed / 0.08)
internal fun annotationLabelInRange(camera: Vec3, x: Int, y: Int, z: Int, distance: Double): Boolean =
    camera.distanceToSqr(x + 0.5, y + 0.5, z + 0.5) <= distance * distance

/** The budget counts drawn notes, not off-screen candidates or unresolved surfaces. */
internal fun <T, Q : Any> selectDrawableAnnotations(candidates: List<T>, limit: Int, visible: (T) -> Boolean,
                                                   distance: (T) -> Double, resolve: (T) -> Q?): List<Pair<T, Q>> =
    candidates.asSequence().filter(visible).sortedBy(distance).mapNotNull { note ->
        resolve(note)?.let { note to it }
    }.take(limit).toList()

internal fun guidanceSegmentBounds(from: Vec3, to: Vec3, radius: Double): AABB = AABB(from, to).inflate(radius)
internal inline fun visibleGuidanceSegment(bounds: AABB, camera: Vec3, distance: Double, frustum: (AABB) -> Boolean): Boolean =
    bounds.distanceToSqr(camera) <= distance * distance && frustum(bounds)

/** Hidden overlays can receive world-load invalidations indefinitely; a full rebuild subsumes them. */
internal class DirtyRenderCells<K>(private val limit: Int) {
    private val cells = mutableSetOf<K>()
    var requiresFull = false
        private set
    fun isEmpty() = cells.isEmpty()
    fun mark(key: K) {
        if (requiresFull || key in cells) return
        if (cells.size == limit) {
            cells.clear()
            requiresFull = true
        } else cells.add(key)
    }
    fun drain(): Set<K> = cells.toSet().also { cells.clear() }
    fun clear() { cells.clear(); requiresFull = false }
}
