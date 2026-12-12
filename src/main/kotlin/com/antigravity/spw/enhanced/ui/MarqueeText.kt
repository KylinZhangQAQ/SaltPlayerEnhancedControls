package com.antigravity.spw.enhanced.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Text
import kotlinx.coroutines.delay

/**
 * 平滑横向滚动文本组件：
 * - 严格保留外部传入的原版字体、字号、字重、颜色、行高与字距，不自创样式
 * - 通过独立 clipToBounds 容器将文本完全限制在原始显示区域内，绝不溢出到其他组件
 * - 仅在超出显示区域时按「开头停顿 -> 匀速滚至末尾 -> 末尾停顿 -> 平滑回滚到开头」循环
 * - resetKey 变化（切歌/换句）时立即重置滚动位置
 */
@Composable
fun MarqueeText(
    text: String,
    resetKey: Any,
    enabled: Boolean,
    paused: Boolean,
    speedDpPerSec: Float,
    startPauseMs: Long,
    endPauseMs: Long,
    onlyWhenOverflow: Boolean,
    color: Color,
    style: TextStyle,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    modifier: Modifier = Modifier
) {
    if (!enabled) {
        Box(modifier = modifier.fillMaxWidth().clipToBounds()) {
            Text(
                text = text,
                modifier = Modifier.fillMaxWidth(),
                color = color,
                fontSize = fontSize,
                fontWeight = fontWeight,
                style = style,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        return
    }

    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    val speedPxPerSec = with(density) { speedDpPerSec.coerceIn(10f, 120f).dp.toPx() }.coerceAtLeast(12f)

    LaunchedEffect(resetKey, text) {
        scrollState.scrollTo(0)
    }

    LaunchedEffect(
        resetKey,
        text,
        enabled,
        paused,
        speedPxPerSec,
        startPauseMs,
        endPauseMs,
        onlyWhenOverflow,
        scrollState.maxValue
    ) {
        // 悬停淡出等暂停场景原地冻结滚动位置，不瞬间弹回开头；切歌/换句由上方 LaunchedEffect(resetKey, text) 归零
        if (paused) return@LaunchedEffect
        scrollState.scrollTo(0)

        val maxScroll = scrollState.maxValue
        if (onlyWhenOverflow && maxScroll <= 0) return@LaunchedEffect
        if (maxScroll <= 0) return@LaunchedEffect

        // 正向滚动与返回开头统一按距离与用户配置速度计算时长，使用 LinearEasing 保持平稳匀速，
        // 避免返回开头过快或长歌词被硬截断急回。
        val scrollDurationMs = ((maxScroll / speedPxPerSec) * 1000f).toInt().coerceIn(600, 45_000)

        while (true) {
            delay(startPauseMs.coerceAtLeast(100L))
            scrollState.animateScrollTo(
                value = maxScroll,
                animationSpec = tween(durationMillis = scrollDurationMs, easing = LinearEasing)
            )
            delay(endPauseMs.coerceAtLeast(100L))
            scrollState.animateScrollTo(
                value = 0,
                animationSpec = tween(durationMillis = scrollDurationMs, easing = LinearEasing)
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .horizontalScroll(scrollState, enabled = false)
    ) {
        Text(
            text = text,
            color = color,
            fontSize = fontSize,
            fontWeight = fontWeight,
            style = style,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible
        )
    }
}
