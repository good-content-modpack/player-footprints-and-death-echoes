package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.util.Mth
import net.minecraft.util.datafix.DataFixers
import net.minecraft.world.level.storage.DimensionDataStorage
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID

class PlayerTrailColorsTest {
    @Test fun `first assignments use contrast palette and then split widest gap`() {
        val colors = PlayerTrailColors()
        CampaignSource.entries.forEach { source ->
            assertThrows(IllegalArgumentException::class.java) { colors.assign(source.id) }
        }
        val expected = listOf(185f, 56f, 104f, 270f, 36f, 315f, 220f, 150f, 245f)
        val assigned = (1L..256L).map { index -> colors.assign(UUID(0, index)) }
        assertEquals(expected.map { Mth.hsvToRgb(it / 360f, .78f, 1f) }, assigned.take(9))
        assertEquals(256, assigned.distinct().size)
        assigned.forEach { assertTrue(maxOf(it and 255, (it shr 8) and 255) >= 170) }
    }

    @Test fun `rejoining and reopening world keep assignments and next slot`(@TempDir dir: Path) {
        SharedConstants.tryDetectVersion()
        fun open() = DimensionDataStorage(dir.toFile(), DataFixers.getDataFixer())
        fun palette(storage: DimensionDataStorage) = TraceSavedDataAuthority.get(storage, dir, "colors",
            PlayerTrailColors::load, ::PlayerTrailColors)
        val storage = open()
        val first = palette(storage)
        val alice = UUID(1, 1)
        val bob = UUID(2, 2)
        val cyan = first.assign(bob)
        assertEquals(cyan, first.assign(bob))
        val yellow = first.assign(alice)
        assertNotEquals(cyan, yellow)
        storage.save()
        val restored = palette(open())
        assertEquals(yellow, restored.assign(alice))
        assertEquals(cyan, restored.assign(bob))
        assertFalse(restored.isDirty)
        val next = UUID(3, 3)
        assertEquals(first.assign(next), restored.assign(next))
        assertTrue(restored.isDirty)
        assertEquals(cyan, PlayerTrailColors().assign(alice))
    }

    @Test fun `unsupported versions and duplicate mappings cannot silently reset colors`() {
        val colors = PlayerTrailColors()
        colors.assign(UUID(5, 6))
        val tag = colors.save(CompoundTag())
        assertThrows(IllegalArgumentException::class.java) { PlayerTrailColors.load(tag.copy().apply { putInt("Version", 2) }) }
        val entries = tag.getList("Colors", 10)
        entries.add(entries.getCompound(0).copy())
        assertThrows(IllegalArgumentException::class.java) { PlayerTrailColors.load(tag) }
    }
}
