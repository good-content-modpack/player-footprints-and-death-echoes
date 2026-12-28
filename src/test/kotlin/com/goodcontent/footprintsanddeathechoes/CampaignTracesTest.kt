package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.CampaignDecal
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
