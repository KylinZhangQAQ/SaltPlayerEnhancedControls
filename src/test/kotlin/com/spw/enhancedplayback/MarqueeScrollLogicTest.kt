package com.spw.enhancedplayback

import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.ui.MarqueeProgressMemory
import com.spw.enhancedplayback.ui.MenuPopupTracker
import com.spw.enhancedplayback.ui.computeMarqueeDurationMs
import com.spw.enhancedplayback.ui.computeResumeSegment
import com.spw.enhancedplayback.ui.shouldScrollSecondaryLyric
import com.spw.enhancedplayback.ui.shouldWantMiniLyrics
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MarqueeScrollLogicTest {

    @Test
    fun `computes proportional marquee duration and respects bounds`() {
        assertEquals(0, computeMarqueeDurationMs(distancePx = 0, speedPxPerSec = 50f))
        assertEquals(4_000, computeMarqueeDurationMs(distancePx = 200, speedPxPerSec = 50f))
        // 极短溢出兜底 600ms，超长文本封顶 45_000ms
        assertEquals(600, computeMarqueeDurationMs(distancePx = 5, speedPxPerSec = 50f))
        assertEquals(45_000, computeMarqueeDurationMs(distancePx = 10_000, speedPxPerSec = 20f))
    }

    @Test
    fun `resumes from paused midway offset without jumping back to zero`() {
        // 正向滚动中途暂停：应继续向 maxScroll 滚动剩余距离 200px
        val forward = computeResumeSegment(
            currentPos = 100,
            maxScroll = 300,
            scrollingForward = true,
            speedPxPerSec = 50f
        )
        assertTrue(forward.needsMidwayResume)
        assertFalse(forward.atEnd)
        assertEquals(300, forward.targetPos)
        assertEquals(4_000, forward.durationMs)

        // 反向回滚中途暂停：应继续向 0 回滚剩余距离 100px
        val backward = computeResumeSegment(
            currentPos = 100,
            maxScroll = 300,
            scrollingForward = false,
            speedPxPerSec = 50f
        )
        assertTrue(backward.needsMidwayResume)
        assertFalse(backward.atEnd)
        assertEquals(0, backward.targetPos)
        assertEquals(2_000, backward.durationMs)
    }

    @Test
    fun `handles start, end, and non-overflow states cleanly on resume`() {
        val atStart = computeResumeSegment(currentPos = 0, maxScroll = 300, scrollingForward = true, speedPxPerSec = 50f)
        assertFalse(atStart.needsMidwayResume)
        assertFalse(atStart.atEnd)

        val atEnd = computeResumeSegment(currentPos = 300, maxScroll = 300, scrollingForward = true, speedPxPerSec = 50f)
        assertFalse(atEnd.needsMidwayResume)
        assertTrue(atEnd.atEnd)
        assertEquals(0, atEnd.targetPos)

        val noOverflow = computeResumeSegment(currentPos = 0, maxScroll = 0, scrollingForward = true, speedPxPerSec = 50f)
        assertFalse(noOverflow.needsMidwayResume)
        assertFalse(noOverflow.atEnd)
        assertEquals(0, noOverflow.durationMs)
    }

    @Test
    fun `enables independent secondary marquee only for real translation or transliteration`() {
        val bilingual = LyricLine(
            startMs = 0L,
            endMs = 5_000L,
            text = "Short original",
            translation = "这是一段非常非常长、可能会超出底栏可视区域的中文翻译文本",
            transliteration = "romaji line"
        )
        val cfgTransOn = MiniLyricsConfig(showTranslation = true, showTransliteration = false)
        val cfgTransOffRomanOn = MiniLyricsConfig(showTranslation = false, showTransliteration = true)
        val cfgBothOff = MiniLyricsConfig(showTranslation = false, showTransliteration = false)

        // 双语开启翻译 -> 第二行翻译启用独立 MarqueeText
        assertTrue(shouldScrollSecondaryLyric(bilingual, cfgTransOn))
        // 关闭翻译开启音译 -> 第二行音译启用独立 MarqueeText
        assertTrue(shouldScrollSecondaryLyric(bilingual, cfgTransOffRomanOn))
        // 关闭翻译与音译 -> 第二行回退曲名-歌手，使用原省略号逻辑
        assertFalse(shouldScrollSecondaryLyric(bilingual, cfgBothOff))
    }

    @Test
    fun `keeps fallback subtitle and translation-only lyrics free from duplicate scrolling`() {
        val cfg = MiniLyricsConfig(showTranslation = true, showTransliteration = false)

        // 无翻译（或占位符 //）-> 回退副标题，不启用翻译跑马灯
        val noTrans = LyricLine(startMs = 0L, endMs = 4_000L, text = "单语原文歌词", translation = "//")
        assertFalse(shouldScrollSecondaryLyric(noTrans, cfg))
        val (p1, s1) = MiniLyricsCoordinator.formatDisplayLines(noTrans, cfg, "曲名 - 歌手")
        assertEquals("单语原文歌词", p1)
        assertEquals("曲名 - 歌手", s1)

        // 纯翻译（无原文）-> 翻译提升至第一行，第二行为回退副标题，避免重复展示与多余跑马灯
        val onlyTrans = LyricLine(startMs = 0L, endMs = 4_000L, text = "", translation = "只有中文翻译的歌词")
        assertFalse(shouldScrollSecondaryLyric(onlyTrans, cfg))
        val (p2, s2) = MiniLyricsCoordinator.formatDisplayLines(onlyTrans, cfg, "曲名 - 歌手")
        assertEquals("只有中文翻译的歌词", p2)
        assertEquals("曲名 - 歌手", s2)

        // 无歌词 -> false
        assertFalse(shouldScrollSecondaryLyric(null, cfg))
    }

    @Test
    fun `progress memory preserves forward and backward offsets across unmount and remount`() {
        val primary = MarqueeProgressMemory()
        val secondary = MarqueeProgressMemory()

        // 1) 原文正向滚动中途暂停并卸载 -> 保存偏移 180 与 forward=true
        primary.resetFor("LYRICS:t1:0", "Long original line")
        assertTrue(primary.saveIfMatching("LYRICS:t1:0", "Long original line", offsetPx = 180, forward = true))

        // 2) 翻译反向滚动中途暂停并卸载 -> 独立保存偏移 95 与 forward=false，两行互不干扰
        secondary.resetFor("LYRICS_SUB:t1:0", "超长中文翻译行")
        assertTrue(secondary.saveIfMatching("LYRICS_SUB:t1:0", "超长中文翻译行", offsetPx = 95, forward = false))

        // 3) 模拟歌词分支重新挂载：原文恢复 180/true，翻译恢复 95/false，均不触发归零重置
        val (pOff, pFwd, pReset) = primary.restoreOrReset("LYRICS:t1:0", "Long original line", maxScroll = 400)
        assertEquals(180, pOff)
        assertTrue(pFwd)
        assertFalse(pReset)
        val pPlan = computeResumeSegment(pOff, maxScroll = 400, scrollingForward = pFwd, speedPxPerSec = 50f)
        assertTrue(pPlan.needsMidwayResume)
        assertEquals(400, pPlan.targetPos)

        val (sOff, sFwd, sReset) = secondary.restoreOrReset("LYRICS_SUB:t1:0", "超长中文翻译行", maxScroll = 300)
        assertEquals(95, sOff)
        assertFalse(sFwd)
        assertFalse(sReset)
        val sPlan = computeResumeSegment(sOff, maxScroll = 300, scrollingForward = sFwd, speedPxPerSec = 50f)
        assertTrue(sPlan.needsMidwayResume)
        assertEquals(0, sPlan.targetPos)
    }

    @Test
    fun `progress memory resets on resetKey or text change and blocks stale coroutine writes`() {
        val memory = MarqueeProgressMemory()
        memory.resetFor("LYRICS:t1:1", "First line")
        assertTrue(memory.saveIfMatching("LYRICS:t1:1", "First line", offsetPx = 220, forward = true))

        // resetKey 变化（切句/切歌）-> 归零重置
        val (off1, fwd1, reset1) = memory.restoreOrReset("LYRICS:t1:2", "Second line", maxScroll = 350)
        assertEquals(0, off1)
        assertTrue(fwd1)
        assertTrue(reset1)

        // 旧协程退出尝试回写旧 key -> 被拒绝，绝不覆盖新歌词进度
        assertFalse(memory.saveIfMatching("LYRICS:t1:1", "First line", offsetPx = 225, forward = false))
        assertEquals(0, memory.savedOffsetPx)
        assertTrue(memory.scrollingForward)

        // 同 key 但文本变化 -> 同样归零重置
        assertTrue(memory.saveIfMatching("LYRICS:t1:2", "Second line", offsetPx = 140, forward = false))
        val (off2, fwd2, reset2) = memory.restoreOrReset("LYRICS:t1:2", "Second line edited", maxScroll = 350)
        assertEquals(0, off2)
        assertTrue(fwd2)
        assertTrue(reset2)
    }

    @Test
    fun `progress memory clamps on smaller maxScroll and survives repeated hover cycles`() {
        val memory = MarqueeProgressMemory()
        memory.resetFor("LYRICS:t1:3", "Very long lyric")

        // 连续多次悬停 -> 移出 -> 悬停 -> 移出，进度逐步推进不丢失
        assertTrue(memory.saveIfMatching("LYRICS:t1:3", "Very long lyric", offsetPx = 120, forward = true))
        assertEquals(Triple(120, true, false), memory.restoreOrReset("LYRICS:t1:3", "Very long lyric", maxScroll = 500))

        assertTrue(memory.saveIfMatching("LYRICS:t1:3", "Very long lyric", offsetPx = 360, forward = true))
        // 窗口变窄导致 maxScroll 缩小至 250 -> 偏移自动约束至 250（终点态）
        val (clampedOff, fwd, reset) = memory.restoreOrReset("LYRICS:t1:3", "Very long lyric", maxScroll = 250)
        assertEquals(250, clampedOff)
        assertTrue(fwd)
        assertFalse(reset)
        val endPlan = computeResumeSegment(clampedOff, maxScroll = 250, scrollingForward = fwd, speedPxPerSec = 50f)
        assertTrue(endPlan.atEnd)
        assertEquals(0, endPlan.targetPos)

        // 起点恢复（0）
        assertTrue(memory.saveIfMatching("LYRICS:t1:3", "Very long lyric", offsetPx = 0, forward = true))
        val (startOff, startFwd, startReset) = memory.restoreOrReset("LYRICS:t1:3", "Very long lyric", maxScroll = 250)
        assertEquals(0, startOff)
        assertTrue(startFwd)
        assertFalse(startReset)
        val startPlan = computeResumeSegment(startOff, maxScroll = 250, scrollingForward = startFwd, speedPxPerSec = 50f)
        assertFalse(startPlan.needsMidwayResume)
        assertFalse(startPlan.atEnd)
    }

    @Test
    fun `menu popup tracker pins bottom bar while menu is open and ignores unrelated popups`() {
        val tracker = MenuPopupTracker()
        val moreMenuPopup = Any()
        val audioOutputPopup = Any()
        val unrelatedPagePopup = Any()

        // 1) 在 MiniPlayerMenu 组合期间登记两个底栏弹窗（初始均关闭）
        assertFalse(tracker.registerAndEvaluate(moreMenuPopup, isExpanded = false))
        assertFalse(tracker.registerAndEvaluate(audioOutputPopup, isExpanded = false))

        // 2) 其他页面的无关弹窗变化应被忽略（返回 null）
        assertNull(tracker.onPopupStateChanged(unrelatedPagePopup, expanded = true))

        // 3) 点击三个点打开菜单：即便此时底栏失去 hover，wantMiniLyrics 也必须保持 false（不卸载菜单、不闪烁）
        assertEquals(true, tracker.onPopupStateChanged(moreMenuPopup, expanded = true))
        assertFalse(
            shouldWantMiniLyrics(
                miniLyricsEnabled = true,
                restoreOnHover = true,
                hovered = false,
                menuPopupOpen = true
            )
        )

        // 4) 连续开关 10 次无状态残留
        repeat(10) {
            assertEquals(false, tracker.onPopupStateChanged(moreMenuPopup, expanded = false))
            assertTrue(
                shouldWantMiniLyrics(
                    miniLyricsEnabled = true,
                    restoreOnHover = true,
                    hovered = false,
                    menuPopupOpen = false
                )
            )
            assertEquals(true, tracker.onPopupStateChanged(moreMenuPopup, expanded = true))
            assertFalse(
                shouldWantMiniLyrics(
                    miniLyricsEnabled = true,
                    restoreOnHover = true,
                    hovered = false,
                    menuPopupOpen = true
                )
            )
        }

        // 5) 两个弹窗同时存在时，只有全部关闭才释放底栏锁定
        assertEquals(true, tracker.onPopupStateChanged(audioOutputPopup, expanded = true))
        assertEquals(true, tracker.onPopupStateChanged(moreMenuPopup, expanded = false))
        assertEquals(false, tracker.onPopupStateChanged(audioOutputPopup, expanded = false))
    }
}
