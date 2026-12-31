package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.CampaignSource
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.server.MinecraftServer
import net.minecraft.util.Mth
import net.minecraft.world.level.saveddata.SavedData
import java.util.PriorityQueue
import java.util.UUID

/** One overworld registry across dimensions. Never reclaim a slot when a player or trail disappears. */
internal class PlayerTrailColors : SavedData() {
    private val colors = linkedMapOf<UUID, Int>()

    fun assign(id: UUID): Int {
        require(isPlayer(id))
        return colors.getOrPut(id) {
            val index = colors.size
            val hue = hues[index % hues.size]
            // Very large rosters reuse hues with different saturation. The first pass favors contrast.
            val saturation = 0.78f - (index / hues.size % 4) * 0.1f
            val rgb = Mth.hsvToRgb(hue / 360f, saturation, 1f)
            setDirty()
            rgb
        }
    }

    override fun save(tag: CompoundTag): CompoundTag {
        val entries = ListTag()
        colors.forEach { (id, rgb) ->
            entries.add(CompoundTag().apply { putUUID("Player", id); putInt("RGB", rgb) })
        }
        tag.putInt("Version", 1)
        tag.put("Colors", entries)
        return tag
    }

    companion object {
        private const val KEY = "footprints_and_death_echoes_player_colors"
        private fun isPlayer(id: UUID) = id != UUID(0, 0) && CampaignSource.of(id) == null

        // Cyan, yellow, lime, violet, orange, pink, blue, mint. Bisect the widest remaining
        // gap first, never crossing the red sector reserved for campaigns.
        private val hues = buildList<Float> {
            addAll(listOf(185f, 56f, 104f, 270f, 36f, 315f, 220f, 150f))
            val gaps = PriorityQueue(compareByDescending<Pair<Float, Float>> { it.second - it.first }.thenBy { it.first })
            gaps.addAll(sorted().zipWithNext())
            while (size < 256) {
                val (low, high) = gaps.remove()
                val mid = (low + high) / 2f
                add(mid)
                gaps.add(low to mid)
                gaps.add(mid to high)
            }
        }

        fun get(server: MinecraftServer) = TraceSavedDataAuthority.get(server.overworld(), KEY, ::load, ::PlayerTrailColors)

        fun load(tag: CompoundTag): PlayerTrailColors {
            require(tag.getInt("Version") == 1)
            val entries = tag.get("Colors") as? ListTag ?: error("Missing trail colors")
            val result = PlayerTrailColors()
            for (entry in entries) {
                require(entry is CompoundTag && entry.hasUUID("Player") && entry.contains("RGB", Tag.TAG_INT.toInt()))
                val id = entry.getUUID("Player")
                val rgb = entry.getInt("RGB")
                require(isPlayer(id) && rgb in 1..0xffffff && result.colors.put(id, rgb) == null)
            }
            return result
        }
    }
}
