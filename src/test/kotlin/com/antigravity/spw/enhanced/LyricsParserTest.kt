package com.antigravity.spw.enhanced

import com.antigravity.spw.enhanced.config.MiniLyricsConfig
import com.antigravity.spw.enhanced.lyrics.LyricsParser
import com.antigravity.spw.enhanced.lyrics.MiniLyricsCoordinator
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LyricsParserTest {

    @Test
    fun `parses ttml with word spans, translation, transliteration, and ignores bg`() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:10.000" end="00:15.000">
                    <span begin="00:10.000" end="00:11.000">Hello </span>
                    <span begin="00:11.000" end="00:12.500">world</span>
                    <span ttm:role="x-bg">(oh yeah)</span>
                    <span ttm:role="x-translation">你好世界</span>
                    <span ttm:role="x-roman">ni hao shi jie</span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val lines = LyricsParser.parseTtml(ttml)
        assertEquals(1, lines.size)
        val line = lines[0]
        assertEquals(10_000L, line.startMs)
        assertEquals(15_000L, line.endMs)
        assertEquals("Hello world", line.text)
        assertEquals("你好世界", line.translation)
        assertEquals("ni hao shi jie", line.transliteration)
        assertEquals(2, line.words.size)

        val (primary, secondary) = MiniLyricsCoordinator.formatDisplayLines(
            line,
            MiniLyricsConfig(showTranslation = true, showTransliteration = false),
            fallbackSubtitle = "Song - Artist"
        )
        assertEquals("Hello world", primary)
        assertEquals("你好世界", secondary)
    }

    @Test
    fun `parses spw-lyrics spl format with trailing end timestamp and leading word before angle tag`() {
        // 还原 Don't Wanna Know (QQ音乐 SPW-Lyrics SPL 格式)：原文行带行尾结束时间戳，翻译行无结束时间戳
        val spl = """
            [00:10.000]I<00:10.200> don't<00:10.500> wanna<00:10.800> know[00:11.500]
            [00:10.000]我不想知道
            [00:12.000]Kind<00:12.300> of<00:12.600> dress<00:12.900> you're<00:13.200> wearing[00:14.000]
            [00:12.000]你正穿着怎样的连衣裙
        """.trimIndent()

        val lines = LyricsParser.parseLrc(spl)
        assertEquals(2, lines.size)
        assertEquals("I don't wanna know", lines[0].text)
        assertEquals("我不想知道", lines[0].translation)
        assertEquals(10_000L, lines[0].startMs)
        assertEquals(11_500L, lines[0].endMs)
        assertEquals(4, lines[0].words.size)
        assertEquals("I", lines[0].words[0].text)

        val (primary, secondary) = MiniLyricsCoordinator.formatDisplayLines(
            lines[0],
            MiniLyricsConfig(showTranslation = true),
            fallbackSubtitle = "Don't Wanna Know - Maroon 5"
        )
        assertEquals("I don't wanna know", primary)
        assertEquals("我不想知道", secondary)
    }

    @Test
    fun `parses enhanced lrc and merges same-timestamp translation`() {
        val lrc = """
            [00:05.00]<00:05.00>I <00:05.50>just <00:06.00>want
            [00:05.00]我只是想
            [00:10.50]To be with you
        """.trimIndent()

        val lines = LyricsParser.parseLrc(lrc)
        assertEquals(2, lines.size)
        assertEquals("I just want", lines[0].text)
        assertEquals("我只是想", lines[0].translation)
        assertEquals(3, lines[0].words.size)
        assertEquals("To be with you", lines[1].text)
    }

    @Test
    fun `applies offsetMs once in findActiveLineIndex`() {
        val lrc = """
            [00:10.00]Line 1
            [00:20.00]Line 2
        """.trimIndent()
        val lines = LyricsParser.parseLrc(lrc)

        // offsetMs = +2000 means lyrics appear 2s later: at pos=11000 -> effective=9000 -> before Line 1
        assertEquals(-1, LyricsParser.findActiveLineIndex(lines, positionMs = 11_000L, offsetMs = 2_000L))
        // at pos=12500 -> effective=10500 -> Line 1
        assertEquals(0, LyricsParser.findActiveLineIndex(lines, positionMs = 12_500L, offsetMs = 2_000L))
        // at pos=22000 -> effective=20000 -> Line 2
        assertEquals(1, LyricsParser.findActiveLineIndex(lines, positionMs = 22_000L, offsetMs = 2_000L))
        assertTrue(lines.isNotEmpty())
    }
}
