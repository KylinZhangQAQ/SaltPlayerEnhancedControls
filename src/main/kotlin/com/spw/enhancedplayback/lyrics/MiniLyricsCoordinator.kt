package com.spw.enhancedplayback.lyrics

import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.logger.LogLevel
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.playback.PlaybackStateHub
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 迷你歌词只读数据协调器：
 * 1. 优先通过 JMX v1 只读消费 SPW-Lyrics 提供的当前歌词（完整保留逐字、翻译、音译与 offsetMs）
 * 2. 当 SPW-Lyrics 未安装或返回 following_host / unavailable 时，无缝回退至官方 WorkshopApi 歌词回调
 * 3. 切歌时立即清空旧歌词，暂停时冻结时间轴不错误推进
 * 4. 绝不搜索歌词、绝不覆盖任何歌词插件的数据与缓存
 */
class MiniLyricsCoordinator(
    private val playbackHub: PlaybackStateHub,
    private val logger: PluginLogger,
    private val configProvider: () -> MiniLyricsConfig,
    private val jmxReader: () -> SpwLyricsJmxClient.Snapshot? = { SpwLyricsJmxClient.readSnapshot() }
) : AutoCloseable {

    private val _state = MutableStateFlow(ActiveLyricsState())
    val state: StateFlow<ActiveLyricsState> = _state.asStateFlow()

    private val lock = Any()
    private var lastJmxSessionId: String = ""
    private var lastJmxTrackRevision: Long = -1L
    private var lastJmxRevision: Long = -1L
    private var blockedJmxSessionId: String = ""
    private var blockedJmxTrackRevision: Long = -1L
    private var cachedJmxLines: List<LyricLine> = emptyList()
    private var cachedJmxOffsetMs: Long = 0L
    private var cachedJmxSourceLabel: String = ""
    private var cachedJmxStatus: String = ""
    private var lastTrackKey: String = ""

    private var cachedHostLines: List<LyricLine> = emptyList()
    private var lastHostRawSize: Int = -1
    private var lastHostFirstText: String = ""

    private val ticker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "spw-enhanced-minilyrics").apply { isDaemon = true }
    }

    fun start() {
        logger.info(TAG, "注册只读歌词协调器（兼容 SPW-Lyrics JMX v1 与官方 WorkshopApi 歌词回调）。")
        ticker.scheduleWithFixedDelay({
            runCatching { tick() }.onFailure {
                logger.logSampled("tick_err", 10_000L, LogLevel.ERROR, TAG, "歌词同步轮询异常: ${it.message}")
            }
        }, 120L, 160L, TimeUnit.MILLISECONDS)
    }

    /**
     * 配置变化时立即异步刷新一次歌词快照，避免从关闭切换为开启迷你歌词时等待 160ms 轮询周期。
     */
    fun onConfigChanged() {
        if (configProvider().enabled) {
            ticker.execute {
                runCatching { tick() }.onFailure {
                    logger.logSampled("tick_cfg_err", 10_000L, LogLevel.ERROR, TAG, "配置变更触发歌词刷新异常: ${it.message}")
                }
            }
        }
    }

    fun tick() = synchronized(lock) {
        if (!configProvider().enabled) return@synchronized

        val track = playbackHub.currentTrack.value
        val trackKey = track.stableKey
        if (trackKey != lastTrackKey) {
            // 切歌：立即清除上一首歌词状态，并封锁旧曲尚未刷新的 JMX trackRevision，防止旧歌词回流
            val wasRealSwitch = lastTrackKey.isNotEmpty() && trackKey.isNotEmpty()
            if (wasRealSwitch && lastJmxTrackRevision > 0L) {
                blockedJmxSessionId = lastJmxSessionId
                blockedJmxTrackRevision = lastJmxTrackRevision
            } else if (!wasRealSwitch) {
                blockedJmxSessionId = ""
                blockedJmxTrackRevision = -1L
            }
            lastTrackKey = trackKey
            cachedJmxLines = emptyList()
            cachedHostLines = emptyList()
            lastJmxRevision = -1L
            lastHostRawSize = -1
            lastHostFirstText = ""
            _state.value = ActiveLyricsState(trackKey = trackKey)
            if (trackKey.isNotEmpty()) {
                logger.info(TAG, "切歌清空旧歌词，等待新曲有效歌词: title='${track.title}', artist='${track.artist}'")
            }
        }

        val posMs = playbackHub.estimatedPositionMs()

        // 1. 优先读取 SPW-Lyrics JMX v1 快照（按曲目身份与 revision 过滤切歌窗口期的旧曲迟到快照）
        val jmx = jmxReader()
        if (jmx != null) {
            val isBlockedOldRevision = blockedJmxTrackRevision > 0L &&
                jmx.sessionId == blockedJmxSessionId &&
                jmx.trackRevision == blockedJmxTrackRevision
            val isMismatchedTrack = isJmxSnapshotMismatched(jmx, track)

            if (isBlockedOldRevision || isMismatchedTrack) {
                publishState(
                    trackKey = trackKey,
                    sourceKind = LyricsSourceKind.NONE,
                    sourceLabel = "",
                    line = null,
                    lineIndex = -1,
                    hasTimeline = false
                )
                return@synchronized
            }

            if (blockedJmxTrackRevision > 0L) {
                blockedJmxSessionId = ""
                blockedJmxTrackRevision = -1L
            }

            val jmxChanged = jmx.sessionId != lastJmxSessionId ||
                jmx.trackRevision != lastJmxTrackRevision ||
                jmx.revision != lastJmxRevision

            if (jmxChanged) {
                lastJmxSessionId = jmx.sessionId
                lastJmxTrackRevision = jmx.trackRevision
                lastJmxRevision = jmx.revision
                cachedJmxStatus = jmx.status
                cachedJmxOffsetMs = jmx.offsetMs
                cachedJmxSourceLabel = jmx.sourceName.ifBlank { jmx.source.ifBlank { "SPW-Lyrics" } }

                cachedJmxLines = when {
                    jmx.isReady -> parseJmxSnapshot(jmx)
                    jmx.isExplicitEmpty -> emptyList()
                    else -> emptyList()
                }
                logger.info(
                    TAG,
                    "SPW-Lyrics 快照更新: status=${jmx.status}, format=${jmx.format}, " +
                        "source=$cachedJmxSourceLabel, offset=${jmx.offsetMs}ms, lines=${cachedJmxLines.size}"
                )
            }

            when {
                jmx.isReady && cachedJmxLines.isNotEmpty() -> {
                    val idx = LyricsParser.findActiveLineIndex(cachedJmxLines, posMs, cachedJmxOffsetMs)
                    val line = if (idx in cachedJmxLines.indices) cachedJmxLines[idx] else null
                    publishState(
                        trackKey = trackKey,
                        sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
                        sourceLabel = cachedJmxSourceLabel,
                        line = line,
                        lineIndex = idx,
                        hasTimeline = true,
                        offsetMs = cachedJmxOffsetMs
                    )
                    return@synchronized
                }
                jmx.isExplicitEmpty -> {
                    publishState(
                        trackKey = trackKey,
                        sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
                        sourceLabel = cachedJmxSourceLabel,
                        line = null,
                        lineIndex = -1,
                        hasTimeline = false
                    )
                    return@synchronized
                }
                // loading / following_host / unavailable -> 允许平滑回退到官方 WorkshopApi 歌词
            }
        } else if (lastJmxRevision != -1L) {
            // SPW-Lyrics 被停用或注销端点，清空其缓存并切换至官方 API
            lastJmxSessionId = ""
            lastJmxTrackRevision = -1L
            lastJmxRevision = -1L
            cachedJmxLines = emptyList()
            logger.info(TAG, "SPW-Lyrics JMX 端点不可用，切换为官方 WorkshopApi 只读歌词源。")
        }

        // 2. 官方 WorkshopApi 歌词时间轴 + 当前行回调
        val hostRaw = playbackHub.hostLyricsLines.value
        val firstText = hostRaw.firstOrNull()?.pureMainText.orEmpty()
        if (hostRaw.size != lastHostRawSize || firstText != lastHostFirstText) {
            lastHostRawSize = hostRaw.size
            lastHostFirstText = firstText
            cachedHostLines = LyricsParser.fromWorkshopLines(hostRaw)
            logger.logSampled(
                "host_lines",
                1000L,
                LogLevel.INFO,
                TAG,
                "官方歌词时间轴更新: lines=${cachedHostLines.size}"
            )
        }

        val directLine = LyricsParser.fromWorkshopLine(playbackHub.hostLyricsLine.value)
        if (cachedHostLines.isNotEmpty()) {
            val idx = LyricsParser.findActiveLineIndex(cachedHostLines, posMs, 0L)
            val resolved = if (idx in cachedHostLines.indices) cachedHostLines[idx] else directLine
            publishState(
                trackKey = trackKey,
                sourceKind = LyricsSourceKind.WORKSHOP_API,
                sourceLabel = "SPW-Host",
                line = resolved,
                lineIndex = idx,
                hasTimeline = true
            )
        } else if (directLine != null) {
            publishState(
                trackKey = trackKey,
                sourceKind = LyricsSourceKind.WORKSHOP_API,
                sourceLabel = "SPW-Host",
                line = directLine,
                lineIndex = 0,
                hasTimeline = true
            )
        } else {
            publishState(
                trackKey = trackKey,
                sourceKind = LyricsSourceKind.NONE,
                sourceLabel = "",
                line = null,
                lineIndex = -1,
                hasTimeline = false
            )
        }
    }

    private fun parseJmxSnapshot(jmx: SpwLyricsJmxClient.Snapshot): List<LyricLine> {
        if (jmx.ttml.isNotBlank()) {
            val ttmlLines = LyricsParser.parseTtml(jmx.ttml)
            if (ttmlLines.isNotEmpty()) return ttmlLines
        }
        if (jmx.spl.isNotBlank()) {
            val lrcLines = LyricsParser.parseLrc(jmx.spl)
            if (lrcLines.isNotEmpty()) return lrcLines
        }
        return emptyList()
    }

    private fun publishState(
        trackKey: String,
        sourceKind: LyricsSourceKind,
        sourceLabel: String,
        line: LyricLine?,
        lineIndex: Int,
        hasTimeline: Boolean,
        offsetMs: Long = 0L
    ) {
        val prev = _state.value
        val next = ActiveLyricsState(
            trackKey = trackKey,
            sourceKind = sourceKind,
            sourceLabel = sourceLabel,
            currentLine = line,
            lineIndex = lineIndex,
            hasTimeline = hasTimeline,
            offsetMs = offsetMs
        )
        if (prev != next) {
            _state.value = next
            if (prev.currentLine?.text != line?.text && line != null) {
                logger.logSampled(
                    "lyric_line",
                    2000L,
                    LogLevel.DEBUG,
                    TAG,
                    "歌词行诊断: trackKey=$trackKey, provider=$sourceKind/$sourceLabel, idx=$lineIndex, " +
                        "original='${line.text}', translation='${line.translation.orEmpty()}', " +
                        "roman='${line.transliteration.orEmpty()}', words=${line.words.size}"
                )
            }
        }
    }

    override fun close() {
        ticker.shutdownNow()
    }

    companion object {
        private const val TAG = "MiniLyrics"

        /**
         * 统一双行显示规则：
         * - 第一行（primary）：优先显示原文；若无原文仅有翻译，则回退显示翻译。
         * - 第二行（secondary）：若存在原文且存在翻译（且开启显示翻译），优先显示翻译作为第二行；
         *   否则若开启音译且存在音译则显示音译；否则回退显示 fallbackSubtitle（歌曲名称 - 歌手名称）。
         */
        fun formatDisplayLines(
            line: LyricLine,
            cfg: MiniLyricsConfig,
            fallbackSubtitle: String
        ): Pair<String, String> {
            val original = line.text.trim().takeUnless { LyricsParser.isEmptyPlaceholder(it) }.orEmpty()
            val translation = LyricsParser.sanitizeSecondaryText(line.translation).orEmpty()
            val roman = LyricsParser.sanitizeSecondaryText(line.transliteration).orEmpty()

            if (original.isEmpty()) {
                val onlySub = when {
                    translation.isNotEmpty() -> translation
                    roman.isNotEmpty() -> roman
                    else -> ""
                }
                return onlySub to fallbackSubtitle
            }

            val secondLine = when {
                cfg.showTranslation && translation.isNotEmpty() -> translation
                cfg.showTransliteration && roman.isNotEmpty() -> roman
                else -> fallbackSubtitle
            }
            return original to secondLine
        }

        fun formatDisplayLyric(line: LyricLine, cfg: MiniLyricsConfig): String =
            formatDisplayLines(line, cfg, "").first

        internal fun isJmxSnapshotMismatched(
            jmx: SpwLyricsJmxClient.Snapshot,
            track: com.spw.enhancedplayback.playback.TrackInfo
        ): Boolean {
            if (jmx.trackId.isNotBlank() && track.id.isNotBlank() && jmx.trackId != track.id) {
                return true
            }
            if (jmx.path.isNotBlank() && track.path.isNotBlank() &&
                !jmx.path.trim().equals(track.path.trim(), ignoreCase = true)
            ) {
                return true
            }
            return false
        }
    }
}
