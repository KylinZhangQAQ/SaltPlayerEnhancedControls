package com.spw.enhancedplayback.storage

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Comparator

enum class MigrationStatus {
    NO_OP_NEW_ONLY,
    INITIALIZED_FRESH,
    CLEANED_EMPTY_LEGACY,
    MIGRATED_ATOMIC,
    MIGRATED_COPIED,
    MERGED_BOTH_EXISTED,
    PARTIAL_CLEANUP_PENDING,
    FAILED_LEGACY_PRESERVED
}

data class MigrationReport(
    val status: MigrationStatus,
    val resumedFromIncomplete: Boolean = false,
    val totalSourceFiles: Int = 0,
    val copiedCount: Int = 0,
    val deduplicatedCount: Int = 0,
    val conflictCount: Int = 0,
    val conflictFiles: List<String> = emptyList(),
    val verifiedCount: Int = 0,
    val legacyDeleted: Boolean = false,
    val errorMessage: String? = null
) {
    fun toLogSummary(): String = buildString {
        append("数据目录迁移结果: status=$status")
        if (resumedFromIncomplete) append(", resumed=true")
        if (totalSourceFiles > 0 || conflictCount > 0) {
            append(", sourceFiles=$totalSourceFiles, copied=$copiedCount, deduplicated=$deduplicatedCount")
            append(", conflicts=$conflictCount, verified=$verifiedCount, legacyDeleted=$legacyDeleted")
        }
        if (conflictFiles.isNotEmpty()) {
            append(", conflictArchived=${conflictFiles.joinToString(",")}")
        }
        if (!errorMessage.isNullOrBlank()) {
            append(", error=$errorMessage")
        }
    }
}

/**
 * 旧版数据目录自动迁移器（兼容早期插件 ID `com.antigravity.spw.enhancedplayback`）。
 *
 * 设计原则（数据安全优先）：
 * 1. 仅在插件启动最早期、任何配置与持久化数据读取之前同步执行；
 * 2. 幂等且可恢复：迁移期间在新目录写入 `.migration_state.tmp` 状态标记，异常中断后下次启动自动续迁；
 * 3. 新旧共存时绝不覆盖新目录已有不同内容文件：同哈希去重、异哈希将旧文件确定性归档至 `migrated_conflicts/`；
 * 4. 严格执行「复制 → 全量 SHA-256 + 字节数 + 数量校验 → 清理旧目录」流程，校验未通过绝不删除旧目录。
 */
object LegacyDataDirMigrator {

    // 仅作为历史旧版数据目录的迁移来源标识保留
    const val LEGACY_DIR_NAME = "com.antigravity.spw.enhancedplayback"
    const val CURRENT_DIR_NAME = "com.spw.enhancedplayback"
    const val STATE_FILE_NAME = ".migration_state.tmp"
    const val CONFLICT_DIR_NAME = "migrated_conflicts"

    interface FileOps {
        fun atomicMoveDir(source: Path, target: Path)
        fun copyFileAtomically(source: Path, target: Path)
        fun deleteTree(root: Path)
        fun writeStateFile(stateFile: Path, content: String)
    }

    object DefaultFileOps : FileOps {
        override fun atomicMoveDir(source: Path, target: Path) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        }

        override fun copyFileAtomically(source: Path, target: Path) {
            val parent = target.parent
            if (parent != null) Files.createDirectories(parent)
            val tmp = target.resolveSibling("${target.fileName}.migtmp")
            try {
                Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING)
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(tmp) }
                throw t
            }
        }

        override fun deleteTree(root: Path) {
            if (!Files.exists(root)) return
            val paths = Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).toList()
            }
            for (p in paths) {
                Files.deleteIfExists(p)
            }
        }

        override fun writeStateFile(stateFile: Path, content: String) {
            val parent = stateFile.parent
            if (parent != null) Files.createDirectories(parent)
            Files.writeString(stateFile, content, StandardCharsets.UTF_8)
        }
    }

    private data class VerifiedTarget(
        val destination: Path,
        val expectedSha256: String,
        val expectedSize: Long
    )

    fun migrateIfNeeded(
        targetDataDir: Path,
        legacyDirOverride: Path? = null,
        fileOps: FileOps = DefaultFileOps
    ): MigrationReport {
        val parentDir = targetDataDir.parent
        val legacyDir = legacyDirOverride ?: parentDir?.resolve(LEGACY_DIR_NAME)
        if (legacyDir == null || legacyDir.normalize() == targetDataDir.normalize()) {
            return ensureFreshDir(targetDataDir)
        }

        val stateFile = targetDataDir.resolve(STATE_FILE_NAME)
        val resumed = Files.exists(stateFile)

        // 场景 B（仅新目录存在）与 场景 D（均不存在）
        if (!Files.exists(legacyDir)) {
            if (resumed) runCatching { Files.deleteIfExists(stateFile) }
            return if (Files.exists(targetDataDir)) {
                MigrationReport(status = MigrationStatus.NO_OP_NEW_ONLY, resumedFromIncomplete = resumed)
            } else {
                ensureFreshDir(targetDataDir)
            }
        }

        if (!Files.isDirectory(legacyDir) || !Files.isReadable(legacyDir)) {
            return MigrationReport(
                status = MigrationStatus.FAILED_LEGACY_PRESERVED,
                resumedFromIncomplete = resumed,
                errorMessage = "旧数据目录不可读或非目录，已保留原状等待下次重试"
            )
        }

        // 扫描旧目录全部子目录与普通文件
        val legacySubDirs = mutableListOf<Path>()
        val legacyFiles = mutableListOf<Path>()
        try {
            Files.walk(legacyDir).use { stream ->
                stream.forEach { p ->
                    if (p == legacyDir) return@forEach
                    val rel = legacyDir.relativize(p)
                    if (Files.isDirectory(p)) {
                        legacySubDirs.add(rel)
                    } else if (Files.isRegularFile(p)) {
                        legacyFiles.add(rel)
                    }
                }
            }
        } catch (t: Throwable) {
            return MigrationReport(
                status = MigrationStatus.FAILED_LEGACY_PRESERVED,
                resumedFromIncomplete = resumed,
                errorMessage = "扫描旧数据目录失败: ${t.javaClass.simpleName}: ${t.message}"
            )
        }

        // 场景 G：旧目录为空（不含任何普通文件）
        if (legacyFiles.isEmpty()) {
            return try {
                Files.createDirectories(targetDataDir)
                fileOps.deleteTree(legacyDir)
                val deleted = !Files.exists(legacyDir)
                if (deleted) runCatching { Files.deleteIfExists(stateFile) }
                MigrationReport(
                    status = if (deleted) MigrationStatus.CLEANED_EMPTY_LEGACY else MigrationStatus.PARTIAL_CLEANUP_PENDING,
                    resumedFromIncomplete = resumed,
                    legacyDeleted = deleted,
                    errorMessage = if (deleted) null else "空旧目录未能立即删除，下次启动将继续清理"
                )
            } catch (t: Throwable) {
                MigrationReport(
                    status = MigrationStatus.FAILED_LEGACY_PRESERVED,
                    resumedFromIncomplete = resumed,
                    errorMessage = "清理空旧目录失败: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }

        val targetExistedBefore = Files.exists(targetDataDir)

        // 场景 A：仅旧目录存在 -> 优先尝试原子重命名（零拷贝、同卷 O(1)）
        if (!targetExistedBefore) {
            val atomicMoved = runCatching {
                fileOps.atomicMoveDir(legacyDir, targetDataDir)
                Files.isDirectory(targetDataDir) && !Files.exists(legacyDir)
            }.getOrDefault(false)

            if (atomicMoved) {
                val verified = verifyCopiedCount(targetDataDir, legacyFiles)
                if (verified == legacyFiles.size) {
                    return MigrationReport(
                        status = MigrationStatus.MIGRATED_ATOMIC,
                        resumedFromIncomplete = resumed,
                        totalSourceFiles = legacyFiles.size,
                        copiedCount = legacyFiles.size,
                        verifiedCount = verified,
                        legacyDeleted = true
                    )
                }
            }
        }

        // 场景 C（新旧共存）/ 场景 A 跨卷降级 / 场景 E（中断续迁）：
        // 严格遵循「写入状态标记 → 创建目录结构 → 安全复制/冲突隔离 → 全量 SHA-256 校验 → 删除旧目录 → 清理标记」
        try {
            Files.createDirectories(targetDataDir)
            fileOps.writeStateFile(stateFile, "IN_PROGRESS\nfiles=${legacyFiles.size}\n")
        } catch (t: Throwable) {
            return MigrationReport(
                status = MigrationStatus.FAILED_LEGACY_PRESERVED,
                resumedFromIncomplete = resumed,
                totalSourceFiles = legacyFiles.size,
                errorMessage = "新数据目录不可写，已保留旧目录: ${t.javaClass.simpleName}: ${t.message}"
            )
        }

        val verifiedTargets = ArrayList<VerifiedTarget>(legacyFiles.size)
        val conflictPaths = mutableListOf<String>()
        var copiedCount = 0
        var deduplicatedCount = 0

        try {
            // 1. 先同步全部子目录结构
            for (relDir in legacySubDirs) {
                Files.createDirectories(targetDataDir.resolve(relDir))
            }

            // 2. 逐文件迁移与冲突处理
            for (relFile in legacyFiles) {
                val src = legacyDir.resolve(relFile)
                val dest = targetDataDir.resolve(relFile)
                val srcSize = Files.size(src)
                val srcSha = sha256Hex(src)

                if (!Files.exists(dest)) {
                    fileOps.copyFileAtomically(src, dest)
                    copiedCount++
                    verifiedTargets.add(VerifiedTarget(dest, srcSha, srcSize))
                } else {
                    val destSha = sha256Hex(dest)
                    if (destSha == srcSha) {
                        // 内容完全一致，去重保留新目录一份
                        deduplicatedCount++
                        verifiedTargets.add(VerifiedTarget(dest, srcSha, srcSize))
                    } else {
                        // 内容不同：绝不覆盖新目录文件，旧文件确定性归档至 migrated_conflicts/
                        val conflictDest = resolveConflictTarget(targetDataDir, relFile, srcSha)
                        if (!Files.exists(conflictDest) || sha256Hex(conflictDest) != srcSha) {
                            fileOps.copyFileAtomically(src, conflictDest)
                        }
                        copiedCount++
                        conflictPaths.add(targetDataDir.relativize(conflictDest).toString().replace('\\', '/'))
                        verifiedTargets.add(VerifiedTarget(conflictDest, srcSha, srcSize))
                    }
                }
            }

            // 3. 全量校验：文件存在、字节数一致、SHA-256 一致、数量一致
            var verifiedCount = 0
            for (item in verifiedTargets) {
                if (!Files.isRegularFile(item.destination)) {
                    throw IOException("校验失败：目标文件缺失 (${item.destination.fileName})")
                }
                val actualSize = Files.size(item.destination)
                if (actualSize != item.expectedSize) {
                    throw IOException("校验失败：文件大小不一致 (${item.destination.fileName})")
                }
                val actualSha = sha256Hex(item.destination)
                if (actualSha != item.expectedSha256) {
                    throw IOException("校验失败：文件哈希不一致 (${item.destination.fileName})")
                }
                verifiedCount++
            }
            if (verifiedCount != legacyFiles.size) {
                throw IOException("校验失败：已校验数量 ($verifiedCount) 与源文件数 (${legacyFiles.size}) 不一致")
            }

            // 4. 校验 100% 通过后才清理旧目录
            return try {
                fileOps.deleteTree(legacyDir)
                val deleted = !Files.exists(legacyDir)
                if (deleted) {
                    runCatching { Files.deleteIfExists(stateFile) }
                }
                val finalStatus = when {
                    !deleted -> MigrationStatus.PARTIAL_CLEANUP_PENDING
                    targetExistedBefore -> MigrationStatus.MERGED_BOTH_EXISTED
                    else -> MigrationStatus.MIGRATED_COPIED
                }
                MigrationReport(
                    status = finalStatus,
                    resumedFromIncomplete = resumed,
                    totalSourceFiles = legacyFiles.size,
                    copiedCount = copiedCount,
                    deduplicatedCount = deduplicatedCount,
                    conflictCount = conflictPaths.size,
                    conflictFiles = conflictPaths,
                    verifiedCount = verifiedCount,
                    legacyDeleted = deleted,
                    errorMessage = if (deleted) null else "数据已完整迁移并校验，但旧目录删除受阻，下次启动将继续清理"
                )
            } catch (cleanupError: Throwable) {
                MigrationReport(
                    status = MigrationStatus.PARTIAL_CLEANUP_PENDING,
                    resumedFromIncomplete = resumed,
                    totalSourceFiles = legacyFiles.size,
                    copiedCount = copiedCount,
                    deduplicatedCount = deduplicatedCount,
                    conflictCount = conflictPaths.size,
                    conflictFiles = conflictPaths,
                    verifiedCount = verifiedCount,
                    legacyDeleted = false,
                    errorMessage = "数据已完整校验，但清理旧目录失败（下次启动重试）: ${cleanupError.javaClass.simpleName}: ${cleanupError.message}"
                )
            }
        } catch (t: Throwable) {
            // 任何复制或校验异常：保留 .migration_state.tmp 与旧目录，绝不删除旧数据
            return MigrationReport(
                status = MigrationStatus.FAILED_LEGACY_PRESERVED,
                resumedFromIncomplete = resumed,
                totalSourceFiles = legacyFiles.size,
                copiedCount = copiedCount,
                deduplicatedCount = deduplicatedCount,
                conflictCount = conflictPaths.size,
                conflictFiles = conflictPaths,
                verifiedCount = 0,
                legacyDeleted = false,
                errorMessage = "迁移中止，旧数据已完整保留: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    private fun ensureFreshDir(targetDataDir: Path): MigrationReport {
        return try {
            Files.createDirectories(targetDataDir)
            MigrationReport(status = MigrationStatus.INITIALIZED_FRESH)
        } catch (t: Throwable) {
            MigrationReport(
                status = MigrationStatus.FAILED_LEGACY_PRESERVED,
                errorMessage = "初始化新数据目录失败: ${t.javaClass.simpleName}: ${t.message}"
            )
        }
    }

    private fun verifyCopiedCount(targetDataDir: Path, expectedRelFiles: List<Path>): Int {
        var count = 0
        for (rel in expectedRelFiles) {
            if (Files.isRegularFile(targetDataDir.resolve(rel))) count++
        }
        return count
    }

    internal fun resolveConflictTarget(targetDataDir: Path, relFile: Path, srcSha256: String): Path {
        val conflictRoot = targetDataDir.resolve(CONFLICT_DIR_NAME)
        val rawCandidate = conflictRoot.resolve(appendLegacySuffix(relFile, ".legacy"))
        if (!Files.exists(rawCandidate) || runCatching { sha256Hex(rawCandidate) == srcSha256 }.getOrDefault(false)) {
            return rawCandidate
        }
        return conflictRoot.resolve(appendLegacySuffix(relFile, ".legacy-${srcSha256.take(8)}"))
    }

    private fun appendLegacySuffix(relFile: Path, suffix: String): Path {
        val fileName = relFile.fileName.toString()
        val dot = fileName.lastIndexOf('.')
        val renamed = if (dot > 0) {
            fileName.substring(0, dot) + suffix + fileName.substring(dot)
        } else {
            fileName + suffix
        }
        val parent = relFile.parent
        return if (parent != null) parent.resolve(renamed) else Path.of(renamed)
    }

    internal fun sha256Hex(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
