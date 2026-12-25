package com.spw.enhancedplayback.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Text
import com.spw.enhancedplayback.lyrics.LyricWord

/**
 * 与最终渲染文本字符区间对齐后的逐字时间片。
 */
internal data class AlignedLyricWord(
    val startChar: Int,
    val endChar: Int,
    val startMs: Long,
    val endMs: Long
)

/**
 * 纯时间轴逐字进度快照：
 * - wordIndex == -1：尚未唱到第一个字；
 * - completed == true：整句已唱完；
 * - 否则表示当前停留在 wordIndex，且该字内部进度为 wordFraction (0f..1f)。
 */
internal data class KaraokeTimelineProgress(
    val wordIndex: Int,
    val wordFraction: Float,
    val completed: Boolean
)

/**
 * 统一偏移计算（与 LyricsParser.findActiveLineIndex 保持完全一致的符号约定：正 offsetMs 表示延后歌词）：
 * 仅在读取播放进度时减一次 offsetMs，杜绝重复补偿。
 */
internal fun computeEffectiveLyricsPositionMs(playbackPosMs: Long, offsetMs: Long): Long =
    playbackPosMs - offsetMs

/**
 * 将真实逐字时间戳列表精确映射到渲染文本的字符索引区间 [startChar, endChar)：
 * - 支持中英文混排、标点与空格、以及 TTML/SPL 空白折叠后的对齐；
 * - 若 words 为空（普通 LRC）则返回空列表，绝不伪造逐字时间戳。
 */
internal fun alignWordsToText(text: String, words: List<LyricWord>): List<AlignedLyricWord> {
    if (text.isEmpty() || words.isEmpty()) return emptyList()

    val result = ArrayList<AlignedLyricWord>(words.size)
    var cursor = 0
    val len = text.length

    for (word in words) {
        val raw = word.text
        if (raw.isEmpty()) continue
        if (cursor >= len) break

        // 跳过渲染文本中已折叠或前导的空白，尝试精确匹配词片段
        val normalizedWord = raw.replace(Regex("\\s+"), " ")
        var matchStart = text.indexOf(normalizedWord, startIndex = cursor)
        var matchLen = normalizedWord.length

        if (matchStart < 0) {
            val trimmed = normalizedWord.trim()
            if (trimmed.isEmpty()) {
                // 纯空白词片：若当前游标正处于空格上则消费 1 个空格
                if (cursor < len && text[cursor].isWhitespace()) {
                    result.add(
                        AlignedLyricWord(
                            startChar = cursor,
                            endChar = cursor + 1,
                            startMs = word.startMs,
                            endMs = word.endMs.coerceAtLeast(word.startMs)
                        )
                    )
                    cursor += 1
                }
                continue
            }
            matchStart = text.indexOf(trimmed, startIndex = cursor)
            matchLen = trimmed.length
        }

        if (matchStart >= 0 && matchLen > 0) {
            val startIdx = matchStart.coerceIn(0, len)
            val endIdx = (matchStart + matchLen).coerceIn(startIdx, len)
            if (endIdx > startIdx) {
                result.add(
                    AlignedLyricWord(
                        startChar = startIdx,
                        endChar = endIdx,
                        startMs = word.startMs,
                        endMs = word.endMs.coerceAtLeast(word.startMs)
                    )
                )
                cursor = endIdx
            }
        }
    }

    return result
}

/**
 * 根据有效播放位置计算当前字词索引与字内平滑进度（0f..1f）。
 */
internal fun computeKaraokeProgress(
    alignedWords: List<AlignedLyricWord>,
    effectivePosMs: Long
): KaraokeTimelineProgress {
    if (alignedWords.isEmpty()) {
        return KaraokeTimelineProgress(wordIndex = -1, wordFraction = 0f, completed = false)
    }

    val first = alignedWords.first()
    if (effectivePosMs < first.startMs) {
        return KaraokeTimelineProgress(wordIndex = -1, wordFraction = 0f, completed = false)
    }

    val last = alignedWords.last()
    if (effectivePosMs >= last.endMs) {
        return KaraokeTimelineProgress(wordIndex = alignedWords.lastIndex, wordFraction = 1f, completed = true)
    }

    for (i in alignedWords.indices) {
        val w = alignedWords[i]
        if (effectivePosMs < w.startMs) {
            // 位于上一词结束与当前词开始之间的停顿间隙：保持上一词完整高亮
            return if (i > 0) {
                KaraokeTimelineProgress(wordIndex = i - 1, wordFraction = 1f, completed = false)
            } else {
                KaraokeTimelineProgress(wordIndex = -1, wordFraction = 0f, completed = false)
            }
        }
        if (effectivePosMs <= w.endMs) {
            val dur = w.endMs - w.startMs
            val frac = if (dur <= 0L) {
                1f
            } else {
                ((effectivePosMs - w.startMs).toFloat() / dur.toFloat()).coerceIn(0f, 1f)
            }
            return KaraokeTimelineProgress(wordIndex = i, wordFraction = frac, completed = false)
        }
    }

    return KaraokeTimelineProgress(wordIndex = alignedWords.lastIndex, wordFraction = 1f, completed = true)
}

/**
 * 结合单次缓存的 TextLayoutResult 将逐字进度转换为精确像素横坐标，
 * 自动适配中英文混排、比例字体字距与标点宽度。
 */
internal fun computeHighlightRightPx(
    layout: TextLayoutResult,
    textLength: Int,
    alignedWords: List<AlignedLyricWord>,
    effectivePosMs: Long,
    totalWidthPx: Float
): Float {
    if (textLength <= 0 || alignedWords.isEmpty() || totalWidthPx <= 0f) return 0f
    val progress = computeKaraokeProgress(alignedWords, effectivePosMs)
    if (progress.wordIndex < 0) return 0f
    if (progress.completed) return totalWidthPx

    val word = alignedWords[progress.wordIndex]
    val safeStart = word.startChar.coerceIn(0, textLength)
    val safeEnd = word.endChar.coerceIn(safeStart, textLength)
    val startX = layout.getHorizontalPosition(safeStart, usePrimaryDirection = true).coerceIn(0f, totalWidthPx)
    val endX = layout.getHorizontalPosition(safeEnd, usePrimaryDirection = true).coerceIn(startX, totalWidthPx)
    return (startX + (endX - startX) * progress.wordFraction).coerceIn(0f, totalWidthPx)
}

/**
 * 零逐帧重组的逐字高亮文本渲染器：
 * - 位于 MarqueeText 的 horizontalScroll 容器内部，与横向滚动坐标天然 100% 同步；
 * - 文本布局仅在歌词变化时测量一次（onTextLayout），每帧仅在 drawWithContent 阶段读取时间轴状态；
 * - 仅在播放中且存在真实逐字时间戳时运行 Compose 帧时钟（withFrameNanos），暂停立即停帧冻结；
 * - 无逐字时间戳（普通 LRC）或开关关闭时直接退化为单层普通 Text，零额外开销。
 */
@Composable
internal fun KaraokeLyricText(
    text: String,
    resetKey: Any,
    words: List<LyricWord>,
    wordByWordEnabled: Boolean,
    offsetMs: Long,
    isPlaying: Boolean,
    paused: Boolean,
    timelineSyncVersion: Long,
    positionProvider: (() -> Long)?,
    color: Color,
    fontSize: TextUnit,
    fontWeight: FontWeight?,
    style: TextStyle,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null
) {
    val alignedWords = remember(text, words, wordByWordEnabled) {
        if (wordByWordEnabled && words.isNotEmpty()) alignWordsToText(text, words) else emptyList()
    }

    if (alignedWords.isEmpty() || positionProvider == null) {
        Text(
            text = text,
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible,
            onTextLayout = { onTextLayout?.invoke(it) }
        )
        return
    }

    val layoutRef = remember(resetKey, text) { arrayOfNulls<TextLayoutResult>(1) }
    // 该状态仅在 drawWithContent 阶段读取，绝不在 Composition 阶段读取，实现 60fps 零重组逐字推进
    val effectivePosState = remember(resetKey, text) {
        mutableStateOf(computeEffectiveLyricsPositionMs(positionProvider(), offsetMs))
    }

    LaunchedEffect(resetKey, text, isPlaying, paused, offsetMs, timelineSyncVersion) {
        // 首次挂载、暂停、Seek、快进/快退与切歌时立即同步一次精确位置
        effectivePosState.value = computeEffectiveLyricsPositionMs(positionProvider(), offsetMs)
        if (!isPlaying || paused) return@LaunchedEffect
        while (true) {
            withFrameNanos {
                effectivePosState.value = computeEffectiveLyricsPositionMs(positionProvider(), offsetMs)
            }
        }
    }

    Box {
        // 底层：未唱部分保持低对比柔和原色，清晰可读且与高亮层形成柔和反差
        Text(
            text = text,
            color = color.copy(alpha = 0.45f),
            fontSize = fontSize,
            fontWeight = fontWeight,
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible,
            onTextLayout = {
                layoutRef[0] = it
                onTextLayout?.invoke(it)
            }
        )

        // 顶层：已唱与当前字平滑渐变高亮层（同容器同坐标，随 MarqueeText 横向滚动完全对齐）
        Text(
            text = text,
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible,
            modifier = Modifier
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    val layout = layoutRef[0]
                    val width = size.width
                    if (width <= 0f) return@drawWithContent
                    val effectivePos = effectivePosState.value
                    val rightPx = if (layout != null) {
                        computeHighlightRightPx(
                            layout = layout,
                            textLength = text.length,
                            alignedWords = alignedWords,
                            effectivePosMs = effectivePos,
                            totalWidthPx = width
                        )
                    } else {
                        0f
                    }
                    if (rightPx <= 0.5f) return@drawWithContent
                    drawContent()
                    if (rightPx >= width - 0.5f) return@drawWithContent

                    // 字内平滑羽化边缘（10dp），让当前演唱字呈现顺滑渐变高亮
                    val featherPx = 10.dp.toPx().coerceAtMost(rightPx)
                    val fadeStart = ((rightPx - featherPx) / width).coerceIn(0f, 1f)
                    val fadeEnd = (rightPx / width).coerceIn(fadeStart, 1f)
                    val maskBrush = Brush.horizontalGradient(
                        colorStops = arrayOf(
                            0f to Color.Black,
                            fadeStart to Color.Black,
                            fadeEnd to Color.Transparent,
                            1f to Color.Transparent
                        ),
                        startX = 0f,
                        endX = width
                    )
                    drawRect(brush = maskBrush, blendMode = BlendMode.DstIn)
                }
        )
    }
}
