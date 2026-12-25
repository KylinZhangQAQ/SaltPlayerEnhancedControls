package com.spw.enhancedplayback

import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.lyrics.LyricsParser
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.SecondarySlotKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.alignWordsToText
import com.spw.enhancedplayback.ui.computeEffectiveLyricsPositionMs
import com.spw.enhancedplayback.ui.computeKaraokeProgress
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KaraokeWordHighlighterTest {

    @Test
    fun `SPL last word uses explicitEndMs accurately and plain LRC never fabricates word timings`() {
        val spl = """
            [00:10.000]风<00:10.500>吹<00:11.000>过[00:12.400]
            [00:15.000]普通LRC整句无逐字时间戳
        """.trimIndent()

        val lines = LyricsParser.parseLrc(spl)
        assertEquals(2, lines.size)

        // 第一行 SPL：首词 10000..10500，中词 10500..11000，尾词必须精确使用 explicitEndMs = 12400
        val line0 = lines[0]
        assertEquals("风吹过", line0.text)
        assertEquals(3, line0.words.size)
        assertEquals(LyricWord(10_000L, 10_500L, "风"), line0.words[0])
        assertEquals(LyricWord(10_500L, 11_000L, "吹"), line0.words[1])
        assertEquals(LyricWord(11_000L, 12_400L, "过"), line0.words[2])

        // 第二行普通 LRC：绝不伪造逐字时间
        val line1 = lines[1]
        assertEquals("普通LRC整句无逐字时间戳", line1.text)
        assertTrue(line1.words.isEmpty())
    }

    @Test
    fun `SPL without explicitEndMs falls back to next line start and normalizes out-of-order timestamps`() {
        val spl = """
            [00:05.000]你<00:05.800>好
            [00:08.500]世界
        """.trimIndent()

        val lines = LyricsParser.parseLrc(spl)
        assertEquals(2, lines.size)
        assertEquals(2, lines[0].words.size)
        // 无 explicitEndMs 时，尾词结束时间采用下一行开始时间 8500ms
        assertEquals(8_500L, lines[0].words[1].endMs)

        // 异常乱序/倒退时间戳应被安全规范化，绝不产生负时长
        val malformed = listOf(
            LyricWord(2_000L, 2_500L, "A"),
            LyricWord(1_800L, 1_500L, "B"),
            LyricWord(3_000L, 2_900L, "C")
        )
        val normalized = LyricsParser.normalizeWords(malformed, lineEndMs = 4_000L, hasExplicitEnd = true)
        assertEquals(3, normalized.size)
        assertTrue(normalized[1].startMs >= normalized[0].startMs)
        assertTrue(normalized[1].endMs >= normalized[1].startMs)
        assertTrue(normalized[2].endMs >= normalized[2].startMs)
    }

    @Test
    fun `aligns mixed CJK English punctuation and spaces accurately`() {
        val text = "Hello, 世界! Stay with me."
        val words = listOf(
            LyricWord(0L, 500L, "Hello, "),
            LyricWord(500L, 900L, "世"),
            LyricWord(900L, 1_300L, "界!"),
            LyricWord(1_300L, 1_800L, " Stay "),
            LyricWord(1_800L, 2_200L, "with "),
            LyricWord(2_200L, 2_800L, "me.")
        )

        val aligned = alignWordsToText(text, words)
        assertEquals(6, aligned.size)
        assertEquals("Hello, ", text.substring(aligned[0].startChar, aligned[0].endChar))
        assertEquals("世", text.substring(aligned[1].startChar, aligned[1].endChar))
        assertEquals("界!", text.substring(aligned[2].startChar, aligned[2].endChar))
        assertEquals(" Stay ", text.substring(aligned[3].startChar, aligned[3].endChar))
        assertEquals("with ", text.substring(aligned[4].startChar, aligned[4].endChar))
        assertEquals("me.", text.substring(aligned[5].startChar, aligned[5].endChar))

        // 空 words 时返回空对齐列表，触发普通 LRC 降级
        assertTrue(alignWordsToText(text, emptyList()).isEmpty())
    }

    @Test
    fun `timeline progress computes before-start, intra-word interpolation, gap hold, seek, and completion`() {
        val text = "风吹过"
        val aligned = alignWordsToText(
            text,
            listOf(
                LyricWord(1_000L, 2_000L, "风"),
                LyricWord(2_500L, 3_500L, "吹"),
                LyricWord(3_500L, 4_500L, "过")
            )
        )

        // 1) 句首前：全部未唱
        val before = computeKaraokeProgress(aligned, effectivePosMs = 800L)
        assertEquals(-1, before.wordIndex)
        assertEquals(0f, before.wordFraction)
        assertFalse(before.completed)

        // 2) 第一字中点：字内平滑进度 0.5f
        val midFirst = computeKaraokeProgress(aligned, effectivePosMs = 1_500L)
        assertEquals(0, midFirst.wordIndex)
        assertEquals(0.5f, midFirst.wordFraction, 0.001f)
        assertFalse(midFirst.completed)

        // 3) 词间停顿间隙（2000..2500）：保持第一字 100% 高亮，第二字尚未开始
        val inGap = computeKaraokeProgress(aligned, effectivePosMs = 2_250L)
        assertEquals(0, inGap.wordIndex)
        assertEquals(1f, inGap.wordFraction)
        assertFalse(inGap.completed)

        // 4) 快进/Seek 至第三字 25% 处
        val seekForward = computeKaraokeProgress(aligned, effectivePosMs = 3_750L)
        assertEquals(2, seekForward.wordIndex)
        assertEquals(0.25f, seekForward.wordFraction, 0.001f)

        // 5) 快退回第一字 20% 处
        val seekBackward = computeKaraokeProgress(aligned, effectivePosMs = 1_200L)
        assertEquals(0, seekBackward.wordIndex)
        assertEquals(0.2f, seekBackward.wordFraction, 0.001f)

        // 6) 整句唱完后：completed = true
        val after = computeKaraokeProgress(aligned, effectivePosMs = 5_000L)
        assertEquals(2, after.wordIndex)
        assertEquals(1f, after.wordFraction)
        assertTrue(after.completed)
    }

    @Test
    fun `offsetMs sign matches LyricsParser findActiveLineIndex with single compensation`() {
        val lines = LyricsParser.parseLrc("[00:10.000]A<00:11.000>B[00:12.000]")
        // 正 offsetMs (+500ms) 表示歌词延后 500ms：播到 10200ms 时有效位置为 9700ms（尚未激活）
        assertEquals(-1, LyricsParser.findActiveLineIndex(lines, positionMs = 10_200L, offsetMs = 500L))
        assertEquals(9_700L, computeEffectiveLyricsPositionMs(playbackPosMs = 10_200L, offsetMs = 500L))

        // 播到 11000ms 且 offsetMs=+500ms -> 有效位置 10500ms -> A 刚好唱到 50%
        assertEquals(0, LyricsParser.findActiveLineIndex(lines, positionMs = 11_000L, offsetMs = 500L))
        val aligned = alignWordsToText(lines[0].text, lines[0].words)
        val eff = computeEffectiveLyricsPositionMs(playbackPosMs = 11_000L, offsetMs = 500L)
        val progress = computeKaraokeProgress(aligned, eff)
        assertEquals(0, progress.wordIndex)
        assertEquals(0.5f, progress.wordFraction, 0.001f)

        // 负 offsetMs (-500ms) 表示歌词提前 500ms：播到 10000ms 时有效位置为 10500ms
        assertEquals(10_500L, computeEffectiveLyricsPositionMs(playbackPosMs = 10_000L, offsetMs = -500L))
    }

    @Test
    fun `slot snapshot propagates real words and offsetMs without affecting static bottom song meta`() {
        val song = SongIdentityState.fromTrack(TrackInfo(id = "t-karaoke", title = "七里香", artist = "周杰伦"))
        val words = listOf(LyricWord(1_000L, 1_500L, "窗"), LyricWord(1_500L, 2_000L, "外"))
        val state = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(1_000L, 2_000L, "窗外", words = words),
            lineIndex = 0,
            hasTimeline = true,
            offsetMs = 250L
        )
        val cfg = MiniLyricsConfig(
            enabled = true,
            wordByWordHighlight = true,
            animationType = LyricAnimationType.VERTICAL_SCROLL
        )

        val snap = assertNotNull(resolveMiniLyricsSlots(song, state, cfg, scrollPaused = false))
        assertEquals(words, snap.primary.words)
        assertEquals(250L, snap.primary.offsetMs)
        assertTrue(snap.primary.wordByWordEnabled)
        assertEquals(SecondarySlotKind.SONG_META, snap.secondary.kind)
        assertEquals("七里香 - 周杰伦", snap.secondary.text)

        // 纯翻译无原文回退行不应错误绑定原词列表
        val onlyTransState = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(2_000L, 4_000L, "", translation = "纯翻译行", words = words),
            lineIndex = 1,
            hasTimeline = true,
            offsetMs = 250L
        )
        val snapTrans = assertNotNull(resolveMiniLyricsSlots(song, onlyTransState, cfg, scrollPaused = false))
        assertEquals("纯翻译行", snapTrans.primary.text)
        assertTrue(snapTrans.primary.words.isEmpty())
        // 底部歌名-歌手 contentKey 依然保持完全一致
        assertEquals(snap.secondary.contentKey, snapTrans.secondary.contentKey)
    }
}
