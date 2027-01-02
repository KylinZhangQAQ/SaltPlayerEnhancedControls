package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.AmllLyricAnnotation
import com.spw.enhancedplayback.compat.AmllPreparedLine
import com.spw.enhancedplayback.compat.AmllPreparedLyrics
import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.compat.applySpwStructuredRoles
import com.spw.enhancedplayback.compat.attachAmllGeneratedRomanizations
import com.spw.enhancedplayback.compat.flattenAmllGeneratedRomanization
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.SeekbarLyricPreview
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext
import com.spw.enhancedplayback.lyrics.TransliterationDisplayPolicy
import com.spw.enhancedplayback.lyrics.preferredTranslation
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.SecondarySlotKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import com.spw.enhancedplayback.ui.shouldScrollSecondaryLyric
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull

class TransliterationDisplayPolicyTest {
    private val song = SongIdentityState.fromTrack(TrackInfo(id = "policy", title = "Song", artist = "Artist"))
    private val amllOn = TransliterationDisplayContext(
        amllControlled = true,
        amllRomanizationEnabled = true,
        amllJapaneseRomanEnabled = true,
        amllJapaneseDocument = false
    )
    private val amllOff = amllOn.copy(amllRomanizationEnabled = false)

    private fun hostRuby(text: String, reading: String) =
        HostNativeRuby(text, listOf(HostNativeRubySpan(0, text.length, reading)))

    private fun cfg(
        showTranslation: Boolean = true,
        showTransliteration: Boolean = true,
        animationType: LyricAnimationType = LyricAnimationType.FADE
    ) = MiniLyricsConfig(
        enabled = true,
        showTranslation = showTranslation,
        showTransliteration = showTransliteration,
        animationType = animationType
    )

    private fun preview(
        line: LyricLine,
        cfg: MiniLyricsConfig,
        context: TransliterationDisplayContext
    ): SeekbarLyricPreview = resolveSeekbarLyricPreview(
        LyricsTimeline(lines = listOf(line), transliterationContext = context),
        1_500L,
        cfg
    )

    private fun mini(
        line: LyricLine,
        cfg: MiniLyricsConfig,
        context: TransliterationDisplayContext
    ) = resolveMiniLyricsSlots(
        song,
        ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = line,
            lineIndex = 0,
            hasTimeline = true,
            transliterationContext = context
        ),
        cfg,
        scrollPaused = false
    )

    @Test
    fun `global transliteration off hides every language source from preview and mini while preserving original and translation`() {
        data class Case(
            val line: LyricLine,
            val expectedRoman: String,
            val onContext: TransliterationDisplayContext
        )

        val cases = listOf(
            Case(
                LyricLine(
                    1_000, 3_000, "내 뒤에 따라오는 개들이 있나",
                    translation = "跟在我身后的恶犬们在么",
                    amllGeneratedRomanization = "nae dwie ttaraoneun gaedeuri inna"
                ),
                "nae dwie ttaraoneun gaedeuri inna",
                amllOn
            ),
            Case(
                LyricLine(
                    1_000, 3_000, "夜に駆ける",
                    translation = "向夜晚奔去",
                    amllGeneratedRomanization = "yoru ni kakeru"
                ),
                "yoru ni kakeru",
                amllOn
            ),
            Case(
                LyricLine(
                    1_000, 3_000, "夜に駆ける",
                    translation = "向夜晚奔去",
                    amllRomanization = "yoru ni kakeru"
                ),
                "yoru ni kakeru",
                amllOn
            ),
            Case(
                LyricLine(
                    1_000, 3_000, "내 맘대로 살고 싶어",
                    translation = "我想随心所欲地生活",
                    transliteration = "内 芒得罗 撒尔高 西坡",
                    hostNativeRuby = hostRuby("내 맘대로 살고 싶어", "内 芒得罗 撒尔高 西坡")
                ),
                "内 芒得罗 撒尔高 西坡",
                TransliterationDisplayContext()
            ),
            Case(
                LyricLine(
                    1_000, 3_000, "I love you",
                    translation = "我爱你",
                    transliteration = "爱老虎油",
                    hostNativeRuby = hostRuby("I love you", "爱老虎油")
                ),
                "爱老虎油",
                TransliterationDisplayContext()
            ),
            Case(
                LyricLine(
                    1_000, 3_000, "你哋好嗎",
                    translation = "你们好吗",
                    amllGeneratedRomanization = "nei5 dei6 hou2 maa3"
                ),
                "nei5 dei6 hou2 maa3",
                amllOn
            ),
            Case(
                LyricLine(
                    1_000, 3_000, "Привет",
                    translation = "你好",
                    amllGeneratedRomanization = "privet"
                ),
                "privet",
                amllOn
            )
        )

        for ((line, expectedRoman, onContext) in cases) {
            val before = line.copy()
            val offPreview = preview(line, cfg(), amllOff)
            assertEquals(
                listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION),
                offPreview.rows.map { it.kind }
            )
            assertEquals(line.text, offPreview.rows[0].text)
            assertEquals(line.translation, offPreview.rows[1].text)
            assertFalse(offPreview.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })

            val offMiniTranslation = assertNotNull(mini(line, cfg(), amllOff))
            assertEquals(line.text, offMiniTranslation.primary.text)
            assertEquals(SecondarySlotKind.TRANSLATION, offMiniTranslation.secondary.kind)
            assertEquals(line.translation, offMiniTranslation.secondary.text)

            val noTranslationCfg = cfg(showTranslation = false)
            val offMiniRoman = assertNotNull(mini(line, noTranslationCfg, amllOff))
            assertEquals(SecondarySlotKind.SONG_META, offMiniRoman.secondary.kind)
            assertTrue(offMiniRoman.secondary.text != expectedRoman)
            assertFalse(shouldScrollSecondaryLyric(line, noTranslationCfg, amllOff))

            // 仅显示层过滤，不删除或改写任何上游/AMLL 投影数据。
            assertEquals(before, line)
            assertEquals(before.amllGeneratedRomanization, line.amllGeneratedRomanization)
            assertEquals(before.amllRomanization, line.amllRomanization)
            assertEquals(before.transliteration, line.transliteration)
            assertEquals(before.translation, line.translation)

            val onPreview = preview(line, cfg(), onContext)
            assertEquals(
                listOf(
                    LyricPreviewRowKind.ORIGINAL,
                    LyricPreviewRowKind.TRANSLATION,
                    LyricPreviewRowKind.TRANSLITERATION
                ),
                onPreview.rows.map { it.kind }
            )
            assertEquals(expectedRoman, onPreview.rows[2].text)
            val onMini = assertNotNull(mini(line, noTranslationCfg, onContext))
            assertEquals(SecondarySlotKind.TRANSLATION, onMini.secondary.kind)
            assertEquals(expectedRoman, onMini.secondary.text)
            assertTrue(shouldScrollSecondaryLyric(line, noTranslationCfg, onContext))
        }
    }

    @Test
    fun `plugin local gate and AMLL global gate both have to permit display and AMLL absence falls back to plugin gate`() {
        val line = LyricLine(
            1_000, 3_000, "내 뒤에",
            translation = "后面",
            transliteration = "raw",
            amllGeneratedRomanization = "nae dwie",
            hostNativeRuby = hostRuby("내 뒤에", "nae dwie")
        )
        val pluginOff = cfg(showTransliteration = false)
        assertFalse(TransliterationDisplayPolicy.resolve(pluginOff, amllOn).enabled)
        assertFalse(preview(line, pluginOff, amllOn).rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertEquals(SecondarySlotKind.SONG_META, mini(line, pluginOff.copy(showTranslation = false), amllOn)!!.secondary.kind)
        assertEquals("后面", preview(line, pluginOff, amllOn).rows.last().text)

        // AMLL 未安装/不可用时没有额外全局约束，插件自己的开关独立生效。
        val amllUnavailable = TransliterationDisplayContext()
        assertTrue(preview(line, cfg(), amllUnavailable).rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertFalse(preview(line, pluginOff, amllUnavailable).rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
    }

    @Test
    fun `AMLL source priority is generated then authored and never falls back to host or upstream`() {
        val generated = LyricLine(
            1_000, 3_000, "夜に",
            transliteration = "raw",
            amllGeneratedRomanization = "generated",
            amllRomanization = "amll-authored",
            hostNativeRuby = hostRuby("夜に", "host-native")
        )
        val authored = generated.copy(amllGeneratedRomanization = null, amllDisplayedRomanization = "amll-authored")
        val noAmll = authored.copy(amllRomanization = null, amllDisplayedRomanization = null)
        assertEquals("generated", preview(generated, cfg(), amllOn).rows.last().text)
        assertEquals("amll-authored", preview(authored, cfg(), amllOn).rows.last().text)
        val noAmllPreview = preview(noAmll, cfg(), amllOn)
        assertEquals(listOf("夜に"), noAmllPreview.rows.map { it.text })
        assertFalse(noAmllPreview.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertEquals("raw", noAmll.transliteration)
        assertEquals("host-native", preview(noAmll, cfg(), TransliterationDisplayContext()).rows.last().text)
    }

    @Test
    fun `Japanese ruby mode hides roman on Japanese lines but preserves originals and does not affect Korean or non-Japanese documents`() {
        val japaneseFuriganaOnly = TransliterationDisplayContext(
            amllControlled = true,
            amllRomanizationEnabled = true,
            amllJapaneseRomanEnabled = false,
            amllJapaneseDocument = true
        )
        val japaneseWithKana = LyricLine(
            1_000, 3_000, "夜に駆ける",
            translation = "向夜晚奔去",
            transliteration = "yoru ni kakeru",
            amllGeneratedRomanization = "yoru ni kakeru"
        )
        val japaneseKanjiOnly = LyricLine(
            1_000, 3_000, "君の名は",
            translation = "你的名字",
            amllRomanization = "kimi no na wa"
        )
        for (line in listOf(japaneseWithKana, japaneseKanjiOnly)) {
            val offPreview = preview(line, cfg(), japaneseFuriganaOnly)
            assertEquals(
                listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION),
                offPreview.rows.map { it.kind }
            )
            assertEquals(line.translation, offPreview.rows[1].text)

            val miniOff = assertNotNull(mini(line, cfg(showTranslation = false), japaneseFuriganaOnly))
            assertEquals(SecondarySlotKind.SONG_META, miniOff.secondary.kind)
            assertFalse(shouldScrollSecondaryLyric(line, cfg(showTranslation = false), japaneseFuriganaOnly))
        }

        // 混合日语曲目中的韩语行按 AMLL RubySelection 的韩语例外继续允许罗马音。
        val koreanInJapaneseDoc = LyricLine(
            1_000, 3_000, "안녕하세요",
            transliteration = "annyeonghaseyo",
            amllGeneratedRomanization = "annyeonghaseyo"
        )
        assertEquals("annyeonghaseyo", preview(koreanInJapaneseDoc, cfg(), japaneseFuriganaOnly).rows.last().text)
        // 纯拉丁行不属于日语注音对象；非日语曲目也不受日语注音方式影响。
        val latin = LyricLine(1_000, 3_000, "Hello", transliteration = "haro", amllGeneratedRomanization = "haro")
        assertEquals("haro", preview(latin, cfg(), japaneseFuriganaOnly).rows.last().text)
        val notJapaneseDocument = japaneseFuriganaOnly.copy(amllJapaneseDocument = false)
        assertEquals("yoru ni kakeru", preview(japaneseWithKana, cfg(), notJapaneseDocument).rows.last().text)
        // 日语注音方式为罗马音或两者都显示时，总闸开启后显示罗马音。
        val japaneseRoman = japaneseFuriganaOnly.copy(amllJapaneseRomanEnabled = true)
        assertEquals("yoru ni kakeru", preview(japaneseWithKana, cfg(), japaneseRoman).rows.last().text)

        // 振假名（非拉丁文本）从不被 flatten 当罗马音；原文汉字/假名始终保留。
        assertNull(
            flattenAmllGeneratedRomanization(
                "夜に駆ける",
                listOf(AmllLyricAnnotation(0, 1, "よる", generated = true))
            )
        )
        assertTrue(preview(japaneseWithKana, cfg(showTranslation = false, showTransliteration = false), japaneseRoman)
            .rows.single().text == "夜に駆ける")

        // 总闸关闭时，即使日语注音方式为罗马音/两者都显示，也必须隐藏罗马音。
        val globalOff = japaneseRoman.copy(amllRomanizationEnabled = false)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL), preview(japaneseWithKana, cfg(showTranslation = false), globalOff).rows.map { it.kind })
        assertEquals("夜に駆ける", preview(japaneseWithKana, cfg(showTranslation = false), globalOff).rows.single().text)
    }

    @Test
    fun `typewriter and all six animations follow the same policy without losing words or animation state`() {
        val words = listOf(LyricWord(1_000, 1_500, "내"), LyricWord(1_500, 2_000, " 뒤에"))
        val line = LyricLine(
            1_000, 3_000, "내 뒤에",
            words = words,
            amllGeneratedRomanization = "nae dwie"
        )
        for (animation in LyricAnimationType.entries) {
            val config = cfg(showTranslation = false, animationType = animation)
            val off = assertNotNull(mini(line, config, amllOff))
            assertEquals(animation, off.animationType)
            assertEquals("내 뒤에", off.primary.text)
            assertEquals(words, off.primary.words)
            assertEquals(SecondarySlotKind.SONG_META, off.secondary.kind)
            assertTrue(off.secondary.text != "nae dwie")

            val on = assertNotNull(mini(line, config, amllOn))
            assertEquals(animation, on.animationType)
            assertEquals("내 뒤에", on.primary.text)
            assertEquals(words, on.primary.words)
            assertEquals(SecondarySlotKind.TRANSLATION, on.secondary.kind)
            assertEquals("nae dwie", on.secondary.text)
        }
    }

    @Test
    fun `SPW structured roles keep authoritative translation while preview ignores upstream transliteration`() {
        val parsedWrongSlots = LyricLine(
            1_000, 3_000, "멈춘 시간 속",
            translation = "蒙村 西甘 嗖",
            transliteration = "停下的时间里"
        )
        val authoritative = listOf(
            SpwLyricsJmxClient.StructuredLine(
                startMs = 1_000, endMs = 3_000, text = "멈춘 시간 속",
                translation = "停下的时间里",
                romanization = "蒙村 西甘 嗖"
            )
        )
        val corrected = applySpwStructuredRoles(listOf(parsedWrongSlots), authoritative).single()
        assertEquals("停下的时间里", corrected.translation)
        assertEquals("蒙村 西甘 嗖", corrected.transliteration)

        val hidden = preview(corrected, cfg(), amllOff)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION), hidden.rows.map { it.kind })
        assertEquals("停下的时间里", hidden.rows[1].text)
        val shown = preview(corrected, cfg(), amllOn)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION), shown.rows.map { it.kind })
        assertEquals("停下的时间里", shown.rows[1].text)
        assertFalse(shown.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertEquals("蒙村 西甘 嗖", corrected.transliteration)

        // 时间或原文不匹配时不应用角色，不能把旧选择串到新歌词。
        val stale = authoritative.map { it.copy(text = "旧的原文") }
        assertEquals(parsedWrongSlots, applySpwStructuredRoles(listOf(parsedWrongSlots), stale).single())
    }

    @Test
    fun `AMLL role classification separates host merged subtext from translation without content guessing`() {
        val original = "멈춘 시간 속"
        val mergedHomophone = LyricLine(
            1_000, 3_000, original,
            translation = "蒙村 西甘 嗖"
        )
        val preparedHomophone = AmllPreparedLyrics(
            "id|path",
            listOf(
                AmllPreparedLine(
                    1_000, 3_000, "멈춘 시간 속", emptyList(),
                    translation = "",
                    romanization = "蒙村 西甘 嗖"
                )
            )
        )
        val homophone = attachAmllGeneratedRomanizations(listOf(mergedHomophone), preparedHomophone).single()
        assertTrue(homophone.amllRolesResolved)
        assertEquals("蒙村 西甘 嗖", homophone.amllRomanization)
        assertEquals("蒙村 西甘 嗖", homophone.translation) // raw 上游缓存字段不被删除或覆盖
        val quiet = preview(homophone, cfg(), amllOff)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL), quiet.rows.map { it.kind })
        assertEquals("멈춘 시간 속", quiet.rows.single().text)
        val loud = preview(homophone, cfg(), amllOn)
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLITERATION),
            loud.rows.map { it.kind }
        )
        assertEquals("蒙村 西甘 嗖", loud.rows.last().text)

        // AMLL 自动韩语替换后的权威结果：translation 为空、romanization 已清空、仅有生成注音。
        val generated = AmllPreparedLyrics(
            "id|path",
            listOf(
                AmllPreparedLine(
                    1_000, 3_000, original,
                    listOf(AmllLyricAnnotation(0, original.length, "meomchun sigan sok", true)),
                    translation = "",
                    romanization = ""
                )
            )
        )
        val replaced = attachAmllGeneratedRomanizations(listOf(mergedHomophone), generated).single()
        assertTrue(replaced.amllRolesResolved)
        assertEquals("meomchun sigan sok", replaced.amllGeneratedRomanization)
        assertEquals("蒙村 西甘 嗖", replaced.translation)
        assertEquals(listOf(LyricPreviewRowKind.ORIGINAL), preview(replaced, cfg(), amllOff).rows.map { it.kind })
        assertEquals(
            "meomchun sigan sok",
            preview(replaced, cfg(), amllOn).rows.last().text
        )

        // 真实语义译文在总开关关闭时仍保留。
        val semanticRaw = LyricLine(
            1_000, 3_000, "멈춘 시간 속",
            translation = "停下的时间里"
        )
        val semanticPrepared = AmllPreparedLyrics(
            "id|path",
            listOf(
                AmllPreparedLine(
                    1_000, 3_000, "멈춘 시간 속", emptyList(),
                    translation = "停下的时间里",
                    romanization = ""
                )
            )
        )
        val semantic = attachAmllGeneratedRomanizations(listOf(semanticRaw), semanticPrepared).single()
        val semanticOff = preview(semantic, cfg(), amllOff)
        assertEquals(
            listOf(LyricPreviewRowKind.ORIGINAL, LyricPreviewRowKind.TRANSLATION),
            semanticOff.rows.map { it.kind }
        )
        assertEquals("停下的时间里", semanticOff.rows.last().text)
        assertEquals("停下的时间里", semantic.preferredTranslation())
    }
}
