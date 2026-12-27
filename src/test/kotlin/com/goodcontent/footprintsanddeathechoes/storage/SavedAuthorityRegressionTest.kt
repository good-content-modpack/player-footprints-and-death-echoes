package com.goodcontent.footprintsanddeathechoes.storage

import net.minecraft.SharedConstants
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.util.datafix.DataFixers
import net.minecraft.world.level.storage.DimensionDataStorage
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class SavedAuthorityRegressionTest {
    @TempDir lateinit var directory: Path

    @Test fun unsupportedAndUnreadableSavedDataNeverRegisterWritableReplacements() {
        SharedConstants.tryDetectVersion()
        val storage = DimensionDataStorage(directory.toFile(), DataFixers.getDataFixer())
        val newerDeath = directory.resolve("death.dat")
        val newerUpdates = directory.resolve("updates.dat")
        val unreadable = directory.resolve("unreadable.dat")
        for (path in listOf(newerDeath, newerUpdates)) {
            NbtIo.writeCompressed(CompoundTag().apply {
                putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion.version)
                put("data", CompoundTag().apply { putInt("schema", 999); putString("future", "leave intact") })
            }, path.toFile())
        }
        Files.write(unreadable, byteArrayOf(42))
        val originals = listOf(newerDeath, newerUpdates, unreadable).associateWith(Files::readAllBytes)
        repeat(2) {
            assertThrows(TraceReadUnavailableException::class.java) {
                TraceSavedDataAuthority.get(storage, directory, "death", DeathTraceSavedData::load) { error("replaced newer death data") }
            }
            assertThrows(TraceReadUnavailableException::class.java) {
                TraceSavedDataAuthority.get(storage, directory, "updates", AnnotationUpdateIndex::load) { error("replaced newer update index") }
            }
            assertThrows(TraceReadUnavailableException::class.java) {
                TraceSavedDataAuthority.get(storage, directory, "unreadable", DeathTraceSavedData::load) { error("replaced corrupt bytes") }
            }
        }
        val created = TraceSavedDataAuthority.get(storage, directory, "missing", AnnotationUpdateIndex::load, ::AnnotationUpdateIndex)
        val id = UUID.randomUUID()
        created.touch(id, 11)
        storage.save()
        val reopened = DimensionDataStorage(directory.toFile(), DataFixers.getDataFixer())
        val loaded = TraceSavedDataAuthority.get(reopened, directory, "missing", AnnotationUpdateIndex::load) { error("lost valid data") }
        assertEquals(11L, loaded.updatedAt(id))
        originals.forEach { (path, original) -> assertArrayEquals(original, Files.readAllBytes(path)) }
    }

    @Test fun arenaAppendNeverReusesAnInteriorGapAndReadsLegacyDigits() {
        fun name(index: Int) = index.toString().padStart(20, '0') + ".nbt"
        val first = directory.resolve(name(0))
        val third = directory.resolve(name(2).map { if (it in '0'..'9') '٠' + (it - '0') else it }.joinToString(""))
        Files.write(first, byteArrayOf(20))
        Files.write(third, byteArrayOf(22))
        assertEquals(3, ArenaDuelArchiveApi.slotCount(directory))
        assertNull(ArenaDuelArchiveApi.getAt(directory, 1))
        assertArrayEquals(byteArrayOf(22), ArenaDuelArchiveApi.getAt(directory, 2))
        assertEquals(3, ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(23)))
        assertEquals(4, ArenaDuelArchiveApi.slotCount(directory))
        assertArrayEquals(byteArrayOf(23), ArenaDuelArchiveApi.getAt(directory, 3))
        assertArrayEquals(byteArrayOf(20), Files.readAllBytes(first))
        assertArrayEquals(byteArrayOf(22), Files.readAllBytes(third))

        Files.write(directory.resolve(name(2)), byteArrayOf(92))
        assertThrows(IOException::class.java) { ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(24)) }
        assertArrayEquals(byteArrayOf(92), Files.readAllBytes(directory.resolve(name(2))))
        assertArrayEquals(byteArrayOf(22), Files.readAllBytes(third))
    }
}
