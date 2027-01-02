package com.spw.enhancedplayback.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import com.spw.enhancedplayback.config.BottomInfoDisplayMode
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.LyricsFallbackMode
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.lyrics.LyricsParser
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.playback.TrackInfo
import java.text.BreakIterator
import java.util.Locale

/**
 * 根据「底部信息显示模式」生成迷你歌词第二行（无翻译时）的歌曲元信息文本。
 * 任一字段为空时自动避免多余分隔符；选择 NONE 时返回空字符串并彻底隐藏布局占位。
 */
internal fun formatBottomInfoText(
    title: String,
    artist: String,
    mode: BottomInfoDisplayMode
): String {
    val cleanTitle = title.trim()
    val cleanArtist = artist.trim()
    return when (mode) {
        BottomInfoDisplayMode.NONE -> ""
        BottomInfoDisplayMode.TITLE_ONLY -> cleanTitle
        BottomInfoDisplayMode.TITLE_ARTIST -> when {
            cleanTitle.isNotEmpty() && cleanArtist.isNotEmpty() -> "$cleanTitle - $cleanArtist"
            cleanTitle.isNotEmpty() -> cleanTitle
            else -> cleanArtist
        }
        BottomInfoDisplayMode.ARTIST_TITLE -> when {
            cleanArtist.isNotEmpty() && cleanTitle.isNotEmpty() -> "$cleanArtist - $cleanTitle"
            cleanArtist.isNotEmpty() -> cleanArtist
            else -> cleanTitle
        }
    }
}

/**
 * 独立歌曲身份状态切片：与歌词行更新解耦，仅在曲目或歌名/歌手元数据变化时变更。
 */
internal data class SongIdentityState(
    val trackKey: String,
    val title: String,
    val artist: String,
    val fallbackSubtitle: String
) {
    companion object {
        fun fromTrack(track: TrackInfo): SongIdentityState {
            val title = track.title
            val artist = track.artist
            val trackKey = track.stableKey.ifBlank {
                if (title.isNotBlank() || artist.isNotBlank()) "$title|$artist" else ""
            }
            val fallbackSubtitle = when {
                title.isNotBlank() && artist.isNotBlank() -> "$title - $artist"
                title.isNotBlank() -> title
                else -> artist
            }
            return SongIdentityState(
                trackKey = trackKey,
                title = title,
                artist = artist,
                fallbackSubtitle = fallbackSubtitle
            )
        }
    }
}

internal enum class SecondarySlotKind {
    TRANSLATION,
    SONG_META,
    EMPTY
}

/**
 * 迷你歌词第一行（原文）独立槽位状态。
 * contentKey 仅在曲目身份、原文内容或设置预览序号变化时变更，自动去重。
 */
internal data class PrimaryLyricSlotState(
    val trackKey: String,
    val contentKey: String,
    val text: String,
    val scrollResetKey: String,
    val words: List<LyricWord> = emptyList(),
    val offsetMs: Long = 0L,
    val wordByWordEnabled: Boolean = false
)

/**
 * 迷你歌词第二行独立槽位状态：
 * - TRANSLATION：双语翻译/音译，与原文在同一帧原子提交并共享同一套动画；若仅翻译变化则仅第二行局部动画。
 * - SONG_META：底部「歌名 - 歌手」静态元信息，contentKey 不含歌词行号，普通换句时恒定不变、像素级静止零闪烁；
 *   仅在切歌或歌曲元信息变化时随统一动画策略过渡。
 */
internal data class SecondaryRowSlotState(
    val kind: SecondarySlotKind,
    val trackKey: String,
    val contentKey: String,
    val text: String,
    val scrollEnabled: Boolean,
    val scrollResetKey: String
)

internal data class MiniLyricsSlotSnapshot(
    val trackKey: String,
    val primary: PrimaryLyricSlotState,
    val secondary: SecondaryRowSlotState,
    val scrollPaused: Boolean,
    val speedDpPerSec: Float,
    val startPauseMs: Long,
    val endPauseMs: Long,
    val animationType: LyricAnimationType,
    val animationDurationMs: Int
)

internal data class TitleBarSlotSnapshot(
    val trackKey: String,
    val contentKey: String,
    val primaryText: String,
    val secondaryText: String,
    val scrollResetKey: String,
    val secondaryScrollResetKey: String,
    val scrollEnabled: Boolean,
    val speedDpPerSec: Float,
    val startPauseMs: Long,
    val endPauseMs: Long,
    val onlyWhenOverflow: Boolean,
    val animationType: LyricAnimationType,
    val animationDurationMs: Int
)

internal enum class AnimationUpdateKind {
    NONE,
    LYRIC_ONLY,
    BILINGUAL_UNIT,
    TRANSLATION_ONLY,
    SONG_META_ONLY,
    TRACK_SWITCH
}

/**
 * 校验到达的歌词状态是否属于当前歌曲，拦截切歌窗口期内迟到的旧歌曲歌词事件。
 */
internal fun isLyricsStateValidForTrack(
    song: SongIdentityState,
    lyricsState: ActiveLyricsState
): Boolean {
    if (song.trackKey.isBlank() || lyricsState.trackKey.isBlank()) return true
    return lyricsState.trackKey == song.trackKey
}

/**
 * 分类前后两次迷你歌词快照之间的更新边界，用于确定是否属于切歌或局部更新。
 */
internal fun classifyMiniLyricsUpdate(
    previous: MiniLyricsSlotSnapshot?,
    current: MiniLyricsSlotSnapshot
): AnimationUpdateKind {
    if (previous == null) return AnimationUpdateKind.NONE
    if (previous.trackKey != current.trackKey) return AnimationUpdateKind.TRACK_SWITCH
    val primaryChanged = previous.primary.contentKey != current.primary.contentKey
    val secondaryChanged = previous.secondary.contentKey != current.secondary.contentKey
    return when {
        !primaryChanged && !secondaryChanged -> AnimationUpdateKind.NONE
        primaryChanged && secondaryChanged -> AnimationUpdateKind.BILINGUAL_UNIT
        primaryChanged -> AnimationUpdateKind.LYRIC_ONLY
        current.secondary.kind == SecondarySlotKind.SONG_META -> AnimationUpdateKind.SONG_META_ONLY
        else -> AnimationUpdateKind.TRANSLATION_ONLY
    }
}

/**
 * 将独立歌曲身份状态与歌词状态合成为互不干扰的双行槽位快照。
 * 返回 null 表示当前无有效可渲染歌词（或该歌词属于已过期的旧歌曲）。
 */
internal fun resolveMiniLyricsSlots(
    song: SongIdentityState,
    lyricsState: ActiveLyricsState,
    cfg: MiniLyricsConfig,
    scrollPaused: Boolean,
    previewNonce: Int = 0
): MiniLyricsSlotSnapshot? {
    if (!isLyricsStateValidForTrack(song, lyricsState)) return null
    val activeLine = lyricsState.currentLine ?: return null

    val bottomInfoSubtitle = formatBottomInfoText(song.title, song.artist, cfg.bottomInfoMode)
    val (lyricPrimary, lyricSecondary) = MiniLyricsCoordinator.formatDisplayLines(
        line = activeLine,
        cfg = cfg,
        fallbackSubtitle = bottomInfoSubtitle,
        transliterationContext = lyricsState.transliterationContext
    )
    if (lyricPrimary.isBlank()) return null

    val effectiveTrackKey = lyricsState.trackKey.ifBlank { song.trackKey }
    val previewSuffix = if (previewNonce > 0) ":p$previewNonce" else ""
    // 仅当第一行确实展示原文（非纯翻译提升回退）时才绑定真实逐字时间戳，防止错位
    val originalRaw = activeLine.text.trim().takeUnless { LyricsParser.isEmptyPlaceholder(it) }.orEmpty()
    val primaryWords = if (originalRaw.isNotEmpty()) activeLine.words else emptyList()
    val primarySlot = PrimaryLyricSlotState(
        trackKey = effectiveTrackKey,
        contentKey = "LYRIC_P:$effectiveTrackKey:$lyricPrimary$previewSuffix",
        text = lyricPrimary,
        scrollResetKey = "LYRICS:$effectiveTrackKey:${lyricsState.lineIndex}:$lyricPrimary",
        words = primaryWords,
        offsetMs = lyricsState.offsetMs,
        wordByWordEnabled = cfg.wordByWordHighlight
    )

    val hasTranslationLine = shouldScrollSecondaryLyric(activeLine, cfg, lyricsState.transliterationContext)
    val secondarySlot = when {
        hasTranslationLine && lyricSecondary.isNotBlank() -> SecondaryRowSlotState(
            kind = SecondarySlotKind.TRANSLATION,
            trackKey = effectiveTrackKey,
            contentKey = "LYRIC_S:$effectiveTrackKey:$lyricSecondary$previewSuffix",
            text = lyricSecondary,
            scrollEnabled = true,
            scrollResetKey = "LYRICS_SUB:$effectiveTrackKey:${lyricsState.lineIndex}:$lyricSecondary"
        )
        lyricSecondary.isNotBlank() -> SecondaryRowSlotState(
            kind = SecondarySlotKind.SONG_META,
            trackKey = song.trackKey.ifBlank { effectiveTrackKey },
            // 底部歌名/歌手不包含歌词 lineIndex 与 previewNonce，普通换句时恒定不变、绝不闪烁
            contentKey = "META:${song.trackKey.ifBlank { effectiveTrackKey }}:$lyricSecondary",
            text = lyricSecondary,
            scrollEnabled = true,
            scrollResetKey = "LYRIC_META:${effectiveTrackKey}:$lyricSecondary"
        )
        else -> SecondaryRowSlotState(
            kind = SecondarySlotKind.EMPTY,
            trackKey = song.trackKey.ifBlank { effectiveTrackKey },
            contentKey = "EMPTY:${song.trackKey.ifBlank { effectiveTrackKey }}",
            text = "",
            scrollEnabled = false,
            scrollResetKey = ""
        )
    }

    return MiniLyricsSlotSnapshot(
        trackKey = effectiveTrackKey,
        primary = primarySlot,
        secondary = secondarySlot,
        scrollPaused = scrollPaused,
        speedDpPerSec = cfg.scrollSpeedDpPerSec,
        startPauseMs = cfg.startPauseMs,
        endPauseMs = cfg.endPauseMs,
        animationType = cfg.animationType,
        animationDurationMs = cfg.animationDurationMs.coerceIn(100, 600)
    )
}

internal fun resolveTitleBarSlots(
    song: SongIdentityState,
    wantMiniLyrics: Boolean,
    fallbackMode: LyricsFallbackMode,
    scrollEnabled: Boolean,
    speedDpPerSec: Float,
    startPauseMs: Long,
    endPauseMs: Long,
    onlyWhenOverflow: Boolean,
    animationType: LyricAnimationType,
    animationDurationMs: Int,
    previewNonce: Int = 0
): TitleBarSlotSnapshot {
    val fallbackCombined = wantMiniLyrics &&
        fallbackMode == LyricsFallbackMode.COMBINED_LINE &&
        song.title.isNotBlank() &&
        song.artist.isNotBlank()
    val primaryText = if (fallbackCombined) "${song.title} - ${song.artist}" else song.title
    val secondaryText = if (fallbackCombined) "" else song.artist
    val previewSuffix = if (previewNonce > 0) ":p$previewNonce" else ""
    return TitleBarSlotSnapshot(
        trackKey = song.trackKey,
        contentKey = "TITLE:${song.trackKey}:$fallbackCombined:$primaryText|$secondaryText$previewSuffix",
        primaryText = primaryText,
        secondaryText = secondaryText,
        scrollResetKey = "TITLE:${song.trackKey}:$primaryText",
        secondaryScrollResetKey = "ARTIST:${song.trackKey}:$secondaryText",
        scrollEnabled = scrollEnabled,
        speedDpPerSec = speedDpPerSec,
        startPauseMs = startPauseMs,
        endPauseMs = endPauseMs,
        onlyWhenOverflow = onlyWhenOverflow,
        animationType = animationType,
        animationDurationMs = animationDurationMs.coerceIn(100, 600)
    )
}

/**
 * 统一动画协调器核心：根据用户选择的动画类型、时长及是否为切歌过渡，生成视觉语言完全一致的 ContentTransform。
 * 所有过渡均显式关闭 SizeTransform（using(null)），防止动画期间父容器尺寸跳变。
 */
internal fun buildUnifiedContentTransform(
    animationType: LyricAnimationType,
    durationMs: Int,
    isTrackSwitch: Boolean
): ContentTransform {
    val baseMs = durationMs.coerceIn(100, 600)
    val enterMs = if (isTrackSwitch) (baseMs * 1.15f).toInt().coerceIn(120, 560) else baseMs
    val exitMs = (enterMs * 0.78f).toInt().coerceIn(80, 420)

    val transform = when (animationType) {
        LyricAnimationType.NONE -> {
            if (isTrackSwitch) {
                fadeIn(tween(durationMillis = 120, easing = FastOutSlowInEasing)) togetherWith
                    fadeOut(tween(durationMillis = 90, easing = FastOutSlowInEasing))
            } else {
                EnterTransition.None togetherWith ExitTransition.None
            }
        }
        LyricAnimationType.FADE -> {
            fadeIn(tween(durationMillis = enterMs, easing = FastOutSlowInEasing)) togetherWith
                fadeOut(tween(durationMillis = exitMs, easing = FastOutSlowInEasing))
        }
        LyricAnimationType.VERTICAL_SCROLL -> {
            (slideInVertically(tween(durationMillis = enterMs, easing = FastOutSlowInEasing)) { height ->
                (height * 0.85f).toInt().coerceAtLeast(1)
            } + fadeIn(tween(durationMillis = enterMs, easing = FastOutSlowInEasing))) togetherWith
                (slideOutVertically(tween(durationMillis = exitMs, easing = FastOutSlowInEasing)) { height ->
                    -(height * 0.85f).toInt().coerceAtLeast(1)
                } + fadeOut(tween(durationMillis = exitMs, easing = FastOutSlowInEasing)))
        }
        LyricAnimationType.SLIDE -> {
            (slideInHorizontally(tween(durationMillis = enterMs, easing = FastOutSlowInEasing)) { width ->
                (width * 0.16f).toInt().coerceIn(12, 48)
            } + fadeIn(tween(durationMillis = enterMs, easing = FastOutSlowInEasing))) togetherWith
                (slideOutHorizontally(tween(durationMillis = exitMs, easing = FastOutSlowInEasing)) { width ->
                    -(width * 0.16f).toInt().coerceIn(12, 48)
                } + fadeOut(tween(durationMillis = exitMs, easing = FastOutSlowInEasing)))
        }
        LyricAnimationType.SCALE_FADE -> {
            (scaleIn(
                animationSpec = tween(durationMillis = enterMs, easing = FastOutSlowInEasing),
                initialScale = 0.94f
            ) + fadeIn(tween(durationMillis = enterMs, easing = FastOutSlowInEasing))) togetherWith
                (scaleOut(
                    animationSpec = tween(durationMillis = exitMs, easing = FastOutSlowInEasing),
                    targetScale = 0.96f
                ) + fadeOut(tween(durationMillis = exitMs, easing = FastOutSlowInEasing)))
        }
        LyricAnimationType.TYPEWRITER -> {
            // 旧句柔和快速淡出，新句立即显现并由 TypewriterRevealBox 从左到右渐进揭示
            fadeIn(tween(durationMillis = enterMs.coerceAtMost(90), easing = FastOutSlowInEasing)) togetherWith
                fadeOut(tween(durationMillis = (exitMs * 0.7f).toInt().coerceAtLeast(70), easing = FastOutSlowInEasing))
        }
    }
    return ContentTransform(
        targetContentEnter = transform.targetContentEnter,
        initialContentExit = transform.initialContentExit,
        sizeTransform = null
    )
}

/**
 * 基于 Unicode 字素簇（BreakIterator.getCharacterInstance）拆分字符结束索引，
 * 确保中文、英文、数字、标点、空格、Emoji、国旗及 ZWJ 组合字符均按完整视觉字符出现而不被拆裂。
 */
internal fun splitGraphemeBoundaries(text: String): IntArray {
    if (text.isEmpty()) return IntArray(0)
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    val ends = ArrayList<Int>(text.length)
    var boundary = iterator.first()
    var next = iterator.next()
    while (next != BreakIterator.DONE) {
        if (next > boundary) {
            ends.add(next)
        }
        boundary = next
        next = iterator.next()
    }
    return IntArray(ends.size) { ends[it] }
}

/**
 * 结合当前动画时长设置与字素数量计算自然、连贯的打字机总时长（毫秒）：
 * - 短句不会慢到拖沓，长句也不会一闪而过或拖入下一句；
 * - 严格响应用户在设置中选择的 animationDurationMs（160~450ms）。
 */
internal fun computeTypewriterTotalDurationMs(graphemeCount: Int, baseDurationMs: Int): Int {
    if (graphemeCount <= 0) return 0
    val safeBase = baseDurationMs.coerceIn(100, 600)
    val perCharMs = (safeBase / 7.5f).coerceIn(22f, 65f)
    val maxTotalMs = (safeBase * 4.5f).toInt().coerceAtMost(1_400)
    return (graphemeCount * perCharMs).toInt().coerceIn(safeBase, maxTotalMs)
}

/**
 * 根据已流逝时间计算当前应完整显示的离散字素个数（0..totalGraphemes）。
 */
internal fun computeVisibleGraphemeCount(
    totalGraphemes: Int,
    elapsedMs: Long,
    totalDurationMs: Int
): Int {
    if (totalGraphemes <= 0) return 0
    if (elapsedMs <= 0L) return 0
    if (totalDurationMs <= 0 || elapsedMs >= totalDurationMs) return totalGraphemes
    val step = ((elapsedMs.toDouble() / totalDurationMs.toDouble()) * totalGraphemes).toInt() + 1
    return step.coerceIn(1, totalGraphemes)
}

/**
 * 将离散可见字素数量映射为 TextLayoutResult 上的精确像素右边界，
 * 每个字符以完整字素为单位离散出现，零布局重排且与 MarqueeText 横向滚动坐标一致。
 */
internal fun computeTypewriterVisibleRightPx(
    layout: TextLayoutResult,
    boundaries: IntArray,
    visibleGraphemes: Int,
    totalWidthPx: Float
): Float {
    if (boundaries.isEmpty() || totalWidthPx <= 0f) return totalWidthPx.coerceAtLeast(0f)
    if (visibleGraphemes <= 0) return 0f
    if (visibleGraphemes >= boundaries.size) return totalWidthPx
    val endChar = boundaries[visibleGraphemes - 1].coerceIn(0, layout.layoutInput.text.length)
    return layout.getHorizontalPosition(endChar, usePrimaryDirection = true).coerceIn(0f, totalWidthPx)
}

/**
 * 纯内存打字机已播放记录（提升至悬停期间保持挂载的父组件中）：
 * - 同一句歌词在鼠标移入/移出导致歌词分支卸载再重挂载时，不会重新触发 TYPEWRITER；
 * - 真正发生歌词换句、切歌或设置预览（revealKey 变更）时，才会重新执行逐字出现动画。
 */
class TypewriterPlayedMemory {
    private var lastAnimatedKey: String? = null

    /**
     * 判断当前 revealKey 是否需要执行逐字出现动画；若是新 key 则记录并返回 true。
     */
    fun consumeShouldAnimate(revealKey: String): Boolean {
        if (lastAnimatedKey == revealKey) return false
        lastAnimatedKey = revealKey
        return true
    }

    fun hasPlayed(revealKey: String): Boolean = lastAnimatedKey == revealKey

    fun reset() {
        lastAnimatedKey = null
    }
}

/**
 * 真正的字符级离散打字机显示容器：
 * - 单协程（withFrameNanos）按字素步进 0 -> 1 -> 2 -> ... -> N，不为每个字符创建协程；
 * - 进度状态仅在 drawWithContent 阶段读取，零 Compose 重组、零布局尺寸跳动；
 * - 仅绑定 (revealKey, text, enabled, durationMs)，与播放暂停/恢复/Seek 完全解耦；
 * - 配合父级 TypewriterPlayedMemory，鼠标移入移出导致的组件重挂载绝不重播当前句打字机动画；
 * - 内部直接包裹 KaraokeLyricText，已出现的字符同步呈现真实时间轴逐字高亮。
 */
@Composable
internal fun DiscreteTypewriterBox(
    text: String,
    revealKey: String,
    enabled: Boolean,
    durationMs: Int,
    layoutProvider: () -> TextLayoutResult?,
    playedMemory: TypewriterPlayedMemory? = null,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val boundaries = remember(text) { splitGraphemeBoundaries(text) }
    val totalGraphemes = boundaries.size
    val totalDurationMs = remember(totalGraphemes, durationMs) {
        computeTypewriterTotalDurationMs(totalGraphemes, durationMs)
    }
    // 仅当 enabled 且该 revealKey 尚未播放过时才从 0 开始逐字显示；悬停返回重挂载直接满字显示
    val shouldAnimateInitial = remember(revealKey, text, enabled) {
        enabled && totalGraphemes > 0 && (playedMemory?.hasPlayed(revealKey) != true)
    }
    // 仅在 drawWithContent 中读取，杜绝逐字重组
    val visibleCountState = remember(revealKey, text) {
        mutableStateOf(if (shouldAnimateInitial) 0 else totalGraphemes)
    }

    LaunchedEffect(revealKey, text, enabled, totalDurationMs) {
        if (!enabled || totalGraphemes <= 0) {
            visibleCountState.value = totalGraphemes
            return@LaunchedEffect
        }
        val shouldPlay = playedMemory?.consumeShouldAnimate(revealKey) ?: true
        if (!shouldPlay) {
            visibleCountState.value = totalGraphemes
            return@LaunchedEffect
        }
        visibleCountState.value = 0
        val startNanos = withFrameNanos { it }
        val totalNanos = totalDurationMs.coerceAtLeast(1) * 1_000_000L
        while (true) {
            val nowNanos = withFrameNanos { it }
            val elapsedNanos = (nowNanos - startNanos).coerceAtLeast(0L)
            val count = computeVisibleGraphemeCount(
                totalGraphemes = totalGraphemes,
                elapsedMs = elapsedNanos / 1_000_000L,
                totalDurationMs = totalDurationMs
            )
            if (visibleCountState.value != count) {
                visibleCountState.value = count
            }
            if (count >= totalGraphemes || elapsedNanos >= totalNanos) {
                visibleCountState.value = totalGraphemes
                break
            }
        }
    }

    Box(
        modifier = modifier.drawWithContent {
            if (!enabled || totalGraphemes <= 0) {
                drawContent()
                return@drawWithContent
            }
            val visible = visibleCountState.value
            if (visible <= 0) return@drawWithContent
            if (visible >= totalGraphemes) {
                drawContent()
                return@drawWithContent
            }
            val layout = layoutProvider()
            val rightPx = if (layout != null) {
                computeTypewriterVisibleRightPx(layout, boundaries, visible, size.width)
            } else {
                // 布局首帧兜底按离散字素比例计算，待 onTextLayout 到达后立即切到精确像素边界
                size.width * (visible.toFloat() / totalGraphemes.toFloat())
            }
            if (rightPx <= 0.5f) return@drawWithContent
            clipRect(right = rightPx) {
                this@drawWithContent.drawContent()
            }
        }
    ) {
        content()
    }
}
