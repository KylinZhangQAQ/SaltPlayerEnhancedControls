package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.HostNativeLyricLine
import com.spw.enhancedplayback.compat.HostNativeRomanizationSnapshot
import com.spw.enhancedplayback.compat.attachHostNativeRuby
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext
import com.spw.enhancedplayback.lyrics.flattenHostNativeRuby
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HostNativeRomanizationTest {
    private val allVisible = MiniLyricsConfig(
        showTranslation = true,
        showTransliteration = true,
        wordByWordHighlight = true
    )

    private data class RealHostSample(
        val text: String,
        val spans: List<HostNativeRubySpan>,
        val expected: String
    )

    /**
     * 2027-01-02 从正在运行的 Salt Player 1.21.0.0（MS，Java 25.0.4.1）宿主进程内
     * JapaneseLyricsRomanizer.DocumentAnalysis.readLine 实际返回的 LyricRuby 列表采集。
     * 这里直接固化真实宿主输出，不用自造读音替代宿主兼容性样本。
     */
    private val realHostSamples = listOf(
        RealHostSample(
            "君の名前を呼ぶ声が聞こえる",
            listOf(
                HostNativeRubySpan(0, 1, "kimi"), HostNativeRubySpan(1, 2, "no"),
                HostNativeRubySpan(2, 4, "namae"), HostNativeRubySpan(4, 5, "o"),
                HostNativeRubySpan(5, 7, "yobu"), HostNativeRubySpan(7, 8, "koe"),
                HostNativeRubySpan(8, 9, "ga"), HostNativeRubySpan(9, 13, "kikoeru")
            ),
            "kiminonamaeoyobukoegakikoeru"
        ),
        RealHostSample(
            "今日は晴れです",
            listOf(
                HostNativeRubySpan(0, 2, "kyou"), HostNativeRubySpan(2, 3, "wa"),
                HostNativeRubySpan(3, 5, "hare"), HostNativeRubySpan(5, 7, "desu")
            ),
            "kyouwaharedesu"
        ),
        RealHostSample(
            "学校へ行く",
            listOf(
                HostNativeRubySpan(0, 2, "gakkou"), HostNativeRubySpan(2, 3, "e"),
                HostNativeRubySpan(3, 5, "iku")
            ),
            "gakkoueiku"
        ),
        RealHostSample(
            "コーヒーを飲む",
            listOf(
                HostNativeRubySpan(0, 4, "kōhī"), HostNativeRubySpan(4, 5, "o"),
                HostNativeRubySpan(5, 7, "nomu")
            ),
            "kōhīonomu"
        ),
        RealHostSample(
            "ありがとう",
            listOf(HostNativeRubySpan(0, 5, "arigatou")),
            "arigatou"
        ),
        RealHostSample(
            "少し待ってください",
            listOf(
                HostNativeRubySpan(0, 2, "sukoshi"), HostNativeRubySpan(2, 4, "mat"),
                HostNativeRubySpan(4, 5, "te"), HostNativeRubySpan(5, 9, "kudasai")
            ),
            "sukoshimattekudasai"
        ),
        RealHostSample(
            "東京の夜は静かだ",
            listOf(
                HostNativeRubySpan(0, 2, "toukyou"), HostNativeRubySpan(2, 3, "no"),
                HostNativeRubySpan(3, 4, "yoru"), HostNativeRubySpan(4, 5, "wa"),
                HostNativeRubySpan(5, 7, "shizuka"), HostNativeRubySpan(7, 8, "da")
            ),
            "toukyounoyoruwashizukada"
        ),
        RealHostSample(
            "夢の中で会いましょう",
            listOf(
                HostNativeRubySpan(0, 1, "yume"), HostNativeRubySpan(1, 2, "no"),
                HostNativeRubySpan(2, 3, "naka"), HostNativeRubySpan(3, 4, "de"),
                HostNativeRubySpan(4, 6, "ai"), HostNativeRubySpan(6, 9, "masho"),
                HostNativeRubySpan(9, 10, "u")
            ),
            "yumenonakadeaimashou"
        ),
        RealHostSample(
            "歌う（みんなで歌う）",
            listOf(
                HostNativeRubySpan(0, 2, "utau"), HostNativeRubySpan(3, 6, "minna"),
                HostNativeRubySpan(6, 7, "de"), HostNativeRubySpan(7, 9, "utau")
            ),
            "utau（minnadeutau）"
        ),
        RealHostSample(
            "走る (君と走る)",
            listOf(
                HostNativeRubySpan(0, 2, "hashiru"), HostNativeRubySpan(4, 5, "kimi"),
                HostNativeRubySpan(5, 6, "to"), HostNativeRubySpan(6, 8, "hashiru")
            ),
            "hashiru (kimitohashiru)"
        ),
        RealHostSample(
            "食べられる",
            listOf(
                HostNativeRubySpan(0, 2, "tabe"), HostNativeRubySpan(2, 5, "rareru")
            ),
            "taberareru"
        ),
        RealHostSample(
            "いってきます",
            listOf(
                HostNativeRubySpan(0, 2, "it"), HostNativeRubySpan(2, 3, "te"),
                HostNativeRubySpan(3, 4, "ki"), HostNativeRubySpan(4, 6, "masu")
            ),
            "ittekimasu"
        ),
        RealHostSample(
            "きっと、大丈夫。",
            listOf(
                HostNativeRubySpan(0, 3, "kitto"), HostNativeRubySpan(4, 7, "daijoubu")
            ),
            "kitto、daijoubu。"
        ),
        RealHostSample(
            "ラーメンを食べたい",
            listOf(
                HostNativeRubySpan(0, 4, "rāmen"), HostNativeRubySpan(4, 5, "o"),
                HostNativeRubySpan(5, 7, "tabe"), HostNativeRubySpan(7, 9, "tai")
            ),
            "rāmenotabetai"
        ),
        RealHostSample(
            "桜の花びらが舞い落ちる",
            listOf(
                HostNativeRubySpan(0, 1, "sakura"), HostNativeRubySpan(1, 2, "no"),
                HostNativeRubySpan(2, 5, "hanabira"), HostNativeRubySpan(5, 6, "ga"),
                HostNativeRubySpan(6, 8, "mai"), HostNativeRubySpan(8, 11, "ochiru")
            ),
            "sakuranohanabiragamaiochiru"
        ),
        RealHostSample(
            "君と僕 二人で海へ行こう",
            listOf(
                HostNativeRubySpan(0, 1, "kimi"), HostNativeRubySpan(1, 2, "to"),
                HostNativeRubySpan(2, 3, "boku"), HostNativeRubySpan(4, 5, "ni"),
                HostNativeRubySpan(5, 6, "nin"), HostNativeRubySpan(6, 7, "de"),
                HostNativeRubySpan(7, 8, "umi"), HostNativeRubySpan(8, 9, "e"),
                HostNativeRubySpan(9, 11, "iko"), HostNativeRubySpan(11, 12, "u")
            ),
            "kimitoboku ninindeumieikou"
        )
    )

    private fun sample(text: String): RealHostSample = realHostSamples.first { it.text == text }

    private fun hostRuby(text: String) = HostNativeRuby(text, sample(text).spans)

    private fun hostLine(startMs: Long, text: String, endMs: Long = startMs + 5_000L) =
        HostNativeLyricLine(startMs, endMs, text, sample(text).spans)

    private fun hostAt(startMs: Long, text: String, reading: String, endMs: Long = startMs + 2_000L) =
        HostNativeLyricLine(
            startMs, endMs, text,
            listOf(HostNativeRubySpan(0, text.length, reading))
        )

    private fun readingOf(line: LyricLine): String? = flattenHostNativeRuby(line.hostNativeRuby)

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val c = text[index]
            if (c.isHighSurrogate()) {
                if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return true
                index += 2
            } else if (c.isLowSurrogate()) {
                return true
            } else {
                index++
            }
        }
        return false
    }

    private fun preview(
        lines: List<LyricLine>,
        targetMs: Long,
        cfg: MiniLyricsConfig = allVisible,
        context: TransliterationDisplayContext = TransliterationDisplayContext()
    ) = resolveSeekbarLyricPreview(LyricsTimeline(lines = lines, transliterationContext = context), targetMs, cfg)

    @Test
    fun `real host runtime ruby samples flatten to original-mapped romanization without regeneration`() {
        for (sample in realHostSamples) {
            val flattened = flattenHostNativeRuby(HostNativeRuby(sample.text, sample.spans))
            assertEquals(sample.expected, flattened, "宿主真实样本: ${sample.text}")
        }
        // 促音跨 span 组合、は/へ/を助词、长音 macron、括号与标点均由宿主真实输出保留。
        assertEquals("ittekimasu", flattenHostNativeRuby(hostRuby("いってきます")))
        assertEquals("kōhīonomu", flattenHostNativeRuby(hostRuby("コーヒーを飲む")))
        assertEquals("utau（minnadeutau）", flattenHostNativeRuby(hostRuby("歌う（みんなで歌う）")))
    }

    @Test
    fun `real runtime 忍者 embedded lyrics samples preserve host ruby for pure Japanese and mixed lines`() {
        // 2027-01-02 Salt Player 1.21.0.0 运行态：AMLL、SPW-Lyrics 均关闭，播放《忍者》
        // 内嵌歌词，lyricsRomanizationMode=On、showPronunciation=true 时 DocumentAnalysis 的真实输出。
        val realNingzhe = listOf(
            RealHostSample(
                "はい はい はい わかりました",
                listOf(
                    HostNativeRubySpan(0, 2, "hai"), HostNativeRubySpan(3, 5, "hai"),
                    HostNativeRubySpan(6, 8, "hai"), HostNativeRubySpan(9, 12, "wakari"),
                    HostNativeRubySpan(12, 14, "mashi"), HostNativeRubySpan(14, 15, "ta")
                ),
                "hai hai hai wakarimashita"
            ),
            RealHostSample(
                "いち に さん し樱花落满地",
                listOf(
                    HostNativeRubySpan(0, 2, "ichi"), HostNativeRubySpan(3, 4, "ni"),
                    HostNativeRubySpan(5, 7, "san"), HostNativeRubySpan(8, 9, "shi"),
                    HostNativeRubySpan(10, 12, "hanaochi"), HostNativeRubySpan(13, 14, "chi")
                ),
                // 宿主只给部分字符注音时保留未注音汉字，不杜撰整行读音、不改写原字符。
                "ichi ni san shi樱hanaochi满chi"
            ),
            RealHostSample(
                "いち に さん し黑夜里偷袭",
                listOf(
                    HostNativeRubySpan(0, 2, "ichi"), HostNativeRubySpan(3, 4, "ni"),
                    HostNativeRubySpan(5, 7, "san"), HostNativeRubySpan(8, 9, "shi"),
                    HostNativeRubySpan(10, 11, "yoru"), HostNativeRubySpan(11, 12, "sato")
                ),
                "ichi ni san shi黑yorusato偷袭"
            ),
            RealHostSample(
                "いち に さん し忍者的物语",
                listOf(
                    HostNativeRubySpan(0, 2, "ichi"), HostNativeRubySpan(3, 4, "ni"),
                    HostNativeRubySpan(5, 7, "san"), HostNativeRubySpan(8, 9, "shi"),
                    HostNativeRubySpan(9, 11, "ninja"), HostNativeRubySpan(11, 12, "teki"),
                    HostNativeRubySpan(12, 13, "butsu")
                ),
                "ichi ni san shininjatekibutsu语"
            ),
            RealHostSample(
                "いち に さん し隐身要彻底",
                listOf(
                    HostNativeRubySpan(0, 2, "ichi"), HostNativeRubySpan(3, 4, "ni"),
                    HostNativeRubySpan(5, 7, "san"), HostNativeRubySpan(8, 9, "shi"),
                    HostNativeRubySpan(10, 11, "mi"), HostNativeRubySpan(11, 12, "you"),
                    HostNativeRubySpan(13, 14, "soko")
                ),
                "ichi ni san shi隐miyou彻soko"
            ),
            RealHostSample(
                "居酒屋里的小神龛",
                listOf(
                    HostNativeRubySpan(0, 3, "izakaya"), HostNativeRubySpan(3, 4, "sato"),
                    HostNativeRubySpan(4, 5, "teki"), HostNativeRubySpan(5, 7, "kogami")
                ),
                "izakayasatotekikogami龛"
            ),
            RealHostSample(
                "京都的夜晚",
                listOf(
                    HostNativeRubySpan(0, 2, "kyouto"), HostNativeRubySpan(2, 3, "teki"),
                    HostNativeRubySpan(3, 4, "yoru")
                ),
                "kyoutotekiyoru晚"
            )
        )
        for (sample in realNingzhe) {
            assertEquals(
                sample.expected,
                flattenHostNativeRuby(HostNativeRuby(sample.text, sample.spans)),
                "《忍者》真实宿主样本: ${sample.text}"
            )
        }
        // 真实《忍者》内嵌歌词行：原文+宿主原生读音直接进入预览，不依赖 AMLL/SPW-Lyrics。
        val line = LyricLine(
            43_600L, 45_380L, "はい はい はい わかりました",
            hostNativeRuby = HostNativeRuby("はい はい はい わかりました", realNingzhe.first().spans)
        )
        val result = preview(
            listOf(line), 44_000L, allVisible,
            context = TransliterationDisplayContext(amllControlled = false)
        )
        assertEquals(
            listOf("はい はい はい わかりました", "hai hai hai wakarimashita"),
            result.rows.map { it.text }
        )
    }

    @Test
    fun `host provides original and ruby preview renders original then romanization`() {
        val line = LyricLine(
            1_000L, 5_000L, "今日は晴れです",
            hostNativeRuby = hostRuby("今日は晴れです")
        )
        val result = preview(listOf(line), 2_000L)
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLITERATION),
            result.rows.map { it.kind }
        )
        assertEquals(listOf("今日は晴れです", "kyouwaharedesu"), result.rows.map { it.text })
        assertNull(result.rows[1].highlightCharRange)
    }

    @Test
    fun `host without ruby and ordinary no-annotation lyrics remain unchanged`() {
        val hostNoRuby = LyricLine(
            1_000L, 5_000L, "君の名前を呼ぶ声が聞こえる",
            hostNativeRuby = HostNativeRuby("君の名前を呼ぶ声が聞こえる", emptyList())
        )
        val plain = LyricLine(5_000L, 9_000L, "普通の歌詞")
        val translated = LyricLine(9_000L, 13_000L, "普通の歌詞", translation = "普通歌词")
        val timeline = listOf(hostNoRuby, plain, translated)
        assertTrue(preview(timeline, 2_000L).rows.map { it.text } == listOf("君の名前を呼ぶ声が聞こえる"))
        assertEquals(listOf("普通の歌詞"), preview(timeline, 6_000L).rows.map { it.text })
        assertEquals(listOf("普通の歌詞", "普通歌词"), preview(timeline, 10_000L).rows.map { it.text })
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION),
            preview(timeline, 10_000L).rows.map { it.kind }
        )
    }

    @Test
    fun `plugin romanization switch hides and restores host native ruby while preserving original and translation`() {
        val line = LyricLine(
            1_000L, 5_000L, "コーヒーを飲む",
            translation = "喝咖啡",
            hostNativeRuby = hostRuby("コーヒーを飲む")
        )
        val snapshot = line.copy()

        val on = preview(listOf(line), 2_000L)
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION, LyricPreviewRowKind.TRANSLITERATION),
            on.rows.map { it.kind }
        )
        assertEquals(listOf("コーヒーを飲む", "喝咖啡", "kōhīonomu"), on.rows.map { it.text })

        val off = preview(listOf(line), 2_000L, allVisible.copy(showTransliteration = false))
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION),
            off.rows.map { it.kind }
        )
        assertEquals(listOf("コーヒーを飲む", "喝咖啡"), off.rows.map { it.text })

        val restored = preview(listOf(line), 2_000L, allVisible.copy(showTransliteration = true))
        assertEquals(listOf("コーヒーを飲む", "喝咖啡", "kōhīonomu"), restored.rows.map { it.text })

        val noTranslation = preview(listOf(line), 2_000L, allVisible.copy(showTranslation = false))
        assertEquals(listOf("コーヒーを飲む", "kōhīonomu"), noTranslation.rows.map { it.text })
        // 显示开关只影响派生预览，不改写歌词行或宿主注音字段。
        assertEquals(snapshot, line)
        assertEquals(hostRuby("コーヒーを飲む"), line.hostNativeRuby)
    }

    @Test
    fun `multi-line Japanese lyrics bind each target timestamp to its own romanization`() {
        val rawLines = listOf(
            LyricLine(10_000L, 15_000L, "君の名前を呼ぶ声が聞こえる", translation = "能听见呼唤你名字的声音"),
            LyricLine(20_000L, 25_000L, "今日は晴れです", translation = "今天是晴天"),
            LyricLine(30_000L, 35_000L, "コーヒーを飲む", translation = "喝咖啡")
        )
        // 宿主行顺序与插件不同且有一个额外空行，验证不按数组下标硬拼。
        val snapshot = HostNativeRomanizationSnapshot(
            modeName = "On",
            lines = listOf(
                hostLine(30_000L, "コーヒーを飲む"),
                HostNativeLyricLine(0L, 5_000L, "前奏", emptyList()),
                hostLine(10_000L, "君の名前を呼ぶ声が聞こえる"),
                hostLine(20_000L, "今日は晴れです")
            )
        )
        val attached = attachHostNativeRuby(rawLines, snapshot)
        assertEquals("kiminonamaeoyobukoegakikoeru", preview(attached, 11_000L).rows.last().text)
        assertEquals("kyouwaharedesu", preview(attached, 21_000L).rows.last().text)
        assertEquals("kōhīonomu", preview(attached, 31_000L).rows.last().text)
        assertEquals(
            listOf("君の名前を呼ぶ声が聞こえる", "能听见呼唤你名字的声音", "kiminonamaeoyobukoegakikoeru"),
            preview(attached, 11_000L).rows.map { it.text }
        )
        // 每句都保留自己的原文、翻译，不把邻句罗马音或翻译串过来。
        assertEquals(listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"), preview(attached, 21_000L).rows.map { it.text })
    }

    @Test
    fun `harmony line keeps host ruby and gathers separate host background line in same window`() {
        val sameLine = LyricLine(
            1_000L, 5_000L, "歌う（みんなで歌う）",
            hostNativeRuby = hostRuby("歌う（みんなで歌う）")
        )
        assertEquals(
            listOf("歌う（みんなで歌う）", "utau（minnadeutau）"),
            preview(listOf(sameLine), 2_000L).rows.map { it.text }
        )

        // 插件把主句与和声合并为一行，宿主仍保存为两个独立行（同一开始时间附近）。
        val merged = LyricLine(10_000L, 15_000L, "歌う (みんなで歌う)")
        val snapshot = HostNativeRomanizationSnapshot(
            modeName = "On",
            lines = listOf(
                HostNativeLyricLine(10_000L, 15_000L, "歌う", listOf(HostNativeRubySpan(0, 2, "utau"))),
                HostNativeLyricLine(10_000L, 15_000L, "みんなで歌う", listOf(
                    HostNativeRubySpan(0, 3, "minna"), HostNativeRubySpan(3, 4, "de"),
                    HostNativeRubySpan(4, 6, "utau")
                ))
            )
        )
        val attached = attachHostNativeRuby(listOf(merged), snapshot).single()
        assertNotNull(attached.hostNativeRuby)
        assertEquals(
            listOf("歌う (みんなで歌う)", "utau (minnadeutau)"),
            preview(listOf(attached), 11_000L).rows.map { it.text }
        )
    }

    @Test
    fun `bindings use normalized original and nearest timestamp then clear when host line is gone`() {
        val pluginLines = listOf(
            LyricLine(10_000L, 15_000L, "Same line  one"),
            LyricLine(20_000L, 25_000L, "Same line one"),
            LyricLine(30_000L, 35_000L, "Same line one")
        )
        val hostSnapshot = HostNativeRomanizationSnapshot(
            modeName = "On",
            lines = listOf(
                HostNativeLyricLine(30_000L, 35_000L, "Same line one", listOf(HostNativeRubySpan(0, 13, "third"))),
                HostNativeLyricLine(10_000L, 15_000L, "Same line one", listOf(HostNativeRubySpan(0, 13, "first"))),
                HostNativeLyricLine(20_000L, 25_000L, "Same line one", listOf(HostNativeRubySpan(0, 13, "second")))
            )
        )
        val attached = attachHostNativeRuby(pluginLines, hostSnapshot)
        assertEquals(
            listOf("first", "second", "third"),
            attached.map { flattenHostNativeRuby(it.hostNativeRuby) }
        )
        // 宿主文档/歌词重应用后旧快照不可再沿用：不匹配时清空上一轮注音。
        val cleared = attachHostNativeRuby(attached, HostNativeRomanizationSnapshot("On", emptyList()))
        assertTrue(cleared.all { it.hostNativeRuby == null })
        assertTrue(attachHostNativeRuby(attached, null).all { it.hostNativeRuby == null })
    }

    @Test
    fun `malformed overlapping and empty host spans are ignored without duplicate or broken ranges`() {
        assertNull(flattenHostNativeRuby(null))
        assertNull(flattenHostNativeRuby(HostNativeRuby("君の名前", emptyList())))
        assertNull(flattenHostNativeRuby(HostNativeRuby("", listOf(HostNativeRubySpan(0, 0, "x")))))
        // 越界/空文本/零长度全部忽略；整段有效读音只替换一次。
        val malformed = HostNativeRuby(
            "abc",
            listOf(
                HostNativeRubySpan(-1, 2, "bad"),
                HostNativeRubySpan(1, 1, "zero"),
                HostNativeRubySpan(2, 9, "beyond"),
                HostNativeRubySpan(0, 3, "  whole  ")
            )
        )
        assertEquals("whole", flattenHostNativeRuby(malformed))
        // 重叠区间：按起点排序后跳过已被前一区间覆盖的部分，不回退游标、不重复追加。
        val overlapping = HostNativeRuby(
            "abcdef",
            listOf(
                HostNativeRubySpan(2, 4, "zz"),
                HostNativeRubySpan(0, 2, "xx"),
                HostNativeRubySpan(0, 2, "dup"),
                HostNativeRubySpan(1, 3, "yy")
            )
        )
        assertEquals("xxzzef", flattenHostNativeRuby(overlapping))
        // 读音与原文完全相同或只有空白时不算有效罗马音。
        assertNull(flattenHostNativeRuby(HostNativeRuby("abc", listOf(HostNativeRubySpan(0, 3, "abc")))))
        assertNull(flattenHostNativeRuby(HostNativeRuby("abc", listOf(HostNativeRubySpan(0, 3, "   ")))))
        // 越界宿主 span 不会写入行；带空 ruby 的宿主行不会覆盖已有正确绑定。
        val line = attachHostNativeRuby(
            listOf(LyricLine(1_000L, 3_000L, "abc")),
            HostNativeRomanizationSnapshot(
                "On",
                listOf(HostNativeLyricLine(1_000L, 3_000L, "abc", listOf(HostNativeRubySpan(0, 9, "broken"))))
            )
        ).single()
        assertNull(line.hostNativeRuby)
    }

    @Test
    fun `host native takes precedence while AMLL and upstream remain independent fallbacks`() {
        val original = "今日は晴れです"
        val base = LyricLine(
            1_000L, 5_000L, original,
            translation = "今天是晴天",
            transliteration = "raw upstream",
            amllGeneratedRomanization = "amll generated",
            amllRomanization = "amll authored",
            hostNativeRuby = hostRuby(original)
        )
        val amllOn = TransliterationDisplayContext(
            amllControlled = true, amllRomanizationEnabled = true,
            amllJapaneseRomanEnabled = true, amllJapaneseDocument = true
        )
        val amllOff = amllOn.copy(amllRomanizationEnabled = false)

        val withAmll = preview(listOf(base), 2_000L, context = amllOn)
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION, LyricPreviewRowKind.TRANSLITERATION),
            withAmll.rows.map { it.kind }
        )
        // 宿主原生可用时与原生歌词区域保持一致，优先于 AMLL 生成/自带与源歌词显式罗马音。
        assertEquals("kyouwaharedesu", withAmll.rows.last().text)
        assertEquals(1, withAmll.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        // 来源字段各自保留，不被宿主原生或另一个来源覆盖。
        assertEquals("amll generated", base.amllGeneratedRomanization)
        assertEquals("amll authored", base.amllRomanization)
        assertEquals("raw upstream", base.transliteration)
        assertEquals(hostRuby(original), base.hostNativeRuby)

        // 宿主原生由插件自己的罗马音开关与宿主模式决定，不受 AMLL 总闸影响。
        val amllHidden = preview(listOf(base), 2_000L, context = amllOff)
        assertEquals(
            listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"),
            amllHidden.rows.map { it.text }
        )
        assertEquals(1, amllHidden.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })

        // 宿主原生缺失（宿主关闭/不可用/不匹配）时，原有 AMLL 同步优先级保持不变：
        // generated → AMLL 自带 → 上游显式 transliteration，绝不被宿主字段覆盖或重复。
        val amllOnly = base.copy(hostNativeRuby = null)
        assertEquals("amll generated", preview(listOf(amllOnly), 2_000L, context = amllOn).rows.last().text)
        val authoredOnly = amllOnly.copy(amllGeneratedRomanization = null)
        assertEquals("amll authored", preview(listOf(authoredOnly), 2_000L, context = amllOn).rows.last().text)
        val rawOnly = authoredOnly.copy(amllRomanization = null)
        assertEquals("raw upstream", preview(listOf(rawOnly), 2_000L, context = amllOn).rows.last().text)
        assertTrue(preview(listOf(authoredOnly), 2_000L, context = amllOff).rows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertTrue(preview(listOf(rawOnly), 2_000L, context = amllOff).rows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })

        // 宿主原生没有 AMLL/上游数据时独立展示，且仍只有一行罗马音。
        val hostOnly = base.copy(amllGeneratedRomanization = null, amllRomanization = null, transliteration = null)
        val hostOnlyRows = preview(listOf(hostOnly), 2_000L, context = amllOff).rows
        assertEquals(listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"), hostOnlyRows.map { it.text })
        assertEquals(1, hostOnlyRows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })

        // 插件自己的罗马音开关同时关闭 AMLL 与宿主原生结果，只保留原文与翻译。
        val pluginOff = preview(listOf(base), 2_000L, allVisible.copy(showTransliteration = false), amllOn)
        assertEquals(listOf("今日は晴れです", "今天是晴天"), pluginOff.rows.map { it.text })
        assertTrue(preview(listOf(amllOnly), 2_000L, allVisible.copy(showTransliteration = false), amllOn).rows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })
    }

    @Test
    fun `source matrix native AMLL SPW combinations stay separated and never duplicate romanization`() {
        val original = "今日は晴れです"
        val native = hostRuby(original)

        // A：仅宿主原生（AMLL、SPW-Lyrics 均关闭）→ 原文 + 宿主罗马音。
        val onlyNative = LyricLine(1_000L, 5_000L, original, hostNativeRuby = native)
        assertEquals(
            listOf(original, "kyouwaharedesu"),
            preview(listOf(onlyNative), 2_000L, context = TransliterationDisplayContext()).rows.map { it.text }
        )
        // B：全部注音来源关闭/缺失 → 纯原文正常显示，无空白罗马音行。
        val neither = LyricLine(1_000L, 5_000L, original)
        assertEquals(listOf(original), preview(listOf(neither), 2_000L).rows.map { it.text })

        // C：AMLL + 原生，无 SPW-Lyrics。AMLL 字段与宿主字段分别保留；宿主原生优先且只有一行罗马音。
        val withAmll = LyricLine(
            1_000L, 5_000L, original,
            translation = "今天是晴天",
            amllGeneratedRomanization = "amll generated",
            amllRomanization = "amll authored",
            hostNativeRuby = native
        )
        val amllOn = TransliterationDisplayContext(
            amllControlled = true, amllRomanizationEnabled = true,
            amllJapaneseRomanEnabled = true, amllJapaneseDocument = true
        )
        val comboAmll = preview(listOf(withAmll), 2_000L, context = amllOn)
        assertEquals(
            listOf(original, "今天是晴天", "kyouwaharedesu"),
            comboAmll.rows.map { it.text }
        )
        assertEquals(1, comboAmll.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertEquals("amll generated", withAmll.amllGeneratedRomanization)
        assertEquals("amll authored", withAmll.amllRomanization)
        assertEquals(native, withAmll.hostNativeRuby)
        // AMLL 自身注音在原生缺失时仍正常显示。
        assertEquals(
            "amll generated",
            preview(listOf(withAmll.copy(hostNativeRuby = null)), 2_000L, context = amllOn).rows.last().text
        )

        // D：SPW-Lyrics 显式翻译/罗马音 + 原生，无 AMLL。SPW 字段保留；宿主原生优先、可回退 SPW 原文轨道。
        val withSpw = LyricLine(
            1_000L, 5_000L, original,
            translation = "今天是晴天",
            transliteration = "spw upstream roman",
            hostNativeRuby = native
        )
        val comboSpw = preview(listOf(withSpw), 2_000L)
        assertEquals(
            listOf(original, "今天是晴天", "kyouwaharedesu"),
            comboSpw.rows.map { it.text }
        )
        assertEquals(withSpw.translation, "今天是晴天")
        assertEquals(withSpw.transliteration, "spw upstream roman")
        assertEquals(1, comboSpw.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        val spwOnly = withSpw.copy(hostNativeRuby = null)
        assertEquals(
            listOf(original, "今天是晴天", "spw upstream roman"),
            preview(listOf(spwOnly), 2_000L, context = TransliterationDisplayContext()).rows.map { it.text }
        )

        // E：AMLL + SPW-Lyrics + 原生同时存在。只输出一行宿主原生罗马音，AMLL/SPW 字段互不覆盖、不重复。
        val all = withSpw.copy(
            amllGeneratedRomanization = "amll generated",
            amllRomanization = "amll authored"
        )
        val comboAll = preview(listOf(all), 2_000L, context = amllOn)
        assertEquals(
            listOf(original, "今天是晴天", "kyouwaharedesu"),
            comboAll.rows.map { it.text }
        )
        assertEquals(1, comboAll.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertEquals("amll generated", all.amllGeneratedRomanization)
        assertEquals("amll authored", all.amllRomanization)
        assertEquals("spw upstream roman", all.transliteration)
        assertEquals(native, all.hostNativeRuby)
        // 宿主关闭（hostNativeRuby=null）后按既有 AMLL > SPW 上游优先级回退，仍只有一行。
        assertEquals(
            "amll generated",
            preview(listOf(all.copy(hostNativeRuby = null)), 2_000L, context = amllOn).rows.last().text
        )
        val noAmllFields = all.copy(hostNativeRuby = null, amllGeneratedRomanization = null, amllRomanization = null)
        assertEquals(
            "spw upstream roman",
            preview(listOf(noAmllFields), 2_000L, context = amllOn).rows.last().text
        )
    }

    @Test
    fun `offset word highlight and translation behavior stay unchanged when host native ruby is present`() {
        val line = LyricLine(
            10_000L, 15_000L, "君の名前",
            translation = "你的名字",
            hostNativeRuby = HostNativeRuby(
                "君の名前",
                listOf(
                    HostNativeRubySpan(0, 1, "kimi"), HostNativeRubySpan(1, 2, "no"),
                    HostNativeRubySpan(2, 4, "namae")
                )
            ),
            words = listOf(LyricWord(10_000L, 10_500L, "君"), LyricWord(10_500L, 11_500L, "の名前"))
        )
        val timeline = LyricsTimeline(lines = listOf(line), offsetMs = 500L)
        val first = resolveSeekbarLyricPreview(timeline, 10_750L, allVisible)
        assertEquals(10_250L, first.effectiveTimeMs)
        assertEquals(10_750L, first.targetTimeMs)
        assertEquals(0..0, first.rows[0].highlightCharRange)
        assertEquals(listOf("君の名前", "你的名字", "kiminonamae"), first.rows.map { it.text })
        assertNull(first.rows[1].highlightCharRange)
        assertNull(first.rows[2].highlightCharRange)

        val secondWord = resolveSeekbarLyricPreview(timeline, 11_250L, allVisible)
        assertEquals(1..3, secondWord.rows[0].highlightCharRange)
        val highlightOff = resolveSeekbarLyricPreview(timeline, 10_750L, allVisible.copy(wordByWordHighlight = false))
        assertNull(highlightOff.rows[0].highlightCharRange)
        assertEquals("kiminonamae", highlightOff.rows.last().text)
        // 偏移、边界与尾奏逻辑不变。
        assertFalse(resolveSeekbarLyricPreview(timeline, 10_200L, allVisible).hasLyrics)
        assertTrue(resolveSeekbarLyricPreview(timeline, 10_500L, allVisible).hasLyrics)
    }

    @Test
    fun `global alignment prevents earlier repeated line from stealing later hosts only candidate`() {
        val repeated = "はい はい はい"
        val raw = listOf(
            LyricLine(10_000L, 12_000L, repeated),
            LyricLine(11_000L, 13_000L, repeated)
        )

        // 反例 1：只有后一条宿主候选。局部贪心会让 L1 抢占 11000ms 的 H2，全局最优应保持 L1 未匹配。
        val onlyLater = attachHostNativeRuby(
            raw,
            HostNativeRomanizationSnapshot("On", listOf(hostAt(11_000L, repeated, "later")))
        )
        assertNull(readingOf(onlyLater[0]))
        assertEquals("later", readingOf(onlyLater[1]))

        // 反例 2：宿主整体提前 1200ms。两行必须分别落到各自顺序对应的宿主行。
        val earlier = attachHostNativeRuby(
            raw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(hostAt(8_800L, repeated, "first"), hostAt(9_800L, repeated, "second"))
            )
        )
        assertEquals("first", readingOf(earlier[0]))
        assertEquals("second", readingOf(earlier[1]))

        // 宿主整体延后 1200ms，同样保持一一对应，不因最近的单边候选改变出现顺序。
        val later = attachHostNativeRuby(
            raw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(hostAt(11_200L, repeated, "first"), hostAt(12_200L, repeated, "second"))
            )
        )
        assertEquals("first", readingOf(later[0]))
        assertEquals("second", readingOf(later[1]))
    }

    @Test
    fun `global alignment maximizes cardinality then minimizes total distance and degrades on ties`() {
        val repeated = "はい はい はい"
        val three = (0..2).map { LyricLine(10_000L + it * 1_000L, 12_000L + it * 1_000L, repeated) }
        val twoHosts = attachHostNativeRuby(
            three,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(hostAt(10_800L, repeated, "first"), hostAt(11_800L, repeated, "second"))
            )
        )
        // 最大匹配数 2；方案 (L1→H1,L2→H2) 总差 400ms，优于 (L0→H1,L1→H2) 的 1600ms。
        assertNull(readingOf(twoHosts[0]))
        assertEquals("first", readingOf(twoHosts[1]))
        assertEquals("second", readingOf(twoHosts[2]))

        val two = three.take(2)
        val equalDistance = attachHostNativeRuby(
            two,
            HostNativeRomanizationSnapshot("On", listOf(hostAt(10_500L, repeated, "tie")))
        )
        // 两条插件行与该宿主候选距离相等：存在等价最优解，均不强行关联。
        assertNull(readingOf(equalDistance[0]))
        assertNull(readingOf(equalDistance[1]))

        val uniqueCloser = attachHostNativeRuby(
            two,
            HostNativeRomanizationSnapshot("On", listOf(hostAt(10_400L, repeated, "closer")))
        )
        assertEquals("closer", readingOf(uniqueCloser[0]))
        assertNull(readingOf(uniqueCloser[1]))

        val single = listOf(LyricLine(10_000L, 12_000L, repeated))
        val symmetric = attachHostNativeRuby(
            single,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(hostAt(9_000L, repeated, "before"), hostAt(11_000L, repeated, "after"))
            )
        )
        assertNull(readingOf(symmetric.single()))

        val uniqueNearest = attachHostNativeRuby(
            single,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(hostAt(9_000L, repeated, "far"), hostAt(10_800L, repeated, "near"))
            )
        )
        assertEquals("near", readingOf(uniqueNearest.single()))
    }

    @Test
    fun `interleaved repeated text groups align independently with shuffled host input`() {
        val a = "はい はい はい"
        val b = "ありがとう"
        val c = "今日は晴れです"
        val plugin = listOf(
            LyricLine(10_000L, 11_000L, a),
            LyricLine(10_500L, 11_500L, b),
            LyricLine(11_000L, 12_000L, a),
            LyricLine(11_500L, 12_500L, b),
            LyricLine(12_000L, 13_000L, c)
        )
        val host = listOf(
            hostAt(11_100L, a, "A2"),
            hostAt(11_600L, b, "B2"),
            hostAt(12_000L, c, "C"),
            hostAt(10_100L, a, "A1"),
            hostAt(10_400L, b, "B1")
        )
        val attached = attachHostNativeRuby(plugin, HostNativeRomanizationSnapshot("On", host))
        assertEquals(listOf("A1", "B1", "A2", "B2", "C"), attached.map(::readingOf))
        assertEquals(plugin.map { it.text }, attached.map { it.text })
    }

    @Test
    fun `exact matching tolerance is inclusive at 1500ms and rejects beyond it`() {
        val text = "はい はい はい"
        val plugin = listOf(LyricLine(10_000L, 12_000L, text))
        assertEquals(
            "at-boundary",
            readingOf(attachHostNativeRuby(plugin, HostNativeRomanizationSnapshot("On", listOf(hostAt(8_500L, text, "at-boundary")))).single())
        )
        assertNull(
            readingOf(attachHostNativeRuby(plugin, HostNativeRomanizationSnapshot("On", listOf(hostAt(8_499L, text, "outside")))).single())
        )
    }

    @Test
    fun `harmony never reuses its main candidate and consumes each background once`() {
        val sameText = "歌う (歌う)"
        val raw = listOf(LyricLine(10_000L, 15_000L, sameText))

        // 宿主只有一条主句候选：主句读音只出现一次，不能把主句自己当和声再次消费。
        val onlyMain = attachHostNativeRuby(
            raw,
            HostNativeRomanizationSnapshot("On", listOf(hostAt(10_000L, "歌う", "utau-main", 15_000L)))
        ).single()
        assertEquals(sameText, onlyMain.text)
        assertEquals("utau-main", readingOf(onlyMain))

        // 主句与独立和声文本相同但读音不同：主句后只拼接另一条宿主候选的读音。
        val withIndependent = attachHostNativeRuby(
            raw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(
                    hostAt(10_000L, "歌う", "utau-main", 15_000L),
                    hostAt(12_000L, "歌う", "utau-bg", 15_000L)
                )
            )
        ).single()
        assertEquals("utau-main (utau-bg)", readingOf(withIndependent))

        // 多个和声片段（含重复文本）按出现顺序各消费一次候选。
        val multiRaw = listOf(LyricLine(10_000L, 20_000L, "主歌 (和声A) (和声B) (和声A)"))
        val multi = attachHostNativeRuby(
            multiRaw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(
                    hostAt(10_000L, "主歌", "main", 20_000L),
                    hostAt(11_000L, "和声A", "a1", 20_000L),
                    hostAt(12_000L, "和声B", "b", 20_000L),
                    hostAt(13_000L, "和声A", "a2", 20_000L)
                )
            )
        ).single()
        assertEquals("main (a1) (b) (a2)", readingOf(multi))

        // 和声缺失时安全降级为主句读音，不伪造括号内容。
        val missing = attachHostNativeRuby(
            listOf(LyricLine(10_000L, 15_000L, "歌う (みんなで歌う)")),
            HostNativeRomanizationSnapshot("On", listOf(hostAt(10_000L, "歌う", "utau-main", 15_000L)))
        ).single()
        assertEquals("utau-main", readingOf(missing))
    }

    @Test
    fun `harmony window ends at the earlier valid line end or next line start with half open bounds`() {
        val merged = "歌う (和声)"
        val main = hostAt(10_000L, "歌う", "main", 25_000L)

        // end=12000 早于 nextStart=20000：结束时间点及其后的间隙候选不得被当前行收拢。
        val endEarlierRaw = listOf(
            LyricLine(10_000L, 12_000L, merged),
            LyricLine(20_000L, 22_000L, "次")
        )
        val onlyOutsideEnd = attachHostNativeRuby(
            endEarlierRaw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(main, hostAt(12_000L, "和声", "at-end", 22_000L), hostAt(15_000L, "和声", "in-gap", 22_000L))
            )
        ).first()
        assertEquals("main", readingOf(onlyOutsideEnd))

        val withInsideEnd = attachHostNativeRuby(
            endEarlierRaw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(
                    main,
                    hostAt(11_999L, "和声", "inside", 22_000L),
                    hostAt(12_000L, "和声", "at-end", 22_000L),
                    hostAt(15_000L, "和声", "in-gap", 22_000L)
                )
            )
        ).first()
        assertEquals("main (inside)", readingOf(withInsideEnd))

        // end=20000 晚于 nextStart=15000：下一行开始时间点及其后候选必须排除。
        val nextEarlierRaw = listOf(
            LyricLine(10_000L, 20_000L, merged),
            LyricLine(15_000L, 16_000L, "次")
        )
        val onlyAtNext = attachHostNativeRuby(
            nextEarlierRaw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(main, hostAt(15_000L, "和声", "at-next", 16_000L))
            )
        ).first()
        assertEquals("main", readingOf(onlyAtNext))

        val beforeNext = attachHostNativeRuby(
            nextEarlierRaw,
            HostNativeRomanizationSnapshot(
                "On",
                listOf(main, hostAt(14_999L, "和声", "before-next", 16_000L), hostAt(15_000L, "和声", "at-next", 16_000L))
            )
        ).first()
        assertEquals("main (before-next)", readingOf(beforeNext))

        // end 无效且没有下一行：保守地只保留主句读音，不采用无上界搜索。
        val noValidBound = attachHostNativeRuby(
            listOf(LyricLine(10_000L, 10_000L, merged)),
            HostNativeRomanizationSnapshot("On", listOf(main, hostAt(12_000L, "和声", "unbounded-would-match", 15_000L)))
        ).single()
        assertEquals("main", readingOf(noValidBound))

        // end 无效但下一行有效：可以使用下一行开始作为上界。
        val invalidEndWithNext = attachHostNativeRuby(
            listOf(LyricLine(10_000L, 9_000L, merged), LyricLine(20_000L, 22_000L, "次")),
            HostNativeRomanizationSnapshot("On", listOf(main, hostAt(15_000L, "和声", "inside-by-next", 22_000L)))
        ).first()
        assertEquals("main (inside-by-next)", readingOf(invalidEndWithNext))

        // 负数开始时间是无效时间，和声第二遍保守跳过，不关联任何宿主读音。
        val negativeStart = attachHostNativeRuby(
            listOf(LyricLine(-1_000L, 5_000L, merged)),
            HostNativeRomanizationSnapshot("On", listOf(main, hostAt(1_000L, "和声", "bg", 5_000L)))
        ).single()
        assertNull(readingOf(negativeStart))
    }

    @Test
    fun `matching key handles width and punctuation variants without altering original or merging missing punctuation`() {
        val variants = listOf(
            "歌う（みんな）" to "歌う(みんな)",
            "はい、わかりました。" to "はい,わかりました.",
            "はい \u3000 わかりました" to " はい\u00A0わかりました ",
            "忍者１２３" to "忍者123",
            "ｶﾀｶﾅ" to "カタカナ",
            "はい。明日" to "はい.明日"
        )
        for ((hostText, pluginText) in variants) {
            val raw = listOf(LyricLine(10_000L, 12_000L, pluginText, translation = "译文"))
            val attached = attachHostNativeRuby(
                raw,
                HostNativeRomanizationSnapshot("On", listOf(hostAt(10_000L, hostText, "host-reading")))
            ).single()
            assertEquals("host-reading", readingOf(attached), "匹配键应统一宽度/标点: $hostText <-> $pluginText")
            assertEquals(pluginText, attached.text, "原文必须保持不变")
            assertEquals("译文", attached.translation)
        }

        // 只做兼容宽度/标点统一，不删除实质标点；缺少标点的文本仍保持未匹配并回退。
        val missingPunctuation = attachHostNativeRuby(
            listOf(LyricLine(10_000L, 12_000L, "はいわかりました")),
            HostNativeRomanizationSnapshot("On", listOf(hostAt(10_000L, "はい、わかりました。", "host-reading")))
        ).single()
        assertNull(readingOf(missingPunctuation))
        assertEquals("はいわかりました", missingPunctuation.text)
    }

    @Test
    fun `unicode boundaries preserve emoji and clusters while rejecting spans that split them`() {
        val music = "🎵"
        val family = "👨‍👩‍👧‍👦"

        // emoji 位于注音区间之前/之后，合法日文读音不受影响，输出无未配对代理字符。
        val beforeText = "${music}君の名前"
        val before = flattenHostNativeRuby(
            HostNativeRuby(
                beforeText,
                listOf(
                    HostNativeRubySpan(2, 3, "kimi"), HostNativeRubySpan(3, 4, "no"),
                    HostNativeRubySpan(4, 6, "namae")
                )
            )
        )
        assertEquals("${music}kiminonamae", before)
        assertFalse(hasUnpairedSurrogate(before!!))

        val afterText = "君の名前${music}"
        val after = flattenHostNativeRuby(
            HostNativeRuby(
                afterText,
                listOf(
                    HostNativeRubySpan(0, 1, "kimi"), HostNativeRubySpan(1, 2, "no"),
                    HostNativeRubySpan(2, 4, "namae")
                )
            )
        )
        assertEquals("kiminonamae${music}", after)
        assertFalse(hasUnpairedSurrogate(after!!))

        // 起点或终点落在代理对中间：该 ruby 被跳过，不生成半个 emoji；同行合法区间仍可用。
        val splitText = "${music}今日"
        assertNull(
            flattenHostNativeRuby(HostNativeRuby(splitText, listOf(HostNativeRubySpan(1, 3, "bad-start"))))
        )
        val validAlongsideBad = flattenHostNativeRuby(
            HostNativeRuby(
                splitText,
                listOf(
                    HostNativeRubySpan(1, 3, "bad-start"),
                    HostNativeRubySpan(2, 3, "kyou"), HostNativeRubySpan(3, 4, "hi")
                )
            )
        )
        assertEquals("${music}kyouhi", validAlongsideBad)
        assertFalse(hasUnpairedSurrogate(validAlongsideBad!!))

        val splitEndText = "今日${music}"
        assertNull(
            flattenHostNativeRuby(HostNativeRuby(splitEndText, listOf(HostNativeRubySpan(0, 3, "bad-end"))))
        )
        val validBeforeEmoji = flattenHostNativeRuby(
            HostNativeRuby(
                splitEndText,
                listOf(HostNativeRubySpan(0, 1, "kyou"), HostNativeRubySpan(1, 2, "hi"))
            )
        )
        assertEquals("kyouhi${music}", validBeforeEmoji)
        assertFalse(hasUnpairedSurrogate(validBeforeEmoji!!))

        // ZWJ 家庭 emoji 是单个字素簇；其内部边界不能作为 ruby 边界。
        val familyText = "${family}今日"
        val familyBase = family.length
        assertNull(
            flattenHostNativeRuby(HostNativeRuby(familyText, listOf(HostNativeRubySpan(0, 2, "man"))))
        )
        val familyValid = flattenHostNativeRuby(
            HostNativeRuby(
                familyText,
                listOf(
                    HostNativeRubySpan(familyBase, familyBase + 1, "kyou"),
                    HostNativeRubySpan(familyBase + 1, familyBase + 2, "hi")
                )
            )
        )
        assertEquals("${family}kyouhi", familyValid)
        assertFalse(hasUnpairedSurrogate(familyValid!!))

        // 组合字符不能被切开；合法 ruby 可以覆盖整个组合簇或在组合簇之后。
        val combiningText = "e\u0301A"
        assertNull(
            flattenHostNativeRuby(HostNativeRuby(combiningText, listOf(HostNativeRubySpan(0, 1, "e"))))
        )
        assertEquals(
            "e\u0301ei",
            flattenHostNativeRuby(HostNativeRuby(combiningText, listOf(HostNativeRubySpan(2, 3, "ei"))))
        )
        assertEquals(
            "eA",
            flattenHostNativeRuby(HostNativeRuby(combiningText, listOf(HostNativeRubySpan(0, 2, "e"))))
        )

        // 变体选择符属于前一个 emoji 的字素簇，不能把 emoji 与 VS16 分开替换。
        val variationText = "❤\uFE0FA"
        assertNull(
            flattenHostNativeRuby(HostNativeRuby(variationText, listOf(HostNativeRubySpan(0, 1, "heart"))))
        )
        assertEquals(
            "❤\uFE0Fei",
            flattenHostNativeRuby(HostNativeRuby(variationText, listOf(HostNativeRubySpan(2, 3, "ei"))))
        )

        // 日文预组合浊音/半浊音、促音与连续合法区间保持原有 UTF-16 语义。
        assertEquals(
            "gakkou",
            flattenHostNativeRuby(
                HostNativeRuby(
                    "がっこう",
                    listOf(HostNativeRubySpan(0, 1, "ga"), HostNativeRubySpan(1, 2, "k"), HostNativeRubySpan(2, 4, "kou"))
                )
            )
        )
        assertEquals(
            "gappi",
            flattenHostNativeRuby(
                HostNativeRuby(
                    "がっぴ",
                    listOf(HostNativeRubySpan(0, 1, "ga"), HostNativeRubySpan(1, 2, "p"), HostNativeRubySpan(2, 3, "pi"))
                )
            )
        )
        assertEquals(
            "gakkou",
            flattenHostNativeRuby(HostNativeRuby("か\u3099っこう", listOf(HostNativeRubySpan(0, 2, "ga"), HostNativeRubySpan(2, 5, "kkou"))))
        )
        // 原文自身若含未配对代理，展平结果不返回任何可能继续传播非法 UTF-16 的字符串。
        assertNull(
            flattenHostNativeRuby(HostNativeRuby("A\uD83C", listOf(HostNativeRubySpan(0, 1, "a"))))
        )
        assertNull(
            flattenHostNativeRuby(HostNativeRuby("\uDE00A", listOf(HostNativeRubySpan(1, 2, "a"))))
        )
    }
}
