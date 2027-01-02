package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.AmllLyricAnnotation
import com.spw.enhancedplayback.compat.AmllDisplayState
import com.spw.enhancedplayback.compat.AmllPreparedLine
import com.spw.enhancedplayback.compat.AmllPreparedLyrics
import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.compat.attachAmllGeneratedRomanizations
import com.spw.enhancedplayback.compat.flattenAmllGeneratedRomanization
import com.spw.enhancedplayback.compat.toDisplayContext
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import com.spw.enhancedplayback.playback.PlaybackMemoryManager
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.SecondarySlotKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class AmllPreparedLyricsTest {
    private fun preparedLine(
        startMs: Long,
        original: String,
        annotations: List<AmllLyricAnnotation>
    ) = AmllPreparedLine(startMs, startMs + 2_000L, original, annotations)

    @Test
    fun `flattens generated syllable annotations preserving original spaces and punctuation`() {
        val original = "내 뒤에 (있나)"
        val annotations = listOf(
            AmllLyricAnnotation(0, 1, "nae", generated = true),
            AmllLyricAnnotation(2, 3, "dwi", generated = true),
            AmllLyricAnnotation(3, 4, "e", generated = true),
            // 6..8 是 있나；原文未注音的标点、括号与空格原样保留。
            AmllLyricAnnotation(6, 7, "it", generated = true),
            AmllLyricAnnotation(7, 8, "na", generated = true)
        )
        assertEquals(
            "nae dwie (itna)",
            flattenAmllGeneratedRomanization(original, annotations)
        )
    }

    @Test
    fun `only generated Latin annotations become romanization and malformed ranges are ignored`() {
        val original = "夜に駆ける"
        val annotations = listOf(
            AmllLyricAnnotation(0, 2, "夜に", generated = false),
            AmllLyricAnnotation(1, 2, "に", generated = true),
            AmllLyricAnnotation(2, 5, "ka ke ru", generated = true),
            AmllLyricAnnotation(20, 30, "broken", generated = true),
            AmllLyricAnnotation(0, 0, "empty", generated = true)
        )
        assertEquals("夜にka ke ru", flattenAmllGeneratedRomanization(original, annotations))
        assertNull(flattenAmllGeneratedRomanization("中文", listOf(AmllLyricAnnotation(0, 2, "zhong wen", generated = false))))
        assertNull(flattenAmllGeneratedRomanization("中文", listOf(AmllLyricAnnotation(0, 2, "假名", generated = true))))
        assertNull(flattenAmllGeneratedRomanization("", annotations))
    }

    @Test
    fun `attaches readings by normalized original and nearest timestamp never by array index`() {
        val raw = listOf(
            LyricLine(1_000, 3_000, "重复原文"),
            LyricLine(10_000, 12_000, "重复原文"),
            LyricLine(20_000, 22_000, "另一句", translation = "原文翻译")
        )
        val prepared = AmllPreparedLyrics(
            trackKey = "id|path",
            lines = listOf(
                preparedLine(9_900, "重复原文", listOf(AmllLyricAnnotation(0, 4, "second reading", true))),
                preparedLine(1_400, "重复原文", listOf(AmllLyricAnnotation(0, 4, "first reading", true))),
                preparedLine(20_000, "另一句", emptyList())
            )
        )
        val enriched = attachAmllGeneratedRomanizations(raw, prepared)
        assertEquals("first reading", enriched[0].amllGeneratedRomanization)
        assertEquals("second reading", enriched[1].amllGeneratedRomanization)
        assertNull(enriched[2].amllGeneratedRomanization)
        assertEquals("原文翻译", enriched[2].translation)

        // 超出关联容差绝不猜测。
        val far = AmllPreparedLyrics("id|path", listOf(
            preparedLine(6_000, "重复原文", listOf(AmllLyricAnnotation(0, 4, "too far", true)))
        ))
        assertTrue(attachAmllGeneratedRomanizations(raw, far).all { it.amllGeneratedRomanization == null })

        // AMLL 文档中位于前面的无注音行会被过滤，候选索引必须是过滤后的连续下标（真实宿主回归）。
        val manyUnannotated = (0 until 70).map { index ->
            preparedLine(index * 1_000L, "第${index}句", emptyList())
        } + preparedLine(1_000, "重复原文", listOf(AmllLyricAnnotation(0, 4, "late candidate", true)))
        assertEquals(
            "late candidate",
            attachAmllGeneratedRomanizations(raw, AmllPreparedLyrics("id|path", manyUnannotated))
                .first().amllGeneratedRomanization
        )
    }

    @Test
    fun `reapplied raw lyrics reject stale AMLL readings and attach only to new matching content`() {
        val oldRaw = LyricLine(0, 2_000, "旧的原文", transliteration = "old raw")
        val newRaw = LyricLine(0, 2_000, "新的原文", transliteration = "new raw phonetic")
        val oldPrepared = AmllPreparedLyrics("id|path", listOf(
            preparedLine(0, "旧的原文", listOf(AmllLyricAnnotation(0, 4, "old reading", true)))
        ))
        val newPrepared = AmllPreparedLyrics("id|path", listOf(
            preparedLine(0, "新的原文", listOf(AmllLyricAnnotation(0, 4, "new reading", true)))
        ))
        assertEquals("old reading", attachAmllGeneratedRomanizations(listOf(oldRaw), oldPrepared).single().amllGeneratedRomanization)
        // 歌词已重新应用，但 AMLL 文档还是旧的：不把旧原文的注音串到新原文。
        assertNull(attachAmllGeneratedRomanizations(listOf(newRaw), oldPrepared).single().amllGeneratedRomanization)
        // AMLL 完成新一轮准备后使用新原文的注音。
        val refreshed = attachAmllGeneratedRomanizations(listOf(newRaw), newPrepared).single()
        assertEquals("new reading", refreshed.amllGeneratedRomanization)
        assertEquals("new raw phonetic", refreshed.transliteration)
        assertNull(attachAmllGeneratedRomanizations(listOf(newRaw), null).single().amllGeneratedRomanization)
    }

    @Test
    fun `SPW merged parenthetical harmonies receive AMLL split generated readings inside the line window`() {
        val raw = listOf(
            LyricLine(165_597, 166_152, "왜"),
            LyricLine(166_152, 169_000, "내 뒤에 따라오는 개들이 있나 (있나)", translation = "跟在我身后的恶犬们在么"),
            LyricLine(169_000, 170_315, "남의 인생 사고 파는 파파라치"),
            LyricLine(170_315, 172_187, "차마 필요없다 （없다）"),
            LyricLine(172_187, 173_547, "이 노래 끝나기 전에")
        )
        fun lineAt(start: Long, original: String, reading: String) =
            preparedLine(start, original, listOf(AmllLyricAnnotation(0, original.length, reading, true)))
        val prepared = AmllPreparedLyrics(
            "id|path",
            listOf(
                lineAt(165_597, "왜", "wae"),
                lineAt(166_152, "내 뒤에 따라오는 개들이 있나 ", "nae dwie ttaraoneun gaedeuri inna"),
                lineAt(168_335, "있나", "inna"),
                lineAt(169_000, "남의 인생 사고 파는 파파라치", "namui insaeng sago paneun paparachi"),
                lineAt(170_315, "차마 필요없다 ", "chama piryoeopda"),
                lineAt(171_780, "없다", "eopda"),
                lineAt(172_187, "이 노래 끝나기 전에", "i norae kkeunnagi jeone")
            )
        )
        val enriched = attachAmllGeneratedRomanizations(raw, prepared)
        assertEquals("wae", enriched[0].amllGeneratedRomanization)
        assertEquals(
            "nae dwie ttaraoneun gaedeuri inna (inna)",
            enriched[1].amllGeneratedRomanization
        )
        assertEquals("跟在我身后的恶犬们在么", enriched[1].translation)
        assertEquals("namui insaeng sago paneun paparachi", enriched[2].amllGeneratedRomanization)
        assertEquals("chama piryoeopda (eopda)", enriched[3].amllGeneratedRomanization)
        assertEquals("i norae kkeunnagi jeone", enriched[4].amllGeneratedRomanization)
    }

    @Test
    fun `parenthetical fallback never reuses another line timestamp and keeps exact matches first`() {
        val raw = listOf(
            LyricLine(1_000, 3_000, "主句 (和声)"),
            LyricLine(2_600, 4_000, "和声"),
            LyricLine(10_000, 12_000, "新句 (旧和声)")
        )
        val prepared = AmllPreparedLyrics(
            "id|path",
            listOf(
                preparedLine(1_000, "主句 ", listOf(AmllLyricAnnotation(0, 2, "main reading", true))),
                preparedLine(1_500, "和声", listOf(AmllLyricAnnotation(0, 2, "harmony reading", true))),
                // AMLL 旧文档只与已替换的新原文括号内文本相同，主句不匹配，整体保持空缺。
                preparedLine(10_000, "旧句 ", listOf(AmllLyricAnnotation(0, 2, "stale main", true))),
                preparedLine(11_500, "旧和声", listOf(AmllLyricAnnotation(0, 3, "stale harmony", true)))
            )
        )
        val enriched = attachAmllGeneratedRomanizations(raw, prepared)
        // 第一遍精确匹配先保留独立的“和声”行，合并行只拿主句，不跨行抢占或重复。
        assertEquals("main reading", enriched[0].amllGeneratedRomanization)
        assertEquals("harmony reading", enriched[1].amllGeneratedRomanization)
        assertNull(enriched[2].amllGeneratedRomanization)

        val backgroundOutOfWindow = AmllPreparedLyrics(
            "id|path",
            listOf(
                preparedLine(1_000, "主句 ", listOf(AmllLyricAnnotation(0, 2, "main reading", true))),
                preparedLine(9_000, "和声", listOf(AmllLyricAnnotation(0, 2, "too late", true)))
            )
        )
        val mainOnly = attachAmllGeneratedRomanizations(raw.take(1), backgroundOutOfWindow).single()
        assertEquals("main reading", mainOnly.amllGeneratedRomanization)
    }

    @Test
    fun `preview uses only AMLL generated romanization and never falls back to upstream transliteration`() {
        val base = LyricLine(
            startMs = 1_000,
            endMs = 5_000,
            text = "멈춘 시간 속",
            translation = "停下的时间里",
            transliteration = "raw phonetic",
            words = listOf(LyricWord(1_000, 2_000, "멈춘"), LyricWord(2_000, 3_000, " 시간")),
            amllGeneratedRomanization = "meomchun sigan sok"
        )
        val amllContext = TransliterationDisplayContext(
            amllControlled = true,
            amllRomanizationEnabled = true,
            amllJapaneseRomanEnabled = true,
            amllJapaneseDocument = false
        )
        val timeline = LyricsTimeline(lines = listOf(base), transliterationContext = amllContext)
        val both = resolveSeekbarLyricPreview(timeline, 1_500, MiniLyricsConfig(showTranslation = true, showTransliteration = true))
        assertEquals(listOf("멈춘 시간 속", "停下的时间里", "meomchun sigan sok"), both.rows.map { it.text })
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION, LyricPreviewRowKind.TRANSLITERATION),
            both.rows.map { it.kind }
        )
        assertTrue(both.rows[0].highlightCharRange != null)
        assertNull(both.rows[1].highlightCharRange)
        assertNull(both.rows[2].highlightCharRange)

        val noRoman = resolveSeekbarLyricPreview(timeline, 1_500, MiniLyricsConfig(showTranslation = true, showTransliteration = false))
        assertEquals(listOf("멈춘 시간 속", "停下的时间里"), noRoman.rows.map { it.text })
        val onlyRoman = resolveSeekbarLyricPreview(timeline, 1_500, MiniLyricsConfig(showTranslation = false, showTransliteration = true))
        assertEquals(listOf("멈춘 시간 속", "meomchun sigan sok"), onlyRoman.rows.map { it.text })

        // AMLL 来源下没有生成结果时不跨来源读取上游 transliteration，也不留下空行。
        val fallback = resolveSeekbarLyricPreview(
            LyricsTimeline(
                lines = listOf(base.copy(
                    amllGeneratedRomanization = null,
                    amllDisplayedRomanization = null
                )),
                transliterationContext = amllContext
            ),
            1_500, MiniLyricsConfig(showTranslation = true, showTransliteration = true)
        )
        assertEquals(listOf("멈춘 시간 속", "停下的时间里"), fallback.rows.map { it.text })
        assertTrue(fallback.rows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertEquals("raw phonetic", base.transliteration)
    }

    @Test
    fun `AMLL prepared authored romanization is projected separately and governed by the global display context`() {
        val raw = LyricLine(
            1_000, 3_000, "夜に駆ける",
            translation = "向夜晚奔去",
            transliteration = "raw roman"
        )
        val prepared = AmllPreparedLyrics(
            "id|path",
            listOf(preparedLine(1_000, "夜に駆ける", emptyList()).copy(romanization = "amll authored roman")),
            AmllDisplayState(romanization = true, japaneseShowRoman = true, japaneseShowFurigana = false, japaneseDocument = true)
        )
        val enriched = attachAmllGeneratedRomanizations(listOf(raw), prepared).single()
        assertEquals("amll authored roman", enriched.amllRomanization)
        assertNull(enriched.amllGeneratedRomanization)
        assertEquals("raw roman", enriched.transliteration)
        val cfg = MiniLyricsConfig(showTranslation = true, showTransliteration = true)
        val onTimeline = LyricsTimeline(lines = listOf(enriched), transliterationContext = prepared.toDisplayContext())
        assertEquals("amll authored roman", resolveSeekbarLyricPreview(onTimeline, 1_500, cfg).rows.last().text)

        val display = prepared.display!!
        val hidden = prepared.copy(display = display.copy(romanization = false))
        val offTimeline = LyricsTimeline(lines = listOf(enriched), transliterationContext = hidden.toDisplayContext())
        val offPreview = resolveSeekbarLyricPreview(offTimeline, 1_500, cfg)
        assertEquals(listOf("夜に駆ける", "向夜晚奔去"), offPreview.rows.map { it.text })
        assertEquals("amll authored roman", enriched.amllRomanization)

        val furiganaOnly = prepared.copy(display = display.copy(japaneseShowRoman = false, japaneseShowFurigana = true))
        val furiganaTimeline = LyricsTimeline(lines = listOf(enriched), transliterationContext = furiganaOnly.toDisplayContext())
        assertEquals(listOf("夜に駆ける", "向夜晚奔去"), resolveSeekbarLyricPreview(furiganaTimeline, 1_500, cfg).rows.map { it.text })
    }

    @Test
    fun `coordinator toggles AMLL global romanization live without reloading lyrics or deleting generated data`(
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
        val track = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
        val rawSnapshot = SpwLyricsJmxClient.Snapshot(
            sessionId = "s1", revision = 1, trackRevision = 1, trackKey = "t1", trackId = "t1",
            path = "", title = "", artist = "", album = "", durationMs = 200_000L,
            origin = "plugin", source = "QQ", sourceName = "QQ音乐", format = "lrc", ttml = "",
            spl = "[00:10.000]내 뒤에 따라오는 개들이 있나\n[00:10.000]跟在我身后的恶犬们在么\n[00:20.000]结尾",
            offsetMs = 0, status = "ready", updating = false, updatedAtNanos = 1
        )
        val generatedLines = listOf(
            preparedLine(
                10_000, "내 뒤에 따라오는 개들이 있나",
                listOf(AmllLyricAnnotation(0, 16, "nae dwie ttaraoneun gaedeuri inna", true))
            )
        )
        fun doc(globalOn: Boolean) = AmllPreparedLyrics(
            "t1|", generatedLines,
            AmllDisplayState(
                romanization = globalOn,
                japaneseShowRoman = true,
                japaneseShowFurigana = false,
                japaneseDocument = false
            )
        )
        var prepared: AmllPreparedLyrics? = doc(globalOn = true)
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub,
            logger = logger,
            configProvider = { MiniLyricsConfig(enabled = true, showTranslation = true, showTransliteration = true) },
            jmxReader = { rawSnapshot },
            amllPreparedProvider = { prepared }
        )
        val cfg = MiniLyricsConfig(enabled = true, showTranslation = false, showTransliteration = true)
        try {
            trackFlow.value = track
            hub.onPositionUpdated(11_000)
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            fun lyricLine() = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("nae dwie ttaraoneun gaedeuri inna", lyricLine().amllGeneratedRomanization)
            assertTrue(timeline.transliterationContext.amllControlled)
            assertTrue(timeline.transliterationContext.amllRomanizationEnabled)
            var preview = resolveSeekbarLyricPreview(timeline, 11_000, cfg)
            assertEquals("nae dwie ttaraoneun gaedeuri inna", preview.rows.last().text)
            var miniSnap = resolveMiniLyricsSlots(SongIdentityState.fromTrack(track), coordinator.state.value, cfg, false)
            assertEquals("nae dwie ttaraoneun gaedeuri inna", miniSnap!!.secondary.text)

            // AMLL 总开关关闭：文档与生成注音不变，只改变运行态显示策略。
            prepared = doc(globalOn = false)
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("nae dwie ttaraoneun gaedeuri inna", lyricLine().amllGeneratedRomanization)
            assertFalse(timeline.transliterationContext.amllRomanizationEnabled)
            assertFalse(coordinator.state.value.transliterationContext.amllRomanizationEnabled)
            preview = resolveSeekbarLyricPreview(timeline, 11_000, cfg)
            assertFalse(preview.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
            assertEquals(lyricLine().text, preview.rows.single().text)
            miniSnap = resolveMiniLyricsSlots(SongIdentityState.fromTrack(track), coordinator.state.value, cfg, false)
            assertEquals(SecondarySlotKind.SONG_META, miniSnap!!.secondary.kind)

            // 再打开仅更新显示上下文，无需重应用歌词、重载歌曲或重新生成文档。
            prepared = doc(globalOn = true)
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertTrue(timeline.transliterationContext.amllRomanizationEnabled)
            assertEquals("nae dwie ttaraoneun gaedeuri inna", lyricLine().amllGeneratedRomanization)
            assertEquals("nae dwie ttaraoneun gaedeuri inna", resolveSeekbarLyricPreview(timeline, 11_000, cfg).rows.last().text)
            miniSnap = resolveMiniLyricsSlots(SongIdentityState.fromTrack(track), coordinator.state.value, cfg, false)
            assertEquals("nae dwie ttaraoneun gaedeuri inna", miniSnap!!.secondary.text)
            assertEquals(rawSnapshot.revision, 1L)
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }

    @Test
    fun `coordinator refreshes generated auxiliary lyrics across reapply versions and track changes`(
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
        var prepared: AmllPreparedLyrics? = null
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub,
            logger = logger,
            configProvider = { MiniLyricsConfig(enabled = true, showTranslation = true, showTransliteration = true) },
            jmxReader = { snapshot },
            amllPreparedProvider = { prepared }
        )
        fun snapshot(revision: Long, trackId: String, original: String, translation: String, roman: String) =
            SpwLyricsJmxClient.Snapshot(
                sessionId = "s1", revision = revision, trackRevision = revision, trackKey = trackId, trackId = trackId,
                path = "", title = "", artist = "", album = "", durationMs = 200_000L,
                origin = "plugin", source = "QQ", sourceName = "QQ音乐", format = "lrc", ttml = "",
                spl = "[00:10.000]$original\n[00:10.000]$translation\n[00:10.000]$roman\n[00:20.000]结尾",
                offsetMs = 0, status = "ready", updating = false, updatedAtNanos = revision
            )
        fun amllDocument(original: String, reading: String) = AmllPreparedLyrics(
            "t1|", listOf(preparedLine(10_000, original, listOf(AmllLyricAnnotation(0, original.length, reading, true))))
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(12_000)
            snapshot = snapshot(1, "t1", "旧的原文", "旧译文", "旧音译")
            prepared = amllDocument("旧的原文", "old reading")
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            assertEquals("old reading", timeline.lines.first().amllGeneratedRomanization)
            assertEquals("旧译文", timeline.lines.first().translation)

            // 场景 B：SPW Lyrics 重新应用新歌词；AMLL 尚未刷新时不得复用旧注音。
            snapshot = snapshot(2, "t1", "新的原文", "新译文", "新音译")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("新的原文", timeline.lines.first().text)
            assertEquals("新译文", timeline.lines.first().translation)
            assertNull(timeline.lines.first().amllGeneratedRomanization)

            // 场景 C：AMLL 按新原文更新富文档，插件缓存随之刷新，旧音译被替换。
            prepared = amllDocument("新的原文", "new reading")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("new reading", timeline.lines.first().amllGeneratedRomanization)
            assertFalse(timeline.lines.first().transliteration == "old reading")
            prepared = amllDocument("新的原文", "newer reading")
            coordinator.tick()
            assertEquals("newer reading", coordinator.previewTimeline.value.lines.first().amllGeneratedRomanization)

            // 场景 E：AMLL 注音缺失时仍保留 SPW 原始时间轴与原始音译字段。
            prepared = AmllPreparedLyrics("t1|", emptyList())
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertNull(timeline.lines.first().amllGeneratedRomanization)
            assertEquals("新音译", timeline.lines.first().transliteration)

            // 场景 D：切曲立即清空，旧文档不匹配新曲时绝不会残留。
            prepared = amllDocument("新的原文", "old song reading")
            trackFlow.value = TrackInfo(id = "t2", title = "Next", artist = "Artist", durationMs = 180_000L)
            hub.onPositionUpdated(12_000)
            coordinator.tick()
            assertTrue(coordinator.previewTimeline.value.lines.isEmpty())
            snapshot = snapshot(3, "t2", "下一首", "下一首译文", "下一首音译")
            coordinator.tick()
            assertNull(coordinator.previewTimeline.value.lines.first().amllGeneratedRomanization)
            prepared = AmllPreparedLyrics("t2|", listOf(
                preparedLine(10_000, "下一首", listOf(AmllLyricAnnotation(0, 3, "xia yi shou", true)))
            ))
            coordinator.tick()
            assertEquals("xia yi shou", coordinator.previewTimeline.value.lines.first().amllGeneratedRomanization)
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }
}
