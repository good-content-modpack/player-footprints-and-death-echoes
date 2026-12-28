package com.goodcontent.footprintsanddeathechoes.prototype

import com.goodcontent.footprintsanddeathechoes.client.death.GeometrySnapshot
import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.goodcontent.footprintsanddeathechoes.echo.EchoEncoding
import com.goodcontent.footprintsanddeathechoes.echo.EchoFrame
import com.goodcontent.footprintsanddeathechoes.echo.EchoRoot
import net.minecraft.world.phys.Vec3

class PrototypeGeometryTrack {
    private val frames = ArrayList<EchoFrame>()
    private var topology: IntArray? = null
    var missing = 0
        private set
    var mismatched = 0
        private set
    var substituted = 0
        private set

    fun clear() { frames.clear(); topology = null; missing = 0; mismatched = 0; substituted = 0 }
    fun holdGap() { frames.lastOrNull()?.let { frames.add(it); substituted++ } }

    fun add(boneSlots: Int, position: Vec3, supplied: GeometrySnapshot?) {
        val snapshot = supplied?.takeIf { it.vertices.isNotEmpty() && it.topology.isNotEmpty() }
        if (snapshot == null) { missing++; holdGap(); return }
        val prior = topology
        if (prior != null && (snapshot.vertices.size != frames.first().channels.size || !prior.contentEquals(snapshot.topology))) {
            mismatched++
            holdGap()
            return
        }
        val frame = EchoFrame(EchoRoot(position.x.toFloat(), position.y.toFloat(), position.z.toFloat(), 0f, 0f), snapshot.vertices)
        if (prior == null) {
            topology = snapshot.topology
            // If geometry appears later, align the entire track explicitly with the first valid pose.
            repeat(boneSlots - 1) { frames.add(frame); substituted++ }
        }
        frames.add(frame)
    }

    fun clip(boneSlots: Int): EchoClip? = topology?.takeIf { frames.size == boneSlots }?.let {
        EchoClip(EchoEncoding.GEOMETRY, EchoClip.SAMPLE_RATE, it.copyOf(), frames.toList())
    }
}