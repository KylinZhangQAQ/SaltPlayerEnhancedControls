package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.AmllDisplayState
import com.spw.enhancedplayback.compat.AmllLyricAnnotation
import com.spw.enhancedplayback.compat.AmllPreparedLine
import com.spw.enhancedplayback.compat.AmllPreparedLyrics
import com.spw.enhancedplayback.compat.AmllPreparedWord
import com.spw.enhancedplayback.compat.AmllPreparedLyricsReader
import com.spw.enhancedplayback.compat.AmllSyllable
import com.spw.enhancedplayback.compat.HostNativeLyricLine
import com.spw.enhancedplayback.compat.HostNativeRomanizationSnapshot
import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.compat.attachAmllGeneratedRomanizations
import com.spw.enhancedplayback.compat.clearAmllDerivedFields
import com.spw.enhancedplayback.compat.displayedRomanization
import com.spw.enhancedplayback.compat.flattenAmllDisplayedRomanization
import com.spw.enhancedplayback.compat.projectAmllDisplayRuby
import com.spw.enhancedplayback.compat.toDisplayContext
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan as LyricRubySpan
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricsSourceKind
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.lyrics.RomanizationSource
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext
import com.spw.enhancedplayback.lyrics.preferredRomanization
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import com.spw.enhancedplayback.playback.PlaybackMemoryManager
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.spw.enhancedplayback.playback.TrackInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * 1.1.5 专项：AMLL 大屏实际显示的罗马音投影（native Line::ruby / DisplayLine.ruby）必须进入
 * Reader → prepared → LyricLine.amllDisplayedRomanization → 进度条预览；不得恢复宿主/上游补位。
 * Fake 类模拟 AMLL 1.4.4 已编译对象的真实 getter 与 displayLines 内部方法名，生产 Reader 通过同一反射路径读取。
 */
internal data class FakeSyllable(
    val text: String,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val timed: Boolean = false
)

internal data class FakeAnnotation(
    val start: Int,
    val end: Int,
    val syllables: List<FakeSyllable>,
    val distribute: Boolean = false,
    val generated: Boolean = false
)

internal data class FakeWord(
    val text: String,
    val ruby: String = "",
    val rubySyllables: List<FakeSyllable> = emptyList()
)

internal data class FakeLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<FakeWord>,
    val annotations: List<FakeAnnotation> = emptyList(),
    val translation: String = "翻译",
    val romanization: String = "",
    val romanizationSyllables: List<FakeSyllable> = emptyList(),
    val romanizationAbove: Boolean = false
)

internal data class FakeDisplayRow(val ruby: List<FakeAnnotation>, val translation: String = "翻译")

internal class FakeAmllDocument(
    val lines: List<FakeLine>,
    private val nativeRows: List<FakeDisplayRow>? = null
) {
    @Suppress("unused", "FunctionName")
    fun `displayLines$io_github_gaboron_amllspw_amll_into_spw`(language: String): List<FakeDisplayRow> {
        require(language == "zh-CN")
        return nativeRows ?: error("display rows intentionally unavailable")
    }
}

/** 缺少 displayLines 方法时生产 Reader 应回退到与 native Line::ruby() 等价的纯投影。 */
internal class FakeMirrorOnlyDocument(val lines: List<FakeLine>)

internal class AmllDisplayedRomanizationTest {
    private val cfg = MiniLyricsConfig(
        enabled = true,
        showTranslation = true,
        showTransliteration = true,
        wordByWordHighlight = true
    )
    private val amllOn = AmllDisplayState(
        romanization = true,
        japaneseShowRoman = true,
        japaneseShowFurigana = false,
        japaneseDocument = true
    )
    private val japaneseContext = TransliterationDisplayContext(
        amllControlled = true,
        amllRomanizationEnabled = true,
        amllJapaneseRomanEnabled = true,
        amllJapaneseDocument = true
    )

    private fun syl(text: String, timed: Boolean = false, start: Long = 0L, end: Long = 0L) =
        FakeSyllable(text, start, end, timed)

    private fun ann(
        start: Int,
        end: Int,
        text: String,
        generated: Boolean = false,
        timed: Boolean = false,
        startMs: Long = 0L,
        endMs: Long = 0L
    ) = FakeAnnotation(start, end, listOf(syl(text, timed, startMs, endMs)), generated = generated)

    private fun line(
        text: String,
        words: List<FakeWord>,
        annotations: List<FakeAnnotation> = emptyList(),
        romanization: String = "",
        romanizationSyllables: List<FakeSyllable> = emptyList(),
        romanizationAbove: Boolean = false,
        startMs: Long = 1_000L,
        endMs: Long = 5_000L
    ) = FakeLine(
        startMs = startMs,
        endMs = endMs,
        text = text,
        words = words,
        annotations = annotations,
        romanization = romanization,
        romanizationSyllables = romanizationSyllables,
        romanizationAbove = romanizationAbove
    )

    private fun singleWord(text: String) = listOf(FakeWord(text))

    private fun generatedYoru(): FakeLine {
        val original = "夜に駆ける"
        val annotations = listOf(
            ann(0, 1, "yo", generated = true),
            ann(1, 2, "ru", generated = true),
            ann(2, 3, "ka", generated = true),
            ann(3, 4, "ke", generated = true),
            ann(4, 5, "ru", generated = true)
        )
        return line(original, singleWord(original), annotations = annotations)
    }

    private fun authoredLaanLou(): FakeLine {
        val original = "攔路"
        val annotations = listOf(
            ann(0, 1, "laan4", generated = false, timed = true, startMs = 1_000L, endMs = 2_000L),
            ann(1, 2, "lou6", generated = false, timed = true, startMs = 2_000L, endMs = 3_000L)
        )
        return line(original, singleWord(original), annotations = annotations)
    }

    private fun wordLevelHoshi(): FakeLine {
        val original = "星を歌う"
        val words = listOf(
            FakeWord("星", ruby = "hoshi", rubySyllables = listOf(syl("ho"), syl("shi"))),
            FakeWord("を", ruby = "o"),
            FakeWord("歌う", ruby = "utau", rubySyllables = listOf(syl("u"), syl("ta"), syl("u")))
        )
        return line(original, words)
    }

    private fun furiganaOnly(): FakeLine {
        val original = "星空"
        return line(
            original,
            singleWord(original),
            annotations = listOf(
                FakeAnnotation(0, 1, listOf(syl("ほし")), generated = false),
                FakeAnnotation(1, 2, listOf(syl("ぞら")), generated = false)
            )
        )
    }

    private fun lineOnlyRomanization(): FakeLine {
        val original = "사랑해"
        return line(
            original,
            singleWord(original),
            romanization = "sa rang hae",
            romanizationSyllables = listOf(
                syl("sa", timed = true, start = 1_000, end = 1_500),
                syl("rang", timed = true, start = 1_500, end = 2_000),
                syl("hae", timed = true, start = 2_000, end = 2_500)
            ),
            romanizationAbove = true
        )
    }

    private fun partialCoverage(): FakeLine {
        val original = "사랑해"
        val sa = syl("sa", timed = true, start = 1_000, end = 1_500)
        val rang = syl("rang", timed = true, start = 1_500, end = 2_000)
        val hae = syl("hae", timed = true, start = 2_000, end = 2_500)
        return line(
            original,
            singleWord(original),
            annotations = listOf(FakeAnnotation(0, 1, listOf(sa), generated = true)),
            romanization = "sa rang hae",
            romanizationSyllables = listOf(sa, rang, hae)
        )
    }

    private fun mixedRuby(): FakeLine {
        val original = "星を歌う"
        val words = listOf(
            FakeWord("星", ruby = "hoshi"),
            FakeWord("を", ruby = "o"),
            FakeWord("歌"),
            FakeWord("う")
        )
        val annotations = listOf(
            ann(0, 1, "sei", generated = true),
            ann(2, 3, "uta", generated = true),
            ann(3, 4, "u", generated = false)
        )
        return line(original, words, annotations = annotations)
    }

    private fun expectedDisplayRows(line: FakeLine): List<FakeAnnotation> {
        // 模拟 native displayLines().ruby 的最终已投影列表；word.ruby 优先且重叠 raw annotation 被剔除。
        return when (line.text) {
            "夜に駆ける" -> line.annotations
            "攔路" -> line.annotations
            "星" -> listOf(FakeAnnotation(0, 1, listOf(syl("ほし"))))
            "星を歌う" -> when {
                line.annotations.isEmpty() -> listOf(
                    FakeAnnotation(0, 1, listOf(syl("ho"), syl("shi"))),
                    FakeAnnotation(1, 2, listOf(syl("o"))),
                    FakeAnnotation(2, 4, listOf(syl("u"), syl("ta"), syl("u")))
                )
                else -> listOf(
                    FakeAnnotation(0, 1, listOf(syl("hoshi"))),
                    FakeAnnotation(1, 2, listOf(syl("o"))),
                    FakeAnnotation(2, 3, listOf(syl("uta")), generated = true),
                    FakeAnnotation(3, 4, listOf(syl("u")), generated = false)
                )
            }
            else -> line.annotations
        }
    }

    private fun nativeDoc(line: FakeLine): FakeAmllDocument =
        FakeAmllDocument(listOf(line), listOf(FakeDisplayRow(expectedDisplayRows(line))))

    private fun readerProject(line: FakeLine): AmllPreparedLyrics =
        AmllPreparedLyricsReader.extract("t1|", nativeDoc(line), amllOn)

    private class Pipeline(
        tempDir: Path,
        original: String,
        var prepared: AmllPreparedLyrics?,
        var amllEnabled: Boolean,
        var hostSnapshot: HostNativeRomanizationSnapshot?
    ) : AutoCloseable {
        private val logger = PluginLogger(tempDir.resolve("logs"))
        private val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"),
            logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) },
            seekExecutor = {}
        )
        private val hub = PlaybackStateHub(logger, memory)
        private val trackFlow: MutableStateFlow<TrackInfo>
        var hostReads = 0
        val coordinator: MiniLyricsCoordinator
        val cfg = MiniLyricsConfig(
            enabled = true, showTranslation = true, showTransliteration = true, wordByWordHighlight = true
        )

        init {
            val field = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            trackFlow = field.get(hub) as MutableStateFlow<TrackInfo>
            val raw = SpwLyricsJmxClient.Snapshot(
                sessionId = "s1", revision = 1, trackRevision = 1, trackKey = "t1", trackId = "t1",
                path = "", title = "", artist = "", album = "", durationMs = 200_000L,
                origin = "plugin", source = "QQ", sourceName = "QQ音乐", format = "spl", ttml = "",
                spl = "[00:01.000]$original\n[00:01.000]翻译",
                offsetMs = 0, status = "ready", updating = false, updatedAtNanos = 1
            )
            coordinator = MiniLyricsCoordinator(
                playbackHub = hub,
                logger = logger,
                configProvider = { cfg },
                jmxReader = { raw },
                amllPreparedProvider = { this.prepared },
                hostNativeRomanizationProvider = { hostReads++; this.hostSnapshot },
                amllEnabledProvider = { this.amllEnabled }
            )
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(2_000L)
        }

        fun tick() = coordinator.tick()

        fun preview(): List<String> = resolveSeekbarLyricPreview(
            coordinator.previewTimeline.value, 2_000L, cfg
        ).rows.map { it.text }

        override fun close() {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }

    private fun hostSnapshot(original: String, reading: String) = HostNativeRomanizationSnapshot(
        "On",
        listOf(
            HostNativeLyricLine(
                1_000L, 5_000L, original,
                listOf(LyricRubySpan(0, original.length, reading))
            )
        )
    )

    private fun assertPipeline(line: FakeLine, expected: String?, tempDir: Path) {
        val pipeline = Pipeline(
            tempDir.resolve(line.text.hashCode().toString()),
            line.text,
            prepared = readerProject(line),
            amllEnabled = true,
            hostSnapshot = hostSnapshot(line.text, "host fallback must not show")
        )
        try {
            pipeline.tick()
            val timeline = pipeline.coordinator.previewTimeline.value
            val projected = timeline.lines.first { it.startMs == 1_000L }
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertEquals(expected, projected.amllDisplayedRomanization, "Reader/attach projection: ${line.text}")
            assertNull(projected.hostNativeRuby, "AMLL source must clear host native ruby")
            assertEquals(0, pipeline.hostReads, "AMLL source must not call host reader")
            if (expected == null) {
                assertNull(projected.amllGeneratedRomanization)
                assertNull(projected.amllRomanization)
            }
            val rows = resolveSeekbarLyricPreview(timeline, 2_000L, pipeline.cfg).rows
            val romanRows = rows.filter { it.kind == LyricPreviewRowKind.TRANSLITERATION }
            if (expected == null) {
                assertTrue(romanRows.isEmpty(), "no transliteration row expected")
                assertTrue(rows.any { it.kind == LyricPreviewRowKind.ORIGINAL && it.text == line.text })
                assertTrue(rows.any { it.kind == LyricPreviewRowKind.TRANSLATION && it.text == "翻译" })
            } else {
                assertEquals(listOf(expected), romanRows.map { it.text })
                assertEquals(line.text, rows.first { it.kind == LyricPreviewRowKind.ORIGINAL }.text)
            }
        } finally {
            pipeline.close()
        }
    }

    @Test
    fun `A generated Latin annotations display as AMLL through Reader attach coordinator and preview`(@TempDir tempDir: Path) {
        val line = generatedYoru()
        val prepared = readerProject(line).lines.single()
        assertTrue(prepared.annotations.all { it.generated })
        assertEquals("yorukakeru", prepared.displayRuby.joinToString("") { it.text })
        assertPipeline(line, "yorukakeru", tempDir)
    }

    @Test
    fun `B authored Latin annotations are not disguised as generated but display through displayed field`(@TempDir tempDir: Path) {
        val line = authoredLaanLou()
        val prepared = readerProject(line).lines.single()
        assertTrue(prepared.annotations.all { !it.generated })
        assertNull(flattenAmllDisplayedRomanization("中文", listOf(AmllLyricAnnotation(0, 2, "假名", false))))
        assertEquals("laan4lou6", prepared.displayedRomanization())
        val raw = LyricLine(1_000L, 5_000L, line.text, translation = "翻译")
        val attached = attachAmllGeneratedRomanizations(listOf(raw), AmllPreparedLyrics("t1|", listOf(prepared))).single()
        assertNull(attached.amllGeneratedRomanization, "authored annotations must not be stored as generated")
        assertEquals("laan4lou6", attached.amllDisplayedRomanization)
        assertPipeline(line, "laan4lou6", tempDir)
    }

    @Test
    fun `C word level Latin ruby is projected without any line annotations or line romanization`(@TempDir tempDir: Path) {
        val line = wordLevelHoshi()
        val prepared = readerProject(line).lines.single()
        assertTrue(prepared.annotations.isEmpty())
        assertTrue(prepared.displayRuby.isNotEmpty())
        assertTrue(prepared.displayRuby.all { !it.generated })
        assertEquals("hoshioutau", prepared.displayedRomanization())
        assertPipeline(line, "hoshioutau", tempDir)
    }

    @Test
    fun `D furigana only annotations and kana word ruby never become romanization`(@TempDir tempDir: Path) {
        val annotationFurigana = furiganaOnly()
        assertEquals("ほしぞら", readerProject(annotationFurigana).lines.single().displayRuby.joinToString("") { it.text })
        assertNull(readerProject(annotationFurigana).lines.single().displayedRomanization())
        assertPipeline(annotationFurigana, null, tempDir)
        val kanaWord = line("星", listOf(FakeWord("星", ruby = "ほし")))
        assertEquals("ほし", readerProject(kanaWord).lines.single().displayRuby.single().text)
        assertNull(readerProject(kanaWord).lines.single().displayedRomanization())
        assertPipeline(kanaWord, null, tempDir)
    }

    @Test
    fun `E word ruby overlap priority dedup and syllable order mirror native Line ruby and Reader fallback`() {
        val line = mixedRuby()
        val words = line.words.map {
            AmllPreparedWord(
                it.text,
                it.ruby,
                it.rubySyllables.map { s -> AmllSyllable(s.text, s.startMs, s.endMs, s.timed) }
            )
        }
        val raw = line.annotations.map { a ->
            AmllLyricAnnotation(
                a.start, a.end, a.syllables.joinToString("") { it.text }, a.generated,
                a.syllables.map { s -> AmllSyllable(s.text, s.startMs, s.endMs, s.timed) }, a.distribute
            )
        }
        val projected = projectAmllDisplayRuby(words, raw)
        assertEquals(listOf(0 to "hoshi", 1 to "o", 2 to "uta", 3 to "u"), projected.map { it.start to it.text })
        assertEquals(listOf(false, false, true, false), projected.map { it.generated })
        assertEquals("hoshioutau", flattenAmllDisplayedRomanization(line.text, projected))
        // displayLines 方法不可用时，生产 Reader 必须走同一规则的镜像回退，而不是只读 raw annotations。
        val mirrored = AmllPreparedLyricsReader.extract("t1|", FakeMirrorOnlyDocument(listOf(line)), amllOn).lines.single()
        assertEquals(projected, mirrored.displayRuby)
        assertEquals("hoshioutau", mirrored.displayedRomanization())
        // 正常真实投影路径与镜像产生相同内容。
        assertEquals("hoshioutau", readerProject(line).lines.single().displayedRomanization())
    }

    @Test
    fun `F line romanization follows AMLL auxiliary visibility coverage and above metadata`() {
        val coveredSyllables = listOf(
            syl("laan4", true, 1_000, 2_000),
            syl("lou6", true, 2_000, 3_000)
        )
        val cases = listOf(
            l@Triple(lineOnlyRomanization(), "sa rang hae", true),
            Triple(
                partialCoverage(), "sa rang hae", false
            ),
            Triple(
                // annotations 非空且没有 romanizationSyllables 未覆盖项 -> 大屏不显示 line.romanization；
                // generated ruby 完整覆盖原文，预览取 ruby 投影。
                line(
                    "攔路", singleWord("攔路"),
                    annotations = coveredSyllables.mapIndexed { index, syllable ->
                        FakeAnnotation(index, index + 1, listOf(syllable), generated = true)
                    },
                    romanization = "authored full line must be suppressed",
                    romanizationSyllables = coveredSyllables
                ),
                "laan4lou6", false
            ),
            Triple(
                // annotations 含假名且覆盖判定成立 -> 大屏既无 Latin ruby 也不显示 line.romanization。
                furiganaOnly().copy(romanization = "must not display", romanizationSyllables = emptyList()),
                null, false
            ),
            Triple(
                // 无 annotations 时即使有 word ruby 也同时显示 line.romanization 辅助行；整行文本优先。
                wordLevelHoshi().copy(romanization = "hoshi o utau", romanizationAbove = true),
                "hoshi o utau", true
            )
        )
        for ((index, case) in cases.withIndex()) {
            val line = case.first
            val expected = case.second
            val prepared = readerProject(line).lines.single()
            assertEquals(line.romanizationAbove, prepared.romanizationAbove, "case $index metadata")
            assertEquals(expected, prepared.displayedRomanization(), "case $index")
            val raw = listOf(LyricLine(1_000L, 5_000L, line.text, translation = "翻译"))
            val attached = attachAmllGeneratedRomanizations(raw, AmllPreparedLyrics("t1|", listOf(prepared))).single()
            assertEquals(expected, attached.amllDisplayedRomanization, "case $index attach")
            val rows = resolveSeekbarLyricPreview(
                LyricsTimeline(
                    lines = listOf(attached), transliterationContext = japaneseContext,
                    romanizationSource = RomanizationSource.AMLL
                ),
                2_000L, cfg
            ).rows
            val roman = rows.filter { it.kind == LyricPreviewRowKind.TRANSLITERATION }
            if (expected == null) assertTrue(roman.isEmpty()) else assertEquals(listOf(expected), roman.map { it.text })
        }
        assertTrue(cases.first().first.romanizationAbove)
    }

    @Test
    fun `G mixed generated authored and word ruby preserves order content and overlap rules`(@TempDir tempDir: Path) {
        val line = mixedRuby()
        val prepared = readerProject(line).lines.single()
        assertEquals(listOf("hoshi", "o", "uta", "u"), prepared.displayRuby.map { it.text })
        assertEquals(listOf(false, false, true, false), prepared.displayRuby.map { it.generated })
        assertEquals("hoshioutau", prepared.displayedRomanization())
        assertEquals("seiutau", prepared.annotations.joinToString("") { it.text })
        val attached = attachAmllGeneratedRomanizations(
            listOf(LyricLine(1_000L, 5_000L, line.text)),
            AmllPreparedLyrics("t1|", listOf(prepared))
        ).single()
        assertEquals(
            "seiをutaう",
            attached.amllGeneratedRomanization,
            "legacy generated field remains raw generated-only flatten and does not absorb authored or word ruby"
        )
        assertEquals("hoshioutau", attached.amllDisplayedRomanization)
        assertPipeline(line, "hoshioutau", tempDir)
    }

    @Test
    fun `H AMLL without any romanization stays empty while host data exists`(@TempDir tempDir: Path) {
        val original = "没有罗马音的歌词"
        val line = line(original, singleWord(original))
        val prepared = readerProject(line)
        assertNull(prepared.lines.single().displayedRomanization())
        val pipeline = Pipeline(
            tempDir, original, prepared, amllEnabled = true,
            hostSnapshot = hostSnapshot(original, "host native must not appear")
        )
        try {
            pipeline.tick()
            val timeline = pipeline.coordinator.previewTimeline.value
            val projected = timeline.lines.first { it.startMs == 1_000L }
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertNull(projected.amllDisplayedRomanization)
            assertNull(projected.hostNativeRuby)
            assertEquals(0, pipeline.hostReads)
            val rows = resolveSeekbarLyricPreview(timeline, 2_000L, pipeline.cfg).rows
            assertEquals(listOf(original, "翻译"), rows.map { it.text })
            assertFalse(rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        } finally {
            pipeline.close()
        }
    }

    @Test
    fun `I runtime source switch clears displayed field immediately and restores host native without residue`(@TempDir tempDir: Path) {
        val line = wordLevelHoshi()
        val pipeline = Pipeline(
            tempDir, line.text, prepared = readerProject(line), amllEnabled = true,
            hostSnapshot = hostSnapshot(line.text, "host native reading")
        )
        try {
            pipeline.tick()
            var timeline = pipeline.coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertEquals("hoshioutau", timeline.lines.first().amllDisplayedRomanization)
            assertNull(timeline.lines.first().hostNativeRuby)
            assertEquals(0, pipeline.hostReads)
            assertEquals(listOf(line.text, "翻译", "hoshioutau"), pipeline.preview())

            pipeline.amllEnabled = false
            pipeline.tick()
            timeline = pipeline.coordinator.previewTimeline.value
            val hostLine = timeline.lines.first()
            assertEquals(RomanizationSource.HOST_NATIVE, timeline.romanizationSource)
            assertNull(hostLine.amllDisplayedRomanization)
            assertNull(hostLine.amllGeneratedRomanization)
            assertNull(hostLine.amllRomanization)
            assertEquals("host native reading", com.spw.enhancedplayback.lyrics.flattenHostNativeRuby(hostLine.hostNativeRuby))
            assertTrue(pipeline.hostReads > 0)
            assertEquals(listOf(line.text, "翻译", "host native reading"), pipeline.preview())

            // 旧 AMLL prepared 仍被故意保留；只开启 AMLL 必须立即重新投影，不回退宿主。
            pipeline.amllEnabled = true
            pipeline.tick()
            timeline = pipeline.coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertNull(timeline.lines.first().hostNativeRuby)
            assertEquals("hoshioutau", timeline.lines.first().amllDisplayedRomanization)
            assertEquals(listOf(line.text, "翻译", "hoshioutau"), pipeline.preview())

            // 关闭 AMLL 且 prepared 缺失/已清空：AMLL 新字段不得残留，也不得以旧值补位。
            pipeline.amllEnabled = false
            pipeline.prepared = null
            pipeline.hostSnapshot = null
            pipeline.tick()
            timeline = pipeline.coordinator.previewTimeline.value
            assertNull(timeline.lines.first().amllDisplayedRomanization)
            assertNull(timeline.lines.first().hostNativeRuby)
            assertEquals(listOf(line.text, "翻译"), pipeline.preview())
            assertEquals(timeline.lines.map { it.amllDisplayedRomanization }, clearAmllDerivedFields(timeline.lines).map { it.amllDisplayedRomanization })
        } finally {
            pipeline.close()
        }
    }

    @Test
    fun `J big screen visible romanization matches preview text for every projection fixture`(@TempDir tempDir: Path) {
        val fixtures = listOf(
            "generated" to (generatedYoru() to "yorukakeru"),
            "authored annotations" to (authoredLaanLou() to "laan4lou6"),
            "word ruby" to (wordLevelHoshi() to "hoshioutau"),
            "furigana only" to (furiganaOnly() to null),
            "line romanization only above" to (lineOnlyRomanization() to "sa rang hae"),
            "partial coverage full auxiliary" to (partialCoverage() to "sa rang hae"),
            "mixed generated authored word ruby" to (mixedRuby() to "hoshioutau")
        )
        for ((index, entry) in fixtures.withIndex()) {
            val (name, pair) = entry
            val (line, expected) = pair
            val prepared = readerProject(line)
            val pipeline = Pipeline(
                tempDir.resolve("j$index"), line.text, prepared, amllEnabled = true,
                hostSnapshot = hostSnapshot(line.text, "host fallback")
            )
            try {
                pipeline.tick()
                val timeline = pipeline.coordinator.previewTimeline.value
                assertEquals(RomanizationSource.AMLL, timeline.romanizationSource, name)
                val actualLine = timeline.lines.first { it.startMs == 1_000L }
                assertNull(actualLine.hostNativeRuby, name)
                assertEquals(0, pipeline.hostReads, name)
                assertEquals(expected, actualLine.amllDisplayedRomanization, name)
                val rows = resolveSeekbarLyricPreview(timeline, 2_000L, pipeline.cfg).rows
                assertEquals(
                    rows,
                    resolveSeekbarLyricPreview(timeline, 2_000L, pipeline.cfg).rows,
                    "$name repeated preview request must stay identical"
                )
                assertEquals(line.text, rows.first { it.kind == LyricPreviewRowKind.ORIGINAL }.text, name)
                assertEquals("翻译", rows.first { it.kind == LyricPreviewRowKind.TRANSLATION }.text, name)
                val roman = rows.filter { it.kind == LyricPreviewRowKind.TRANSLITERATION }
                if (expected == null) {
                    assertTrue(roman.isEmpty(), "$name must stay empty")
                } else {
                    assertEquals(listOf(expected), roman.map { it.text }, name)
                }
                // 普通底栏既有策略未改：仍只读旧 AMLL 字段，不消费新 displayed 字段。
                val legacyBottom = attachedRawLine(line, prepared).preferredRomanization()
                when (name) {
                    "authored annotations", "word ruby", "furigana only" ->
                        assertNull(legacyBottom, "bottom legacy does not consume new displayed field: $name")
                    "line romanization only above" ->
                        assertEquals("sa rang hae", legacyBottom, "bottom legacy raw authored line stays unchanged")
                }
            } finally {
                pipeline.close()
            }
        }
    }

    private fun attachedRawLine(line: FakeLine, prepared: AmllPreparedLyrics): LyricLine {
        val raw = LyricLine(1_000L, 5_000L, line.text, translation = "翻译")
        return attachAmllGeneratedRomanizations(listOf(raw), prepared).single()
    }
}
