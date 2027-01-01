// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.client

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.*
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import com.goodcontent.footprintsanddeathechoes.logic.visibleSnow
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import net.minecraftforge.client.event.RenderLevelStageEvent
import org.joml.Matrix4f
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.math.*

/** World and GL objects stay on the main thread. Only detached field inputs reach the worker. */
internal object TideRenderer {
    private class Page(val texture: DynamicTexture,val mesh: VertexBuffer) : AutoCloseable {
        override fun close() { mesh.close();texture.close() }
    }
    private class Section(val key: FieldSection,val pages: List<Page>,val cells: Map<BlockPos,TideCell>,
                          val terrain: List<Pair<BlockPos, Long>>) : AutoCloseable {
        var cursor=0
        val bounds=AABB(key.x*16.0,key.y*16.0,key.z*16.0,key.x*16+16.0,key.y*16+18.0,key.z*16+16.0)
        override fun close() = pages.forEach(Page::close)
    }
    private data class Job(val key: FieldSection,val terrain: List<Pair<BlockPos,Long>>,val result: CompletableFuture<List<TideCell>>)
    private var pending: Job?=null
    private var epoch=-1L
    private var layers=-1L
    private var world: Level?=null
    private var checked=Long.MIN_VALUE
    private val sections=linkedMapOf<FieldSection,Section>()
    private val watch=ArrayDeque<FieldSection>()

    fun release(level: Level?=null) {
        if (level!=null && world !== level) return
        pending?.result?.cancel(false);pending=null
        sections.values.forEach(Section::close);sections.clear();watch.clear();world=null
        checked=Long.MIN_VALUE
    }
    fun inspect(pos: BlockPos,at: Vec3): List<TrailShare> {
        if (epoch!=TrailIndex.epoch || layers!=TraceLayers.revision) return emptyList()
        val cell=sections[FieldSection.of(pos)]?.cells?.get(pos) ?: return emptyList()
        val u=((at.x-pos.x)*16).toInt().coerceIn(0,15);val v=((at.z-pos.z)*16).toInt().coerceIn(0,15)
        return if (cell.pixels[v*16+u]!=0) cell.shares else emptyList()
    }
    private fun signature(level: Level,p: BlockPos): Long = if (!level.hasChunkAt(p)) -1 else
        (Block.getId(level.getBlockState(p)).toLong() shl 32) or Block.getId(level.getBlockState(p.above())).toLong()

    private fun update(level: Level,viewer: UUID) {
        if (world!==level || epoch!=TrailIndex.epoch || layers!=TraceLayers.revision) {
            release();world=level;epoch=TrailIndex.epoch;layers=TraceLayers.revision;TrailIndex.rebuild()
        }
        if (checked!=level.gameTime) {
            checked=level.gameTime
            repeat(min(4,watch.size)) {
                val key=watch.removeFirst();val section=sections[key] ?: return@repeat
                watch.addLast(key)
                for (i in 0 until min(24,section.terrain.size)) {
                    val (p,value)=section.terrain[section.cursor]
                    section.cursor=(section.cursor+1)%section.terrain.size
                    if (value!=signature(level,p)) { TrailIndex.retry(key);break }
                }
            }
        }
        pending?.let { job ->
            if (!job.result.isDone) return
            pending=null
            if (!TrailIndex.pending(job.key)) {
                val result=job.result.join()
                val pages=result.chunked(256).mapNotNull { upload(level,job.key,it) }
                val section=Section(job.key,pages,result.associateBy { it.pos },job.terrain)
                val previous=sections.put(job.key,section)
                if (previous==null) watch.addLast(job.key) else previous.close()
            }
        }
        val key=TrailIndex.takeDirty() ?: return
        val cells=mutableListOf<FieldInput>();val terrain=mutableListOf<Pair<BlockPos,Long>>()
        TrailIndex.local(key) { p,rows ->
            val sig=signature(level,p)
            if (FieldSection.of(p)==key) terrain.add(p to sig)
            if (sig == -1L) return@local
            val state=level.getBlockState(p)
            val block=BuiltInRegistries.BLOCK.getKey(state.block)
            val weights=mutableMapOf<com.goodcontent.footprintsanddeathechoes.dto.TraceOwner,Double>()
            for (r in rows) {
                val owner=r.owner ?: continue
                if (r.strength>0 && r.support?.blockId==block && TraceLayers.footprint(owner.id,viewer,r.own))
                    weights[owner]=(weights[owner] ?: 0.0)+r.strength
            }
            if (weights.isEmpty()) return@local
            val shape=state.getCollisionShape(level,p)
            if (shape.isEmpty) return@local
            val snow=visibleSnow(level,p)
            val y=if (snow>0) 1+snow else shape.max(net.minecraft.core.Direction.Axis.Y)
            if (snow==0.0 && y>=1 && level.getBlockState(p.above()).isCollisionShapeFullBlock(level,p.above())) return@local
            cells.add(FieldInput(p,p.y+y,weights))
        }
        if (terrain.isEmpty()) {
            sections.remove(key)?.close();watch.remove(key);return
        }
        pending=Job(key,terrain,CompletableFuture.supplyAsync { TideLines.build(key,cells) })
    }

    private fun upload(level: Level,key: FieldSection,cells: List<TideCell>): Page? {
        val side=ceil(sqrt(cells.size.toDouble())).toInt()
        val image=NativeImage(side*16,side*16,false)
        val buf=BufferBuilder(32768)
        buf.begin(VertexFormat.Mode.QUADS,DefaultVertexFormat.NEW_ENTITY)
        for ((i,cell) in cells.withIndex()) {
            val p=cell.pos
            if (!level.hasChunkAt(p)) continue
            val ix=i%side;val iz=i/side
            for (z in 0..15) for (x in 0..15) image.setPixelRGBA(ix*16+x,iz*16+z,cell.pixels[z*16+x])
            fun face(x0: Double,z0: Double,x1: Double,z1: Double,height: Double) {
                fun point(u: Double,v: Double) {
                    buf.vertex(p.x-key.x*16+u,p.y-key.y*16+height+.005,p.z-key.z*16+v)
                        .color(255,255,255,255).uv(((ix+u)/side).toFloat(),((iz+v)/side).toFloat())
                        .overlayCoords(OverlayTexture.NO_OVERLAY).uv2(0xf000f0).normal(0f,1f,0f).endVertex()
                }
                point(x0,z0);point(x0,z1);point(x1,z1);point(x1,z0)
            }
            val snow=visibleSnow(level,p)
            if (snow>0) { face(0.0,0.0,1.0,1.0,1+snow);continue }
            val shape=level.getBlockState(p).getCollisionShape(level,p)
            if (shape.isEmpty) continue
            if (shape===net.minecraft.world.phys.shapes.Shapes.block()) { face(0.0,0.0,1.0,1.0,1.0);continue }
            // Partition at collision box edges. Emit only the top face of each stair/slab column.
            val boxes=shape.toAabbs()
            val xs=boxes.flatMap { listOf(it.minX,it.maxX) }.map { it.coerceIn(0.0,1.0) }.distinct().sorted()
            val zs=boxes.flatMap { listOf(it.minZ,it.maxZ) }.map { it.coerceIn(0.0,1.0) }.distinct().sorted()
            for ((l,r) in xs.zipWithNext()) for ((a,b) in zs.zipWithNext()) {
                val y=com.goodcontent.footprintsanddeathechoes.logic.collisionTopAt(shape,(l+r)/2,(a+b)/2) ?: continue
                face(l,a,r,b,y)
            }
        }
        val data=buf.endOrDiscardIfEmpty() ?: run { image.close();return null }
        val texture=DynamicTexture(image)
        val mesh=VertexBuffer(VertexBuffer.Usage.STATIC)
        try { mesh.bind();mesh.upload(data) } finally { VertexBuffer.unbind() }
        return Page(texture,mesh)
    }

    fun draw(level: Level,viewer: UUID,event: RenderLevelStageEvent,distance: Double,alpha: Float): Int {
        update(level,viewer)
        if (sections.isEmpty()) return 0
        val camera=event.camera.position
        val type=TracesRenderTypes.footprints
        val old=RenderSystem.getShaderColor().copyOf()
        var count=0
        type.setupRenderState()
        try {
            RenderSystem.setShaderColor(1f,1f,1f,alpha)
            val shader=RenderSystem.getShader() ?: return 0
            for ((key,section) in sections) {
                if (section.pages.isEmpty() || section.bounds.distanceToSqr(camera)>distance*distance ||
                    !event.frustum.isVisible(section.bounds) || !level.chunkSource.hasChunk(key.x,key.z)) continue
                val matrix=Matrix4f(event.poseStack.last().pose()).translate((key.x*16-camera.x).toFloat(),
                    (key.y*16-camera.y).toFloat(),(key.z*16-camera.z).toFloat())
                for (page in section.pages) {
                    RenderSystem.setShaderTexture(0,page.texture.id)
                    page.mesh.bind();page.mesh.drawWithShader(matrix,event.projectionMatrix,shader)
                }
                count+=section.cells.size
            }
        } finally {
            VertexBuffer.unbind();RenderSystem.setShaderColor(old[0],old[1],old[2],old[3]);type.clearRenderState()
        }
        return count
    }
}
