package com.goodcontent.footprintsanddeathechoes.client

import net.minecraft.core.BlockPos
import net.minecraft.world.phys.shapes.VoxelShape
import kotlin.math.floor

/** Clip the offset shoe, not the player's anchor. All fragments retain the original texture coordinates. */
internal object FootprintClipper {
    // A notched tread remains distinguishable from solid player marks even at
    // similar hues. Split the original rectangle before terrain clipping.
    fun campaignTread(quad: SurfaceQuad) = listOf(
        SurfaceQuad(cut(quad.vertices) { 0.55 - it.v }),
        SurfaceQuad(cut(quad.vertices) { it.v - 0.75 }),
    )

    fun clip(quad: SurfaceQuad, supportY: Int, capturedY: Double, shapeAt: (BlockPos) -> VoxelShape?): List<SurfaceQuad> {
        val vertices = quad.vertices
        val minX = vertices.minOf { it.position.x }
        val maxX = vertices.maxOf { it.position.x }
        val minZ = vertices.minOf { it.position.z }
        val maxZ = vertices.maxOf { it.position.z }
        val result = mutableListOf<SurfaceQuad>()
        for (x in floor(minX).toInt()..floor(maxX).toInt()) for (z in floor(minZ).toInt()..floor(maxZ).toInt()) {
            val left = maxOf(minX, x.toDouble())
            val right = minOf(maxX, x + 1.0)
            val near = maxOf(minZ, z.toDouble())
            val far = minOf(maxZ, z + 1.0)
            if (left >= right || near >= far) continue
            val shape = shapeAt(BlockPos(x, supportY, z)) ?: continue
            if (shape.isEmpty) continue
            // Within each rectangle the highest collision face is constant, even on stairs.
            val xs = sortedSetOf(left, right)
            val zs = sortedSetOf(near, far)
            shape.forAllBoxes { x0, _, z0, x1, _, z1 ->
                if (x + x0 > left && x + x0 < right) xs.add(x + x0)
                if (x + x1 > left && x + x1 < right) xs.add(x + x1)
                if (z + z0 > near && z + z0 < far) zs.add(z + z0)
                if (z + z1 > near && z + z1 < far) zs.add(z + z1)
            }
            val rows = zs.zipWithNext()
            for ((a, b) in xs.zipWithNext()) for ((c, d) in rows) {
                if (!SurfaceAnchorResolver.matchesFootprintSurface(shape, (a + b) / 2 - x, capturedY - supportY, (c + d) / 2 - z)) continue
                if (a == minX && b == maxX && c == minZ && d == maxZ) return listOf(quad)
                var polygon = cut(vertices) { it.position.x - a }
                polygon = cut(polygon) { b - it.position.x }
                polygon = cut(polygon) { it.position.z - c }
                polygon = cut(polygon) { d - it.position.z }
                // The render batch accepts only quads. Pair fan triangles and pad an odd last triangle.
                for (i in 1 until polygon.lastIndex step 2) {
                    result.add(SurfaceQuad(listOf(polygon[0], polygon[i], polygon[i + 1], polygon.getOrNull(i + 2) ?: polygon[i + 1])))
                }
            }
        }
        return result
    }

    private inline fun cut(input: List<SurfaceVertex>, distance: (SurfaceVertex) -> Double): List<SurfaceVertex> {
        var previous = input.lastOrNull() ?: return input
        var from = distance(previous)
        val output = mutableListOf<SurfaceVertex>()
        for (current in input) {
            val to = distance(current)
            if ((from < 0 && to > 0) || (from > 0 && to < 0)) {
                val t = from / (from - to)
                output.add(SurfaceVertex(
                    previous.position.lerp(current.position, t),
                    previous.u + (current.u - previous.u) * t.toFloat(),
                    previous.v + (current.v - previous.v) * t.toFloat(),
                    previous.packedLight,
                ))
            }
            if (to >= 0) output.add(current)
            previous = current
            from = to
        }
        return output
    }
}
