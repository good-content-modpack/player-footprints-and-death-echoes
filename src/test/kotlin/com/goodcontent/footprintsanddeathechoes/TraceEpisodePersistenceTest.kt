package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.trace.TraceEpisodes
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TraceEpisodePersistenceTest {
    @Test fun twoIndependentStartsForTheSamePlayerCannotReuseTheirEpisodeIdentity() {
        val player = java.util.UUID(1, 3)
        val a = TraceEpisodes.token(player)
        val b = TraceEpisodes.token(player)
        org.junit.jupiter.api.Assertions.assertNotEquals(a, b)
        val stored = CompoundTag().apply {
            putString("dimension", "minecraft:overworld")
            putLong("origin", BlockPos.ZERO.asLong())
            putString("token", a)
        }
        assertEquals(a, TraceEpisodes.decode(stored)?.episodeId)
        stored.putString("token", "$player:trace:20")
        assertEquals("$player:trace:20", TraceEpisodes.decode(stored)?.episodeId)
    }
    @Test fun `malformed position and dimension do not synthesize an already committed journey`() {
        val raw = CompoundTag().apply {
            putString("token", "journey:17")
            putString("dimension", "minecraft:overworld")
            putBoolean("committedPublished", true)
            putBoolean("armed", true)
        }
        assertNull(TraceEpisodes.decode(raw))
        raw.putInt("origin", 0)
        assertNull(TraceEpisodes.decode(raw))
        raw.putLong("origin", 0L)
        val saved = TraceEpisodes.decode(raw.copy())!!
        assertEquals(BlockPos.ZERO, saved.origin)
        assertEquals("minecraft:overworld", saved.dimension.toString())
        assertEquals("journey:17", saved.episodeId)
        assertTrue(saved.armed && saved.committedPublished)
        raw.putString("dimension", "minecraft:")
        assertNull(TraceEpisodes.decode(raw))
    }
}
