package com.goodcontent.footprintsanddeathechoes.client.death

import com.goodcontent.footprintsanddeathechoes.echo.EchoClip
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import kotlin.math.roundToInt

data class GeometrySnapshot(val vertices: FloatArray, val topology: IntArray)
class GeometryCaptureLimit(message: String) : IllegalStateException(message)

class CaptureBufferSource : MultiBufferSource {
    private val batches = linkedMapOf<RenderType, VertexConsumer>()
    private var remainingVertices = EchoClip.MAX_GEOMETRY_VERTICES * 2
    private var discardedOverflow = false

    override fun getBuffer(renderType: RenderType): VertexConsumer = batches.getOrPut(renderType) {
        if (capturesGeometry(renderType.toString(), renderType.mode())) CaptureVertexConsumer {
            if (remainingVertices > 0) { remainingVertices--; true }
            else { discardedOverflow = true; false }
        } else DiscardVertexConsumer()
    }

    fun snapshot(): GeometrySnapshot {
        if (discardedOverflow) throw GeometryCaptureLimit("captured player geometry exceeded the raw vertex allowance")
        val vertices = ArrayList<Float>()
        val edges = ArrayList<Int>()
        batches.forEach { (renderType, consumer) ->
            val batch = (consumer as? CaptureVertexConsumer)?.positions ?: return@forEach
            val primitiveSize = when (renderType.mode()) {
                VertexFormat.Mode.QUADS -> 4
                VertexFormat.Mode.TRIANGLES -> 3
                else -> return@forEach
            }
            appendCompletePrimitives(batch, primitiveSize, vertices, edges)
        }
        require(vertices.size / 3 <= EchoClip.MAX_GEOMETRY_VERTICES) { "captured player geometry exceeds the prototype vertex cap" }
        require(edges.size <= EchoClip.MAX_TOPOLOGY_INDICES) { "captured player geometry exceeds the prototype topology cap" }
        return GeometrySnapshot(vertices.toFloatArray(), edges.toIntArray())
    }
}

internal fun appendCompletePrimitives(batch: List<Float>, primitiveSize: Int, vertices: MutableList<Float>, edges: MutableList<Int>) {
    val stride = primitiveSize * 3
    for (start in 0..batch.size - stride step stride) {
        if ((start until start + stride).any { !batch[it].isFinite() }) continue
        val first = vertices.size / 3
        if (first + primitiveSize > EchoClip.MAX_GEOMETRY_VERTICES || edges.size + primitiveSize * 2 > EchoClip.MAX_TOPOLOGY_INDICES) {
            throw GeometryCaptureLimit("captured player geometry exceeded the vertex or topology cap")
        }
        for (i in start until start + stride) vertices += batch[i]
        repeat(primitiveSize) { edge ->
            edges += first + edge
            edges += first + (edge + 1) % primitiveSize
        }
    }
}

private val excludedGeometryLayers = listOf("rendertype[text", "rendertype[glint", "rendertype[entity_glint",
    "rendertype[shadow", "rendertype[leash")
internal fun capturesGeometry(name: String, mode: VertexFormat.Mode): Boolean =
    (mode == VertexFormat.Mode.QUADS || mode == VertexFormat.Mode.TRIANGLES) &&
        excludedGeometryLayers.none { name.startsWith(it, ignoreCase = true) }

internal class LayerDiscardBuffers<K> {
    private val sinks = mutableMapOf<K, VertexConsumer>()
    fun layer(key: K): VertexConsumer = sinks.getOrPut(key) { DiscardVertexConsumer() }
}

internal class PoseOnlyBufferSource : MultiBufferSource {
    private val discard = LayerDiscardBuffers<RenderType>()
    override fun getBuffer(renderType: RenderType): VertexConsumer = discard.layer(renderType)
}

private class DiscardVertexConsumer : VertexConsumer {
    override fun vertex(x: Double, y: Double, z: Double): VertexConsumer = this
    override fun vertex(matrix: org.joml.Matrix4f, x: Float, y: Float, z: Float): VertexConsumer = this
    override fun vertex(x: Float, y: Float, z: Float, r: Float, g: Float, b: Float, a: Float, u: Float, v: Float,
                        overlay: Int, light: Int, nx: Float, ny: Float, nz: Float) = Unit
    override fun normal(matrix: org.joml.Matrix3f, x: Float, y: Float, z: Float): VertexConsumer = this
    override fun color(red: Int, green: Int, blue: Int, alpha: Int): VertexConsumer = this
    override fun uv(u: Float, v: Float): VertexConsumer = this
    override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
    override fun uv2(u: Int, v: Int): VertexConsumer = this
    override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this
    override fun endVertex() = Unit
    override fun defaultColor(red: Int, green: Int, blue: Int, alpha: Int) = Unit
    override fun unsetDefaultColor() = Unit
}

internal class CaptureVertexConsumer(private val admit: () -> Boolean = { true }) : VertexConsumer {
    val positions = ArrayList<Float>()
    private var x = 0f
    private var y = 0f
    private var z = 0f
    private var hasPosition = false

    override fun vertex(x: Double, y: Double, z: Double): VertexConsumer = apply {
        this.x = x.toFloat()
        this.y = y.toFloat()
        this.z = z.toFloat()
        hasPosition = true
    }

    override fun color(red: Int, green: Int, blue: Int, alpha: Int): VertexConsumer = this
    override fun uv(u: Float, v: Float): VertexConsumer = this
    override fun overlayCoords(u: Int, v: Int): VertexConsumer = this
    override fun uv2(u: Int, v: Int): VertexConsumer = this
    override fun normal(x: Float, y: Float, z: Float): VertexConsumer = this

    override fun endVertex() {
        val valid = hasPosition && x in -16f..16f && y in -16f..16f && z in -16f..16f
        // Preserve the primitive boundary; a single discarded corner would splice adjacent parts.
        if (admit()) {
            positions += if (valid) x else Float.NaN
            positions += if (valid) y else Float.NaN
            positions += if (valid) z else Float.NaN
        }
        hasPosition = false
    }

    override fun defaultColor(red: Int, green: Int, blue: Int, alpha: Int) = Unit
    override fun unsetDefaultColor() = Unit
}

internal fun GeometrySnapshot.hasSameTopology(other: GeometrySnapshot): Boolean =
    vertices.size == other.vertices.size && topology.contentEquals(other.topology)

internal fun GeometrySnapshot.uniqueEdgeCount(): Int {
    val unique = HashSet<List<Int>>()
    topology.asList().chunked(2).forEach { pair ->
        val first = pointKey(pair[0])
        val second = pointKey(pair[1])
        unique += if (compareKeys(first, second) <= 0) first + second else second + first
    }
    return unique.size
}

private fun GeometrySnapshot.pointKey(index: Int): List<Int> {
    val offset = index * 3
    return listOf(
        (vertices[offset] * 4096f).roundToInt(),
        (vertices[offset + 1] * 4096f).roundToInt(),
        (vertices[offset + 2] * 4096f).roundToInt(),
    )
}

private fun compareKeys(first: List<Int>, second: List<Int>): Int {
    repeat(3) { index ->
        val compared = first[index].compareTo(second[index])
        if (compared != 0) return compared
    }
    return 0
}
