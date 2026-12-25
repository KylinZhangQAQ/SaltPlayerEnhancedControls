package com.spw.enhancedplayback.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.moriafly.salt.ui.Text
import com.spw.enhancedplayback.lyrics.LyricWord
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * 纯内存滚动进度记忆容器，用于将跑马灯偏移与方向提升到稳定父组件中，
 * 避免子组件因悬停淡出卸载导致 ScrollState 销毁后进度归零。
 */
class MarqueeProgressMemory {
    var resetKey: Any? = null
        private set
    var text: String? = null
        private set
    var savedOffsetPx: Int = 0
        private set
    var scrollingForward: Boolean = true
        private set

    fun matches(key: Any, content: String): Boolean =
        resetKey == key && text == content

    fun resetFor(key: Any, content: String) {
        resetKey = key
        text = content
        savedOffsetPx = 0
        scrollingForward = true
    }

    fun saveIfMatching(key: Any, content: String, offsetPx: Int, forward: Boolean): Boolean {
        if (!matches(key, content)) return false
        savedOffsetPx = offsetPx.coerceAtLeast(0)
        scrollingForward = forward
        return true
    }

    /**
     * 恢复并按当前 maxScroll 约束偏移；若 key/text 不一致则归零重置。
     * @return Triple(restoredOffsetPx, restoredForward, resetTriggered)
     */
    fun restoreOrReset(key: Any, content: String, maxScroll: Int): Triple<Int, Boolean, Boolean> {
        if (!matches(key, content)) {
            resetFor(key, content)
            return Triple(0, true, true)
        }
        val clamped = savedOffsetPx.coerceIn(0, maxScroll.coerceAtLeast(0))
        savedOffsetPx = clamped
        return Triple(clamped, scrollingForward, false)
    }
}

internal data class MarqueeResumePlan(
    val needsMidwayResume: Boolean,
    val atEnd: Boolean,
    val targetPos: Int,
    val durationMs: Int
)

internal fun computeMarqueeDurationMs(distancePx: Int, speedPxPerSec: Float): Int {
    if (distancePx <= 0) return 0
    val safeSpeed = speedPxPerSec.coerceAtLeast(12f)
    return ((distancePx / safeSpeed) * 1000f).toInt().coerceIn(600, 45_000)
}

internal fun computeResumeSegment(
    currentPos: Int,
    maxScroll: Int,
    scrollingForward: Boolean,
    speedPxPerSec: Float
): MarqueeResumePlan {
    if (maxScroll <= 0) {
        return MarqueeResumePlan(needsMidwayResume = false, atEnd = false, targetPos = 0, durationMs = 0)
    }
    val clamped = currentPos.coerceIn(0, maxScroll)
    if (clamped in 1 until maxScroll) {
        val target = if (scrollingForward) maxScroll else 0
        val remaining = abs(target - clamped)
        val safeSpeed = speedPxPerSec.coerceAtLeast(12f)
        val duration = ((remaining / safeSpeed) * 1000f).toInt().coerceIn(120, 45_000)
        return MarqueeResumePlan(
            needsMidwayResume = true,
            atEnd = false,
            targetPos = target,
            durationMs = duration
        )
    }
    return MarqueeResumePlan(
        needsMidwayResume = false,
        atEnd = clamped >= maxScroll,
        targetPos = if (clamped >= maxScroll) 0 else maxScroll,
        durationMs = computeMarqueeDurationMs(maxScroll, speedPxPerSec)
    )
}

/**
 * 平滑横向滚动文本组件：
 * - 严格保留外部传入的原版字体、字号、字重、颜色、行高与字距，不自创样式
 * - 通过独立 clipToBounds 容器将文本完全限制在原始显示区域内，绝不溢出到其他组件
 * - 仅在超出显示区域时按「开头停顿 -> 匀速滚至末尾 -> 末尾停顿 -> 平滑回滚到开头」循环
 * - 单协程管理 ScrollState：支持可选外部 MarqueeProgressMemory 跨卸载/重挂载保存并恢复滚动偏移与方向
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
    progressMemory: MarqueeProgressMemory? = null,
    karaokeWords: List<LyricWord> = emptyList(),
    wordByWordEnabled: Boolean = false,
    karaokeOffsetMs: Long = 0L,
    isPlaying: Boolean = false,
    timelineSyncVersion: Long = 0L,
    positionProvider: (() -> Long)? = null,
    typewriterEnabled: Boolean = false,
    typewriterKey: String = "",
    typewriterDurationMs: Int = 260,
    typewriterPlayedMemory: TypewriterPlayedMemory? = null,
    debugTag: String? = null,
    onDebugLog: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    if (!enabled) {
        val staticLayoutRef = remember(resetKey, text) { arrayOfNulls<TextLayoutResult>(1) }
        Box(modifier = modifier.fillMaxWidth().clipToBounds()) {
            DiscreteTypewriterBox(
                text = text,
                revealKey = typewriterKey.ifEmpty { resetKey.toString() },
                enabled = typewriterEnabled,
                durationMs = typewriterDurationMs,
                layoutProvider = { staticLayoutRef[0] },
                playedMemory = typewriterPlayedMemory
            ) {
                Text(
                    text = text,
                    modifier = Modifier.fillMaxWidth(),
                    color = color,
                    fontSize = fontSize,
                    fontWeight = fontWeight,
                    style = style,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { staticLayoutRef[0] = it }
                )
            }
        }
        return
    }

    val scrollState = rememberScrollState()
    // 若未传入外部记忆容器（如标题模式），回退为组件内局部记忆，保持原有行为不变
    val effectiveMemory = progressMemory ?: remember { MarqueeProgressMemory() }
    val scrollingForwardRef = remember { booleanArrayOf(true) }
    // 标记当前挂载实例是否已完成首帧布局后的偏移同步，防止重挂载第 1 帧（maxValue == 0）误将记忆覆盖为 0
    val hasSyncedMountRef = remember { booleanArrayOf(false) }
    val currentKeyRef = remember { arrayOf<Any>(resetKey, text) }
    currentKeyRef[0] = resetKey
    currentKeyRef[1] = text

    fun emitDebug(event: String) {
        val tag = debugTag ?: return
        onDebugLog?.invoke("[Marquee][$tag] $event")
    }

    // 组件卸载时同步写回最后有效偏移与方向（仅在已完成挂载同步且 key 仍匹配时写入，防旧组件覆盖新歌词）
    DisposableEffect(effectiveMemory) {
        onDispose {
            val k = currentKeyRef[0]
            val t = currentKeyRef[1] as String
            if (hasSyncedMountRef[0] && scrollState.maxValue > 0) {
                val saved = effectiveMemory.saveIfMatching(
                    key = k,
                    content = t,
                    offsetPx = scrollState.value,
                    forward = scrollingForwardRef[0]
                )
                if (saved) {
                    emitDebug(
                        "onDispose 保存进度: offset=${scrollState.value}, maxScroll=${scrollState.maxValue}, " +
                            "forward=${scrollingForwardRef[0]}"
                    )
                }
            }
        }
    }

    val density = LocalDensity.current
    val speedPxPerSec = with(density) { speedDpPerSec.coerceIn(10f, 120f).dp.toPx() }.coerceAtLeast(12f)

    LaunchedEffect(
        resetKey,
        text,
        enabled,
        paused,
        speedPxPerSec,
        startPauseMs,
        endPauseMs,
        onlyWhenOverflow,
        scrollState.maxValue,
        effectiveMemory
    ) {
        val maxScroll = scrollState.maxValue

        // 1. 切歌/切句/文本变化时立即归零重置（即使处于暂停态，也不允许新歌词继承上一句偏移）
        if (!effectiveMemory.matches(resetKey, text)) {
            effectiveMemory.resetFor(resetKey, text)
            scrollingForwardRef[0] = true
            hasSyncedMountRef[0] = true
            scrollState.scrollTo(0)
            emitDebug("归零重置: resetTriggered=true, maxScroll=$maxScroll, paused=$paused")
        }

        // 2. 暂停时原地冻结当前偏移与方向（若尚未布局完成则不覆盖既有记忆）
        if (paused) {
            if (hasSyncedMountRef[0] && maxScroll > 0) {
                effectiveMemory.saveIfMatching(resetKey, text, scrollState.value, scrollingForwardRef[0])
                emitDebug(
                    "暂停保持进度: offset=${scrollState.value}, maxScroll=$maxScroll, " +
                        "forward=${scrollingForwardRef[0]}, resetTriggered=false"
                )
            }
            return@LaunchedEffect
        }

        // 3. 首帧尚未测量完成（maxScroll <= 0）时直接等待下一帧，绝不覆写 progressMemory 中的已保存偏移
        if (onlyWhenOverflow && maxScroll <= 0) return@LaunchedEffect
        if (maxScroll <= 0) return@LaunchedEffect

        // 4. 若为卸载后重新挂载（尚未同步本次挂载），从 progressMemory 读取并恢复偏移与方向，绝不先 scrollTo(0)
        val startPos: Int
        if (!hasSyncedMountRef[0]) {
            val savedBeforeClamp = effectiveMemory.savedOffsetPx
            val (restoredPos, restoredForward, resetTriggered) =
                effectiveMemory.restoreOrReset(resetKey, text, maxScroll)
            scrollingForwardRef[0] = restoredForward
            if (scrollState.value != restoredPos) {
                scrollState.scrollTo(restoredPos)
            }
            hasSyncedMountRef[0] = true
            startPos = restoredPos
            emitDebug(
                "重挂载恢复进度: savedOffset=$savedBeforeClamp, restoredOffset=$restoredPos, " +
                    "maxScroll=$maxScroll, forward=$restoredForward, resetTriggered=$resetTriggered"
            )
        } else {
            val clamped = scrollState.value.coerceIn(0, maxScroll)
            if (clamped != scrollState.value) {
                scrollState.scrollTo(clamped)
            }
            startPos = clamped
        }

        val fullDurationMs = computeMarqueeDurationMs(maxScroll, speedPxPerSec)
        val safeStartPause = startPauseMs.coerceAtLeast(100L)
        val safeEndPause = endPauseMs.coerceAtLeast(100L)

        try {
            val resumePlan = computeResumeSegment(
                currentPos = startPos,
                maxScroll = maxScroll,
                scrollingForward = scrollingForwardRef[0],
                speedPxPerSec = speedPxPerSec
            )
            if (resumePlan.needsMidwayResume) {
                emitDebug(
                    "中途续播: from=$startPos, to=${resumePlan.targetPos}, " +
                        "durationMs=${resumePlan.durationMs}, maxScroll=$maxScroll, forward=${scrollingForwardRef[0]}"
                )
                scrollState.animateScrollTo(
                    value = resumePlan.targetPos,
                    animationSpec = tween(durationMillis = resumePlan.durationMs, easing = LinearEasing)
                )
                if (scrollingForwardRef[0]) {
                    delay(safeEndPause)
                    scrollingForwardRef[0] = false
                    scrollState.animateScrollTo(
                        value = 0,
                        animationSpec = tween(durationMillis = fullDurationMs, easing = LinearEasing)
                    )
                }
                scrollingForwardRef[0] = true
            } else if (resumePlan.atEnd) {
                delay(safeEndPause)
                scrollingForwardRef[0] = false
                scrollState.animateScrollTo(
                    value = 0,
                    animationSpec = tween(durationMillis = fullDurationMs, easing = LinearEasing)
                )
                scrollingForwardRef[0] = true
            }

            while (true) {
                scrollingForwardRef[0] = true
                delay(safeStartPause)
                scrollState.animateScrollTo(
                    value = maxScroll,
                    animationSpec = tween(durationMillis = fullDurationMs, easing = LinearEasing)
                )
                delay(safeEndPause)
                scrollingForwardRef[0] = false
                scrollState.animateScrollTo(
                    value = 0,
                    animationSpec = tween(durationMillis = fullDurationMs, easing = LinearEasing)
                )
            }
        } finally {
            // 协程因 paused = true 或组件卸载取消时，同步保存最后有效偏移与方向（仅在 key 仍匹配时写入）
            if (hasSyncedMountRef[0] && maxScroll > 0) {
                val saved = effectiveMemory.saveIfMatching(
                    key = resetKey,
                    content = text,
                    offsetPx = scrollState.value,
                    forward = scrollingForwardRef[0]
                )
                if (saved) {
                    emitDebug(
                        "协程退出保存进度: offset=${scrollState.value}, maxScroll=$maxScroll, " +
                            "forward=${scrollingForwardRef[0]}"
                    )
                }
            }
        }
    }

    val textLayoutRef = remember(resetKey, text) { arrayOfNulls<TextLayoutResult>(1) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clipToBounds()
            .horizontalScroll(scrollState, enabled = false)
    ) {
        DiscreteTypewriterBox(
            text = text,
            revealKey = typewriterKey.ifEmpty { resetKey.toString() },
            enabled = typewriterEnabled,
            durationMs = typewriterDurationMs,
            layoutProvider = { textLayoutRef[0] },
            playedMemory = typewriterPlayedMemory
        ) {
            KaraokeLyricText(
                text = text,
                resetKey = resetKey,
                words = karaokeWords,
                wordByWordEnabled = wordByWordEnabled,
                offsetMs = karaokeOffsetMs,
                isPlaying = isPlaying,
                paused = paused,
                timelineSyncVersion = timelineSyncVersion,
                positionProvider = positionProvider,
                color = color,
                fontSize = fontSize,
                fontWeight = fontWeight,
                style = style,
                onTextLayout = { textLayoutRef[0] = it }
            )
        }
    }
}
