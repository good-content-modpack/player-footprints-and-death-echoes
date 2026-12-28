package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.FootTrace
import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.domain.MovementClass
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.util.Geometry
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Authored only; execution requires separate user approval. */
class LiveTraceFormatTest {
    @Test fun unsupportedDirectoryBarrierCannotInstallFirstRootOrArchiveBytes(@TempDir root: Path) {
        val dimension = ResourceLocation("minecraft", "overworld")
        val refuse: (Path) -> Unit = { throw IOException("fixture provider denies directory barrier") }
        assertThrows(IOException::class.java) { LiveTraceRoot.open(root, dimension, refuse) }
        assertFalse(Files.exists(root.resolve("schema")))
        val shard = root.resolve("r.0.0.traces")
        assertThrows(IOException::class.java) { TraceArchive.publish(shard, byteArrayOf(1), 1, refuse) }
        assertEquals(0L, Files.list(root).use { it.count() })
        assertTrue(LiveTraceRoot.open(root, dimension).isEmpty())
        assertTrue(TraceArchive.publish(shard, byteArrayOf(1), 1))
        assertThrows(IOException::class.java) { TraceArchive.publish(shard, byteArrayOf(2), 2, refuse) }
        assertArrayEquals(byteArrayOf(1), TraceArchive.readLatest(shard).payload)
    }

    @Test fun rootDiscoveryIncludesManifestAndBackupOnly(@TempDir world: Path) {
        val root = world.resolve("data/footprints_and_death_echoes")
        val dimension = ResourceLocation("minecraft", "overworld")
        assertTrue(LiveTraceRoot.open(root, dimension).isEmpty())
        val folder = root.resolve("minecraft/overworld")
        Files.createDirectories(folder)
        Files.write(folder.resolve("r.1.-2.traces.manifest.bak"), byteArrayOf(1))
        Files.write(folder.resolve("r.-4.7.traces.manifest"), byteArrayOf(1))
        assertEquals(setOf(1 to -2, -4 to 7), LiveTraceRoot.open(root, dimension))
    }

    @Test fun populatedUnversionedAndLegacyRootsRejectWithoutDeletion(@TempDir world: Path) {
        val dimension = ResourceLocation("minecraft", "overworld")
        val root = world.resolve("data/footprints_and_death_echoes")
        Files.createDirectories(root)
        val protected = root.resolve("unknown")
        Files.writeString(protected, "user data")
        assertThrows(UnsupportedRootException::class.java) { LiveTraceRoot.open(root, dimension) }
        assertEquals("user data", Files.readString(protected))
        Files.delete(protected)
        val legacy = world.resolve("data/traces/minecraft/overworld")
        Files.createDirectories(legacy)
        val oldShard = legacy.resolve("r.0.0.traces")
        Files.write(oldShard, byteArrayOf(4))
        assertThrows(UnsupportedRootException::class.java) { LiveTraceRoot.open(root, dimension) }
        assertArrayEquals(byteArrayOf(4), Files.readAllBytes(oldShard))
    }

    @Test fun obstructedRootIsNeverTreatedAsAnEmptyArchive(@TempDir world: Path) {
        val path = world.resolve("data/footprints_and_death_echoes")
        Files.createDirectories(path.parent)
        Files.writeString(path, "unknown")
        assertThrows(UnsupportedRootException::class.java) { LiveTraceRoot.open(path, ResourceLocation("minecraft", "overworld")) }
        assertEquals("unknown", Files.readString(path))
        Files.delete(path)
        Files.createSymbolicLink(path, world.resolve("unavailable"))
        assertThrows(UnsupportedRootException::class.java) { LiveTraceRoot.open(path, ResourceLocation("minecraft", "overworld")) }
        assertTrue(Files.isSymbolicLink(path))
    }

    @Test fun publicReaderUsesSegmentedAuthorityEvenIfAFlatFileStillExists(@TempDir dir: Path) {
        val bounds = Geometry.shardToBounds(0, 0)
        val path = dir.resolve("r.0.0.traces")
        val flat = TraceSerializer.encodeV3(TraceShardState(), bounds)
        Files.write(path, flat)
        val id = UUID.randomUUID()
        val pos = BlockPos(1, 70, 2)
        val note = TraceAnnotation(id, "new head", "pin", 0x35E7FF, pos, pos, GLOBAL_TEAM, 1, UUID.randomUUID())
        val state = TraceShardState().apply { applyPublishedAnnotation(id, note, UUID.randomUUID()) }
        TraceArchive.publish(path, TraceSerializer.encodeV4(state, bounds), state.archiveRevision())
        assertEquals(note, TraceSerializer.read(path).annotationById(id))
        assertArrayEquals(flat, Files.readAllBytes(path))
        Files.delete(path)
        assertEquals(note, TraceSerializer.read(path).annotationById(id))
    }

    @Test fun liveEncoderCannotPublishAnUnreadableFootTrace(@TempDir dir: Path) {
        val bounds = Geometry.shardToBounds(0, 0)
        val path = dir.resolve("r.0.0.traces")
        val sample = FootTrace(UUID.randomUUID(), "minecraft:overworld", BlockPos(1, 70, 2), MovementClass.WALK,
            1f, UUID.randomUUID(), 0, 1, 0, true, UUID.randomUUID(), TraceKind.DEPARTURE)
        val valid = TraceShardState().apply { addFootTrace(sample) }
        val original = TraceSerializer.encodeV4(valid, bounds)
        TraceArchive.publish(path, original, 1)
        for (invalid in listOf(sample.copy(y = 2048.01), sample.copy(facingYaw = Float.NaN), sample.copy(levelKey = "x".repeat(257)))) {
            val proposed = TraceShardState().apply { addFootTrace(invalid) }
            assertThrows(IllegalArgumentException::class.java) { TraceArchive.publish(path, TraceSerializer.encodeV4(proposed, bounds), 2) }
            assertArrayEquals(original, TraceArchive.readLatest(path).payload)
        }
        assertEquals(listOf(sample), TraceSerializer.read(path).footTracesSnapshot())
    }

    @Test fun v4AnnotationEchoAndDeleteReceiptRemainAtomic(@TempDir dir: Path) {
        val id = UUID.randomUUID()
        val request = UUID.randomUUID()
        val input = byteArrayOf(2, 3, 4)
        val pos = BlockPos(3, 75, 9)
        val note = TraceAnnotation(id, "Here", "pin", 0x35E7FF, pos, pos, GLOBAL_TEAM, 1, UUID.randomUUID(), input)
        input[0] = 77
        assertEquals(2, note.encodedEcho!![0].toInt())
        note.encodedEcho!![0] = 99
        assertEquals(2, note.encodedEcho!![0].toInt())
        assertEquals(note, note.copy(encodedEcho = byteArrayOf(2, 3, 4)))

        val state = TraceShardState()
        state.applyPublishedAnnotation(id, note, UUID.randomUUID())
        val path = dir.resolve("r.0.0.traces")
        val bytes = TraceSerializer.encodeV4(state, Geometry.shardToBounds(0, 0))
        assertTrue(TraceArchive.publish(path, bytes, state.archiveRevision()))
        val restored = assertInstanceOf(ShardRead.Present::class.java, LiveShardReader.read(path)).value as TraceShardState
        assertEquals(note, restored.annotationById(id))
        restored.applyPublishedAnnotation(id, null, request)
        assertTrue(TraceArchive.publish(path, TraceSerializer.encodeV4(restored, Geometry.shardToBounds(0, 0)), restored.archiveRevision()))
        val deleted = assertInstanceOf(ShardRead.Present::class.java, LiveShardReader.read(path)).value as TraceShardState
        assertNull(deleted.annotationById(id))
        assertEquals(request, deleted.noteReceipts[id], "absence alone cannot reconcile a deletion")
    }

    @Test fun backupOnlyRecoversAndBadOrUnsupportedDataAreNeverAbsent(@TempDir dir: Path) {
        val path = dir.resolve("r.0.0.traces")
        assertEquals(ShardRead.Absent, LiveShardReader.read(path))
        val state = TraceShardState().apply { markDirty() }
        assertTrue(TraceArchive.publish(path, TraceSerializer.encodeV4(state, Geometry.shardToBounds(0, 0)), state.archiveRevision()))
        state.markDirty()
        assertTrue(TraceArchive.publish(path, TraceSerializer.encodeV4(state, Geometry.shardToBounds(0, 0)), state.archiveRevision()))
        Files.delete(path.resolveSibling("${path.fileName}.manifest"))
        assertTrue(LiveShardReader.read(path) is ShardRead.Present)
        assertTrue(Files.exists(path.resolveSibling("${path.fileName}.manifest")))

        val legacyPath = dir.resolve("r.1.0.traces")
        assertTrue(TraceArchive.publish(legacyPath, TraceSerializer.encodeV3(state, Geometry.shardToBounds(1, 0)), state.archiveRevision()))
        assertTrue(LiveShardReader.read(legacyPath) is ShardRead.Unsupported)
        val corruptPath = dir.resolve("r.2.0.traces")
        Files.write(corruptPath.resolveSibling("${corruptPath.fileName}.manifest"), byteArrayOf(1, 2, 3))
        assertTrue(LiveShardReader.read(corruptPath) is ShardRead.Corrupt)
    }
}
