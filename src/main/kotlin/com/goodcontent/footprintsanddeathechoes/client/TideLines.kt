// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.dto.TraceOwner
import net.minecraft.core.BlockPos
import kotlin.math.*

internal data class TrailShare(val owner: TraceOwner, val fraction: Double)
internal data class FieldInput(val pos: BlockPos, val height: Double, val weights: Map<TraceOwner, Double>) {
    val strength = weights.values.sum().coerceIn(0.0,1.0)
}
internal data class TideCell(val pos: BlockPos, val shares: List<TrailShare>, val pixels: IntArray)

/** Pure worker-side rasterisation. One texel is 1/16 of a block; the mesh needs only one
 * quad on a full cube. No movement order, camera coordinates, world reads or lighting. */
internal object TideLines {
    private const val SCALE = 4
    private const val STRIDE = 128
    private const val INSET = 8
    private val ring = intArrayOf(-STRIDE,1-STRIDE,1,1+STRIDE,STRIDE,STRIDE-1,-1,-1-STRIDE)
    private val disc = (-8..8).flatMap { z -> (-8..8).filter { it*it+z*z<=64 }.map { z*STRIDE+it } }.toIntArray()
    private data class Knot(val x: Double, val z: Double, val radius: Double)

    fun build(section: FieldSection, inputs: List<FieldInput>): List<TideCell> {
        val pending = inputs.associateByTo(linkedMapOf()) { it.pos }
        val result = mutableListOf<TideCell>()
        // Cardinal adjacency only. Never project another floor into an occupied column.
        while (pending.isNotEmpty()) {
            val start = pending.keys.first()
            val cells = linkedMapOf<Long, FieldInput>()
            val queue = ArrayDeque<FieldInput>()
            fun attach(cell: FieldInput) {
                val col = column(cell.pos.x,cell.pos.z)
                if (col in cells) return
                cells[col] = cell; pending.remove(cell.pos); queue.add(cell)
            }
            attach(pending.getValue(start))
            while (queue.isNotEmpty()) {
                val a = queue.removeFirst()
                for (i in 0..3) {
                    val other = when (i) { 0 -> a.pos.north(); 1 -> a.pos.east(); 2 -> a.pos.south(); else -> a.pos.west() }
                    val b = pending[other] ?: pending[other.above()] ?: pending[other.below()] ?: continue
                    if (abs(a.height-b.height)<=1.001) attach(b)
                }
            }
            if (cells.values.any { FieldSection.of(it.pos)==section }) raster(section,cells,result)
        }
        return result
    }
    private fun column(x: Int,z: Int) = (x.toLong() shl 32) or (z.toLong() and 0xffffffffL)

    /** Two subpasses of topology-preserving thinning. A fixed halo keeps this a local operation. */
    private fun thin(on: BooleanArray, indices: List<Int>) {
        val drop = IntArray(indices.size)
        repeat(8) {
            var changed = false
            for (pass in 0..1) {
                var count=0
                for (p in indices) {
                    if (!on[p]) continue
                    var adjacent=0; var transitions=0; var before=on[p+ring.last()]
                    for (offset in ring) {
                        val after=on[p+offset]
                        if (after) { adjacent++; if (!before) transitions++ }
                        before=after
                    }
                    if (adjacent !in 2..6 || transitions != 1) continue
                    val n=on[p-STRIDE]; val e=on[p+1]; val s=on[p+STRIDE]; val w=on[p-1]
                    if (pass==0 && (n && e && s || e && s && w)) continue
                    if (pass==1 && (n && e && w || n && s && w)) continue
                    drop[count++] = p
                }
                for (i in 0 until count) on[drop[i]]=false
                if (count>0) changed=true
            }
            if (!changed) return
        }
    }
    private fun raster(section: FieldSection, cells: Map<Long,FieldInput>, out: MutableList<TideCell>) {
        val x0 = section.x*16-INSET; val z0 = section.z*16-INSET
        val field = arrayOfNulls<FieldInput>(STRIDE*STRIDE)
        val sites = ArrayList<Int>(16*cells.size)
        for (c in cells.values) {
            val start=((c.pos.z-z0)*STRIDE+c.pos.x-x0)*SCALE
            for (u in 0..3) for (v in 0..3) {
                val idx=start+v*STRIDE+u;field[idx]=c;sites.add(idx)
            }
        }
        val on = BooleanArray(field.size) { field[it]!=null }
        thin(on,sites)
        // Bins hold nearby discs. Their union forms the single continuous contour, including forks.
        val bins = arrayOfNulls<MutableList<Knot>>(256)
        fun add(k: Knot) {
            val r=k.radius+.14
            for (z in max(0,floor(k.z-r).toInt())..min(15,floor(k.z+r).toInt()))
                for (x in max(0,floor(k.x-r).toInt())..min(15,floor(k.x+r).toInt())) {
                    val i=z*16+x
                    (bins[i] ?: ArrayList<Knot>().also { bins[i]=it }).add(k)
                }
        }
        val spine = arrayOfNulls<Knot>(field.size)
        for (p in sites) {
            val row=field[p]!!
            val x=(p%STRIDE+.5)/SCALE-INSET; val z=(p/STRIDE+.5)/SCALE-INSET
            // Opening by a two-block disk does not promote a full three-lane road into a plaza.
            if (row.strength>.60 && disc.all { (field[p+it]?.strength ?: 0.0)>.60 }) {
                if (disc.any { field[p+it+1]==null || field[p+it-1]==null || field[p+it+STRIDE]==null || field[p+it-STRIDE]==null } ||
                    (p%STRIDE%4==0 && p/STRIDE%4==0)) add(Knot(x,z,2.0))
            }
            if (!on[p]) continue
            var sum=0.0;var dx=0.0;var dz=0.0;var power=0.0
            for (i in -1..1) for (j in -1..1) {
                val n=cells[column(row.pos.x+i,row.pos.z+j)] ?: continue
                val a=n.pos.x-section.x*16+.5-x;val b=n.pos.z-section.z*16+.5-z
                val w=n.strength*exp(-(a*a+b*b)/1.22)
                sum+=w;dx+=a*w;dz+=b*w;power+=n.strength*w
            }
            spine[p]=Knot(x+.72*dx/sum,z+.72*dz/sum,.23+.395*power/sum)
        }
        // Interpolate the thinned strand: individual discs otherwise scallop the rim
        // each time the density-weighted centre moves across a block boundary.
        for (p in sites) {
            val a=spine[p] ?: continue
            add(a)
            for (offset in 1..4) {
                val b=spine[p+ring[offset]] ?: continue
                add(Knot((a.x+b.x)*.5,(a.z+b.z)*.5,(a.radius+b.radius)*.5))
            }
        }
        for (cell in cells.values) {
            if (FieldSection.of(cell.pos)!=section) continue
            val x=cell.pos.x and 15;val z=cell.pos.z and 15
            val knots=bins[z*16+x] ?: continue
            val shares=blend(cell,cells)
            val rgb=colour(shares)
            val pixels=IntArray(256)
            // Clip saturated strands to occupied ground without losing their outer rim.
            val west=column(cell.pos.x-1,cell.pos.z) !in cells
            val east=column(cell.pos.x+1,cell.pos.z) !in cells
            val north=column(cell.pos.x,cell.pos.z-1) !in cells
            val south=column(cell.pos.x,cell.pos.z+1) !in cells
            var covered=false
            for (v in 0..15) for (u in 0..15) {
                val px=x+(u+.5)/16;val pz=z+(v+.5)/16
                var inside=-1.0
                for (k in knots) {
                    val a=k.x-px; val b=k.z-pz
                    inside=max(inside,k.radius-sqrt(a*a+b*b))
                    if (inside>.10) break
                }
                if (inside < -.082) continue
                if (west && u==0 || east && u==15 || north && v==0 || south && v==15) inside=min(inside,.015)
                val edge=(1.55-abs(inside)*21).coerceIn(0.0,1.0)
                val alpha=if (inside<0) edge*.88 else max(edge*.88,.13+cell.strength*.16)
                if (alpha<.05) continue
                var pixel=(alpha*255).roundToInt() shl 24
                for (k in 0..2) pixel=pixel or ((rgb[k]+(255-rgb[k])*.32*edge).roundToInt() shl (k*8))
                pixels[v*16+u]=pixel;covered=true
            }
            if (covered) out.add(TideCell(cell.pos,shares,pixels))
        }
    }
    private fun blend(center: FieldInput, cells: Map<Long,FieldInput>): List<TrailShare> {
        val mix=mutableMapOf<TraceOwner, Double>()
        for (dx in -1..1) for (dz in -1..1) {
            if (dx!=0 && dz!=0 && column(center.pos.x+dx,center.pos.z) !in cells &&
                column(center.pos.x,center.pos.z+dz) !in cells) continue
            val c=cells[column(center.pos.x+dx,center.pos.z+dz)] ?: continue
            val w=when (dx*dx+dz*dz) { 0 -> 1.0;1 -> .34;else -> .11 }
            for ((owner,value) in c.weights) mix[owner]=(mix[owner] ?: 0.0)+value*w
        }
        val total=mix.values.sum()
        return mix.map { TrailShare(it.key,it.value/total) }.sortedWith(compareByDescending<TrailShare> { it.fraction }.thenBy { it.owner.id })
    }
    private fun colour(shares: List<TrailShare>) = IntArray(3) { i ->
        shares.sumOf { part ->
            val v=(TraceRecencyPalette.player(part.owner) shr (16-i*8)) and 255
            v.toDouble().pow(1.65)*part.fraction
        }.pow(1/1.65).roundToInt().coerceIn(0,255)
    }
}
