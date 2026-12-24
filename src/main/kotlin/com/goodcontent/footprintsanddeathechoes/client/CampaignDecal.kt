package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.network.CampaignApproach
import com.goodcontent.footprintsanddeathechoes.network.CampaignMark
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3

/** Geometry is built at subscription update, not on each rendered frame. */
internal class CampaignDecal(val feet: BlockPos, val color: Int, val quads: List<SurfaceQuad>) {
    val bounds = net.minecraft.world.phys.AABB(feet).inflate(0.01)

    companion object {
        const val ALPHA = 0.90f

        fun build(route: CampaignApproach, login: Long, window: Long): List<CampaignDecal> {
            val color = TraceRecencyPalette.campaign(route.createdAt, login, window)
            return route.marks.map { mark ->
                val center = Vec3.atBottomCenterOf(mark.feet).add(0.0, 0.006, 0.0)
                val dx = mark.forward.stepX
                val dz = mark.forward.stepZ
                fun vertex(side: Double, along: Double, u: Float, v: Float) = SurfaceVertex(
                    center.add(dx * along - dz * side, 0.0, dz * along + dx * side), u, v, 0,
                )
                fun strip(left: Double, right: Double, a: Double, b: Double, depth: Double) = SurfaceQuad(listOf(
                    vertex(left, a, 0f, 0f), vertex(right, b, 1f, 0f),
                    vertex(right, b - depth, 1f, 1f), vertex(left, a - depth, 0f, 1f),
                ))
                val quads = buildList {
                    add(strip(-0.275, 0.0, -0.055, 0.245, 0.17))
                    add(strip(0.0, 0.275, 0.245, -0.055, 0.17))
                    when (mark.kind) {
                        CampaignMark.Kind.ORIGIN -> add(strip(-0.30, 0.30, -0.30, -0.30, 0.10))
                        CampaignMark.Kind.SPAWN -> add(strip(-0.30, 0.30, 0.40, 0.40, 0.10))
                        CampaignMark.Kind.STEP -> Unit
                    }
                }
                CampaignDecal(mark.feet, color, quads)
            }
        }
    }
}
