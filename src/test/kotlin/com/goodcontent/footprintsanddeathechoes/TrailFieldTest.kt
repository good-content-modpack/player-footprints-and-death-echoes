// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.*
import com.goodcontent.footprintsanddeathechoes.domain.*
import com.goodcontent.footprintsanddeathechoes.dto.*
import com.goodcontent.footprintsanddeathechoes.logic.CaptureService
import com.goodcontent.footprintsanddeathechoes.network.TraceTileSnapshotPacket
import com.goodcontent.footprintsanddeathechoes.storage.*
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID

class TrailFieldTest {
    private val a = TraceOwner(UUID.randomUUID(),"Cyan",0x22ddff)
    private val b = TraceOwner(UUID.randomUUID(),"Rose",0xff00aa)
    private val p = BlockPos(4,64,5)
    private fun row(actor: UUID = a.id, at: BlockPos = p) = FootTrace(TrailField.id(actor,at),"minecraft:overworld",at.above(),
        MovementClass.WALK,1f,TrailField.unordered,0,10,0,true,actor,support=TraceSupport(at,ResourceLocation("minecraft:stone")))
    private fun deposit(state: TraceShardState,input: FootTrace) {
        val old=state.traceById(input.id)
        val next=TrailField.merge(old,input)
        if (old==null) state.addFootTrace(next) else if (old!==next) state.replaceField(old,next)
    }
    @Test fun densityPlateausAtFixedAreaAndContributors() {
        val state=TraceShardState();val r=row()
        val walk=TrailField.accumulate(0f,MovementClass.WALK)
        assertTrue(TrailField.accumulate(0f,MovementClass.SNEAK)<walk)
        assertTrue(TrailField.accumulate(0f,MovementClass.SPRINT)>walk)
        repeat(20) { deposit(state,r) }
        assertEquals(.943f,state.traceById(r.id)!!.strength,.001f)
        repeat(80) { deposit(state,r) }
        val frozen=state.traceTileSnapshot(0,0);val bytes=state.estimatedFootBytes
        val bounds=BlockPos(0,0,0) to BlockPos(255,255,255)
        val checkpoint=TraceSerializer.encodeV4(state,bounds)
        state.published(state.archiveRevision(),state.currentGeneration(),false)
        for ((previous,limit) in listOf(100 to 10_000,10_000 to 1_000_000)) {
            repeat(limit-previous) { deposit(state,r) }
            assertEquals(frozen,state.traceTileSnapshot(0,0));assertEquals(bytes,state.estimatedFootBytes)
            assertArrayEquals(checkpoint,TraceSerializer.encodeV4(state,bounds))
            assertFalse(state.dirty);assertNull(state.patch())
        }
        deposit(state,row(b.id));deposit(state,row(at=p.above(4)))
        assertEquals(3,state.counts().first);assertEquals(walk,state.traceById(row(b.id).id)!!.strength)
        assertEquals(2,state.removeBySupport(p));assertEquals(1,state.counts().first)
    }
    @Test fun gridEntryDoesNotInventOrthogonalVisitsAtCorners() {
        val points=mutableListOf<BlockPos>()
        CaptureService.crossedCells(Vec3(-1.5,64.0,-1.5),Vec3(1.5,64.0,1.5)) { points.add(BlockPos.containing(it)) }
        assertEquals(listOf(BlockPos(-1,64,-1),BlockPos(0,64,0)),points)
    }
    @Test fun forceAndSurfaceScopedLatestTread() {
        val state=TraceShardState()
        for (force in CampaignForce.entries) {
            val r=row(CampaignSource.MEMBER.idFor(force))
            deposit(state,r);deposit(state,r.copy(createdAt=20,facingYaw=90f));deposit(state,r)
            deposit(state,row(CampaignSource.STEP.idFor(force)))
            assertEquals(90f,state.traceById(r.id)!!.facingYaw)
        }
        assertEquals(CampaignForce.entries.size*2,state.counts().first)
    }
    @Test fun checkpointUpsertsDeletesAndConcurrentDirtyReplay(@TempDir dir: Path) {
        val path=dir.resolve("r.0.0.traces");val state=TraceShardState()
        val bounds=BlockPos(0,0,0) to BlockPos(255,255,255)
        deposit(state,row());val revision=state.archiveRevision()
        assertTrue(TraceArchive.publish(path,TraceSerializer.encodeV4(state,bounds),revision))
        state.published(revision,state.currentGeneration(),false)
        val first=state.tileRevision(0,0)
        repeat(3) { deposit(state,row()) };deposit(state,row(b.id))
        assertEquals(2,state.delta(TraceTileId(0,0),first)!!.size)
        val patch=state.patch()!!
        assertTrue(TraceArchive.append(path,patch));assertTrue(TraceArchive.append(path,patch))
        state.removeTraceById(row().id)
        state.published(patch.revision,patch.generation,true)
        assertTrue(state.dirty);assertEquals(2,TraceSerializer.read(path).counts().first)
        assertNull(state.delta(TraceTileId(0,0),first))
        val next=state.patch()!!;assertTrue(TraceArchive.append(path,next))
        val reopened=TraceSerializer.read(path)
        assertEquals(state.traceTileSnapshot(0,0),reopened.traceTileSnapshot(0,0))
        assertEquals(state.archiveRevision(),reopened.archiveRevision());assertFalse(reopened.dirty)
        assertFalse(TraceArchive.append(path,next.copy(base=revision,revision=next.revision+1)))
    }
    @Test fun fieldDeltaCannotReplaceUnrelatedContributorsOrApplyToWrongBase() {
        val key=TraceTileKey(0,0);val dim="minecraft:overworld"
        val t=VisibleTraceDto("","",MovementClass.WALK,4.5,65.0,5.5,0f,.2f,0,support=row().support,owner=a)
        val other=t.copy(owner=b);val next=t.copy(strength=.55f)
        val packet=TraceTileSnapshotPacket(101,dim,0,0,3,0,1,listOf(next),2)
        val buf=FriendlyByteBuf(Unpooled.buffer())
        try { packet.encode(buf);assertEquals(packet,TraceTileSnapshotPacket.decode(buf)) } finally { buf.release() }
        val state=TracesClientState
        state.clearTraceTiles()
        try {
            assertTrue(state.acceptTraceTilePage(101,dim,key,2,0,1,listOf(t,other)))
            assertFalse(state.acceptTraceTilePage(101,dim,key,3,0,1,listOf(next),1))
            assertTrue(state.acceptTraceTilePage(101,dim,key,3,0,1,listOf(next),2))
            assertEquals(setOf(other,next),state.visibleTraces().toSet())
        } finally { state.clearTraceTiles() }
    }
    @Test fun oneLaneThreeLanesAndOpenGround() {
        val section=FieldSection(0,4,0)
        fun draw(xs: IntRange) = TideLines.build(section,xs.flatMap { x -> (1..14).map { z ->
            FieldInput(BlockPos(x,64,z),65.0,mapOf(a to .75,b to .25)) } })
        val narrow=draw(7..7);val road=draw(6..8);val plaza=draw(2..12)
        fun width(cells: List<TideCell>) = cells.filter { it.pos.z==7 }.sumOf { it.pixels.count { px -> px!=0 } }/256.0
        assertTrue(width(narrow) in .5..1.6);assertTrue(width(road) in .5..1.6);assertTrue(width(plaza)>7)
        assertTrue(road.all { it.shares.first().owner==a && kotlin.math.abs(it.shares.first().fraction-.75)<1e-6 })
        val separate=TideLines.build(section,listOf(FieldInput(p,65.0,mapOf(a to .5)),FieldInput(p.above(3),68.0,mapOf(b to .5))))
        assertEquals(2,separate.size);assertTrue(separate.all { it.shares.size==1 })
    }
    @Test fun gapAndBranchPreserveIndividualContributors() {
        val section = FieldSection(0,4,0)
        fun lane(x: Int, owner: TraceOwner) = (1..14).map { z ->
            FieldInput(BlockPos(x,64,z),65.0,mapOf(owner to 1.0))
        }
        val left = lane(4,a)
        val right = lane(6,b)
        val parallel = TideLines.build(section,left+right)
        assertEquals(setOf(4,6),parallel.map { it.pos.x }.toSet())
        assertTrue(parallel.all { it.shares.single().owner == if (it.pos.x==4) a else b })
        val joined = TideLines.build(section,left+right+lane(5,b).filter { it.pos.z in 6..8 })
        assertTrue(joined.any { it.shares.size == 2 })
        assertTrue(joined.filter { it.pos.z in 2..4 }.all { it.shares.size == 1 })
        val filtered = TideLines.build(section,left)
        assertTrue(filtered.all { it.shares.single() == TrailShare(a,1.0) })
        val middle = filtered.single { it.pos.z==7 }
        // At saturation the contour must not disappear off the edge of a one-block support.
        assertTrue((middle.pixels[128] ushr 24) > (middle.pixels[136] ushr 24))
        assertTrue((middle.pixels[143] ushr 24) > (middle.pixels[136] ushr 24))
    }
    @Test fun vicinityPersistsAndIsScopedByCreatorAndDimension(@TempDir dir: Path) {
        val path=dir.resolve("cooldowns");val history=TrailDiscoveries(path)
        history.shown("a",a.id,p,1000);history.shown("a",a.id,p.east(350),1001)
        TrailDiscoveries.writes.join()
        val again=TrailDiscoveries(path)
        assertFalse(again.eligible("a",a.id,p.east(128),2000));assertFalse(again.eligible("a",a.id,p.east(350),2000))
        assertTrue(again.eligible("a",a.id,p.east(129),2000));assertTrue(again.eligible("a",b.id,p,2000))
        assertTrue(again.eligible("b",a.id,p,2000));assertTrue(again.eligible("a",a.id,p,1000+TrailDiscoveries.HOURS_8))
    }
}
