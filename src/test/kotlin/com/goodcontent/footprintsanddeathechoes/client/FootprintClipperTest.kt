package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.logic.CAPTURED_TRACE_OFFSET
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class FootprintClipperTest {
    private fun vertex(x: Double, z: Double, u: Float, v: Float) = SurfaceVertex(Vec3(x, 1.015, z), u, v, 42)
    private fun square(x: Double) = SurfaceQuad(listOf(
        vertex(x - .125, .375, 0f, 0f), vertex(x - .125, .625, 0f, 1f),
        vertex(x + .125, .625, 1f, 1f), vertex(x + .125, .375, 1f, 0f),
    ))
    private val fullY = 1.0 + CAPTURED_TRACE_OFFSET

    @Test fun `incursion treads preserve a visible gap even when clipped by a ledge`() {
        val parts = FootprintClipper.campaignTread(square(0.0)).flatMap { part ->
            FootprintClipper.clip(part, 0, fullY) { if (it.x < 0) Shapes.block() else null }
        }
        assertEquals(2, parts.size)
        assertTrue(parts.all { p -> p.vertices.size == 4 && p.vertices.all { it.position.x <= 0.0 } })
        assertEquals(.55f, parts.first().vertices.maxOf { it.v }, .00001f)
        assertEquals(.75f, parts.last().vertices.minOf { it.v }, .00001f)
    }

    @Test fun `ledge cuts off half the shoe without stretching the texture`() {
        val pieces = FootprintClipper.clip(square(0.0), 0, fullY) { if (it.x < 0) Shapes.block() else Shapes.empty() }
        val vertices = pieces.single().vertices
        assertEquals(4, vertices.size)
        assertEquals(2, vertices.count { it.position.x == 0.0 && it.u == .5f })
        assertEquals(2, vertices.count { it.position.x == -.125 && it.u == 0f })
        assertTrue(FootprintClipper.clip(square(0.0), 0, fullY) { null }.isEmpty())
    }

    @Test fun `stair only accepts the tread at the captured height`() {
        val slab = Shapes.box(0.0, 0.0, 0.0, 1.0, .5, 1.0)
        val stairs = Shapes.or(slab, Shapes.box(.5, .5, 0.0, 1.0, 1.0, 1.0))
        val low = FootprintClipper.clip(square(.5), 0, fullY - .5) { stairs }.single()
        val high = FootprintClipper.clip(square(.5), 0, fullY) { stairs }.single()
        assertEquals(.5, low.vertices.maxOf { it.position.x })
        assertEquals(.5, high.vertices.minOf { it.position.x })
        assertTrue(FootprintClipper.clip(square(.5), 0, fullY) { slab }.isEmpty())
    }

    @Test fun `rotated shoe preserves area across block seams and loses only unsupported corner`() {
        val shoe = SurfaceQuad(listOf(vertex(.8, 1.0, 0f, 0f), vertex(1.0, 1.2, 0f, 1f),
            vertex(1.2, 1.0, 1f, 1f), vertex(1.0, .8, 1f, 0f)))
        fun area(missingCorner: Boolean) = FootprintClipper.clip(shoe, 0, fullY) {
            if (missingCorner && it.x == 1 && it.z == 1) null else Shapes.block()
        }.sumOf { piece ->
            assertEquals(4, piece.vertices.size)
            val points = piece.vertices.map { it.position }
            points.indices.sumOf { i ->
                val a = points[i]
                val b = points[(i + 1) % 4]
                (a.z * b.x - a.x * b.z) / 2
            }
        }
        assertEquals(.08, area(false), 1e-9)
        assertEquals(.06, area(true), 1e-9)
    }
}
