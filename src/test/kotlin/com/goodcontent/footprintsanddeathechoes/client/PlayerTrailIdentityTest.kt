package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.dto.TraceOwner
import com.goodcontent.footprintsanddeathechoes.dto.VisibleTraceDto
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class PlayerTrailIdentityTest {
    private val viewer = UUID(0, 1)
    private val other = UUID(0, 2)
    private fun step(id: UUID) = VisibleTraceDto(id.toString(), "trail", MovementClass.WALK,
        0.0, 64.0, 0.0, 0f, 1f, 0, createdAt = 100, owner = TraceOwner(id))

    @Test fun `crossing footprints keep their owner colors across clients and payload order`() {
        fun colors(rows: List<VisibleTraceDto>) = TraceVisualModel.marks(rows, 1f, 0f, 10, 100, 20)
            .associate { it.trace.owner!!.id to it.color }
        val first = colors(listOf(step(viewer).copy(own = true), step(other)))
        val second = colors(listOf(step(other).copy(own = true), step(viewer).copy(owner = TraceOwner(viewer, "Renamed"))))
        assertEquals(first, second)
        assertNotEquals(first[viewer], first[other])
        assertEquals(first[other], colors(listOf(step(other)))[other])
        assertEquals(TraceRecencyPalette.player(TraceOwner(viewer)), first[viewer])
    }

    @Test fun `assigned color overrides UUID fallback and never changes with age or login`() {
        val owner = TraceOwner(viewer, "Alice", 0xFFBB33)
        for (kind in TraceKind.entries) for (login in listOf(0L, 100L, 500L)) {
            val traces = listOf(0L, 100L, 750L).map { step(viewer).copy(owner = owner, kind = kind, createdAt = it) }
            val marks = TraceVisualModel.marks(traces, 1f, 0f, 3, login, 20)
            assertEquals(List(3) { owner.trailRgb }, marks.map { it.color })
            assertEquals(List(3) { .5f }, marks.map { it.alpha })
        }
    }

    @Test fun `unavailable assignment fallback stays outside campaign reds`() {
        for (i in 1L..128L) {
            val id = UUID(123, i)
            val hue = TraceRecencyPalette.player(TraceOwner(id))
            val green = (hue shr 8) and 255
            val blue = hue and 255
            assertTrue(maxOf(green, blue) >= 200)
            assertEquals(hue, TraceRecencyPalette.player(TraceOwner(id, "NewName")))
        }
    }

    @Test fun `count deduplicates loaded visible owners in a sphere including its boundary`() {
        val rows = listOf(step(viewer), step(viewer).copy(x = -1.0), step(other).copy(z = -128.0),
            step(UUID(0, 3)).copy(x = 128.0, y = 65.0), step(UUID(0, 4)).copy(y = -65.0),
            step(UUID(0, 5)).copy(kind = TraceKind.ARRIVAL), step(other).copy(owner = null)) +
            CampaignSource.entries.map { step(it.id) }
        fun count() = FootprintRenderCache.countOwners(rows.asSequence(), Vec3(0.0, 64.0, 0.0), viewer)
        val original = TraceLayers.stored()
        try {
            TraceLayers.restore("")
            assertEquals(2, count())
            TraceLayers.toggle(TraceLayer.SELF)
            assertEquals(1, count())
            TraceLayers.toggle(TraceLayer.OTHERS)
            assertEquals(0, count())
        } finally {
            TraceLayers.restore(original)
        }
    }
}
