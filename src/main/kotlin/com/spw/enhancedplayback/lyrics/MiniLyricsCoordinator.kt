package com.spw.enhancedplayback.lyrics

import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.compat.AmllPreparedLyrics
import com.spw.enhancedplayback.compat.AmllPreparedLyricsReader
import com.spw.enhancedplayback.compat.AmllSourceState
import com.spw.enhancedplayback.compat.amllPreparedMatchesTrack
import com.spw.enhancedplayback.compat.HostNativeRomanizationReader
import com.spw.enhancedplayback.compat.HostNativeRomanizationSnapshot
import com.spw.enhancedplayback.compat.attachHostNativeRuby
import com.spw.enhancedplayback.compat.clearAmllDerivedFields
import com.spw.enhancedplayback.compat.describeHostNativeRomanizationFailure
import com.spw.enhancedplayback.compat.attachAmllGeneratedRomanizations
import com.spw.enhancedplayback.compat.applySpwStructuredRoles
import com.spw.enhancedplayback.compat.toDisplayContext
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.logger.LogLevel
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.spw.enhancedplayback.playback.TrackInfo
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
    private val jmxReader: () -> SpwLyricsJmxClient.Snapshot? = { SpwLyricsJmxClient.readSnapshot() },
    private val amllPreparedProvider: ((TrackInfo) -> AmllPreparedLyrics?)? = null,
    private val hostNativeRomanizationProvider: (() -> HostNativeRomanizationSnapshot?)? = null,
    private val amllEnabledProvider: (() -> Boolean)? = null
) : AutoCloseable {

    private val _state = MutableStateFlow(ActiveLyricsState())
    val state: StateFlow<ActiveLyricsState> = _state.asStateFlow()

    // 独立于当前播放行的完整时间轴：进度条悬停查询指定目标时间，不能依赖当前播放位置选中的行。
    private val _previewTimeline = MutableStateFlow(LyricsTimeline())
    val previewTimeline: StateFlow<LyricsTimeline> = _previewTimeline.asStateFlow()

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
    private var lastAmllRawLines: List<LyricLine>? = null
    private var lastAmllPrepared: AmllPreparedLyrics? = null
    private var lastAmllEnrichedLines: List<LyricLine>? = null
    private var lastAmllSourceEnabled: Boolean? = null
    private var lastHostNativeSnapshot: HostNativeRomanizationSnapshot? = null
    private var lastRomanizationSource: RomanizationSource? = null
    private var romanizationSourceGeneration: Long = 0L
    private var lastHostNativeFailureWarnKey: String? = null
    private var lastTransliterationContext: TransliterationDisplayContext = TransliterationDisplayContext()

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
        val cfg = configProvider()
        if (cfg.enabled || cfg.seekbarPreviewEnabled) {
            ticker.execute {
                runCatching { tick() }.onFailure {
                    logger.logSampled("tick_cfg_err", 10_000L, LogLevel.ERROR, TAG, "配置变更触发歌词刷新异常: ${it.message}")
                }
            }
        }
    }

    fun tick() = synchronized(lock) {
        val activeCfg = configProvider()
        if (!activeCfg.enabled && !activeCfg.seekbarPreviewEnabled) return@synchronized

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
            lastAmllRawLines = null
            lastAmllPrepared = null
            lastAmllEnrichedLines = null
            lastAmllSourceEnabled = null
            lastHostNativeSnapshot = null
            lastTransliterationContext = TransliterationDisplayContext()
            _state.value = ActiveLyricsState(trackKey = trackKey)
            _previewTimeline.value = LyricsTimeline(trackKey = trackKey)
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
                publishTimeline(trackKey, emptyList(), 0L, LyricsSourceKind.NONE)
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
                    val enriched = publishTimeline(
                        trackKey, cachedJmxLines, cachedJmxOffsetMs, LyricsSourceKind.SPW_LYRICS_JMX
                    )
                    val idx = LyricsParser.findActiveLineIndex(enriched, posMs, cachedJmxOffsetMs)
                    val line = if (idx in enriched.indices) enriched[idx] else null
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
                    publishTimeline(trackKey, emptyList(), cachedJmxOffsetMs, LyricsSourceKind.SPW_LYRICS_JMX)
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
            val enriched = publishTimeline(trackKey, cachedHostLines, 0L, LyricsSourceKind.WORKSHOP_API)
            val idx = LyricsParser.findActiveLineIndex(enriched, posMs, 0L)
            val resolved = if (idx in enriched.indices) enriched[idx] else directLine
            publishState(
                trackKey = trackKey,
                sourceKind = LyricsSourceKind.WORKSHOP_API,
                sourceLabel = "SPW-Host",
                line = resolved,
                lineIndex = idx,
                hasTimeline = true
            )
        } else if (directLine != null) {
            val enriched = publishTimeline(trackKey, listOf(directLine), 0L, LyricsSourceKind.WORKSHOP_API)
            publishState(
                trackKey = trackKey,
                sourceKind = LyricsSourceKind.WORKSHOP_API,
                sourceLabel = "SPW-Host",
                line = enriched.firstOrNull() ?: directLine,
                lineIndex = 0,
                hasTimeline = true
            )
        } else {
            publishTimeline(trackKey, emptyList(), 0L, LyricsSourceKind.NONE)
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
        val parsed = if (jmx.ttml.isNotBlank()) {
            LyricsParser.parseTtml(jmx.ttml).ifEmpty {
                if (jmx.spl.isNotBlank()) LyricsParser.parseLrc(jmx.spl) else emptyList()
            }
        } else if (jmx.spl.isNotBlank()) {
            LyricsParser.parseLrc(jmx.spl)
        } else {
            emptyList()
        }
        val lines = parsed.ifEmpty {
            jmx.lines.mapNotNull { role ->
                val text = role.text.trim()
                if (text.isEmpty()) return@mapNotNull null
                LyricLine(
                    startMs = role.startMs.coerceAtLeast(0L),
                    endMs = role.endMs.coerceAtLeast(role.startMs),
                    text = text,
                    translation = LyricsParser.sanitizeSecondaryText(role.translation),
                    transliteration = LyricsParser.sanitizeSecondaryText(role.romanization)
                )
            }.sortedBy { it.startMs }
        }
        return applySpwStructuredRoles(lines, jmx.lines, jmx.offsetMs)
    }

    private fun publishTimeline(
        trackKey: String,
        lines: List<LyricLine>,
        offsetMs: Long,
        sourceKind: LyricsSourceKind
    ): List<LyricLine> {
        var preparedForTick: AmllPreparedLyrics? = null
        var romanizationSource = lastRomanizationSource ?: RomanizationSource.HOST_NATIVE
        val enrichedLines = if (lines.isEmpty()) {
            lastAmllRawLines = null
            lastAmllPrepared = null
            lastAmllEnrichedLines = null
            lastAmllSourceEnabled = null
            lastHostNativeSnapshot = null
            lines
        } else {
            val track = playbackHub.currentTrack.value
            val amllSource = if (track.stableKey == trackKey) {
                readAmllSource(track)
            } else {
                AmllSourceState(enabled = false)
            }
            val amllEnabled = amllSource.enabled
            val prepared = if (amllEnabled) amllSource.prepared else null
            val hostNativeSnapshot = if (!amllEnabled && track.stableKey == trackKey) {
                readHostNativeRomanization()
            } else {
                null
            }
            romanizationSource = if (amllEnabled) RomanizationSource.AMLL else RomanizationSource.HOST_NATIVE
            if (lastRomanizationSource != romanizationSource) {
                romanizationSourceGeneration++
                lastRomanizationSource = romanizationSource
                logger.info(
                    TAG,
                    "罗马音来源切换: source=${romanizationSource.name}, amllEnabled=$amllEnabled, " +
                        "generation=$romanizationSourceGeneration, trackKey=$trackKey"
                )
            }
            preparedForTick = prepared
            if (lastAmllRawLines === lines && lastAmllPrepared === prepared &&
                lastAmllSourceEnabled == amllEnabled &&
                lastRomanizationSource == romanizationSource &&
                lastHostNativeSnapshot == hostNativeSnapshot) {
                lastAmllEnrichedLines ?: lines
            } else {
                // 每次来源重建都先清除旧 AMLL 派生字段，再只附加当前来源允许的数据。
                val cleared = clearAmllDerivedFields(lines)
                val amllEnriched = if (amllEnabled) {
                    attachAmllGeneratedRomanizations(cleared, prepared)
                } else {
                    cleared
                }
                val sourceEnriched = if (amllEnabled) {
                    // AMLL 来源下不读取宿主快照，并显式清除原始行可能残留的宿主字段。
                    attachHostNativeRuby(amllEnriched, null)
                } else {
                    attachHostNativeRuby(amllEnriched, hostNativeSnapshot)
                }
                sourceEnriched.also { enriched ->
                    lastAmllRawLines = lines
                    lastAmllPrepared = prepared
                    lastAmllSourceEnabled = amllEnabled
                    lastHostNativeSnapshot = hostNativeSnapshot
                    lastAmllEnrichedLines = enriched
                }
            }
        }
        val transliterationContext = preparedForTick.toDisplayContext(romanizationSource == RomanizationSource.AMLL)
        lastTransliterationContext = transliterationContext
        val prev = _previewTimeline.value
        if (prev.trackKey == trackKey && prev.offsetMs == offsetMs && prev.sourceKind == sourceKind &&
            prev.transliterationContext == transliterationContext && prev.romanizationSource == romanizationSource &&
            (prev.lines === enrichedLines || prev.lines == enrichedLines)) {
            return enrichedLines
        }
        if (enrichedLines !== lines) {
            val applied = enrichedLines.count { it.amllGeneratedRomanization != null }
            if (applied > 0) {
                logger.logSampled(
                    sampleKey = "amll_aux_applied",
                    minIntervalMs = 2_000L,
                    level = LogLevel.DEBUG,
                    tag = TAG,
                    message = "已合并 AMLL 辅助歌词: generated=$applied, trackKey=$trackKey"
                )
            }
            val hostApplied = enrichedLines.count { it.hostNativeRuby != null }
            if (hostApplied > 0) {
                logger.logSampled(
                    sampleKey = "host_native_ruby_applied",
                    minIntervalMs = 2_000L,
                    level = LogLevel.DEBUG,
                    tag = TAG,
                    message = "已合并宿主原生罗马音: lines=$hostApplied, mode=${lastHostNativeSnapshot?.modeName.orEmpty()}, trackKey=$trackKey"
                )
            }
        }
        _previewTimeline.value = LyricsTimeline(
            trackKey = trackKey,
            lines = enrichedLines,
            offsetMs = offsetMs,
            sourceKind = sourceKind,
            transliterationContext = transliterationContext,
            romanizationSource = romanizationSource
        )
        return enrichedLines
    }

    private fun readAmllSource(track: TrackInfo): AmllSourceState {
        if (amllPreparedProvider == null && amllEnabledProvider == null) {
            return AmllPreparedLyricsReader.readSource(track.id, track.path) { failure ->
                logger.logSampled(
                    sampleKey = "amll_prepared_read",
                    minIntervalMs = 30_000L,
                    level = LogLevel.WARN,
                    tag = TAG,
                    message = "AMLL 自动注音只读兼容不可用，保留当前来源的原文/翻译: " +
                        "${failure.javaClass.simpleName}: ${failure.message}"
                )
            }
        }
        val explicitlyEnabled = amllEnabledProvider?.let { provider ->
            runCatching { provider() }.getOrDefault(false)
        }
        if (explicitlyEnabled == false) return AmllSourceState(enabled = false)
        val prepared = amllPreparedProvider?.let { provider ->
            runCatching { provider(track) }.getOrNull()
        }?.takeIf { amllPreparedMatchesTrack(it.trackKey, track.id, track.path) }
        val enabled = explicitlyEnabled ?: (prepared != null)
        return AmllSourceState(enabled = enabled, prepared = prepared.takeIf { enabled })
    }

    private fun readHostNativeRomanization(): HostNativeRomanizationSnapshot? {
        hostNativeRomanizationProvider?.let { provider ->
            return runCatching { provider() }.onFailure(::reportHostNativeRomanizationFailure).getOrNull()
        }
        return HostNativeRomanizationReader.readCurrent { failure ->
            reportHostNativeRomanizationFailure(failure)
        }
    }

    private fun reportHostNativeRomanizationFailure(failure: Throwable) {
        val summary = describeHostNativeRomanizationFailure(failure)
        if (summary != lastHostNativeFailureWarnKey) {
            lastHostNativeFailureWarnKey = summary
            logger.warn(
                TAG,
                "宿主原生罗马音只读兼容不可用，保留 AMLL/上游歌词数据: $summary"
            )
        } else {
            logger.logSampled(
                sampleKey = "host_native_ruby_read",
                minIntervalMs = 30_000L,
                level = LogLevel.DEBUG,
                tag = TAG,
                message = "宿主原生罗马音只读兼容不可用: $summary"
            )
        }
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
            offsetMs = offsetMs,
            transliterationContext = lastTransliterationContext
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
            fallbackSubtitle: String,
            transliterationContext: TransliterationDisplayContext = TransliterationDisplayContext()
        ): Pair<String, String> {
            val original = line.text.trim().takeUnless { LyricsParser.isEmptyPlaceholder(it) }.orEmpty()
            val translation = line.preferredTranslation().orEmpty()
            val displayPolicy = TransliterationDisplayPolicy.resolve(cfg, transliterationContext)
            val roman = line.preferredRomanization()
                .takeIf { displayPolicy.allowsRomanization(original) }
                .orEmpty()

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
                roman.isNotEmpty() -> roman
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
