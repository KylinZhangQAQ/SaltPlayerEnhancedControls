package com.antigravity.spw.enhanced

import com.antigravity.spw.enhanced.compat.SpwLyricsJmxClient
import com.antigravity.spw.enhanced.config.MiniLyricsConfig
import com.antigravity.spw.enhanced.config.PlaybackMemoryConfig
import com.antigravity.spw.enhanced.logger.LogLevel
import com.antigravity.spw.enhanced.logger.PluginLogger
import com.antigravity.spw.enhanced.lyrics.LyricLine
import com.antigravity.spw.enhanced.lyrics.LyricsParser
import com.antigravity.spw.enhanced.lyrics.MiniLyricsCoordinator
import com.antigravity.spw.enhanced.playback.PlaybackMemoryManager
import com.antigravity.spw.enhanced.playback.PlaybackStateHub
import com.antigravity.spw.enhanced.playback.TrackInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNull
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

    @Test
    fun `handles partial translation with slash placeholders like In the Name of Father`() {
        // 模拟 QQ 音乐《以父之名》部分翻译 LRC/SPL：前奏意大利语带中文翻译，主体中文句翻译轨为 "//" 或全角/空格变体
        val spl = """
            [00:18.000]Questo<00:18.400> è<00:18.700> il<00:19.000> momento[00:21.000]
            [00:18.000]这是荣耀的时刻
            [00:55.000]微凉的晨露<00:56.200> 沾湿黑礼服[00:58.500]
            [00:55.000]//
            [00:59.000]石板路有雾<01:00.200> 父在低诉[01:02.500]
            [00:59.000] / / 
            [01:03.000]无奈的觉悟<01:04.200> 只能更残酷[01:06.500]
            [01:03.000]／／
            [01:07.000]//
            [01:10.000]一切都为了<01:11.000> 荣耀的圣徒[01:13.000]
        """.trimIndent()

        val lines = LyricsParser.parseLrc(spl)
        // 孤立占位行 [01:07.000]// 应被跳过，不生成伪歌词行
        assertEquals(5, lines.size)

        // 1) 有翻译的意大利语句：原文与中文翻译正常显示
        assertEquals("Questo è il momento", lines[0].text)
        assertEquals("这是荣耀的时刻", lines[0].translation)
        val (p0, s0) = MiniLyricsCoordinator.formatDisplayLines(
            lines[0],
            MiniLyricsConfig(showTranslation = true),
            fallbackSubtitle = "以父之名 - 周杰伦"
        )
        assertEquals("Questo è il momento", p0)
        assertEquals("这是荣耀的时刻", s0)

        // 2) 翻译轨为 "//"、"/ /"、"／／" 的中文句：translation 为 null，第二行平滑回退为曲名 - 歌手
        for (idx in 1..4) {
            assertNull(lines[idx].translation, "Line $idx should not keep placeholder translation")
            val (primary, secondary) = MiniLyricsCoordinator.formatDisplayLines(
                lines[idx],
                MiniLyricsConfig(showTranslation = true),
                fallbackSubtitle = "以父之名 - 周杰伦"
            )
            assertEquals(lines[idx].text, primary)
            assertEquals("以父之名 - 周杰伦", secondary)
        }
    }

    @Test
    fun `handles monolingual lyrics without translation`() {
        val lrc = """
            [00:10.00]晴天突然下起雨
            [00:15.00]故事的小黄花
        """.trimIndent()

        val lines = LyricsParser.parseLrc(lrc)
        assertEquals(2, lines.size)
        assertNull(lines[0].translation)
        assertNull(lines[1].translation)
        val (primary, secondary) = MiniLyricsCoordinator.formatDisplayLines(
            lines[0],
            MiniLyricsConfig(showTranslation = true),
            fallbackSubtitle = "晴天 - 周杰伦"
        )
        assertEquals("晴天突然下起雨", primary)
        assertEquals("晴天 - 周杰伦", secondary)
    }

    @Test
    fun `handles empty translation string, ttml slash placeholder, and preserves legitimate slashes`() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata">
              <body>
                <div>
                  <p begin="00:05.000" end="00:08.000">
                    <span>微凉的晨露</span>
                    <span ttm:role="x-translation">//</span>
                  </p>
                  <p begin="00:08.000" end="00:12.000">
                    <span>Past // Present</span>
                    <span ttm:role="x-translation">过去 // 现在</span>
                  </p>
                  <p begin="00:12.000" end="00:15.000">
                    <span>Empty sub line</span>
                    <span ttm:role="x-translation">   </span>
                  </p>
                </div>
              </body>
            </tt>
        """.trimIndent()

        val lines = LyricsParser.parseTtml(ttml)
        assertEquals(3, lines.size)
        assertNull(lines[0].translation)
        assertEquals("过去 // 现在", lines[1].translation)
        assertNull(lines[2].translation)

        // 防御性验证：即使直接构造含 "//" 的 LyricLine，formatDisplayLines 也不输出 "//"
        val rawPlaceholderLine = LyricLine(startMs = 0L, endMs = 3000L, text = "测试原文", translation = "//")
        val (p, s) = MiniLyricsCoordinator.formatDisplayLines(
            rawPlaceholderLine,
            MiniLyricsConfig(showTranslation = true),
            fallbackSubtitle = "测试歌曲 - 测试歌手"
        )
        assertEquals("测试原文", p)
        assertEquals("测试歌曲 - 测试歌手", s)
    }

    @Test
    fun `preserves slot alignment when translation is placeholder and transliteration exists, and handles mismatched counts`() {
        val lrc = """
            [00:10.00]Line A
            [00:10.00]//
            [00:10.00]rain ei
            [00:15.00]Line B
            [00:20.00]Line C
            [00:20.00]第三行翻译
        """.trimIndent()

        val lines = LyricsParser.parseLrc(lrc)
        assertEquals(3, lines.size)

        // 原文 + // + 音译：音译不能错位进入 translation 槽
        assertEquals("Line A", lines[0].text)
        assertNull(lines[0].translation)
        assertEquals("rain ei", lines[0].transliteration)

        // 原文数量多于翻译数量：无翻译行不会错配后续翻译
        assertEquals("Line B", lines[1].text)
        assertNull(lines[1].translation)
        assertEquals("Line C", lines[2].text)
        assertEquals("第三行翻译", lines[2].translation)

        // 关闭音译时 Line A 回退曲名；开启音译时显示音译
        val (_, subNoRoman) = MiniLyricsCoordinator.formatDisplayLines(
            lines[0],
            MiniLyricsConfig(showTranslation = true, showTransliteration = false),
            fallbackSubtitle = "Song - Artist"
        )
        assertEquals("Song - Artist", subNoRoman)

        val (_, subWithRoman) = MiniLyricsCoordinator.formatDisplayLines(
            lines[0],
            MiniLyricsConfig(showTranslation = true, showTransliteration = true),
            fallbackSubtitle = "Song - Artist"
        )
        assertEquals("rain ei", subWithRoman)
    }

    @Test
    fun `clears lyrics cleanly across continuous track switches`(@TempDir tempDir: Path) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memoryManager = PlaybackMemoryManager(
            stateFile = tempDir.resolve("mem.json"),
            logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) },
            seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memoryManager)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>

        var currentSnapshot: SpwLyricsJmxClient.Snapshot? = null
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub,
            logger = logger,
            configProvider = { MiniLyricsConfig(enabled = true, showTranslation = true) },
            jmxReader = { currentSnapshot }
        )

        fun snapshot(rev: Long, trackKey: String, spl: String) = SpwLyricsJmxClient.Snapshot(
            sessionId = "s1",
            revision = rev,
            trackRevision = rev,
            trackKey = trackKey,
            trackId = trackKey,
            path = "",
            title = "",
            artist = "",
            album = "",
            durationMs = 200_000L,
            origin = "jmx",
            source = "qq",
            sourceName = "QQ音乐",
            format = "lrc",
            ttml = "",
            spl = spl,
            offsetMs = 0L,
            status = "ready",
            updating = false,
            updatedAtNanos = rev
        )

        try {
            // 第一首：《以父之名》部分翻译
            trackFlow.value = TrackInfo(id = "t1", title = "以父之名", artist = "周杰伦", durationMs = 342_000L)
            hub.onPositionUpdated(56_000L)
            currentSnapshot = snapshot(
                1L,
                "t1",
                "[00:18.00]Questo è il momento\n[00:18.00]这是荣耀的时刻\n[00:55.00]微凉的晨露 沾湿黑礼服\n[00:55.00]//"
            )
            coordinator.tick()
            val line1 = coordinator.state.value.currentLine
            assertEquals("微凉的晨露 沾湿黑礼服", line1?.text)
            assertNull(line1?.translation)

            // 切歌到第二首：在 JMX 尚未返回新歌词前，旧歌词应立即清空无残留
            trackFlow.value = TrackInfo(id = "t2", title = "晴天", artist = "周杰伦", durationMs = 269_000L)
            hub.onPositionUpdated(12_000L)
            currentSnapshot = null
            coordinator.tick()
            assertNull(coordinator.state.value.currentLine)

            // 第二首单语歌词到达
            currentSnapshot = snapshot(2L, "t2", "[00:10.00]故事的小黄花\n[00:20.00]从出生那年就飘着")
            coordinator.tick()
            assertEquals("故事的小黄花", coordinator.state.value.currentLine?.text)
            assertNull(coordinator.state.value.currentLine?.translation)
        } finally {
            coordinator.close()
            hub.close()
            memoryManager.stop()
            logger.close()
        }
    }
}
