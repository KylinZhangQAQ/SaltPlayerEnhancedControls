package com.spw.enhancedplayback

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.lyrics.LyricsParser
import com.spw.enhancedplayback.lyrics.LyricsSourceKind
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.lyrics.formatSeekbarPreviewTime
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import com.spw.enhancedplayback.playback.PlaybackMemoryManager
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.SeekbarPreviewPopupPositionProvider
import com.spw.enhancedplayback.ui.decodeSeekbarPreviewAnchor
import com.spw.enhancedplayback.ui.seekbarPreviewBodyKey
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SeekbarLyricPreviewTest {
    private val allVisible = MiniLyricsConfig(
        showTranslation = true,
        showTransliteration = true,
        wordByWordHighlight = true
    )

    private fun hostRuby(text: String, reading: String) =
        HostNativeRuby(text, listOf(HostNativeRubySpan(0, text.length, reading)))

    @Test
    fun `timeline lookup covers song start midpoint end gaps and lyric boundaries`() {
        val timeline = LyricsTimeline(
            trackKey = "t1",
            lines = listOf(
                LyricLine(10_000, 20_000, "Line 1"),
                LyricLine(20_000, 30_000, "Line 2"),
                LyricLine(40_000, 50_000, "Final")
            )
        )

        val before = resolveSeekbarLyricPreview(timeline, 0L, allVisible)
        assertEquals(-1, before.lineIndex)
        assertTrue(before.rows.isEmpty())
        assertEquals("00:00", formatSeekbarPreviewTime(before.targetTimeMs))
        assertEquals(-1, resolveSeekbarLyricPreview(timeline, 9_999L, allVisible).lineIndex)

        // 起点、句内、原句结束但下一句未开始：均属于当前开始时间所开启的行区间。
        assertEquals("Line 1", resolveSeekbarLyricPreview(timeline, 10_000L, allVisible).rows.single().text)
        assertEquals("Line 1", resolveSeekbarLyricPreview(timeline, 19_999L, allVisible).rows.single().text)
        assertEquals("Line 2", resolveSeekbarLyricPreview(timeline, 30_000L, allVisible).rows.single().text)
        assertEquals("Line 2", resolveSeekbarLyricPreview(timeline, 20_000L, allVisible).rows.single().text)
        assertEquals("Line 2", resolveSeekbarLyricPreview(timeline, 39_999L, allVisible).rows.single().text)
        assertEquals("Final", resolveSeekbarLyricPreview(timeline, 40_000L, allVisible).rows.single().text)
        assertEquals("Final", resolveSeekbarLyricPreview(timeline, 49_999L, allVisible).rows.single().text)

        // 最后一句结束边界与尾奏结束后不再错误显示上一句。
        assertFalse(resolveSeekbarLyricPreview(timeline, 50_000L, allVisible).hasLyrics)
        assertFalse(resolveSeekbarLyricPreview(timeline, 240_000L, allVisible).hasLyrics)
        assertEquals("02:00", formatSeekbarPreviewTime(120_000L))
    }

    @Test
    fun `midpoint timestamp selects the lyric covering that target without using playback clock`() {
        val timeline = LyricsTimeline(
            lines = listOf(
                LyricLine(118_000, 121_000, "前一句"),
                LyricLine(121_000, 125_000, "目标句"),
                LyricLine(125_000, 130_000, "后一句")
            )
        )
        val preview = resolveSeekbarLyricPreview(timeline, 120_000L, allVisible)
        assertEquals("前一句", preview.rows.single().text)
        assertEquals("02:00", formatSeekbarPreviewTime(preview.targetTimeMs))
        assertEquals("目标句", resolveSeekbarLyricPreview(timeline, 121_000L, allVisible).rows.single().text)
    }

    @Test
    fun `formats milliseconds downward and supports hour-long tracks`() {
        assertEquals("00:00", formatSeekbarPreviewTime(0L))
        assertEquals("00:00", formatSeekbarPreviewTime(999L))
        assertEquals("00:59", formatSeekbarPreviewTime(59_999L))
        assertEquals("01:00", formatSeekbarPreviewTime(60_000L))
        assertEquals("02:00", formatSeekbarPreviewTime(120_000L))
        assertEquals("59:59", formatSeekbarPreviewTime(3_599_999L))
        assertEquals("1:00:00", formatSeekbarPreviewTime(3_600_000L))
        assertEquals("00:00", formatSeekbarPreviewTime(-1L))
    }

    @Test
    fun `all multilingual role combinations render in original translation roman order`() {
        val line = LyricLine(
            startMs = 1_000L,
            endMs = 5_000L,
            text = "夜に駆ける",
            translation = "奔向夜色",
            transliteration = "ignored upstream",
            hostNativeRuby = hostRuby("夜に駆ける", "Yoru ni Kakeru")
        )
        val timeline = LyricsTimeline(lines = listOf(line))

        val both = resolveSeekbarLyricPreview(timeline, 1_500L, allVisible)
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION, LyricPreviewRowKind.TRANSLITERATION),
            both.rows.map { it.kind }
        )
        assertEquals(listOf("夜に駆ける", "奔向夜色", "Yoru ni Kakeru"), both.rows.map { it.text })

        val originalRoman = resolveSeekbarLyricPreview(
            timeline, 1_500L,
            allVisible.copy(showTranslation = false, showTransliteration = true)
        )
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLITERATION), originalRoman.rows.map { it.kind })

        val originalTranslation = resolveSeekbarLyricPreview(
            timeline, 1_500L,
            allVisible.copy(showTranslation = true, showTransliteration = false)
        )
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION), originalTranslation.rows.map { it.kind })

        val originalOnly = resolveSeekbarLyricPreview(
            timeline, 1_500L,
            allVisible.copy(showTranslation = false, showTransliteration = false)
        )
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL), originalOnly.rows.map { it.kind })
    }

    @Test
    fun `only translation and only roman remain distinct roles and obey existing switches`() {
        val onlyTranslation = LyricsTimeline(lines = listOf(LyricLine(1_000, 3_000, "", translation = "只有翻译")))
        val translationRows = resolveSeekbarLyricPreview(onlyTranslation, 1_500L, allVisible).rows
        assertEquals(listOf(LyricPreviewRowKind.TRANSLATION), translationRows.map { it.kind })
        assertEquals("只有翻译", translationRows.single().text)
        assertTrue(
            resolveSeekbarLyricPreview(onlyTranslation, 1_500L, allVisible.copy(showTranslation = false)).rows.isEmpty()
        )

        val onlyRoman = LyricsTimeline(lines = listOf(LyricLine(
            1_000, 3_000, "", transliteration = "ignored upstream",
            hostNativeRuby = hostRuby("嘿", "méi yǒu")
        )))
        val romanRows = resolveSeekbarLyricPreview(onlyRoman, 1_500L, allVisible).rows
        assertEquals(listOf(LyricPreviewRowKind.TRANSLITERATION), romanRows.map { it.kind })
        assertEquals("méi yǒu", romanRows.single().text)
        assertTrue(
            resolveSeekbarLyricPreview(onlyRoman, 1_500L, allVisible.copy(showTransliteration = false)).rows.isEmpty()
        )
    }

    @Test
    fun `translation stays bound to its own line and never shifts from a neighboring row`() {
        val timeline = LyricsTimeline(
            lines = listOf(
                LyricLine(1_000, 5_000, "No translation here"),
                LyricLine(5_000, 9_000, "Second line", translation = "第二行翻译"),
                LyricLine(
                    9_000, 13_000, "Third line", transliteration = "ignored upstream",
                    hostNativeRuby = hostRuby("Third line", "third roman")
                )
            )
        )
        val first = resolveSeekbarLyricPreview(timeline, 2_000L, allVisible)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL), first.rows.map { it.kind })
        val second = resolveSeekbarLyricPreview(timeline, 6_000L, allVisible)
        assertEquals(listOf("Second line", "第二行翻译"), second.rows.map { it.text })
        val third = resolveSeekbarLyricPreview(timeline, 10_000L, allVisible)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLITERATION), third.rows.map { it.kind })
        assertEquals(listOf("Third line", "third roman"), third.rows.map { it.text })
    }

    @Test
    fun `TTML explicit roles preserve parsed translation while preview never selects upstream transliteration`() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body><div>
                <p begin="00:10.000" end="00:15.000">
                  <span begin="00:10.000" end="00:12.000">Hello</span>
                  <span begin="00:12.000" end="00:14.000"> world</span>
                  <span begin="00:14.700" end="00:15.000" ttm:role="x-translation">你好</span>
                  <span begin="00:14.800" end="00:15.000" ttm:role="x-roman">ni hao</span>
                </p>
                <p begin="00:20.000" end="00:22.000">
                  <span ttm:role="x-roman">only roman</span>
                </p>
                <p begin="00:25.000" end="00:27.000">
                  <span ttm:role="x-translation">//</span>
                </p>
              </div></body>
            </tt>
        """.trimIndent()
        val parsed = LyricsParser.parseTtml(ttml)
        assertEquals(2, parsed.size)
        assertEquals("ni hao", parsed.first().transliteration)
        assertEquals("only roman", parsed.last().transliteration)
        val timeline = LyricsTimeline(lines = parsed)

        // 译文/上游音译的子时间戳略晚于原文，但 XML 角色明确属于同一个 <p>；译文保留，上游音译不再进入严格来源预览。
        val atEarly = resolveSeekbarLyricPreview(timeline, 10_500L, allVisible)
        assertEquals(listOf("Hello world", "你好"), atEarly.rows.map { it.text })
        val atLate = resolveSeekbarLyricPreview(timeline, 14_900L, allVisible)
        assertEquals(listOf("Hello world", "你好"), atLate.rows.map { it.text })

        val romanOnly = resolveSeekbarLyricPreview(timeline, 20_500L, allVisible)
        assertFalse(romanOnly.hasLyrics)
        assertTrue(romanOnly.rows.isEmpty())
    }

    @Test
    fun `SPL merges same timestamp original translation roman and ordinary LRC fabricates no word highlight`() {
        val spl = """
            [00:01.000]Hello<00:01.300> world[00:02.000]
            [00:01.000]你好
            [00:01.000]ni hao
            [00:03.000]Plain LRC line
        """.trimIndent()
        val parsed = LyricsParser.parseLrc(spl)
        assertEquals("ni hao", parsed.first().transliteration)
        val timeline = LyricsTimeline(lines = parsed)
        val rich = resolveSeekbarLyricPreview(timeline, 1_200L, allVisible)
        assertEquals(listOf("Hello world", "你好"), rich.rows.map { it.text })
        assertEquals(LyricPreviewRowKind.ORIGINAL, rich.rows[0].kind)
        assertEquals(0..4, rich.rows[0].highlightCharRange)
        assertNull(rich.rows[1].highlightCharRange)
        assertTrue(rich.rows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })

        val plain = resolveSeekbarLyricPreview(timeline, 3_500L, allVisible)
        assertEquals("Plain LRC line", plain.rows.single().text)
        assertNull(plain.rows.single().highlightCharRange)
        assertTrue(parsed.last().words.isEmpty())
    }

    @Test
    fun `real word timestamps highlight only the active original word and can be disabled`() {
        val line = LyricLine(
            startMs = 10_000L,
            endMs = 15_000L,
            text = "Hello world",
            translation = "你好世界",
            transliteration = "ignored upstream",
            hostNativeRuby = hostRuby("Hello world", "hello world roman"),
            words = listOf(
                LyricWord(10_000L, 10_500L, "Hello"),
                LyricWord(10_500L, 11_000L, "world")
            )
        )
        val timeline = LyricsTimeline(lines = listOf(line))
        val firstWord = resolveSeekbarLyricPreview(timeline, 10_250L, allVisible)
        assertEquals(0..4, firstWord.rows[0].highlightCharRange)
        assertNull(firstWord.rows[1].highlightCharRange)
        assertNull(firstWord.rows[2].highlightCharRange)

        val secondWord = resolveSeekbarLyricPreview(timeline, 10_750L, allVisible)
        assertEquals(6..10, secondWord.rows[0].highlightCharRange)

        val disabled = resolveSeekbarLyricPreview(timeline, 10_250L, allVisible.copy(wordByWordHighlight = false))
        assertNull(disabled.rows[0].highlightCharRange)
    }

    @Test
    fun `offset is applied once to lookup while displayed target remains the real seek position`() {
        val timeline = LyricsTimeline(
            lines = listOf(
                LyricLine(
                    10_000L, 15_000L, "Delayed line",
                    words = listOf(LyricWord(10_000L, 11_000L, "Delayed"), LyricWord(11_000L, 12_000L, "line"))
                )
            ),
            offsetMs = 500L
        )
        assertFalse(resolveSeekbarLyricPreview(timeline, 10_200L, allVisible).hasLyrics)
        val hit = resolveSeekbarLyricPreview(timeline, 10_500L, allVisible)
        assertEquals(10_000L, hit.effectiveTimeMs)
        assertEquals(10_500L, hit.targetTimeMs)
        assertEquals("00:10", formatSeekbarPreviewTime(hit.targetTimeMs))
        assertEquals(0..6, hit.rows[0].highlightCharRange)

        val negativeOffset = timeline.copy(offsetMs = -500L)
        assertTrue(resolveSeekbarLyricPreview(negativeOffset, 9_500L, allVisible).hasLyrics)
        assertFalse(resolveSeekbarLyricPreview(negativeOffset, 9_499L, allVisible).hasLyrics)
    }

    @Test
    fun `unsorted duplicate malformed and empty lines normalize deterministically without crashing`() {
        val raw = listOf(
            LyricLine(20_000L, 25_000L, "Second"),
            LyricLine(10_000L, 15_000L, "First", translation = "第一"),
            LyricLine(20_000L, 24_000L, "Second", translation = "第二"),
            LyricLine(-500L, -100L, "Negative clamps to zero"),
            LyricLine(30_000L, 31_000L, ""),
            LyricLine(32_000L, 33_000L, "//", translation = " / "),
            LyricLine(40_000L, 41_000L, "A", translation = "译A"),
            LyricLine(40_000L, 41_000L, "B", translation = "译B")
        )
        val timeline = LyricsTimeline(lines = raw)
        val atZero = resolveSeekbarLyricPreview(timeline, 0L, allVisible)
        assertEquals("Negative clamps to zero", atZero.rows.single().text)
        val first = resolveSeekbarLyricPreview(timeline, 12_000L, allVisible)
        assertEquals(listOf("First", "第一"), first.rows.map { it.text })
        val merged = resolveSeekbarLyricPreview(timeline, 21_000L, allVisible)
        assertEquals(listOf("Second", "第二"), merged.rows.map { it.text })
        val distinct = resolveSeekbarLyricPreview(timeline, 40_500L, allVisible)
        assertEquals(listOf("A", "译A"), distinct.rows.map { it.text })
        assertFalse(resolveSeekbarLyricPreview(LyricsTimeline(), 1_000L, allVisible).hasLyrics)
    }

    @Test
    fun `preview popup position mirrors native centering flip clamp and scaled margins`() {
        val window = IntSize(1_000, 600)
        val popup = IntSize(200, 80)
        val provider = SeekbarPreviewPopupPositionProvider(
            anchorOffsetX = 500, anchorOffsetY = 100, edgeMarginPx = 4, verticalGapPx = 8
        )
        assertEquals(
            IntOffset(400, 12),
            provider.calculatePosition(IntRect(0, 0, 1000, 600), window, LayoutDirection.Ltr, popup)
        )
        // 左侧、右侧越界时分别夹在 4 px 安全边距。
        assertEquals(
            IntOffset(4, 12),
            provider.copy(anchorOffsetX = 5).calculatePosition(IntRect(0, 0, 1000, 600), window, LayoutDirection.Ltr, popup)
        )
        assertEquals(
            IntOffset(796, 12),
            provider.copy(anchorOffsetX = 990).calculatePosition(IntRect(0, 0, 1000, 600), window, LayoutDirection.Ltr, popup)
        )
        // 上方空间不足时翻转到指针下方。
        assertEquals(
            IntOffset(400, 58),
            provider.copy(anchorOffsetY = 50).calculatePosition(IntRect(0, 0, 1000, 600), window, LayoutDirection.Ltr, popup)
        )
        // 窗口较矮时在下方也夹在安全边距内，不超出窗口底部。
        val shortWindow = IntSize(500, 300)
        assertEquals(
            IntOffset(150, 16),
            provider.copy(anchorOffsetX = 250, anchorOffsetY = 250).calculatePosition(
                IntRect(0, 0, 500, 300), shortWindow, LayoutDirection.Ltr, IntSize(200, 280)
            )
        )
        // 150% 缩放对应 4dp=6px、8dp=12px：间距随 DPI 调整。
        val scaled = SeekbarPreviewPopupPositionProvider(5, 100, edgeMarginPx = 6, verticalGapPx = 12)
        assertEquals(
            IntOffset(6, 112),
            scaled.calculatePosition(IntRect(0, 0, 1500, 900), IntSize(1500, 900), LayoutDirection.Ltr, IntSize(300, 120))
        )
    }

    @Test
    fun `packed native anchor decodes both signed float coordinates`() {
        fun pack(x: Float, y: Float): Long =
            (java.lang.Float.floatToRawIntBits(x).toLong() shl 32) or
                (java.lang.Float.floatToRawIntBits(y).toLong() and 0xffffffffL)
        assertEquals(123 to 456, decodeSeekbarPreviewAnchor(pack(123.4f, 456.4f)))
        assertEquals(-7 to 12, decodeSeekbarPreviewAnchor(pack(-7.4f, 11.6f)))
        assertEquals(0 to 0, decodeSeekbarPreviewAnchor(pack(0f, 0f)))
    }

    @Test
    fun `visual crossfade key ignores millisecond tick but reacts to word and auxiliary row changes`() {
        val line = LyricLine(
            10_000, 15_000, "Hello world", translation = "你好世界",
            words = listOf(LyricWord(10_000, 10_500, "Hello"), LyricWord(10_500, 11_000, "world"))
        )
        val timeline = LyricsTimeline(lines = listOf(line))
        val a = resolveSeekbarLyricPreview(timeline, 10_250, allVisible)
        val sameWordLater = resolveSeekbarLyricPreview(timeline, 10_260, allVisible)
        val nextWord = resolveSeekbarLyricPreview(timeline, 10_750, allVisible)
        val noTranslation = resolveSeekbarLyricPreview(timeline, 10_250, allVisible.copy(showTranslation = false))
        assertEquals(seekbarPreviewBodyKey(a), seekbarPreviewBodyKey(sameWordLater))
        assertTrue(seekbarPreviewBodyKey(a) != seekbarPreviewBodyKey(nextWord))
        assertTrue(seekbarPreviewBodyKey(a) != seekbarPreviewBodyKey(noTranslation))
    }

    @Test
    fun `coordinator exposes complete JMX timeline with preview only and clears it on track switch`(
        @TempDir tempDir: Path
    ) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"),
            logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) },
            seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memory)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>
        var snapshot: SpwLyricsJmxClient.Snapshot? = null
        // 明确关闭增强迷你歌词，只开启进度条预览：时间轴仍必须同步。
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub,
            logger = logger,
            configProvider = { MiniLyricsConfig(enabled = false, seekbarPreviewEnabled = true, showTranslation = true) },
            jmxReader = { snapshot }
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(0L)
            snapshot = SpwLyricsJmxClient.Snapshot(
                sessionId = "s1", revision = 7L, trackRevision = 3L, trackKey = "t1", trackId = "t1",
                path = "", title = "Song", artist = "Artist", album = "", durationMs = 200_000L,
                origin = "plugin", source = "qq", sourceName = "QQ音乐", format = "lrc", ttml = "",
                spl = "[00:10.00]第一句\n[00:10.00]第一句译文\n[00:30.00]Second line\n[00:30.00]第二句译文\n[00:50.00]Final",
                offsetMs = 250L, status = "ready", updating = false, updatedAtNanos = 1L
            )
            coordinator.tick()
            // 当前播放位置为 0 时主迷你歌词没有当前句，但预览时间轴已经完整可用。
            assertNull(coordinator.state.value.currentLine)
            val timeline = coordinator.previewTimeline.value
            assertEquals("id:t1", timeline.trackKey)
            assertEquals(3, timeline.lines.size)
            assertEquals(250L, timeline.offsetMs)
            assertEquals(LyricsSourceKind.SPW_LYRICS_JMX, timeline.sourceKind)
            val preview = resolveSeekbarLyricPreview(timeline, 10_500L, MiniLyricsConfig(showTranslation = true))
            assertEquals(listOf("第一句", "第一句译文"), preview.rows.map { it.text })
            assertEquals(10_250L, preview.effectiveTimeMs)

            trackFlow.value = TrackInfo(id = "t2", title = "Next", artist = "Artist", durationMs = 180_000L)
            hub.onPositionUpdated(0L)
            snapshot = null
            coordinator.tick()
            val cleared = coordinator.previewTimeline.value
            assertEquals("id:t2", cleared.trackKey)
            assertTrue(cleared.lines.isEmpty())
            assertEquals(LyricsSourceKind.NONE, cleared.sourceKind)
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }
}
