package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.client.death.LayerDiscardBuffers
import com.goodcontent.footprintsanddeathechoes.client.death.capturesGeometry
import com.goodcontent.footprintsanddeathechoes.client.death.echoWorldVertex
import com.goodcontent.footprintsanddeathechoes.dto.GuidancePointDto
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RenderBoundaryTest {
    @Test fun arbitrarilyLongHiddenTraversalUsesFullRebuildAndBoundedScratch() {
        val dirty = DirtyRenderCells<Int>(4)
        repeat(100_000) { dirty.mark(it) }
        assertTrue(dirty.requiresFull)
        assertTrue(dirty.drain().isEmpty())
        assertTrue(dirty.requiresFull)
        dirty.clear()
        dirty.mark(1); dirty.mark(1); dirty.mark(2)
        assertFalse(dirty.requiresFull)
        assertEquals(setOf(1, 2), dirty.drain())
    }

    @Test fun pathClippingRemovesAdjacentDuplicatesWithoutStraighteningRevisitedBends() {
        val a = GuidancePointDto(0.0, 64.0, 0.0)
        val b = GuidancePointDto(4.0, 64.0, 0.0)
        val c = GuidancePointDto(0.0, 64.0, 4.0)
        assertEquals(listOf(a, b, a, c), GuidancePathModel.remainingPath(listOf(a, a, b, b, a, c), Vec3(a.x, a.y, a.z)))
    }

    @Test fun radiusExpandedBoundsCullAnOffscreenRunButKeepCrossingSegments() {
        val camera = Vec3.ZERO
        val offscreen = guidanceSegmentBounds(Vec3(50.0, 0.0, 0.0), Vec3(100.0, 0.0, 0.0), 0.07)
        val crossing = guidanceSegmentBounds(Vec3(-100.0, 8.03, 0.0), Vec3(100.0, 8.03, 0.0), 0.07)
        assertFalse(visibleGuidanceSegment(offscreen, camera, 8.0) { fail("out of range should not reach frustum") })
        assertFalse(visibleGuidanceSegment(crossing, camera, 8.0) { false })
        assertTrue(visibleGuidanceSegment(crossing, camera, 8.0) { true })
    }

    @Test fun borderCoordinatesKeepNarrowVerticesWhenNarrowedOnlyAfterRebasing() {
        val camera = Vec3(29_999_900.0, 64.0, -29_999_900.0)
        val endpoint = camera.add(2.125, 0.035, -0.08)
        val next = endpoint.add(0.014, 0.0, 0.0)
        assertEquals(endpoint.x.toFloat(), next.x.toFloat(), "control demonstrates Float world rounding")
        val first = renderRelative(endpoint, camera)
        val second = renderRelative(next, camera)
        assertEquals(0.014f, second.x.toFloat() - first.x.toFloat(), 0.00001f)
        val echo = echoWorldVertex(Vec3(0.014, 0.0, 0.0), EchoRoot(0f, 0f, 0f, 0f, 0f), first)
        assertEquals(second.x, echo.x, 0.00001)
    }

    @Test fun offscreenAndUnsupportedNotesDoNotConsumeDrawableSlots() {
        val visited = mutableListOf<Int>()
        val selected = selectDrawableAnnotations((0..130).toList(), 128, { it >= 128 }, { it.toDouble() }) { note ->
            visited += note
            "quad".takeIf { note == 130 }
        }
        assertEquals(listOf(128, 129, 130), visited)
        assertEquals(listOf(130 to "quad"), selected)
        val short = selectDrawableAnnotations((1..4).toList(), 1, { true }, { it.toDouble() }) { it.takeIf { it > 1 } }
        assertEquals(listOf(2 to 2), short)
    }

    @Test fun longRunningWorldKeepsFractionalRenderTimeAndMovingGuidancePhase() {
        val ticks = (1L shl 24) + 17
        val now = renderSeconds(ticks, 0f)
        val next = renderSeconds(ticks, 0.5f)
        assertEquals(0.025, next - now, 0.00000001)
        assertTrue((0..1000).any { i ->
            TracesClientRenderer.guidancePulse(i / 1000f, now) != TracesClientRenderer.guidancePulse(i / 1000f, next)
        })
    }

    @Test fun renderCellsRecheckRemovedAndRestoredTerrainWithoutRepeatingResolutionOnUnchangedTicks() {
        val stamps = ObservedTerrainGeometry<String, List<String>>(2)
        var state = 1L; var resolutions = 0
        fun frame(tick: Long) = stamps.get(listOf("same trace"), tick, { state }) {
            resolutions++; listOf("quad").filter { state != 0L }
        }
        for (tick in 0L..8L) assertEquals(listOf("quad"), frame(tick))
        assertEquals(1, resolutions)
        state = 0L
        assertTrue(frame(10).isEmpty())
        state = 1L
        assertEquals(listOf("quad"), frame(12))
        assertEquals(3, resolutions)
    }

    @Test fun targetRayChecksWallsBeyondNormalBlockReachAndRetainsFloatingNoteHits() {
        val eye = Vec3.ZERO; val end = Vec3(0.0, 0.0, 8.0)
        val note = net.minecraft.world.phys.AABB(-0.1, -0.1, 7.0, 0.1, 0.1, 7.1)
        assertNull(AnnotationTargeting.visibleNoteDistance(note, eye, end, 36.0), "wall at six bounds the same ray, even if crosshair hits an entity")
        assertEquals(49.0, AnnotationTargeting.visibleNoteDistance(note, eye, end, 64.0))
    }

    @Test fun supportChangeAndRecessedCenterUseActualCollisionTops() {
        val closed = net.minecraft.world.phys.shapes.Shapes.box(0.0, 0.0, 0.0, 1.0, 0.1875, 1.0)
        val open = net.minecraft.world.phys.shapes.Shapes.box(0.0, 0.0, 0.0, 0.1875, 1.0, 1.0)
        assertTrue(SurfaceAnchorResolver.matchesFootprintSurface(closed, 0.5, 0.1995, 0.5))
        assertFalse(SurfaceAnchorResolver.matchesFootprintSurface(open, 0.5, 0.1995, 0.5))
        val floor = net.minecraft.world.phys.shapes.Shapes.box(0.0, 0.0, 0.0, 1.0, 0.25, 1.0)
        assertEquals(0.25, SurfaceAnchorResolver.annotationSurface(net.minecraft.world.phys.shapes.Shapes.or(open, floor)))
        assertEquals(1.0, SurfaceAnchorResolver.annotationSurface(net.minecraft.world.phys.shapes.Shapes.empty()))
        assertEquals(8.0, guidanceAnimationTime(8.0, 0.08))
        assertEquals(16.0, guidanceAnimationTime(8.0, 0.16))
        assertFalse(annotationLabelInRange(Vec3.ZERO, 4, 0, 0, 4.0))
        assertTrue(annotationLabelInRange(Vec3.ZERO, 4, 0, 0, 5.0))
    }

    @Test fun poseDiscardBuffersAreLayerDistinctAndGeometrySkipsExcludedLayers() {
        val sinks = LayerDiscardBuffers<String>()
        val texture = sinks.layer("texture")
        assertSame(texture, sinks.layer("texture"))
        assertNotSame(texture, sinks.layer("glint"))
        repeat(10_000) { assertSame(texture, texture.vertex(1.0, 2.0, 3.0)); texture.endVertex() }
        assertTrue(capturesGeometry("RenderType[entity_solid]", VertexFormat.Mode.QUADS))
        assertFalse(capturesGeometry("RenderType[entity_glint]", VertexFormat.Mode.QUADS))
        assertFalse(capturesGeometry("RenderType[text_background]", VertexFormat.Mode.QUADS))
        assertFalse(capturesGeometry("RenderType[entity_solid]", VertexFormat.Mode.LINES))
    }
}
