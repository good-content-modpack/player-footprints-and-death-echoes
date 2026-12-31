package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.CampaignDecal
import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import com.goodcontent.footprintsanddeathechoes.domain.CampaignForce
import com.goodcontent.footprintsanddeathechoes.server.CampaignCapture
import com.goodcontent.footprintsanddeathechoes.storage.TraceSerializer
import com.goodcontent.footprintsanddeathechoes.storage.TraceShardState
import com.goodcontent.footprintsanddeathechoes.util.Geometry
import java.nio.file.Path
import net.minecraft.resources.ResourceLocation
import com.goodcontent.footprintsanddeathechoes.client.TraceRecencyPalette
import com.goodcontent.footprintsanddeathechoes.network.CampaignApproach
import com.goodcontent.footprintsanddeathechoes.network.CampaignMark
import com.goodcontent.footprintsanddeathechoes.network.TraceQueryResponsePacket
import com.goodcontent.footprintsanddeathechoes.server.CampaignTraces
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.FriendlyByteBuf
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CampaignTracesTest {
    private val dimension = "minecraft:overworld"
    private val path = listOf(BlockPos(-2, 64, 0), BlockPos(-1, 62, 0), BlockPos(-1, 63, -1))

    @Test fun `snapshot survives NBT and response round trips without creating player footprints`() {
        val tag = CampaignTraces.snapshot(dimension, 321, path.map(BlockPos::asLong).toLongArray())
        val buf = FriendlyByteBuf(Unpooled.buffer())
        try {
            buf.writeNbt(tag)
            val saved = buf.readNbt()!!
            assertNull(CampaignTraces.visible(saved, "minecraft:the_nether", path[1], 4))
            assertNull(CampaignTraces.visible(saved, dimension, BlockPos(80, 64, 0), 16))
            val clipped = CampaignTraces.visible(saved, dimension, path[1], 0)!!.marks.single()
            assertEquals(CampaignMark(path[1], Direction.NORTH, CampaignMark.Kind.STEP), clipped)
            val full = CampaignTraces.visible(saved, dimension, path[1], 16)!!
            val packet = TraceQueryResponsePacket(emptyList(), emptyList(), dimension = dimension, campaignApproach = full)
            packet.encode(buf)
            val decoded = TraceQueryResponsePacket.decode(buf)
            assertTrue(decoded.traces.isEmpty())
            assertEquals(full, decoded.campaignApproach)
            assertEquals(321L, full.createdAt)
            assertEquals(path, full.marks.map { it.feet })
            assertEquals(CampaignMark.Kind.ORIGIN, full.marks.first().kind)
            assertEquals(CampaignMark.Kind.SPAWN, full.marks.last().kind)
            assertEquals(0, buf.readableBytes())
            saved.putLongArray("path", longArrayOf(path.first().asLong(), path.last().asLong()))
            assertNull(CampaignTraces.visible(saved, dimension, path[1], 16))
        } finally { buf.release() }
    }

    @Test fun `publication preflight matches visible geometry and preserves a legitimate zero time`() {
        val good = CampaignTraces.packApproach(path)!!
        assertArrayEquals(path.map(BlockPos::asLong).toLongArray(), good)
        assertNull(CampaignTraces.packApproach(listOf(path.first(), path.last())))
        assertNull(CampaignTraces.packApproach(listOf(BlockPos(1 shl 25, 0, 0), BlockPos((1 shl 25) + 1, 0, 0))))
        assertNull(CampaignTraces.packApproach(listOf(BlockPos.ZERO, BlockPos(1, 2, 0))))
        val saved = CampaignTraces.snapshot(dimension, 0L, good)
        assertEquals(0L, CampaignTraces.visible(saved, dimension, path[1], 16)!!.createdAt)
        saved.putInt("time", 0)
        assertNull(CampaignTraces.visible(saved, dimension, path[1], 16))
        saved.remove("time")
        assertNull(CampaignTraces.visible(saved, dimension, path[1], 16))
    }

    @Test fun `chevrons turn with path and endpoint bars remain distinct`() {
        val route = CampaignApproach(100, listOf(
            CampaignMark(path[0], Direction.EAST, CampaignMark.Kind.ORIGIN),
            CampaignMark(path[1], Direction.NORTH, CampaignMark.Kind.STEP),
            CampaignMark(path[2], Direction.NORTH, CampaignMark.Kind.SPAWN)))
        val marks = CampaignDecal.build(route, 100, 20)
        assertEquals(listOf(3, 2, 3), marks.map { it.quads.size })
        assertTrue(marks[0].quads.first().vertices[1].position.x > -1.5)
        assertTrue(marks[1].quads.first().vertices[1].position.z < 0.5)
        assertTrue(marks[0].quads.last().vertices.all { it.position.x < -1.5 })
        assertTrue(marks[2].quads.last().vertices.all { it.position.z < -0.5 })
        assertEquals(0.90f, CampaignDecal.ALPHA)
        assertEquals(0xD71445, TraceRecencyPalette.campaign(80, 100, 20))
        assertEquals(0xFF2525, marks.first().color)
        assertEquals(0xFF631E, TraceRecencyPalette.campaign(120, 100, 20))
    }

    @Test fun `shared chevrons and member marks use the campaign recency gradient`() {
        for (source in CampaignSource.entries) {
            val colors = listOf(100L, 200L, 300L).map { time ->
                val trace = com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto("id", "sequence",
                    com.goodcontent.footprintsanddeathechoes.domain.MovementClass.WALK, 0, 64, 0, 1f, 1)
                    .copy(createdAt = time, owner = com.goodcontent.footprintsanddeathechoes.dto.TraceOwner(source.id))
                val mark = com.goodcontent.footprintsanddeathechoes.client.TraceVisualModel.marks(
                    listOf(trace), 8f, 0.07f, 1, 200, 100).single()
                assertEquals(TraceRecencyPalette.campaign(time, 200, 100), mark.color)
                val decal = CampaignDecal.fromArchive(trace, mark.color)
                if (source == CampaignSource.MEMBER) assertNull(decal) else assertEquals(mark.color, decal!!.color)
                mark.color
            }
            assertEquals(3, colors.distinct().size)
        }
    }

    @Test fun `force stays with each step across region boundaries without changing archived Pillager ids`() {
        assertEquals("08e9e17b-d3ad-84b7-8163-07a17bbe0001", CampaignSource.MEMBER.id.toString())
        val ids = mutableSetOf<java.util.UUID>()
        for (force in CampaignForce.entries) {
            for (source in CampaignSource.entries) {
                val id = source.idFor(force)
                assertTrue(ids.add(id))
                assertEquals(source, CampaignSource.of(id))
                assertEquals(force, CampaignSource.forceOf(id))
            }
            val capture = CampaignCapture()
            val route = listOf(BlockPos(-1, 71, 0), BlockPos(0, 71, 0), BlockPos(1, 71, 0))
            capture.approach(dimension, 100, route, List(3) { ResourceLocation("minecraft", "stone") }, force)
            val saved = mutableListOf<java.util.UUID>()
            capture.drain(100) { saved.add(it.sourcePlayerInternal) }
            assertEquals(listOf(CampaignSource.ORIGIN, CampaignSource.STEP, CampaignSource.SPAWN).map { it.idFor(force) }, saved)
        }
        assertEquals(9, CampaignForce.entries.flatMap { force -> listOf(0L, 100L, 200L).map {
            TraceRecencyPalette.campaign(it, 100L, 100L, force)
        } }.distinct().size)
    }

    @Test fun `shared chevrons persist in ordinary shard tiles and wash away like footsteps`() {
        val capture = CampaignCapture()
        val route = List(150) { BlockPos(it, 71, 3) }
        val support = ResourceLocation("minecraft", "stone")
        capture.approach(dimension, 10, route, List(route.size) { support })
        val state = TraceShardState()
        assertFalse(capture.drain(11) { false })
        assertFalse(capture.drain(12) { state.addFootTrace(it); true })
        assertTrue(capture.drain(13) { state.addFootTrace(it); true })
        val bounds = Geometry.shardToBounds(0, 0)
        val reopened = TraceSerializer.decodeV4(TraceSerializer.encodeV4(state, bounds), Path.of("campaign"))
        val marks = reopened.nearbyFootTraces(bounds.first, bounds.second).sortedBy { it.sequenceIndex }
        assertEquals(route, marks.map { it.blockPos })
        assertEquals(CampaignSource.ORIGIN.id, marks.first().sourcePlayerInternal)
        assertEquals(CampaignSource.SPAWN.id, marks.last().sourcePlayerInternal)
        assertEquals(CampaignSource.STEP.id, marks[1].sourcePlayerInternal)
        assertTrue(marks.all { it.support?.blockId == support && Direction.fromYRot(it.facingYaw.toDouble()) == Direction.EAST })
        reopened.washBefore(route[1], 15)
        assertFalse(reopened.nearbyFootTraces(bounds.first, bounds.second).any { it.blockPos == route[1] })
    }

    @Test fun `long approaches survive storage while nearby responses stay bounded`() {
        val path = List(4_500) { BlockPos(it, 70, 0) }
        val tag = CampaignTraces.snapshot(dimension, 12, CampaignTraces.packApproach(path)!!)
        val origin = CampaignTraces.visible(tag, dimension, path.first(), 24)!!.marks
        assertEquals(CampaignMark.Kind.ORIGIN, origin.first().kind)
        assertEquals(25, origin.size)
        val end = CampaignTraces.visible(tag, dimension, path.last(), 5_000)!!.marks
        assertEquals(CampaignApproach.MAX_POINTS, end.size)
        assertEquals(path.takeLast(end.size), end.map { it.feet })
        assertEquals(CampaignMark.Kind.SPAWN, end.last().kind)
    }

    @Test fun `wire size is bounded and invalid counts or flags are rejected`() {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        try {
            val full = CampaignApproach(12, List(CampaignApproach.MAX_POINTS) {
                CampaignMark(BlockPos(it, 1, 0), Direction.WEST, CampaignMark.Kind.STEP)
            })
            full.encode(buf)
            assertTrue(buf.readableBytes() < 14 * 1024)
            assertEquals(full, CampaignApproach.decode(buf))
            buf.writeVarLong(12).writeVarInt(CampaignApproach.MAX_POINTS + 1)
            assertThrows(IllegalArgumentException::class.java) { CampaignApproach.decode(buf) }
            buf.writeVarLong(12).writeVarInt(1).writeBlockPos(path[0]).writeByte(12)
            assertThrows(IllegalArgumentException::class.java) { CampaignApproach.decode(buf) }
        } finally { buf.release() }
    }
}
