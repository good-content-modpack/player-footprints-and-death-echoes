package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.client.death.CaptureVertexConsumer
import com.goodcontent.footprintsanddeathechoes.client.death.DeathEchoRenderer
import com.goodcontent.footprintsanddeathechoes.client.death.appendCompletePrimitives
import com.goodcontent.footprintsanddeathechoes.client.death.echoWorldVertex
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding
import com.goodcontent.footprintsanddeathechoes.echo.EchoFrame
import com.goodcontent.footprintsanddeathechoes.echo.EchoPlayback
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.abs

class EchoRenderMathTest {
    @Test fun labelledPoseCannotLeakIfDrawingFails() {
        val pose = PoseStack()
        pose.translate(11.0, -2.0, 3.0)
        val before = Matrix4f(pose.last().pose())
        assertThrows(IllegalStateException::class.java) {
            withLabelPose(pose) {
                pose.translate(50.0, 1.0, 2.0)
                error("simulated font error")
            }
        }
        assertEquals(before, pose.last().pose())
        assertTrue(pose.clear())
    }

    @Test fun fadeLabelsSkipFontOpaqueSentinelsWithoutChangingGenericPacking() {
        assertEquals(3, TraceSightOverlayModel.argb(0xFFFFFF, 1f, 3f / 255) ushr 24)
        assertNull(TraceSightOverlayModel.fontArgb(0xFFFFFF, 1f, 3f / 255))
        assertNull(TraceSightOverlayModel.fontArgb(0xFFFFFF, 1f, 0f))
        assertEquals(4, requireNotNull(TraceSightOverlayModel.fontArgb(0xFFFFFF, 1f, 4f / 255)) ushr 24)
    }

    @Test fun invalidVertexDoesNotJoinItsQuadWithTheNextPrimitive() {
        val consumer = CaptureVertexConsumer()
        for (i in 0 until 8) {
            consumer.vertex(if (i == 1) 33.0 else i.toDouble(), 0.0, 0.0).endVertex()
        }
        val points = mutableListOf<Float>()
        val indices = mutableListOf<Int>()
        appendCompletePrimitives(consumer.positions, 4, points, indices)
        assertEquals(listOf(4f, 5f, 6f, 7f), points.chunked(3).map { it[0] })
        assertEquals(listOf(0, 1, 1, 2, 2, 3, 3, 0), indices)
    }

    @Test fun parallelEdgesDoNotCollapseAtEitherSignOfLargeWorldCoordinates() {
        for (origin in listOf(-600_000.0, 600_000.0)) {
            val a = Vec3(origin, 0.0, 0.0)
            val b = Vec3(origin, 1.0, 0.0)
            assertEquals(DeathEchoRenderer.EdgeKey.of(a, b), DeathEchoRenderer.EdgeKey.of(b, a))
            assertNotEquals(DeathEchoRenderer.EdgeKey.of(a, b), DeathEchoRenderer.EdgeKey.of(a.add(0.2, 0.0, 0.0), b.add(0.2, 0.0, 0.0)))
        }
    }

    @Test fun boneFacingCorrectsTheLimbNotTheRecordedRoot() {
        val anchor = Vec3(100.0, 64.0, 200.0)
        val limb = Vec3(0.0, 0.0, -1.0)
        val root = EchoRoot(2f, 0f, 3f, 0f, 0f)
        assertEquals(Vec3(102.0, 64.0, 204.0), echoWorldVertex(limb, root, anchor, boneFacing = true))
        assertEquals(Vec3(102.0, 64.0, 202.0), echoWorldVertex(limb, root, anchor))
        val turned = echoWorldVertex(limb, root.copy(bodyYaw = (PI / 2).toFloat()), anchor, boneFacing = true)
        assertEquals(101.0, turned.x, 1e-5)
        assertEquals(203.0, turned.z, 1e-5)
    }

    @Test fun boneRotationUsesShortArcWhilePositionsAndGeometryRemainLinear() {
        fun bone(position: Float, angle: Float): EchoFrame = EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f),
            FloatArray(EchoClip.BONE_CHANNEL_COUNT).also { it[0] = position; it[3] = angle })
        val angle = (170 * PI / 180).toFloat()
        val clip = EchoClip(EchoEncoding.BONE, 20, intArrayOf(), listOf(bone(1f, angle), bone(3f, -angle)))
        val middle = EchoPlayback.sample(clip, .025f)
        assertEquals(2f, middle.channels[0])
        assertEquals(PI.toFloat(), abs(middle.channels[3]), 1e-5f)
        fun geo(a: Float) = EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(1f, 0f, 0f, a, 0f, 0f))
        val geometry = EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(0, 1), listOf(geo(angle), geo(-angle)))
        assertEquals(0f, EchoPlayback.sample(geometry, .025f).channels[3], 1e-5f)
    }
}
