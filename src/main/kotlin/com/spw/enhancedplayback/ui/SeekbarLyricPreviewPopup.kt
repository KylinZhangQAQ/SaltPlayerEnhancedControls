package com.spw.enhancedplayback.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.LyricPreviewRow
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.SeekbarLyricPreview
import com.spw.enhancedplayback.lyrics.formatSeekbarPreviewTime
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import kotlin.math.roundToInt

/**
 * 解码宿主 MiniTimeHoverState 内嵌的锚点：高 32 位为 x、低 32 位为 y 的 IEEE-754 float 位模式。
 * 与宿主时间提示的坐标处理一致，返回相对进度条布局的整数像素偏移。
 */
internal fun decodeSeekbarPreviewAnchor(packedAnchor: Long): Pair<Int, Int> {
    val x = Float.fromBits((packedAnchor ushr 32).toInt()).roundToInt()
    val y = Float.fromBits(packedAnchor.toInt()).roundToInt()
    return x to y
}

/**
 * 与宿主 1.21.0 原生时间提示一致的定位策略：
 * 水平以指针为中心居中；默认在进度条上方留 8 dp 间距，顶部空间不足则翻到下方；
 * 窗口四周保留 4 dp 安全边距并把提示框夹在窗口内，防止超出边界或遮挡进度条。
 */
internal data class SeekbarPreviewPopupPositionProvider(
    private val anchorOffsetX: Int,
    private val anchorOffsetY: Int,
    private val edgeMarginPx: Int,
    private val verticalGapPx: Int
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize
    ): IntOffset {
        val popupWidth = popupContentSize.width
        val popupHeight = popupContentSize.height
        val maxLeft = (windowSize.width - popupWidth - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val desiredLeft = anchorBounds.left + anchorOffsetX - popupWidth / 2
        val left = desiredLeft.coerceIn(edgeMarginPx, maxLeft)

        val pointerY = anchorBounds.top + anchorOffsetY
        val aboveTop = pointerY - popupHeight - verticalGapPx
        val belowTop = pointerY + verticalGapPx
        val desiredTop = if (aboveTop >= edgeMarginPx) aboveTop else belowTop
        val maxTop = (windowSize.height - popupHeight - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val top = desiredTop.coerceIn(edgeMarginPx, maxTop)
        return IntOffset(left, top)
    }
}

/**
 * 只按可见歌词内容与高亮词片变化触发内容交叉淡化；同一句内毫秒推进或同一词片内移动不反复动画。
 */
internal fun seekbarPreviewBodyKey(preview: SeekbarLyricPreview): String =
    preview.rows.joinToString("\u001f") { row ->
        "${row.kind}:${row.highlightCharRange?.let { "${it.first}-${it.last}" }.orEmpty()}:${row.text}"
    }

/**
 * 进度条歌词预览浮层。只负责绘制；原生进度条的 Hover、点击、拖动、Seek 与播放状态完全不受它控制。
 */
@Composable
internal fun SeekbarLyricPreviewPopup(
    targetTimeMs: Long,
    anchorOffsetX: Int,
    anchorOffsetY: Int,
    timeline: LyricsTimeline,
    currentTrackKey: String,
    cfg: MiniLyricsConfig
) {
    val density = LocalDensity.current
    val edgeMarginPx = with(density) { 4.dp.roundToPx() }
    val verticalGapPx = with(density) { 8.dp.roundToPx() }
    val positionProvider = remember(anchorOffsetX, anchorOffsetY, edgeMarginPx, verticalGapPx) {
        SeekbarPreviewPopupPositionProvider(
            anchorOffsetX = anchorOffsetX,
            anchorOffsetY = anchorOffsetY,
            edgeMarginPx = edgeMarginPx,
            verticalGapPx = verticalGapPx
        )
    }
    // 切歌后的极短窗口内协调器可能尚未完成下一次 160 ms 同步；曲目身份不匹配时宁可不显示旧歌词。
    val preview = remember(
        targetTimeMs, timeline, currentTrackKey,
        cfg.showTranslation, cfg.showTransliteration, cfg.wordByWordHighlight
    ) {
        if (timeline.trackKey != currentTrackKey) {
            SeekbarLyricPreview.empty(targetTimeMs)
        } else {
            resolveSeekbarLyricPreview(timeline, targetTimeMs, cfg)
        }
    }
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val entrance by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing)
    )
    Popup(
        popupPositionProvider = positionProvider,
        properties = PopupProperties(focusable = false)
    ) {
        Box(
            modifier = Modifier.graphicsLayer {
                alpha = entrance
                val scale = 0.955f + 0.045f * entrance
                scaleX = scale
                scaleY = scale
                translationY = (1f - entrance) * 5.dp.toPx()
                transformOrigin = TransformOrigin(0.5f, 1f)
            }
        ) {
            SeekbarLyricPreviewCard(preview)
        }
    }
}

@Composable
internal fun SeekbarLyricPreviewCard(preview: SeekbarLyricPreview) {
    val colors = SaltTheme.colors
    val styles = SaltTheme.textStyles
    val shape = RoundedCornerShape(18.dp)
    val surfaceTop = lerp(colors.popup, colors.text, 0.045f)
    val surfaceBottom = lerp(colors.popup, colors.background, 0.38f)
    val translationColor = lerp(colors.text, colors.subText, 0.32f)
    val romanizationColor = lerp(colors.text, colors.subText, 0.48f)
    Column(
        modifier = Modifier
            .widthIn(min = 172.dp, max = 380.dp)
            .shadow(
                elevation = 16.dp,
                shape = shape,
                clip = false,
                ambientColor = Color.Black.copy(alpha = 0.34f),
                spotColor = Color.Black.copy(alpha = 0.34f)
            )
            // 两层背景均保持完全不透明，覆盖底层的原生纯时间提示，避免文字透出。
            .clip(shape)
            .background(Brush.verticalGradient(listOf(surfaceTop, surfaceBottom)))
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    listOf(
                        lerp(colors.stroke, colors.highlight, 0.34f).copy(alpha = 0.78f),
                        colors.stroke.copy(alpha = 0.48f)
                    )
                ),
                shape = shape
            )
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(modifier = Modifier.padding(bottom = 9.dp)) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(colors.highlight.copy(alpha = 0.13f))
                    .border(1.dp, colors.highlight.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = formatSeekbarPreviewTime(preview.targetTimeMs),
                    color = lerp(colors.text, colors.subText, 0.18f),
                    style = styles.sub.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.35.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )
            }
        }
        if (!preview.hasLyrics) {
            Text(
                text = "暂无歌词",
                color = translationColor,
                style = styles.sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            return@Column
        }
        val highlight = colors.highlight
        val originalColor = colors.text
        AnimatedContent(
            targetState = preview,
            contentKey = ::seekbarPreviewBodyKey,
            transitionSpec = {
                ContentTransform(
                    targetContentEnter = fadeIn(tween(durationMillis = 125, easing = FastOutSlowInEasing)),
                    initialContentExit = fadeOut(tween(durationMillis = 85, easing = FastOutSlowInEasing)),
                    sizeTransform = null
                )
            }
        ) { current ->
            Column {
                current.rows.forEachIndexed { index, row ->
                    val previousKind = current.rows.getOrNull(index - 1)?.kind
                    when {
                        index > 0 && row.kind != LyricPreviewRowKind.ORIGINAL &&
                            previousKind == LyricPreviewRowKind.ORIGINAL -> {
                            // 原文与辅助轨之间用一小段主题色分隔，保持层级又不过度装饰。
                            Spacer(modifier = Modifier.height(7.dp))
                            Box(
                                modifier = Modifier
                                    .width(24.dp)
                                    .height(2.dp)
                                    .clip(RoundedCornerShape(1.dp))
                                    .background(highlight.copy(alpha = 0.46f))
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                        }
                        index > 0 -> Spacer(modifier = Modifier.height(4.dp))
                    }
                    when (row.kind) {
                        LyricPreviewRowKind.ORIGINAL -> Text(
                            text = highlightedOriginal(row, highlight),
                            color = originalColor,
                            style = styles.main.copy(fontWeight = FontWeight.Bold),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                        LyricPreviewRowKind.TRANSLATION -> Text(
                            text = row.text,
                            color = translationColor,
                            style = styles.sub.copy(fontWeight = FontWeight.Medium),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        LyricPreviewRowKind.TRANSLITERATION -> Text(
                            text = row.text,
                            color = romanizationColor,
                            style = styles.sub.copy(fontStyle = FontStyle.Italic, fontWeight = FontWeight.Medium),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

/**
 * 仅对原文的真实词片命中的字符区间加轻量主题色强调；没有逐字时间时不产生任何高亮。
 */
private fun highlightedOriginal(row: LyricPreviewRow, highlightColor: Color): AnnotatedString {
    val range = row.highlightCharRange ?: return AnnotatedString(row.text)
    if (range.first < 0 || range.last >= row.text.length || range.isEmpty()) return AnnotatedString(row.text)
    return buildAnnotatedString {
        append(row.text)
        addStyle(
            style = SpanStyle(color = highlightColor, fontWeight = FontWeight.Bold),
            start = range.first,
            end = range.last + 1
        )
    }
}
