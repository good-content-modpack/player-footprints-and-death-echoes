package com.goodcontent.footprintsanddeathechoes.storage

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class TraceArchiveSafetyTest {
    @TempDir lateinit var directory: Path

    private fun shard(x: Int = 0) = directory.resolve("r.$x.0.traces")
    private fun file(suffix: String) = directory.resolve("r.0.0.traces.$suffix")

    @Test fun futureFormatAndUnusablePrimaryCannotPromoteTheBackup() {
        val path = shard()
        TraceArchive.publish(path, byteArrayOf(1), 1)
        TraceArchive.publish(path, byteArrayOf(2), 2)
        val primary = file("manifest")
        val backup = file("manifest.bak")
        val previousBackup = Files.readAllBytes(backup)
        val futureHead = Files.readAllBytes(primary).also { ByteBuffer.wrap(it).putInt(4, 2) }
        Files.write(primary, futureHead)
        assertThrows(TraceArchive.UnsupportedArchiveVersion::class.java) { TraceArchive.readLatest(path) }
        assertThrows(TraceArchive.UnsupportedArchiveVersion::class.java) { TraceArchive.publish(path, byteArrayOf(3), 3) }
        assertArrayEquals(futureHead, Files.readAllBytes(primary))
        assertArrayEquals(previousBackup, Files.readAllBytes(backup))
        assertFalse(Files.exists(file("gap")))

        Files.delete(primary)
        Files.createDirectory(primary)
        assertInstanceOf(ShardRead.Unavailable::class.java, LiveShardReader.read(path))
        assertThrows(IOException::class.java) { TraceArchive.publish(path, byteArrayOf(3), 3) }
        assertTrue(Files.isDirectory(primary))
        assertArrayEquals(previousBackup, Files.readAllBytes(backup))
        assertFalse(Files.exists(file("gap")))
    }

    @Test fun backupRestoreIOFailureLeavesTheVerifiedBackupUntouched() {
        val path = shard()
        TraceArchive.publish(path, byteArrayOf(1), 1)
        TraceArchive.publish(path, byteArrayOf(2), 2)
        val backup = file("manifest.bak")
        val bytes = Files.readAllBytes(backup)
        Files.delete(file("manifest"))
        val blocked = Files.createDirectory(directory.resolve(".r.0.0.traces.gap.tmp"))
        assertThrows(IOException::class.java) { TraceArchive.readLatest(path) }
        assertInstanceOf(ShardRead.Unavailable::class.java, LiveShardReader.read(path))
        assertArrayEquals(bytes, Files.readAllBytes(backup))
        assertFalse(Files.exists(file("manifest")))
        Files.delete(blocked)
        assertArrayEquals(byteArrayOf(1), TraceArchive.readLatest(path).payload)
    }

    @Test fun archiveManifestCannotNameAnotherShardAndOnlyKnownSegmentsArePruned() {
        val path = shard()
        val other = shard(1)
        TraceArchive.publish(other, byteArrayOf(11), 1)
        Files.copy(directory.resolve("r.1.0.traces.manifest"), file("manifest"))
        assertThrows(TraceArchive.CorruptArchive::class.java) { TraceArchive.readLatest(path) }
        assertArrayEquals(byteArrayOf(11), TraceArchive.readLatest(other).payload)
        Files.delete(file("manifest"))
        val manualBackup = file("seg.000000000001.bak")
        Files.write(manualBackup, byteArrayOf(23))
        repeat(3) { TraceArchive.publish(path, byteArrayOf(it.toByte()), it.toLong() + 1) }
        assertFalse(Files.exists(file("seg.000000000001")))
        assertTrue(Files.isRegularFile(file("seg.000000000002")))
        assertArrayEquals(byteArrayOf(23), Files.readAllBytes(manualBackup))
        assertArrayEquals(byteArrayOf(11), TraceArchive.readLatest(other).payload)
    }

    @Test fun oversizedSegmentDoesNotTriggerRecoveryOverTheHead() {
        val path = shard()
        TraceArchive.publish(path, byteArrayOf(1), 1)
        TraceArchive.publish(path, byteArrayOf(2), 2)
        val primary = Files.readAllBytes(file("manifest"))
        FileChannel.open(file("seg.000000000002"), StandardOpenOption.WRITE).use {
            it.position((64L shl 20) + 100)
            it.write(ByteBuffer.wrap(byteArrayOf(0)))
        }
        assertThrows(IOException::class.java) { TraceArchive.readLatest(path) }
        assertArrayEquals(primary, Files.readAllBytes(file("manifest")))
        assertFalse(Files.exists(file("gap")))
    }

    @Test fun publishingAfterBackupRecoveryPreservesTheDistinctOrphan() {
        val path = shard()
        TraceArchive.publish(path, byteArrayOf(1), 1)
        TraceArchive.publish(path, byteArrayOf(2), 2)
        val orphan = file("seg.000000000002")
        val bytes = Files.readAllBytes(orphan)
        Files.delete(file("manifest"))
        assertTrue(TraceArchive.publish(path, byteArrayOf(3), 2))
        assertArrayEquals(byteArrayOf(3), TraceArchive.readLatest(path).payload)
        assertArrayEquals(bytes, Files.readAllBytes(orphan))
        assertTrue(Files.isRegularFile(file("seg.000000000003")))
    }
}
