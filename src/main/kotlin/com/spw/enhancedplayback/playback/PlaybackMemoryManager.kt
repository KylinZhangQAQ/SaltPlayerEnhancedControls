package com.spw.enhancedplayback.playback

import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.logger.PluginLogger
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.math.abs

@Serializable
data class TrackFingerprint(
    val trackId: String = "",
    val pathHash: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val fileSize: Long = -1L
) {
    fun isIdentifiable(): Boolean = trackId.isNotBlank() || pathHash.isNotBlank() || title.isNotBlank()

    fun matches(other: TrackFingerprint): Boolean {
        if (!isIdentifiable() || !other.isIdentifiable()) return false
        // 优先使用路径哈希匹配（含文件大小变更校验）
        if (pathHash.isNotBlank() && other.pathHash.isNotBlank()) {
            if (pathHash != other.pathHash) return false
            if (fileSize > 0L && other.fileSize > 0L && fileSize != other.fileSize) return false
            if (durationMs > 0L && other.durationMs > 0L && abs(durationMs - other.durationMs) > 2000L) return false
            return true
        }
        // 其次使用曲库 ID 匹配
        if (trackId.isNotBlank() && other.trackId.isNotBlank()) {
            return trackId == other.trackId
        }
        // 最后使用标题 + 歌手 + 时长回退匹配
        return title.isNotBlank() &&
            title == other.title &&
            artist == other.artist &&
            (durationMs <= 0L || other.durationMs <= 0L || abs(durationMs - other.durationMs) <= 2000L)
    }

    companion object {
        fun fromTrack(
            trackId: String,
            path: String,
            title: String,
            artist: String,
            album: String,
            durationMs: Long
        ): TrackFingerprint {
            val normalizedPath = path.trim().lowercase()
            val pathHash = if (normalizedPath.isNotEmpty()) PluginLogger.sha256Short(normalizedPath) else ""
            val fileSize = if (path.isNotBlank()) {
                runCatching {
                    val p = Path.of(path)
                    if (Files.isRegularFile(p)) Files.size(p) else -1L
                }.getOrDefault(-1L)
            } else {
                -1L
            }
            return TrackFingerprint(
                trackId = trackId.trim(),
                pathHash = pathHash,
                title = title.trim(),
                artist = artist.trim(),
                album = album.trim(),
                durationMs = durationMs.coerceAtLeast(0L),
                fileSize = fileSize
            )
        }
    }
}

@Serializable
data class SavedPlaybackRecord(
    val track: TrackFingerprint,
    val positionMs: Long,
    val finished: Boolean = false,
    val savedAtEpochMs: Long = 0L
)

@Serializable
data class PlaybackMemoryStore(
    val schemaVersion: Int = 1,
    val lastTrack: SavedPlaybackRecord? = null,
    val history: Map<String, SavedPlaybackRecord> = emptyMap()
)

/**
 * 功能一：播放进度记忆管理器。
 * - 独立开关与配置
 * - 定时保存（非每秒写盘）、切歌保存、暂停保存、停用保存
 * - 启动恢复保护窗口，防止播放器初始化 0ms 回调覆盖已保存进度
 * - 严格有效性校验与单次 Seek 恢复
 */
class PlaybackMemoryManager(
    private val stateFile: Path,
    private val logger: PluginLogger,
    private val configProvider: () -> PlaybackMemoryConfig,
    private val seekExecutor: (Long) -> Unit,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val fileExistsChecker: (String) -> Boolean = { path ->
        path.isBlank() || runCatching { Files.isRegularFile(Path.of(path)) }.getOrDefault(false)
    }
) {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()
    private var store: PlaybackMemoryStore = PlaybackMemoryStore()
    private var pendingStartupRestore: SavedPlaybackRecord? = null
    private var startupCompleted: Boolean = false
    private var restoredTrackKey: String? = null

    // 启动恢复保护态：恢复非零进度后，在收到真实播放推进、非零有效位置或用户主动 Seek 之前，
    // 忽略宿主初始化阶段发来的不可信 0ms 回调，并在首次 Seek 落空时允许 onPlayerReady() 幂等补偿一次。
    private var awaitingRestoreConfirmation: Boolean = false
    private var restoredTargetPositionMs: Long = 0L
    private var compensationAttempted: Boolean = false
    private var playerObservedPositionMs: Long = -1L

    private var currentTrack: TrackFingerprint? = null
    private var currentTrackPath: String = ""
    private var currentPositionMs: Long = 0L
    private var lastSavedPositionMs: Long = -1L
    private var lastSaveAtMs: Long = 0L
    private var isPlaying: Boolean = false

    fun start() = synchronized(lock) {
        store = loadStore()
        awaitingRestoreConfirmation = false
        restoredTargetPositionMs = 0L
        compensationAttempted = false
        playerObservedPositionMs = -1L
        restoredTrackKey = null
        val cfg = configProvider()
        val last = store.lastTrack
        if (cfg.enabled && cfg.restoreOnStartup && last != null) {
            pendingStartupRestore = last
            startupCompleted = false
            logger.info(
                TAG,
                "启动加载上次播放记录: title='${last.track.title}', pos=${last.positionMs}ms, finished=${last.finished}"
            )
        } else {
            pendingStartupRestore = null
            startupCompleted = true
            logger.info(TAG, "播放进度记忆已初始化 (enabled=${cfg.enabled}, restoreOnStartup=${cfg.restoreOnStartup})")
        }
    }

    fun onTrackChanged(
        trackId: String,
        path: String,
        title: String,
        artist: String,
        album: String,
        durationMs: Long
    ) = synchronized(lock) {
        val cfg = configProvider()
        val incoming = TrackFingerprint.fromTrack(trackId, path, title, artist, album, durationMs)
        if (!incoming.isIdentifiable()) {
            logger.warn(TAG, "无法识别当前歌曲，跳过进度记忆更新。")
            return@synchronized
        }

        val prev = currentTrack
        if (prev != null && prev.matches(incoming)) {
            // 同一首歌元数据补齐（如 duration 晚到），仅更新指纹，不重复触发切歌
            currentTrack = incoming
            if (path.isNotBlank()) currentTrackPath = path
            tryStartupRestoreIfReadyLocked()
            return@synchronized
        }

        // 切歌前先保存上一首进度（前提：不在启动恢复覆盖窗口且不处于未确认恢复保护态）
        if (cfg.enabled && prev != null && startupCompleted && !awaitingRestoreConfirmation) {
            persistCurrentLocked(reason = "track_switch", finished = false)
        }

        // 切歌立即清理上一首的恢复保护态，避免新歌曲继承旧歌曲恢复目标
        clearRestoreGuardLocked()
        currentTrack = incoming
        currentTrackPath = path
        currentPositionMs = 0L
        lastSavedPositionMs = -1L
        playerObservedPositionMs = -1L

        logger.info(
            TAG,
            "识别当前歌曲: title='${incoming.title}', artist='${incoming.artist}', " +
                "duration=${incoming.durationMs}ms, file=${PluginLogger.sanitizePath(path)}"
        )

        if (!startupCompleted) {
            tryStartupRestoreIfReadyLocked()
        }
    }

    fun onPlayerReady() = synchronized(lock) {
        if (!startupCompleted) {
            tryStartupRestoreIfReadyLocked()
            return@synchronized
        }
        // 首次 Seek 可能在音频引擎尚未就绪时被宿主忽略：就绪后幂等补偿一次，绝不重复跳转
        val track = currentTrack ?: return@synchronized
        val targetPos = restoredTargetPositionMs
        if (awaitingRestoreConfirmation &&
            !compensationAttempted &&
            targetPos > 0L &&
            restoredTrackKey == trackKeyOf(track) &&
            playerObservedPositionMs in 0L..STARTUP_ZERO_TOLERANCE_MS
        ) {
            compensationAttempted = true
            try {
                logger.info(TAG, "播放器就绪后补偿恢复播放进度: title='${track.title}', seekTo=${targetPos}ms")
                seekExecutor(targetPos)
                currentPositionMs = targetPos
                lastSavedPositionMs = targetPos
                lastSaveAtMs = clockMs()
            } catch (t: Throwable) {
                logger.error(TAG, "播放器就绪补偿恢复失败 (seekTo=${targetPos}ms)", t)
            }
        }
    }

    fun onPositionUpdated(positionMs: Long) = synchronized(lock) {
        val cfg = configProvider()
        if (!cfg.enabled) return@synchronized

        val safePos = positionMs.coerceAtLeast(0L)
        playerObservedPositionMs = safePos

        if (!startupCompleted) {
            tryStartupRestoreIfReadyLocked()
            // 尚未完成启动恢复前，避免初始化的 0ms 进度覆盖磁盘记录
            if (!startupCompleted) return@synchronized
        }

        // 启动恢复保护窗口：恢复非零进度后，若宿主仍回调 0ms（尚未就绪或处于初始暂停态），
        // 绝不用 0ms 覆盖已保存的非零进度；一旦出现有效非零位置则自然退出保护态。
        if (awaitingRestoreConfirmation) {
            if (safePos <= STARTUP_ZERO_TOLERANCE_MS) {
                return@synchronized
            }
            clearRestoreGuardLocked()
        }

        currentPositionMs = safePos

        if (!cfg.autoSave) return@synchronized
        val now = clockMs()
        val intervalMs = cfg.saveIntervalSeconds * 1000L
        if (now - lastSaveAtMs >= intervalMs && abs(safePos - lastSavedPositionMs) >= 1000L) {
            persistCurrentLocked(reason = "periodic", finished = false)
        }
    }

    fun onIsPlayingChanged(playing: Boolean) = synchronized(lock) {
        val wasPlaying = isPlaying
        isPlaying = playing
        val cfg = configProvider()
        if (!cfg.enabled) return@synchronized
        if (wasPlaying && !playing && startupCompleted && !awaitingRestoreConfirmation) {
            persistCurrentLocked(reason = "pause", finished = false)
        }
    }

    fun onUserSeek(positionMs: Long) = synchronized(lock) {
        val safePos = positionMs.coerceAtLeast(0L)
        playerObservedPositionMs = safePos
        val cfg = configProvider()

        // 1. 若在启动自动恢复尚未执行前用户主动拖动，则取消自动恢复并尊重用户选择
        val pending = pendingStartupRestore
        if (!startupCompleted && pending != null) {
            val isEchoOfPending = abs(safePos - pending.positionMs) <= 1500L && safePos > 0L
            if (!isEchoOfPending) {
                logger.info(TAG, "检测到用户手动跳转至 ${safePos}ms，取消启动自动恢复。")
                pendingStartupRestore = null
                startupCompleted = true
                clearRestoreGuardLocked()
            }
        }

        // 2. 若正处于启动恢复保护期，区分「插件自身 seekTo 的回声」与「用户主动拖动（含拖回 0ms）」
        if (awaitingRestoreConfirmation) {
            val isEchoOfRestore = restoredTargetPositionMs > 0L && abs(safePos - restoredTargetPositionMs) <= 1500L
            clearRestoreGuardLocked()
            if (isEchoOfRestore) {
                currentPositionMs = safePos
                return@synchronized
            }
        }

        currentPositionMs = safePos
        // 用户主动拖动进度条（包括暂停态拖回 0ms）时立即持久化，确保 0ms 与任意目标位置可靠保存
        if (cfg.enabled && startupCompleted && currentTrack != null && abs(safePos - lastSavedPositionMs) >= 1000L) {
            persistCurrentLocked(reason = "user_seek", finished = false)
        }
    }

    fun onTrackEnded() = synchronized(lock) {
        val cfg = configProvider()
        if (!cfg.enabled) return@synchronized
        clearRestoreGuardLocked()
        if (startupCompleted && currentTrack != null) {
            persistCurrentLocked(reason = "ended", finished = true)
        }
    }

    fun stop() = synchronized(lock) {
        val cfg = configProvider()
        // 启动后未发生真实播放/确认即关闭或自动重启时，磁盘已保留原始有效记录，避免无意义覆盖
        if (cfg.enabled && startupCompleted && !awaitingRestoreConfirmation && currentTrack != null) {
            persistCurrentLocked(reason = "plugin_stop", finished = false)
        }
        pendingStartupRestore = null
    }

    private fun clearRestoreGuardLocked() {
        awaitingRestoreConfirmation = false
        restoredTargetPositionMs = 0L
        compensationAttempted = false
    }

    private fun tryStartupRestoreIfReadyLocked() {
        val pending = pendingStartupRestore ?: run {
            startupCompleted = true
            return
        }
        val cfg = configProvider()
        if (!cfg.enabled || !cfg.restoreOnStartup) {
            pendingStartupRestore = null
            startupCompleted = true
            return
        }

        val track = currentTrack ?: return
        val key = trackKeyOf(track)
        if (restoredTrackKey == key) {
            pendingStartupRestore = null
            startupCompleted = true
            return
        }

        // 检查歌曲是否与上次记录一致
        if (!pending.track.matches(track)) {
            logger.info(
                TAG,
                "启动歌曲与上次记录不一致，跳过恢复 (saved='${pending.track.title}', current='${track.title}')"
            )
            pendingStartupRestore = null
            startupCompleted = true
            return
        }

        // 检查音频文件是否存在（本地文件路径）
        if (currentTrackPath.isNotBlank() && !fileExistsChecker(currentTrackPath)) {
            logger.warn(TAG, "歌曲文件不存在或不可读，安全跳过恢复: ${PluginLogger.sanitizePath(currentTrackPath)}")
            pendingStartupRestore = null
            startupCompleted = true
            return
        }

        // 有效性校验
        val savedPos = pending.positionMs
        val duration = if (track.durationMs > 0L) track.durationMs else pending.track.durationMs
        val minRestoreMs = cfg.minRestorePositionSeconds * 1000L

        if (cfg.restartAfterFinished && pending.finished) {
            logger.info(TAG, "上次记录已播放完毕，按配置从头播放。")
            pendingStartupRestore = null
            startupCompleted = true
            return
        }
        if (savedPos <= 0L || savedPos < minRestoreMs) {
            logger.info(TAG, "保存进度 ${savedPos}ms 小于有效恢复阈值 (${minRestoreMs}ms)，跳过恢复。")
            pendingStartupRestore = null
            startupCompleted = true
            clearRestoreGuardLocked()
            return
        }
        if (duration > 0L && savedPos >= duration) {
            logger.warn(TAG, "数据校验失败：保存进度 ${savedPos}ms >= 歌曲时长 ${duration}ms，跳过恢复。")
            pendingStartupRestore = null
            startupCompleted = true
            clearRestoreGuardLocked()
            return
        }
        if (cfg.restartAfterFinished && duration > 0L && (duration - savedPos) <= NEAR_END_THRESHOLD_MS) {
            logger.info(TAG, "剩余时长不足 ${NEAR_END_THRESHOLD_MS}ms（pos=${savedPos}ms, dur=${duration}ms），按配置从头播放。")
            pendingStartupRestore = null
            startupCompleted = true
            clearRestoreGuardLocked()
            return
        }

        // 仅执行一次 Seek，并开启启动恢复保护期 + 初始化 lastSaveAtMs，防止随后的 0ms 回调反向覆盖磁盘
        pendingStartupRestore = null
        startupCompleted = true
        restoredTrackKey = key
        awaitingRestoreConfirmation = true
        restoredTargetPositionMs = savedPos
        compensationAttempted = false
        playerObservedPositionMs = -1L

        try {
            logger.info(TAG, "恢复播放进度: title='${track.title}', seekTo=${savedPos}ms")
            seekExecutor(savedPos)
            currentPositionMs = savedPos
            lastSavedPositionMs = savedPos
            lastSaveAtMs = clockMs()
        } catch (t: Throwable) {
            logger.error(TAG, "执行播放进度恢复失败 (seekTo=${savedPos}ms)", t)
        }
    }

    private fun persistCurrentLocked(reason: String, finished: Boolean) {
        val track = currentTrack ?: return
        if (!track.isIdentifiable()) return
        val cfg = configProvider()
        val duration = track.durationMs
        val effectiveFinished = finished ||
            (cfg.restartAfterFinished && duration > 0L && currentPositionMs > 0L && (duration - currentPositionMs) <= NEAR_END_THRESHOLD_MS)
        val posToSave = if (effectiveFinished) 0L else currentPositionMs.coerceAtLeast(0L)

        val record = SavedPlaybackRecord(
            track = track,
            positionMs = posToSave,
            finished = effectiveFinished,
            savedAtEpochMs = clockMs()
        )
        val key = trackKeyOf(track)
        val updatedHistory = LinkedHashMap<String, SavedPlaybackRecord>(store.history)
        updatedHistory.remove(key)
        updatedHistory[key] = record
        while (updatedHistory.size > MAX_HISTORY_ENTRIES) {
            val oldest = updatedHistory.keys.firstOrNull() ?: break
            updatedHistory.remove(oldest)
        }

        store = PlaybackMemoryStore(
            schemaVersion = 1,
            lastTrack = record,
            history = updatedHistory
        )
        lastSavedPositionMs = posToSave
        lastSaveAtMs = clockMs()

        saveStore(store, reason)
    }

    private fun loadStore(): PlaybackMemoryStore {
        if (!Files.exists(stateFile)) return PlaybackMemoryStore()
        return try {
            val text = Files.readString(stateFile, StandardCharsets.UTF_8)
            json.decodeFromString<PlaybackMemoryStore>(text)
        } catch (t: Throwable) {
            logger.warn(TAG, "读取播放进度记忆文件失败，将使用空状态重置。", t)
            PlaybackMemoryStore()
        }
    }

    private fun saveStore(data: PlaybackMemoryStore, reason: String) {
        try {
            val parent = stateFile.parent
            if (parent != null) Files.createDirectories(parent)
            val tmp = stateFile.resolveSibling("${stateFile.fileName}.tmp")
            val serialized = json.encodeToString(data)
            Files.writeString(tmp, serialized, StandardCharsets.UTF_8)
            Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            logger.debug(
                TAG,
                "保存播放进度成功 (reason=$reason, title='${data.lastTrack?.track?.title}', " +
                    "pos=${data.lastTrack?.positionMs}ms, finished=${data.lastTrack?.finished})"
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            runCatching {
                val tmp = stateFile.resolveSibling("${stateFile.fileName}.tmp")
                Files.move(tmp, stateFile, StandardCopyOption.REPLACE_EXISTING)
            }.onFailure {
                logger.error(TAG, "保存播放进度失败 (reason=$reason)", it)
            }
        } catch (t: Throwable) {
            logger.error(TAG, "保存播放进度失败 (reason=$reason)", t)
        }
    }

    private fun trackKeyOf(track: TrackFingerprint): String = when {
        track.pathHash.isNotBlank() -> "p:${track.pathHash}"
        track.trackId.isNotBlank() -> "id:${track.trackId}"
        else -> "t:${track.title}|${track.artist}"
    }

    companion object {
        private const val TAG = "PlaybackMemory"
        const val NEAR_END_THRESHOLD_MS = 5_000L
        private const val STARTUP_ZERO_TOLERANCE_MS = 500L
        private const val MAX_HISTORY_ENTRIES = 50
    }
}
