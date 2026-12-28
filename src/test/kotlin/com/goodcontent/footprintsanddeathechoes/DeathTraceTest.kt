package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.death.deathEchoThreadOpacity
import com.goodcontent.footprintsanddeathechoes.client.death.echoWorldVertex
import com.goodcontent.footprintsanddeathechoes.domain.BloodPoolRecord
import com.goodcontent.footprintsanddeathechoes.domain.DeathEchoRecord
import com.goodcontent.footprintsanddeathechoes.dto.VisibleBloodPoolDto
import com.goodcontent.footprintsanddeathechoes.dto.VisibleDeathEchoDto
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoClipCodec
import com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding
import com.goodcontent.footprintsanddeathechoes.echo.EchoFrame
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import com.goodcontent.footprintsanddeathechoes.logic.DeathEchoValidation
import com.goodcontent.footprintsanddeathechoes.network.DeathEchoSubmitPacket
import com.goodcontent.footprintsanddeathechoes.network.TraceQueryResponsePacket
import com.goodcontent.footprintsanddeathechoes.storage.DeathTraceSavedData
import io.netty.buffer.Unpooled
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class DeathTraceTest {
    @Test
    fun `confirmed death request round trips actual final position without episode token`() {
        val request = com.goodcontent.footprintsanddeathechoes.network.DeathCaptureRequestPacket(UUID.randomUUID(), 12.5, -30.0, 45.25)
        val buffer = net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer())
        try {
            request.encode(buffer)
            assertEquals(request, com.goodcontent.footprintsanddeathechoes.network.DeathCaptureRequestPacket.decode(buffer))
            assertEquals(0, buffer.readableBytes())
        } finally {
            buffer.release()
        }
    }

    @Test
    fun `ghost body uses exact player model scale without scaling recorded movement`() {
        val root = EchoRoot(2f, 3f, 4f, 0f, 0f)
        val anchor = Vec3(10.0, 20.0, 30.0)

        val world = echoWorldVertex(Vec3(0.4, 1.0, -0.2), root, anchor)

        assertEquals(12.4, world.x, 0.0001)
        assertEquals(24.0, world.y, 0.0001)
        assertEquals(33.8, world.z, 0.0001)
    }

    @Test
    fun `death echo wires span full opacity while averaging near thirty percent`() {
        val samples = (0 until 144).flatMap { edge ->
            (0 until 120).flatMap { tick ->
                (0..24).map { position -> deathEchoThreadOpacity(edge, position / 24.0, tick / 20.0) }
            }
        }

        assertTrue(samples.min() < 0.001f)
        assertTrue(samples.max() > 0.999f)
        assertEquals(0.3125, samples.average(), 0.015)
    }

    @Test
    fun `opacity changes continuously inside each death echo wire`() {
        val alongWire = (0..64).map { position -> deathEchoThreadOpacity(17, position / 64.0, 2.25) }
        val beforeBoundary = deathEchoThreadOpacity(17, 0.5 - 1.0e-5, 2.25)
        val afterBoundary = deathEchoThreadOpacity(17, 0.5 + 1.0e-5, 2.25)

        assertTrue(alongWire.max() - alongWire.min() > 0.995f)
        assertTrue(kotlin.math.abs(beforeBoundary - afterBoundary) < 0.001f)
    }

    @Test
    fun `death trace saved data persists records and enforces retention`() {
        val owner = UUID.randomUUID()
        val data = DeathTraceSavedData()
        repeat(3) { index ->
            data.addPool(pool(owner, index.toLong()), 2)
        }
        repeat(3) { index ->
            val pool = pool(owner, index.toLong())
            data.addEcho(echo(owner, pool, index.toLong()), maxTotal = 4, maxPerPlayer = 2)
        }

        val loaded = DeathTraceSavedData.load(data.save(CompoundTag()))

        assertEquals(2, loaded.poolCount())
        assertEquals(2, loaded.echoCount())
        assertEquals(listOf(1L, 2L), loaded.poolsWithin(-10.0, 10.0, -10.0, 10.0).map { it.createdAt })
    }

    @Test
    fun `malformed stored echo stays on disk without using a visible or retention slot`() {
        val owner = UUID.randomUUID()
        val valid = echo(owner, pool(owner, 10), 10)
        val rejected = echo(owner, pool(owner, 20), 20)
        val stored = DeathTraceSavedData().apply {
            addEcho(valid, maxTotal = 2, maxPerPlayer = 2)
            addEcho(rejected, maxTotal = 2, maxPerPlayer = 2)
        }.save(CompoundTag())
        val rows = stored.getList("echoes", net.minecraft.nbt.Tag.TAG_COMPOUND.toInt())
        val malformed = rows.getCompound(1).apply { putByteArray("clip", byteArrayOf(0)) }.copy()
        val restored = DeathTraceSavedData.load(stored)
        assertEquals(1, restored.echoCount())
        assertEquals(listOf(valid.id), restored.echoesWithin(-10.0, 10.0, -10.0, 10.0).map { it.id })
        assertEquals(null, restored.echoById(rejected.id.toString(), rejected.createdAt))
        assertThrows(IllegalArgumentException::class.java) { restored.addEcho(rejected, 1, 1) }
        val next = echo(owner, pool(owner, 30), 30)
        restored.addEcho(next, maxTotal = 1, maxPerPlayer = 1)
        val reserialized = restored.save(CompoundTag())
        val savedRows = reserialized.getList("echoes", net.minecraft.nbt.Tag.TAG_COMPOUND.toInt())
        assertEquals(2, savedRows.size)
        assertEquals(malformed, savedRows.getCompound(1))
        assertEquals(listOf(next.id), DeathTraceSavedData.load(reserialized).echoesAfter(0).map { it.id })
    }

    @Test
    fun `return history counts only nearby other-owned deaths strictly after the saved tick`() {
        val viewer = UUID(1, 1)
        val other = UUID(1, 2)
        val wanted = pool(other, 11).copy(x = -96.0)
        val exactTick = pool(other, 10)
        val mine = pool(viewer, 12)
        val far = pool(other, 500).copy(z = 96.01)
        val store = DeathTraceSavedData()
        for (record in listOf(wanted, exactTick, mine, far)) {
            store.addPool(record, 4)
            store.addEcho(echo(record.ownerId, record, record.createdAt).copy(x = record.x, z = record.z), 4, 4)
        }
        assertEquals(1 to 1, com.goodcontent.footprintsanddeathechoes.api.ReturnSummaryApi.recentOtherDeaths(store, viewer, 0.0, 0.0, 10))
    }

    @Test
    fun `late echo from an older death never evicts newer other-owner deaths even after reload`() {
        val a = UUID(1, 1)
        val b = UUID(1, 2)
        val newest = echo(a, pool(a, 30), 30).copy(id = UUID(4, 4))
        val older = echo(b, pool(b, 10), 10)
        val tied = echo(b, pool(b, 30), 30).copy(id = UUID(4, 3))
        val store = DeathTraceSavedData().apply { addEcho(newest, 1, 1); addEcho(older, 1, 1) }
        assertEquals(listOf(newest.id), store.echoesAfter(0).map { it.id })
        val restored = DeathTraceSavedData.load(store.save(CompoundTag()))
        restored.addEcho(tied, 1, 1)
        assertEquals(listOf(newest.id), restored.echoesAfter(0).map { it.id })
        val reverseOrder = DeathTraceSavedData().apply { addEcho(tied, 1, 1); addEcho(newest, 1, 1) }
        assertEquals(listOf(newest.id), reverseOrder.echoesAfter(0).map { it.id })
    }

    @Test
    fun `independently restored duplicate echo bytes do not produce duplicate candidates`() {
        val owner = UUID.randomUUID()
        val one = echo(owner, pool(owner, 10), 10).copy(x = 1.0, z = 1.0)
        val outside = echo(owner, pool(owner, 20), 20).copy(x = 100.0, z = 1.0)
        val stored = DeathTraceSavedData().apply {
            addEcho(one, 2, 2)
            addEcho(outside, 2, 2)
        }.save(CompoundTag())
        val rows = stored.getList("echoes", net.minecraft.nbt.Tag.TAG_COMPOUND.toInt())
        rows.add(rows.getCompound(0).copy())
        val restored = DeathTraceSavedData.load(stored)
        assertEquals(2, restored.echoCount())
        assertEquals(listOf(one.id), restored.echoesWithin(0.0, 1.0, 0.0, 1.0).map { it.id }) // chunk path
        assertEquals(listOf(one.id), restored.echoesWithin(-1_000_000.0, 1.0, 0.0, 1.0).map { it.id }) // linear path
    }

    @Test
    fun `death history temporal indexes stay strict through replacement retention and reload`() {
        val owner = UUID.randomUUID()
        val data = DeathTraceSavedData()
        val pool10 = pool(owner, 10)
        val pool20 = pool(owner, 20)
        val pool30 = pool(owner, 30)
        data.addPool(pool10, maxTotal = 10)
        data.addPool(pool20, maxTotal = 10)
        data.addPool(pool30, maxTotal = 10)

        assertEquals(listOf(30L), data.poolsAfter(20).map { it.createdAt })
        assertEquals(listOf(20L, 30L), data.poolsAfter(10).map { it.createdAt })

        data.addPool(pool20.copy(createdAt = 40), maxTotal = 10)
        assertEquals(listOf(30L, 40L), data.poolsAfter(20).map { it.createdAt })
        assertEquals(listOf(40L), data.poolsAfter(30).map { it.createdAt })

        val echo10 = echo(owner, pool10, 10)
        val echo20 = echo(owner, pool20, 20)
        val echo30 = echo(owner, pool30, 30)
        data.addEcho(echo10, maxTotal = 10, maxPerPlayer = 10)
        data.addEcho(echo20, maxTotal = 10, maxPerPlayer = 10)
        data.addEcho(echo30, maxTotal = 10, maxPerPlayer = 10)
        assertEquals(listOf(30L), data.echoesAfter(20).map { it.createdAt })

        data.addEcho(echo30.copy(createdAt = 40), maxTotal = 10, maxPerPlayer = 10)
        assertEquals(listOf(40L), data.echoesAfter(30).map { it.createdAt })

        val loaded = DeathTraceSavedData.load(data.save(CompoundTag()))
        assertEquals(data.poolsAfter(20).map { it.id to it.createdAt }, loaded.poolsAfter(20).map { it.id to it.createdAt })
        assertEquals(data.echoesAfter(20).map { it.id to it.createdAt }, loaded.echoesAfter(20).map { it.id to it.createdAt })
    }

    @Test
    fun `death trace spatial buckets preserve exact bounds through mutation trimming and reload`() {
        val owner = UUID.randomUUID()
        val west = pool(owner, 1).copy(x = -16.01, z = -0.01)
        val edge = pool(owner, 2).copy(x = -16.0, z = 0.0)
        val east = pool(owner, 3).copy(x = 16.0, z = 16.0)
        val data = DeathTraceSavedData()
        data.addPool(west, maxTotal = 3)
        data.addPool(edge, maxTotal = 3)
        data.addPool(east, maxTotal = 3)

        assertEquals(listOf(west.id), data.poolsWithin(-16.01, -16.01, -0.01, -0.01).map { it.id })
        assertEquals(listOf(edge.id), data.poolsWithin(-16.0, -16.0, 0.0, 0.0).map { it.id })
        assertEquals(setOf(west.id, edge.id), data.poolsWithin(-16.01, -16.0, -0.01, 0.0).map { it.id }.toSet())

        val moved = edge.copy(x = 64.0, z = -64.0)
        data.addPool(moved, maxTotal = 3)
        assertTrue(data.poolsWithin(-16.0, 0.0, -1.0, 1.0).none { it.id == edge.id })
        assertEquals(listOf(moved.id), data.poolsWithin(64.0, 64.0, -64.0, -64.0).map { it.id })

        data.addPool(pool(owner, 4).copy(x = -160.0, z = 160.0), maxTotal = 2)
        assertEquals(0, data.poolsWithin(-16.01, -16.01, -0.01, -0.01).size)
        val loaded = DeathTraceSavedData.load(data.save(CompoundTag()))
        assertEquals(data.poolsWithin(-200.0, 100.0, -100.0, 200.0).map { it.id }.toSet(),
            loaded.poolsWithin(-200.0, 100.0, -100.0, 200.0).map { it.id }.toSet())

        val pool = pool(owner, 10)
        val echo = echo(owner, pool, 10).copy(x = -32.0, z = 48.0)
        data.addEcho(echo, maxTotal = 2, maxPerPlayer = 2)
        assertEquals(listOf(echo.id), data.echoesWithin(-32.0, -32.0, 48.0, 48.0).map { it.id })
        val loadedEchoes = DeathTraceSavedData.load(data.save(CompoundTag()))
        assertEquals(listOf(echo.id), loadedEchoes.echoesWithin(-32.0, -32.0, 48.0, 48.0).map { it.id })
    }

    @Test
    fun `query packet round trips blood pools and compact echoes`() {
        val encoded = validEncodedClip(24)
        val packet = TraceQueryResponsePacket(
            traces = emptyList(),
            annotations = emptyList(),
            bloodPools = listOf(VisibleBloodPoolDto(UUID.randomUUID().toString(), "Dev", 1.25, 64.01, -2.5, 80)),
            deathEchoes = listOf(VisibleDeathEchoDto(UUID.randomUUID().toString(), "Dev", 1.25, 64.0, -2.5, 80, encoded)),
        )
        val buffer = FriendlyByteBuf(Unpooled.buffer())
        packet.encode(buffer)

        val decoded = TraceQueryResponsePacket.decode(buffer)

        assertEquals(packet.bloodPools, decoded.bloodPools)
        assertEquals(1, decoded.deathEchoes.size)
        assertTrue(encoded.contentEquals(decoded.deathEchoes.single().encodedClip))
    }

    @Test
    fun `death submission packet rejects oversized payload`() {
        val packet = DeathEchoSubmitPacket(UUID.randomUUID(), ByteArray(DeathEchoRecord.MAX_ENCODED_ECHO_BYTES + 1))
        assertThrows(IllegalArgumentException::class.java) { packet.encode(FriendlyByteBuf(Unpooled.buffer())) }
    }

    @Test
    fun `server validation requires a short bone clip ending near death`() {
        assertEquals(60, DeathEchoValidation.decodeSubmission(validEncodedClip(60)).frames.size)
        assertThrows(IllegalArgumentException::class.java) { DeathEchoValidation.decodeSubmission(validEncodedClip(61)) }
        assertThrows(IllegalArgumentException::class.java) { DeathEchoValidation.decodeSubmission(validEncodedClip(20, finalX = 9f)) }
        val geometry = EchoClip(
            EchoEncoding.GEOMETRY, 20, intArrayOf(0, 1),
            listOf(EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f))),
        )
        assertThrows(IllegalArgumentException::class.java) {
            DeathEchoValidation.decodeSubmission(EchoClipCodec.encodeQuantized(geometry))
        }
    }

    private fun pool(owner: UUID, created: Long): BloodPoolRecord = BloodPoolRecord(
        UUID.randomUUID(), owner, "Dev", created.toDouble(), 64.01, 0.0, created, "generic",
    )

    private fun echo(owner: UUID, pool: BloodPoolRecord, created: Long): DeathEchoRecord = DeathEchoRecord(
        UUID.randomUUID(), pool.id, owner, "Dev", pool.x, pool.y, pool.z, created, validEncodedClip(20),
    )

    private fun validEncodedClip(frameCount: Int, finalX: Float = 0f): ByteArray {
        val frames = (0 until frameCount).map { index ->
            val channels = FloatArray(EchoClip.BONE_CHANNEL_COUNT)
            repeat(EchoClip.BONE_PART_COUNT) { part ->
                channels[part * EchoClip.CHANNELS_PER_BONE + 6] = 1f
                channels[part * EchoClip.CHANNELS_PER_BONE + 7] = 1f
                channels[part * EchoClip.CHANNELS_PER_BONE + 8] = 1f
            }
            EchoFrame(
                EchoRoot(if (index == frameCount - 1) finalX else -1f, 0f, 0f, 0f, 0f),
                channels,
            )
        }
        return EchoClipCodec.encodeQuantized(EchoClip(EchoEncoding.BONE, EchoClip.SAMPLE_RATE, intArrayOf(), frames))
    }
}
