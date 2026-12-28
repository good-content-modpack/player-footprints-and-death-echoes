package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec
import com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding
import com.goodcontent.footprintsanddeathechoes.echo.EchoFrame
import com.goodcontent.footprintsanddeathechoes.echo.EchoPlayback
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import com.goodcontent.footprintsanddeathechoes.client.death.GeometryCaptureLimit
import com.goodcontent.footprintsanddeathechoes.client.death.GeometrySnapshot
import com.goodcontent.footprintsanddeathechoes.prototype.PrototypeCaptureOwner
import com.goodcontent.footprintsanddeathechoes.prototype.PrototypeGeometryTrack
import com.goodcontent.footprintsanddeathechoes.prototype.PrototypeSamplingClock
import com.goodcontent.footprintsanddeathechoes.prototype.prototypeReplayCycle
import com.goodcontent.footprintsanddeathechoes.prototype.prototypeRootFits
import com.goodcontent.footprintsanddeathechoes.prototype.validatedPrototypePose
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI

class EchoPrototypeTest {
    @Test
    fun `quantized bone clip round trips within one quantization step`() {
        val clip = boneClip(frameCount = 60)
        val decoded = EchoClipCodec.decodeQuantized(EchoClipCodec.encodeQuantized(clip))

        assertEquals(clip.encoding, decoded.encoding)
        assertEquals(clip.frames.size, decoded.frames.size)
        clip.frames.zip(decoded.frames).forEach { (expected, actual) ->
            assertEquals(expected.root.x, actual.root.x, 1f / 4096f)
            expected.channels.zip(actual.channels).forEach { (left, right) ->
                assertEquals(left, right, 1f / 4096f)
            }
        }
    }

    @Test
    fun `delta quantization compresses a slowly moving clip`() {
        val measurement = EchoClipCodec.measure(boneClip(frameCount = 100))

        assertTrue(measurement.quantizedBytes < measurement.rawBytes)
        assertTrue(measurement.deflatedQuantizedBytes < measurement.quantizedBytes)
    }

    @Test
    fun `quantized geometry clip preserves topology and vertex tracks`() {
        val clip = EchoClip(
            EchoEncoding.GEOMETRY,
            EchoClip.SAMPLE_RATE,
            intArrayOf(0, 1, 1, 2, 2, 0),
            (0 until 12).map { frame ->
                EchoFrame(
                    EchoRoot(frame * 0.03f, 0f, frame * -0.02f, frame * 0.01f, 0f),
                    floatArrayOf(
                        0f, frame * 0.004f, 0f,
                        1f, frame * 0.004f, 0f,
                        0.5f, 1f + frame * 0.004f, 0f,
                    ),
                )
            },
        )

        val decoded = EchoClipCodec.decodeQuantized(EchoClipCodec.encodeQuantized(clip))

        assertEquals(EchoEncoding.GEOMETRY, decoded.encoding)
        assertTrue(clip.topology.contentEquals(decoded.topology))
        clip.frames.zip(decoded.frames).forEach { (expected, actual) ->
            expected.channels.zip(actual.channels).forEach { (left, right) ->
                assertEquals(left, right, 1f / 4096f)
            }
        }
    }

    @Test
    fun `geometry topology is bounded and validated`() {
        val frames = listOf(
            EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(0, 2), frames)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(0, 1), listOf(
                EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(Float.NaN, 0f, 0f)),
            ))
        }
    }

    @Test
    fun `playback crosses yaw wrap by the shortest arc`() {
        val channels = FloatArray(EchoClip.BONE_CHANNEL_COUNT)
        val clip = EchoClip(
            EchoEncoding.BONE,
            1,
            intArrayOf(),
            listOf(
                EchoFrame(EchoRoot(0f, 0f, 0f, Math.toRadians(170.0).toFloat(), 0f), channels),
                EchoFrame(EchoRoot(1f, 0f, 0f, Math.toRadians(-170.0).toFloat(), 0f), channels),
            ),
        )

        val midpoint = EchoPlayback.sample(clip, 0.5f)
        assertTrue(kotlin.math.abs(kotlin.math.abs(midpoint.root.bodyYaw) - PI.toFloat()) < 0.001f)
        assertEquals(0.5f, midpoint.root.x, 0.001f)
    }

    @Test
    fun `clips reject more than five seconds`() {
        assertThrows(IllegalArgumentException::class.java) { boneClip(frameCount = 101) }
    }

    @Test
    fun `quantized encoder rejects geometry above decoder wire cap`() {
        val high = FloatArray(EchoClip.MAX_GEOMETRY_VERTICES * 3) { 2048f }
        val low = FloatArray(high.size) { -2048f }
        val root = EchoRoot(0f, 0f, 0f, 0f, 0f)
        val frames = List(200) { EchoFrame(root, if (it % 2 == 0) high else low) }
        val clip = EchoClip(EchoEncoding.GEOMETRY, 40, intArrayOf(0, 1), frames)
        assertEquals("encoded echo is too large", assertThrows(IllegalArgumentException::class.java) {
            EchoClipCodec.encodeQuantized(clip)
        }.message)
    }

    @Test
    fun `delayed first success rebases origin clock and attempts a slot once`() {
        val clock = PrototypeSamplingClock()
        clock.start(0)
        assertEquals(0, clock.nextAttempt(0, 20))
        assertNull(clock.nextAttempt(10_000_000L, 20))
        assertEquals(10, clock.nextAttempt(500_000_000L, 20))
        clock.start(500_000_000L, firstPoseAlreadyCaptured = true)
        assertNull(clock.nextAttempt(520_000_000L, 20))
        assertEquals(1, clock.nextAttempt(550_000_000L, 20))
        assertTrue(clock.expired(2_500_000_000L, 1))
    }

    @Test
    fun `capture ownership range and replay duration use recorded inputs`() {
        val connection = Any()
        val level = Any()
        val player = Any()
        val owner = PrototypeCaptureOwner(connection, level, player)
        assertTrue(owner.matches(connection, level, player))
        assertFalse(owner.matches(connection, Any(), player))
        assertFalse(owner.matches(connection, level, Any()))
        assertFalse(owner.matches(Any(), level, player))
        assertFalse(owner.matches(null, null, null))
        val cap = EchoClip.MAX_ROOT_DISPLACEMENT.toDouble()
        assertTrue(prototypeRootFits(Vec3(cap, -cap, 0.0)))
        assertFalse(prototypeRootFits(Vec3(0.0, 0.0, -cap - 1)))
        assertFalse(prototypeRootFits(Vec3(Double.NaN, 0.0, 0.0)))
        val recorded = boneClip(frameCount = 100)
        assertEquals(recorded.durationSeconds.toDouble() + 0.8, prototypeReplayCycle(recorded))
    }

    @Test
    fun `invalid bones reject just that sample and oversized geometry preserves valid bones`() {
        val empty = GeometrySnapshot(floatArrayOf(), intArrayOf())
        assertNull(validatedPrototypePose(FloatArray(EchoClip.BONE_CHANNEL_COUNT) { Float.NaN }) { empty })
        assertNull(validatedPrototypePose(FloatArray(EchoClip.BONE_CHANNEL_COUNT) { 2049f }) { empty })
        val bones = FloatArray(EchoClip.BONE_CHANNEL_COUNT)
        assertNotNull(validatedPrototypePose(bones) { empty }!!.geometry)
        val recovered = validatedPrototypePose(bones) { throw GeometryCaptureLimit("test vertex cap") }!!
        assertTrue(bones.contentEquals(recovered.boneChannels))
        assertNull(recovered.geometry)
    }

    @Test
    fun `first usable geometry backfills prefix and separately counts later substitutions`() {
        val track = PrototypeGeometryTrack()
        track.add(1, Vec3.ZERO, null)
        track.holdGap()
        val valid = GeometrySnapshot(floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f), intArrayOf(0, 1))
        track.add(3, Vec3(3.0, 0.0, 0.0), valid)
        track.add(4, Vec3.ZERO, valid.copy(topology = intArrayOf(1, 0)))
        assertEquals(1, track.missing)
        assertEquals(1, track.mismatched)
        assertEquals(3, track.substituted)
        val clip = track.clip(4)!!
        track.clear()
        assertEquals(listOf(3f, 3f, 3f, 3f), clip.frames.map { it.root.x })
        assertNull(track.clip(4))
    }

    private fun boneClip(frameCount: Int): EchoClip {
        val frames = (0 until frameCount).map { frame ->
            EchoFrame(
                EchoRoot(frame * 0.01f, 0f, frame * -0.005f, frame * 0.002f, frame * 0.001f),
                FloatArray(EchoClip.BONE_CHANNEL_COUNT) { channel -> channel * 0.01f + frame * 0.0005f },
            )
        }
        return EchoClip(EchoEncoding.BONE, EchoClip.SAMPLE_RATE, intArrayOf(), frames)
    }
}
