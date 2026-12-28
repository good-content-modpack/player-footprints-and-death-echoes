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

    @Test fun unchangedArenaUsesItsValidatedIndexAndFaultsDoNotAdvanceIt() {
        var scans = 0
        assertEquals(0, ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(1), onDiscovery = { scans++ }))
        assertEquals(1, ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(2), onDiscovery = { scans++ }))
        assertEquals(1, scans)
        val fault = IOException("injected arena install failure")
        val observed = assertThrows(IOException::class.java) {
            ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(3), beforeInstall = { throw fault })
        }
        assertSame(fault, observed)
        assertFalse(Files.list(directory).use { paths -> paths.anyMatch { it.toString().endsWith(".pending") } })
        assertEquals(2, ArenaDuelArchiveApi.slotCount(directory))
        assertArrayEquals(byteArrayOf(1), ArenaDuelArchiveApi.getAt(directory, 0))
        assertArrayEquals(byteArrayOf(2), ArenaDuelArchiveApi.getAt(directory, 1))
        ArenaDuelArchiveApi.invalidate(directory)
        assertEquals(2, ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(3), onDiscovery = { scans++ }))
        assertEquals(2, scans)
    }

    @Test fun malformedDeathClipCannotTurnAValidNeighborIntoAWritablePartialArchive() {
        SharedConstants.tryDetectVersion()
        val poolId = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val pool = com.goodcontent.footprintsanddeathechoes.domain.BloodPoolRecord(poolId, owner, "Architect", 0.0, 0.0, 0.0, 0, "")
        val saved = DeathTraceSavedData().apply { addPool(pool, 2) }.save(CompoundTag())
        val badEcho = CompoundTag().apply {
            putUUID("id", UUID.randomUUID()); putUUID("pool", poolId); putUUID("owner", owner); putString("name", "Architect")
            putDouble("x", 0.0); putDouble("y", 0.0); putDouble("z", 0.0); putLong("created", 0); putByteArray("clip", byteArrayOf(0))
        }
        saved.getList("echoes", net.minecraft.nbt.Tag.TAG_COMPOUND.toInt()).add(badEcho)
        val path = directory.resolve("death.dat")
        NbtIo.writeCompressed(CompoundTag().apply {
            putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion.version)
            put("data", saved)
        }, path.toFile())
        val before = Files.readAllBytes(path)
        val storage = DimensionDataStorage(directory.toFile(), DataFixers.getDataFixer())
        assertThrows(TraceReadUnavailableException::class.java) {
            TraceSavedDataAuthority.get(storage, directory, "death", DeathTraceSavedData::load) { error("registered unsafe state") }
        }
        storage.save()
        assertArrayEquals(before, Files.readAllBytes(path))
    }

    @Test fun exactDeathDuplicatesCanonicalizeButMissingCoordinatesAndConflictingIdsReject() {
        val pool = com.goodcontent.footprintsanddeathechoes.domain.BloodPoolRecord(UUID.randomUUID(), UUID.randomUUID(),
            "Architect", 0.0, 0.0, 0.0, 0, "")
        val saved = DeathTraceSavedData().apply { addPool(pool, 2) }.save(CompoundTag())
        val rows = saved.getList("pools", net.minecraft.nbt.Tag.TAG_COMPOUND.toInt())
        rows.add(rows.getCompound(0).copy())
        val loaded = DeathTraceSavedData.load(saved)
        assertEquals(listOf(pool), loaded.poolsWithin(-1.0, 1.0, -1.0, 1.0))
        loaded.addPool(pool.copy(id = UUID.randomUUID(), x = 32.0, createdAt = 1), 1)
        assertEquals(1, loaded.poolCount())
        assertTrue(loaded.poolsWithin(-1.0, 1.0, -1.0, 1.0).isEmpty())
        rows.getCompound(1).putDouble("x", 12.0)
        assertThrows(IllegalArgumentException::class.java) { DeathTraceSavedData.load(saved) }
        rows.removeAt(1)
        rows.getCompound(0).remove("x")
        assertThrows(IllegalArgumentException::class.java) { DeathTraceSavedData.load(saved) }
    }

    @Test fun malformedDuplicateCannotReplaceAnOwnedUpdateTimestamp() {
        val id = UUID(11, 22)
        val index = AnnotationUpdateIndex().apply { touch(id, 99) }
        val before = index.save(CompoundTag())
        val invalid = before.copy()
        invalid.getList("entries", net.minecraft.nbt.Tag.TAG_COMPOUND.toInt()).add(CompoundTag().apply {
            putUUID("id", id)
            putInt("time", 0)
        })
        assertThrows(IllegalArgumentException::class.java) { AnnotationUpdateIndex.load(invalid) }
        assertEquals(99L, AnnotationUpdateIndex.load(before).updatedAt(id))
        assertFalse(AnnotationUpdateIndex.load(before).isDirty)
    }

    @Test fun arenaNamesStayCanonicalWhenTheFormatLocaleChanges() {
        val original = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT)
        try {
            java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, java.util.Locale.forLanguageTag("ar-EG"))
            val localized = "%020d.nbt".format(0)
            assertNotEquals("00000000000000000000.nbt", localized)
            Files.write(directory.resolve(localized), byteArrayOf(12))
            assertEquals(1, ArenaDuelArchiveApi.appendAt(directory, byteArrayOf(34)))
            assertTrue(Files.exists(directory.resolve("00000000000000000001.nbt")))
            java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, java.util.Locale.ROOT)
            ArenaDuelArchiveApi.invalidate(directory)
            assertEquals(2, ArenaDuelArchiveApi.slotCount(directory))
            assertArrayEquals(byteArrayOf(12), ArenaDuelArchiveApi.getAt(directory, 0))
            assertArrayEquals(byteArrayOf(34), ArenaDuelArchiveApi.getAt(directory, 1))
            assertTrue(Files.exists(directory.resolve(localized)))
        } finally { java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, original) }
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
