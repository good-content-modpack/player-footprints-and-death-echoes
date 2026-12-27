package com.goodcontent.footprintsanddeathechoes.storage

import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.SavedData
import java.util.UUID

/** Auxiliary timestamps for annotations. The shard format deliberately remains unchanged. */
class AnnotationUpdateIndex : SavedData() {
    private val updated = mutableMapOf<UUID, Long>()

    fun touch(id: UUID, gameTime: Long) { updated[id] = gameTime.coerceAtLeast(0); setDirty() }
    fun remove(id: UUID) { if (updated.remove(id) != null) setDirty() }
    fun updatedAt(id: UUID): Long? = updated[id]

    override fun save(tag: CompoundTag): CompoundTag = tag.also { root ->
        root.putInt("schema", 1)
        root.put("entries", ListTag().also { list -> updated.forEach { (id, time) ->
            list.add(CompoundTag().also { it.putUUID("id", id); it.putLong("time", time) })
        } })
    }

    companion object {
        private const val KEY = "footprints_and_death_echoes_annotation_updates"
        fun get(level: ServerLevel): AnnotationUpdateIndex = TraceSavedDataAuthority.get(level, KEY, ::load, ::AnnotationUpdateIndex)
        fun load(tag: CompoundTag): AnnotationUpdateIndex = AnnotationUpdateIndex().also { index ->
            require(tag.contains("schema", Tag.TAG_INT.toInt()) && tag.getInt("schema") == 1) {
                "Unsupported Traces annotation update history schema"
            }
            val entries = tag.get("entries") as? ListTag ?: throw IllegalArgumentException("Missing annotation update history")
            entries.forEachIndexed { position, raw ->
                val entry = raw as? CompoundTag ?: throw IllegalArgumentException("Invalid annotation update record $position")
                require(entry.hasUUID("id") && entry.contains("time", Tag.TAG_LONG.toInt()) && entry.getLong("time") >= 0) {
                    "Invalid annotation update record $position"
                }
                require(index.updated.putIfAbsent(entry.getUUID("id"), entry.getLong("time")) == null) {
                    "Duplicate annotation update record $position"
                }
            }
        }
    }
}
