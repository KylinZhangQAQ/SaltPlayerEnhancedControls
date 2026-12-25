package com.spw.enhancedplayback.playback

import com.spw.enhancedplayback.logger.PluginLogger
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class TrackInfo(
    val id: String = "",
    val path: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L
) {
    val stableKey: String
        get() = when {
            id.isNotBlank() -> "id:$id"
            path.isNotBlank() -> "path:${PluginLogger.sha256Short(path.trim().lowercase())}"
            title.isNotBlank() -> "meta:$title|$artist"
            else -> ""
        }
}

/**
 * 统一播放状态中心：
 * - 汇总官方 PlaybackExtensionPoint 回调与主动查询
 * - 在后台单线程刷新当前歌曲元数据（避免阻塞 UI 线程）
 * - 维护平滑插值播放时钟（暂停时冻结，播放时跟随推进）
 */
class PlaybackStateHub(
    private val logger: PluginLogger,
    private val memoryManager: PlaybackMemoryManager
) : AutoCloseable {

    private val _currentTrack = MutableStateFlow(TrackInfo())
    val currentTrack: StateFlow<TrackInfo> = _currentTrack.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    // 仅在 Seek、切歌或播放态切换时递增，用于暂停态拖动进度条时触发逐字高亮单次同步（不随常规播放高频触发重组）
    private val _timelineSyncVersion = MutableStateFlow(0L)
    val timelineSyncVersion: StateFlow<Long> = _timelineSyncVersion.asStateFlow()

    private val _playerState = MutableStateFlow(PlaybackExtensionPoint.State.Idle)
    val playerState: StateFlow<PlaybackExtensionPoint.State> = _playerState.asStateFlow()

    private val _hostLyricsLine = MutableStateFlow<PlaybackExtensionPoint.LyricsLine?>(null)
    val hostLyricsLine: StateFlow<PlaybackExtensionPoint.LyricsLine?> = _hostLyricsLine.asStateFlow()

    private val _hostLyricsLines = MutableStateFlow<List<PlaybackExtensionPoint.LyricsLine>>(emptyList())
    val hostLyricsLines: StateFlow<List<PlaybackExtensionPoint.LyricsLine>> = _hostLyricsLines.asStateFlow()

    @Volatile
    private var anchorPositionMs: Long = 0L

    @Volatile
    private var anchorRealtimeNanos: Long = System.nanoTime()

    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "spw-enhanced-playback-io").apply { isDaemon = true }
    }

    fun start() {
        memoryManager.start()
        ioExecutor.execute {
            refreshInitialState()
        }
        // 轻量级周期校验，防止偶发漏掉换曲回调
        ioExecutor.scheduleWithFixedDelay({
            refreshCurrentMediaItem(forceLog = false)
        }, 1500L, 2500L, TimeUnit.MILLISECONDS)
    }

    fun estimatedPositionMs(): Long {
        val base = anchorPositionMs
        if (!_isPlaying.value) return base
        val elapsedMs = (System.nanoTime() - anchorRealtimeNanos) / 1_000_000L
        val dur = _currentTrack.value.durationMs
        val est = base + elapsedMs.coerceIn(0L, 2_500L)
        return if (dur > 0L) est.coerceAtMost(dur) else est
    }

    fun onStateChanged(state: PlaybackExtensionPoint.State) {
        _playerState.value = state
        logger.debug(TAG, "播放器状态变更: $state")
        when (state) {
            PlaybackExtensionPoint.State.Ready -> {
                ioExecutor.execute {
                    refreshCurrentMediaItem(forceLog = false)
                    memoryManager.onPlayerReady()
                }
            }
            PlaybackExtensionPoint.State.Ended -> {
                memoryManager.onTrackEnded()
            }
            else -> Unit
        }
    }

    fun onIsPlayingChanged(playing: Boolean) {
        val prev = _isPlaying.value
        if (prev && !playing) {
            anchorPositionMs = estimatedPositionMs()
            anchorRealtimeNanos = System.nanoTime()
        } else if (!prev && playing) {
            anchorRealtimeNanos = System.nanoTime()
        }
        _isPlaying.value = playing
        _timelineSyncVersion.value = _timelineSyncVersion.value + 1L
        val eventName = when {
            !prev && playing -> if (anchorPositionMs > 0L) "RESUME" else "PLAY"
            prev && !playing -> "PAUSE"
            else -> if (playing) "PLAY_REPEAT" else "PAUSE_REPEAT"
        }
        val track = _currentTrack.value
        logger.logSampled(
            sampleKey = "play_state:$eventName",
            minIntervalMs = 500L,
            level = com.spw.enhancedplayback.logger.LogLevel.DEBUG,
            tag = TAG,
            message = "播放状态变更: event=$eventName, trackKey=${track.stableKey}, title='${track.title}', pos=${anchorPositionMs}ms (本插件不触发封面更新)"
        )
        memoryManager.onIsPlayingChanged(playing)
        if (playing) {
            ioExecutor.execute { refreshCurrentMediaItem(forceLog = false) }
        }
    }

    fun onPositionUpdated(positionMs: Long) {
        anchorPositionMs = positionMs.coerceAtLeast(0L)
        anchorRealtimeNanos = System.nanoTime()
        memoryManager.onPositionUpdated(anchorPositionMs)
    }

    fun onSeekTo(positionMs: Long) {
        anchorPositionMs = positionMs.coerceAtLeast(0L)
        anchorRealtimeNanos = System.nanoTime()
        _timelineSyncVersion.value = _timelineSyncVersion.value + 1L
        memoryManager.onUserSeek(anchorPositionMs)
    }

    fun onLyricsLineUpdated(line: PlaybackExtensionPoint.LyricsLine?) {
        _hostLyricsLine.value = line
    }

    fun onLyricsLinesUpdated(lines: List<PlaybackExtensionPoint.LyricsLine>) {
        _hostLyricsLines.value = lines
        if (lines.isEmpty()) {
            _hostLyricsLine.value = null
            // 换曲或歌词重载时刷新当前歌曲
            ioExecutor.execute { refreshCurrentMediaItem(forceLog = false) }
        }
    }

    private fun refreshInitialState() {
        runCatching {
            val playing = WorkshopApi.playback.isPlaying()
            _isPlaying.value = playing
        _timelineSyncVersion.value = _timelineSyncVersion.value + 1L
            anchorRealtimeNanos = System.nanoTime()
            memoryManager.onIsPlayingChanged(playing)
        }
        runCatching {
            val existingLines = WorkshopApi.playback.getLyricsLines()
            if (existingLines.isNotEmpty()) {
                _hostLyricsLines.value = existingLines
            }
        }
        refreshCurrentMediaItem(forceLog = true)
    }

    private fun refreshCurrentMediaItem(forceLog: Boolean) {
        val granted = runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)
        }.getOrDefault(false)
        if (!granted) return

        val item = runCatching { WorkshopApi.playback.getCurrentMediaItem() }.getOrNull() ?: return
        val incoming = TrackInfo(
            id = item.id,
            path = item.path,
            title = item.title,
            artist = item.artist,
            album = item.album,
            durationMs = item.duration
        )
        val prev = _currentTrack.value
        val changed = prev.stableKey != incoming.stableKey ||
            prev.title != incoming.title ||
            prev.artist != incoming.artist ||
            prev.durationMs != incoming.durationMs

        if (changed || forceLog) {
            val trackSwitched = prev.stableKey.isNotEmpty() && prev.stableKey != incoming.stableKey
            _currentTrack.value = incoming
            if (trackSwitched) {
                anchorPositionMs = 0L
                anchorRealtimeNanos = System.nanoTime()
                _hostLyricsLine.value = null
                _hostLyricsLines.value = emptyList()
                _timelineSyncVersion.value = _timelineSyncVersion.value + 1L
            }
            memoryManager.onTrackChanged(
                trackId = incoming.id,
                path = incoming.path,
                title = incoming.title,
                artist = incoming.artist,
                album = incoming.album,
                durationMs = incoming.durationMs
            )
        }
    }

    override fun close() {
        runCatching { memoryManager.stop() }
        ioExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "PlaybackStateHub"
    }
}
