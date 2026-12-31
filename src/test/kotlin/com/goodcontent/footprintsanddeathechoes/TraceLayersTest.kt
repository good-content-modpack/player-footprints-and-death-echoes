package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.RevealGesture
import com.goodcontent.footprintsanddeathechoes.client.RevealGesture.Action
import com.goodcontent.footprintsanddeathechoes.client.TraceLayer
import com.goodcontent.footprintsanddeathechoes.client.TraceLayers
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class TraceLayersTest {
    @Test fun `hold opens once with sight on or off and release does not toggle`() {
        for (initial in listOf(true, false)) {
            val input = RevealGesture()
            var sight = initial
            val actions = listOf(input.update(true,true,true,0), input.update(true,true,true,299),
                input.update(true,false,true,300), input.update(true,true,true,500), input.update(true,false,false,550))
            actions.filter { it == Action.TOGGLE }.forEach { sight = !sight }
            assertEquals(listOf(Action.LAYERS), actions.filterNot { it == Action.NONE })
            assertEquals(initial, sight)
            assertEquals(Action.TOGGLE, input.update(true,true,false,700))
        }
    }

    @Test fun `tap toggles on release and interrupt cancels a pending press`() {
        val input = RevealGesture()
        assertEquals(Action.NONE, input.update(true,true,true,0))
        assertEquals(Action.TOGGLE, input.update(true,false,false,100))
        assertEquals(Action.NONE, input.update(true,true,true,200))
        assertEquals(Action.NONE, input.update(false,false,true,300))
        assertEquals(Action.NONE, input.update(true,true,true,700))
        assertEquals(Action.NONE, input.update(true,false,false,800))
    }

    @Test fun `remembered selections survive a settings round trip and ignore unknown names`() {
        val original = TraceLayers.stored()
        try {
            TraceLayers.restore("OTHERS,UNKNOWN, PILLAGERS")
            val saved = TraceLayers.stored()
            TraceLayers.restore("")
            assertTrue(TraceLayers.shown(TraceLayer.PILLAGERS))
            TraceLayers.restore(saved)
            assertFalse(TraceLayers.shown(TraceLayer.PILLAGERS))
            assertFalse(TraceLayers.shown(TraceLayer.OTHERS))
            assertTrue(TraceLayers.shown(TraceLayer.SELF))
        } finally { TraceLayers.restore(original) }
    }

    @Test fun `hiding other players does not hide own marks`() {
        val viewer = UUID.randomUUID()
        TraceLayers.toggle(TraceLayer.OTHERS)
        try {
            assertTrue(TraceLayers.footprint(viewer, viewer))
            assertFalse(TraceLayers.footprint(UUID.randomUUID(), viewer))
            assertTrue(TraceLayers.shown(TraceLayer.PILLAGERS))
        } finally { TraceLayers.toggle(TraceLayer.OTHERS) }
    }
}
