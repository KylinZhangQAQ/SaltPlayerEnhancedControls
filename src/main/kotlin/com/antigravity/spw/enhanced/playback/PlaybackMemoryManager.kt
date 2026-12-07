package com.antigravity.spw.enhanced.playback

import com.antigravity.spw.enhanced.config.PlaybackMemoryConfig
import com.antigravity.spw.enhanced.logger.PluginLogger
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

    private var currentTrack: TrackFingerprint? = null
    private var currentTrackPath: String = ""
    private var currentPositionMs: Long = 0L
    private var lastSavedPositionMs: Long = -1L
    private var lastSaveAtMs: Long = 0L
    private var isPlaying: Boolean = false

    fun start() = synchronized(lock) {
        store = loadStore()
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

        // 切歌前先保存上一首进度（前提：不在启动恢复覆盖窗口内）
        if (cfg.enabled && prev != null && startupCompleted) {
            persistCurrentLocked(reason = "track_switch", finished = false)
        }

        currentTrack = incoming
        currentTrackPath = path
        currentPositionMs = 0L
        lastSavedPositionMs = -1L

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
        }
    }

    fun onPositionUpdated(positionMs: Long) = synchronized(lock) {
        val cfg = configProvider()
        if (!cfg.enabled) return@synchronized

        val safePos = positionMs.coerceAtLeast(0L)
        currentPositionMs = safePos

        if (!startupCompleted) {
            tryStartupRestoreIfReadyLocked()
            // 尚未完成启动恢复前，避免初始化的 0ms 进度覆盖磁盘记录
            if (!startupCompleted) return@synchronized
        }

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
        if (wasPlaying && !playing && startupCompleted) {
            persistCurrentLocked(reason = "pause", finished = false)
        }
    }

    fun onUserSeek(positionMs: Long) = synchronized(lock) {
        currentPositionMs = positionMs.coerceAtLeast(0L)
        // 如果用户在恢复前手动拖动进度条，则取消启动自动恢复，尊重用户操作
        val pending = pendingStartupRestore
        if (!startupCompleted && pending != null && abs(positionMs - pending.positionMs) > 1500L && positionMs > 1000L) {
            logger.info(TAG, "检测到用户手动跳转至 ${positionMs}ms，取消启动自动恢复。")
            pendingStartupRestore = null
            startupCompleted = true
        }
    }

    fun onTrackEnded() = synchronized(lock) {
        val cfg = configProvider()
        if (!cfg.enabled) return@synchronized
        if (startupCompleted && currentTrack != null) {
            persistCurrentLocked(reason = "ended", finished = true)
        }
    }

    fun stop() = synchronized(lock) {
        val cfg = configProvider()
        if (cfg.enabled && startupCompleted && currentTrack != null) {
            persistCurrentLocked(reason = "plugin_stop", finished = false)
        }
        pendingStartupRestore = null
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
        if (savedPos < minRestoreMs) {
            logger.info(TAG, "保存进度 ${savedPos}ms 小于最小恢复位置 ${minRestoreMs}ms，跳过恢复。")
            pendingStartupRestore = null
            startupCompleted = true
            return
        }
        if (duration > 0L && savedPos >= duration) {
            logger.warn(TAG, "数据校验失败：保存进度 ${savedPos}ms >= 歌曲时长 ${duration}ms，跳过恢复。")
            pendingStartupRestore = null
            startupCompleted = true
            return
        }
        if (cfg.restartAfterFinished && duration > 0L && (duration - savedPos) <= NEAR_END_THRESHOLD_MS) {
            logger.info(TAG, "剩余时长不足 ${NEAR_END_THRESHOLD_MS}ms（pos=${savedPos}ms, dur=${duration}ms），按配置从头播放。")
            pendingStartupRestore = null
            startupCompleted = true
            return
        }

        // 仅执行一次 Seek
        pendingStartupRestore = null
        startupCompleted = true
        restoredTrackKey = key

        try {
            logger.info(TAG, "恢复播放进度: title='${track.title}', seekTo=${savedPos}ms")
            seekExecutor(savedPos)
            currentPositionMs = savedPos
            lastSavedPositionMs = savedPos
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
        private const val MAX_HISTORY_ENTRIES = 50
    }
}
