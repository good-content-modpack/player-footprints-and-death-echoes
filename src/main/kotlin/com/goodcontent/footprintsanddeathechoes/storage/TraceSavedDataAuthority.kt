package com.goodcontent.footprintsanddeathechoes.storage

import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.dimension.DimensionType
import net.minecraft.world.level.saveddata.SavedData
import net.minecraft.world.level.storage.DimensionDataStorage
import net.minecraft.world.level.storage.LevelResource
import java.io.IOException
import java.nio.file.Path

/** Vanilla's SavedData lookup returns null after both absence and a swallowed load failure. */
internal object TraceSavedDataAuthority {
    fun <T : SavedData> get(level: ServerLevel, key: String, load: (CompoundTag) -> T, create: () -> T): T {
        val dataDirectory = DimensionType.getStorageFolder(level.dimension(), level.server.getWorldPath(LevelResource.ROOT)).resolve("data")
        return get(level.dataStorage, dataDirectory, key, load, create)
    }

    internal fun <T : SavedData> get(storage: DimensionDataStorage, dataDirectory: Path, key: String,
                                    load: (CompoundTag) -> T, create: () -> T): T {
        val path = dataDirectory.resolve("$key.dat")
        try {
            val existed = TraceArchive.regularFileExists(path)
            val loaded = storage.get(load, key)
            if (loaded != null) return loaded
            if (existed || TraceArchive.regularFileExists(path)) {
                throw IOException("Existing saved data could not be loaded; refusing to replace it: $key")
            }
            return create().also { storage.set(key, it) }
        } catch (error: IOException) {
            throw TraceReadUnavailableException(ShardRead.Unavailable(error.message ?: "Saved data is unavailable: $key"))
        }
    }
}
