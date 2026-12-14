package com.spw.enhancedplayback

import com.spw.enhancedplayback.storage.LegacyDataDirMigrator
import com.spw.enhancedplayback.storage.MigrationStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LegacyDataDirMigratorTest {

    @TempDir
    lateinit var workshopDataRoot: Path

    private fun legacyDir(): Path = workshopDataRoot.resolve(LegacyDataDirMigrator.LEGACY_DIR_NAME)
    private fun targetDir(): Path = workshopDataRoot.resolve(LegacyDataDirMigrator.CURRENT_DIR_NAME)

    @Test
    fun `scenario A - migrates when only legacy dir exists and removes legacy dir`() {
        val old = legacyDir()
        Files.createDirectories(old.resolve("logs"))
        Files.writeString(old.resolve("config.json"), """{"enabled":true}""", StandardCharsets.UTF_8)
        Files.writeString(old.resolve("playback_memory.json"), """{"pos":12345}""", StandardCharsets.UTF_8)
        Files.writeString(old.resolve("logs/enhanced-playback.log"), "log-line-1", StandardCharsets.UTF_8)

        val report = LegacyDataDirMigrator.migrateIfNeeded(targetDir())

        assertTrue(report.status == MigrationStatus.MIGRATED_ATOMIC || report.status == MigrationStatus.MIGRATED_COPIED)
        assertTrue(report.legacyDeleted)
        assertFalse(Files.exists(old))
        assertTrue(Files.isDirectory(targetDir()))
        assertEquals("""{"enabled":true}""", Files.readString(targetDir().resolve("config.json")))
        assertEquals("""{"pos":12345}""", Files.readString(targetDir().resolve("playback_memory.json")))
        assertEquals("log-line-1", Files.readString(targetDir().resolve("logs/enhanced-playback.log")))
    }

    @Test
    fun `scenario A fallback - cross-volume atomic move failure falls back to copy verify delete`() {
        val old = legacyDir()
        Files.createDirectories(old)
        Files.writeString(old.resolve("config.json"), """{"interval":5}""", StandardCharsets.UTF_8)

        val crossVolumeOps = object : LegacyDataDirMigrator.FileOps by LegacyDataDirMigrator.DefaultFileOps {
            override fun atomicMoveDir(source: Path, target: Path) {
                throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "cross-volume")
            }
        }

        val report = LegacyDataDirMigrator.migrateIfNeeded(targetDir(), fileOps = crossVolumeOps)

        assertEquals(MigrationStatus.MIGRATED_COPIED, report.status)
        assertTrue(report.legacyDeleted)
        assertEquals(1, report.verifiedCount)
        assertFalse(Files.exists(old))
        assertFalse(Files.exists(targetDir().resolve(LegacyDataDirMigrator.STATE_FILE_NAME)))
        assertEquals("""{"interval":5}""", Files.readString(targetDir().resolve("config.json")))
    }

    @Test
    fun `scenario B and repeated runs - only new dir exists is idempotent and never creates legacy dir`() {
        val dst = targetDir()
        Files.createDirectories(dst)
        Files.writeString(dst.resolve("config.json"), """{"v":1}""", StandardCharsets.UTF_8)

        val r1 = LegacyDataDirMigrator.migrateIfNeeded(dst)
        val r2 = LegacyDataDirMigrator.migrateIfNeeded(dst)

        assertEquals(MigrationStatus.NO_OP_NEW_ONLY, r1.status)
        assertEquals(MigrationStatus.NO_OP_NEW_ONLY, r2.status)
        assertFalse(Files.exists(legacyDir()))
        assertEquals("""{"v":1}""", Files.readString(dst.resolve("config.json")))
    }

    @Test
    fun `scenario C - merges both dirs, deduplicates identical files, isolates conflicts without overwriting new`() {
        val old = legacyDir()
        val dst = targetDir()
        Files.createDirectories(old.resolve("logs"))
        Files.createDirectories(dst.resolve("logs"))

        // 1) 同名且内容相同 -> 去重保留一份
        Files.writeString(old.resolve("config.json"), """{"same":true}""", StandardCharsets.UTF_8)
        Files.writeString(dst.resolve("config.json"), """{"same":true}""", StandardCharsets.UTF_8)

        // 2) 同名但内容不同 -> 绝不覆盖新目录，旧文件安全归档至 migrated_conflicts/
        Files.writeString(old.resolve("playback_memory.json"), """{"pos":11111}""", StandardCharsets.UTF_8)
        Files.writeString(dst.resolve("playback_memory.json"), """{"pos":99999}""", StandardCharsets.UTF_8)

        // 3) 仅旧目录存在 -> 迁移至新目录
        Files.writeString(old.resolve("logs/old-only.log"), "legacy-log", StandardCharsets.UTF_8)

        // 4) 仅新目录存在 -> 保留不动
        Files.writeString(dst.resolve("logs/new-only.log"), "new-log", StandardCharsets.UTF_8)

        val report = LegacyDataDirMigrator.migrateIfNeeded(dst)

        assertEquals(MigrationStatus.MERGED_BOTH_EXISTED, report.status)
        assertTrue(report.legacyDeleted)
        assertEquals(1, report.deduplicatedCount)
        assertEquals(1, report.conflictCount)
        assertEquals(3, report.verifiedCount)
        assertFalse(Files.exists(old))
        assertFalse(Files.exists(dst.resolve(LegacyDataDirMigrator.STATE_FILE_NAME)))

        // 新目录原有内容完整保留
        assertEquals("""{"same":true}""", Files.readString(dst.resolve("config.json")))
        assertEquals("""{"pos":99999}""", Files.readString(dst.resolve("playback_memory.json")))
        assertEquals("new-log", Files.readString(dst.resolve("logs/new-only.log")))
        // 旧目录独有文件已迁入
        assertEquals("legacy-log", Files.readString(dst.resolve("logs/old-only.log")))
        // 冲突旧文件已安全归档
        val conflictFile = dst.resolve("migrated_conflicts/playback_memory.legacy.json")
        assertTrue(Files.isRegularFile(conflictFile))
        assertEquals("""{"pos":11111}""", Files.readString(conflictFile))
    }

    @Test
    fun `scenario D - neither dir exists initializes new dir without creating legacy`() {
        val report = LegacyDataDirMigrator.migrateIfNeeded(targetDir())

        assertEquals(MigrationStatus.INITIALIZED_FRESH, report.status)
        assertTrue(Files.isDirectory(targetDir()))
        assertFalse(Files.exists(legacyDir()))
    }

    @Test
    fun `scenario G - empty legacy dir is cleaned and new dir exists`() {
        Files.createDirectories(legacyDir().resolve("empty_sub"))

        val report = LegacyDataDirMigrator.migrateIfNeeded(targetDir())

        assertEquals(MigrationStatus.CLEANED_EMPTY_LEGACY, report.status)
        assertTrue(report.legacyDeleted)
        assertTrue(Files.isDirectory(targetDir()))
        assertFalse(Files.exists(legacyDir()))
    }

    @Test
    fun `scenario E - recovers cleanly after interrupted migration`() {
        val old = legacyDir()
        val dst = targetDir()
        Files.createDirectories(old)
        Files.createDirectories(dst)

        // 模拟上次迁移复制到一半时崩溃：存在状态标记文件 + 已复制 1 个文件 + 另有 1 个文件尚未复制
        Files.writeString(old.resolve("a.json"), "content-a", StandardCharsets.UTF_8)
        Files.writeString(old.resolve("b.json"), "content-b", StandardCharsets.UTF_8)
        Files.writeString(dst.resolve("a.json"), "content-a", StandardCharsets.UTF_8)
        Files.writeString(dst.resolve(LegacyDataDirMigrator.STATE_FILE_NAME), "IN_PROGRESS\n", StandardCharsets.UTF_8)

        val report = LegacyDataDirMigrator.migrateIfNeeded(dst)

        assertEquals(MigrationStatus.MERGED_BOTH_EXISTED, report.status)
        assertTrue(report.resumedFromIncomplete)
        assertTrue(report.legacyDeleted)
        assertFalse(Files.exists(old))
        assertFalse(Files.exists(dst.resolve(LegacyDataDirMigrator.STATE_FILE_NAME)))
        assertEquals("content-a", Files.readString(dst.resolve("a.json")))
        assertEquals("content-b", Files.readString(dst.resolve("b.json")))
    }

    @Test
    fun `scenario F - copy failure preserves legacy dir and data intact`() {
        val old = legacyDir()
        val dst = targetDir()
        Files.createDirectories(old)
        Files.createDirectories(dst)
        Files.writeString(old.resolve("config.json"), "precious-data", StandardCharsets.UTF_8)

        val failingCopyOps = object : LegacyDataDirMigrator.FileOps by LegacyDataDirMigrator.DefaultFileOps {
            override fun copyFileAtomically(source: Path, target: Path) {
                throw IOException("Simulated disk full")
            }
        }

        val report = LegacyDataDirMigrator.migrateIfNeeded(dst, fileOps = failingCopyOps)

        assertEquals(MigrationStatus.FAILED_LEGACY_PRESERVED, report.status)
        assertFalse(report.legacyDeleted)
        assertTrue(Files.exists(old))
        assertEquals("precious-data", Files.readString(old.resolve("config.json")))
    }

    @Test
    fun `scenario F - target permission denied preserves legacy dir intact`() {
        val old = legacyDir()
        Files.createDirectories(old)
        Files.writeString(old.resolve("config.json"), "user-config", StandardCharsets.UTF_8)

        val deniedOps = object : LegacyDataDirMigrator.FileOps by LegacyDataDirMigrator.DefaultFileOps {
            override fun atomicMoveDir(source: Path, target: Path) {
                throw AccessDeniedException(target.toString())
            }

            override fun writeStateFile(stateFile: Path, content: String) {
                throw AccessDeniedException(stateFile.toString())
            }
        }

        val report = LegacyDataDirMigrator.migrateIfNeeded(targetDir(), fileOps = deniedOps)

        assertEquals(MigrationStatus.FAILED_LEGACY_PRESERVED, report.status)
        assertFalse(report.legacyDeleted)
        assertTrue(Files.exists(old))
        assertEquals("user-config", Files.readString(old.resolve("config.json")))
    }

    @Test
    fun `migrates multi-level nested directories and large binary file with full sha256 verification`() {
        val old = legacyDir()
        val deepDir = old.resolve("logs/2026/12/archive")
        Files.createDirectories(deepDir)
        Files.writeString(deepDir.resolve("deep.log"), "nested-content", StandardCharsets.UTF_8)

        // 3MB 大文件测试
        val largeBytes = ByteArray(3 * 1024 * 1024) { (it * 31 and 0xFF).toByte() }
        Files.write(old.resolve("large_cache.bin"), largeBytes)

        val crossVolumeOps = object : LegacyDataDirMigrator.FileOps by LegacyDataDirMigrator.DefaultFileOps {
            override fun atomicMoveDir(source: Path, target: Path) {
                throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "force copy path")
            }
        }

        val report = LegacyDataDirMigrator.migrateIfNeeded(targetDir(), fileOps = crossVolumeOps)

        assertEquals(MigrationStatus.MIGRATED_COPIED, report.status)
        assertTrue(report.legacyDeleted)
        assertEquals(2, report.verifiedCount)
        assertFalse(Files.exists(old))
        assertEquals("nested-content", Files.readString(targetDir().resolve("logs/2026/12/archive/deep.log")))
        assertContentEquals(largeBytes, Files.readAllBytes(targetDir().resolve("large_cache.bin")))
    }

    @Test
    fun `partial cleanup failure retries cleanly on next start without duplicating data`() {
        val old = legacyDir()
        val dst = targetDir()
        Files.createDirectories(old)
        Files.createDirectories(dst)
        Files.writeString(old.resolve("playback_memory.json"), """{"pos":5555}""", StandardCharsets.UTF_8)

        val lockedDeleteOps = object : LegacyDataDirMigrator.FileOps by LegacyDataDirMigrator.DefaultFileOps {
            override fun deleteTree(root: Path) {
                throw IOException("File in use")
            }
        }

        // 第 1 次启动：复制与校验成功，但删除旧目录失败 -> PARTIAL_CLEANUP_PENDING
        val r1 = LegacyDataDirMigrator.migrateIfNeeded(dst, fileOps = lockedDeleteOps)
        assertEquals(MigrationStatus.PARTIAL_CLEANUP_PENDING, r1.status)
        assertFalse(r1.legacyDeleted)
        assertEquals("""{"pos":5555}""", Files.readString(dst.resolve("playback_memory.json")))

        // 第 2 次启动：占用解除后自动续迁并完成旧目录清理
        val r2 = LegacyDataDirMigrator.migrateIfNeeded(dst)
        assertEquals(MigrationStatus.MERGED_BOTH_EXISTED, r2.status)
        assertTrue(r2.resumedFromIncomplete)
        assertTrue(r2.legacyDeleted)
        assertFalse(Files.exists(old))
        assertEquals("""{"pos":5555}""", Files.readString(dst.resolve("playback_memory.json")))
    }
}
