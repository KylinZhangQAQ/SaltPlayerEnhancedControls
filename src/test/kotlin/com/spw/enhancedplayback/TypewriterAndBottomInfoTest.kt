package com.spw.enhancedplayback

import com.spw.enhancedplayback.config.BottomInfoDisplayMode
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricWord
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.AnimationUpdateKind
import com.spw.enhancedplayback.ui.SecondarySlotKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.TypewriterPlayedMemory
import com.spw.enhancedplayback.ui.buildUnifiedContentTransform
import com.spw.enhancedplayback.ui.classifyMiniLyricsUpdate
import com.spw.enhancedplayback.ui.computeTypewriterTotalDurationMs
import com.spw.enhancedplayback.ui.computeVisibleGraphemeCount
import com.spw.enhancedplayback.ui.formatBottomInfoText
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import com.spw.enhancedplayback.ui.shouldWantMiniLyrics
import com.spw.enhancedplayback.ui.splitGraphemeBoundaries
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TypewriterAndBottomInfoTest {

    @Test
    fun `typewriter splits Chinese, English, mixed punctuation, spaces, emoji, and combining marks safely`() {
        // 1) 纯中文
        val zh = "风吹过了你的头发"
        val zhBounds = splitGraphemeBoundaries(zh)
        assertEquals(8, zhBounds.size)
        assertEquals("风", zh.substring(0, zhBounds[0]))
        assertEquals("风吹", zh.substring(0, zhBounds[1]))
        assertEquals(zh, zh.substring(0, zhBounds.last()))

        // 2) 纯英文含空格
        val en = "Hello World"
        val enBounds = splitGraphemeBoundaries(en)
        assertEquals(11, enBounds.size)
        assertEquals("Hello ", en.substring(0, enBounds[5]))

        // 3) 中英文混排 + 数字 + 标点
        val mixed = "Hi, 世界! 2026"
        val mixedBounds = splitGraphemeBoundaries(mixed)
        assertEquals(12, mixedBounds.size)
        assertEquals("Hi, 世", mixed.substring(0, mixedBounds[4]))

        // 4) Emoji（代理对）、ZWJ 组合 Emoji 与 Unicode 组合音标：绝不拆分半个字符
        val emoji = "🎵A👨‍👩‍👧‍👦e\u0301!"
        val emojiBounds = splitGraphemeBoundaries(emoji)
        assertEquals(5, emojiBounds.size)
        assertEquals("🎵", emoji.substring(0, emojiBounds[0]))
        assertEquals("🎵A", emoji.substring(0, emojiBounds[1]))
        assertEquals("🎵A👨‍👩‍👧‍👦", emoji.substring(0, emojiBounds[2]))
        assertEquals("🎵A👨‍👩‍👧‍👦e\u0301", emoji.substring(0, emojiBounds[3]))
        assertEquals(emoji, emoji.substring(0, emojiBounds[4]))

        // 5) 空字符串
        assertEquals(0, splitGraphemeBoundaries("").size)
    }

    @Test
    fun `typewriter stepping advances discretely from 0 to N and adapts naturally to length and duration setting`() {
        val shortDur = computeTypewriterTotalDurationMs(graphemeCount = 4, baseDurationMs = 260)
        val midDur = computeTypewriterTotalDurationMs(graphemeCount = 14, baseDurationMs = 260)
        val longDur = computeTypewriterTotalDurationMs(graphemeCount = 60, baseDurationMs = 260)

        assertEquals(260, shortDur)
        assertTrue(midDur in 300..800)
        assertTrue(longDur in midDur..1_400)

        // 离散步进：0ms -> 0，中段单调递增，到达总时长 -> 满字素
        assertEquals(0, computeVisibleGraphemeCount(totalGraphemes = 10, elapsedMs = 0L, totalDurationMs = 400))
        val c1 = computeVisibleGraphemeCount(totalGraphemes = 10, elapsedMs = 50L, totalDurationMs = 400)
        val c2 = computeVisibleGraphemeCount(totalGraphemes = 10, elapsedMs = 200L, totalDurationMs = 400)
        val c3 = computeVisibleGraphemeCount(totalGraphemes = 10, elapsedMs = 399L, totalDurationMs = 400)
        val c4 = computeVisibleGraphemeCount(totalGraphemes = 10, elapsedMs = 400L, totalDurationMs = 400)
        assertTrue(c1 in 1..3)
        assertTrue(c2 in c1..7)
        assertTrue(c3 in c2..10)
        assertEquals(10, c4)
    }

    @Test
    fun `typewriter works orthogonally with karaoke highlight enabled or disabled and keeps other 5 animations intact`() {
        val song = SongIdentityState.fromTrack(TrackInfo(id = "s-tw", title = "青花瓷", artist = "周杰伦"))
        val words = listOf(LyricWord(1_000L, 1_400L, "素"), LyricWord(1_400L, 1_800L, "胚"))
        val line1 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(1_000L, 2_000L, "素胚", words = words),
            lineIndex = 0,
            hasTimeline = true,
            offsetMs = 100L
        )
        val line2 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(2_000L, 3_500L, "勾勒出青花笔锋浓转淡", words = emptyList()),
            lineIndex = 1,
            hasTimeline = true,
            offsetMs = 100L
        )

        // TYPEWRITER + 逐字高亮开启
        val cfgOn = MiniLyricsConfig(animationType = LyricAnimationType.TYPEWRITER, wordByWordHighlight = true)
        val snapOn = assertNotNull(resolveMiniLyricsSlots(song, line1, cfgOn, scrollPaused = false))
        assertEquals(LyricAnimationType.TYPEWRITER, snapOn.animationType)
        assertTrue(snapOn.primary.wordByWordEnabled)
        assertEquals(words, snapOn.primary.words)
        assertEquals(100L, snapOn.primary.offsetMs)

        // 快速切换下一句：contentKey 立即变化，触发旧动画取消与新句重新逐字出现
        val snapNext = assertNotNull(resolveMiniLyricsSlots(song, line2, cfgOn, scrollPaused = false))
        assertNotEquals(snapOn.primary.contentKey, snapNext.primary.contentKey)
        assertEquals(AnimationUpdateKind.LYRIC_ONLY, classifyMiniLyricsUpdate(snapOn, snapNext))

        // TYPEWRITER + 逐字高亮关闭
        val cfgOff = MiniLyricsConfig(animationType = LyricAnimationType.TYPEWRITER, wordByWordHighlight = false)
        val snapOff = assertNotNull(resolveMiniLyricsSlots(song, line1, cfgOff, scrollPaused = false))
        assertFalse(snapOff.primary.wordByWordEnabled)

        // 其他五种动画均保持可用且关闭 SizeTransform
        listOf(
            LyricAnimationType.NONE,
            LyricAnimationType.FADE,
            LyricAnimationType.VERTICAL_SCROLL,
            LyricAnimationType.SLIDE,
            LyricAnimationType.SCALE_FADE
        ).forEach { type ->
            assertNull(buildUnifiedContentTransform(type, durationMs = 260, isTrackSwitch = false).sizeTransform)
            assertNull(buildUnifiedContentTransform(type, durationMs = 260, isTrackSwitch = true).sizeTransform)
        }
    }

    @Test
    fun `bottom info mode formats all four modes and handles missing title or artist gracefully`() {
        // 标准双字段
        assertEquals("晴天", formatBottomInfoText("晴天", "周杰伦", BottomInfoDisplayMode.TITLE_ONLY))
        assertEquals("晴天 - 周杰伦", formatBottomInfoText("晴天", "周杰伦", BottomInfoDisplayMode.TITLE_ARTIST))
        assertEquals("周杰伦 - 晴天", formatBottomInfoText("晴天", "周杰伦", BottomInfoDisplayMode.ARTIST_TITLE))
        assertEquals("", formatBottomInfoText("晴天", "周杰伦", BottomInfoDisplayMode.NONE))

        // 歌名为空
        assertEquals("", formatBottomInfoText("", "周杰伦", BottomInfoDisplayMode.TITLE_ONLY))
        assertEquals("周杰伦", formatBottomInfoText("", "周杰伦", BottomInfoDisplayMode.TITLE_ARTIST))
        assertEquals("周杰伦", formatBottomInfoText("", "周杰伦", BottomInfoDisplayMode.ARTIST_TITLE))
        assertEquals("", formatBottomInfoText("", "周杰伦", BottomInfoDisplayMode.NONE))

        // 歌手为空
        assertEquals("晴天", formatBottomInfoText("晴天", "", BottomInfoDisplayMode.TITLE_ONLY))
        assertEquals("晴天", formatBottomInfoText("晴天", "", BottomInfoDisplayMode.TITLE_ARTIST))
        assertEquals("晴天", formatBottomInfoText("晴天", "", BottomInfoDisplayMode.ARTIST_TITLE))
        assertEquals("", formatBottomInfoText("晴天", "", BottomInfoDisplayMode.NONE))

        // 歌名和歌手均为空
        for (mode in BottomInfoDisplayMode.entries) {
            assertEquals("", formatBottomInfoText("  ", " ", mode))
        }
    }

    @Test
    fun `bottom info mode config parsing preserves legacy default and updates locally without recreating lyric slot`() {
        // 配置解析与旧配置兼容（缺失/空值/未知值均默认回退为 歌名 - 歌手）
        assertEquals(BottomInfoDisplayMode.TITLE_ONLY, BottomInfoDisplayMode.parse("title_only"))
        assertEquals(BottomInfoDisplayMode.TITLE_ARTIST, BottomInfoDisplayMode.parse("title_artist"))
        assertEquals(BottomInfoDisplayMode.ARTIST_TITLE, BottomInfoDisplayMode.parse("artist_title"))
        assertEquals(BottomInfoDisplayMode.NONE, BottomInfoDisplayMode.parse("none"))
        assertEquals(BottomInfoDisplayMode.TITLE_ARTIST, BottomInfoDisplayMode.parse(null))
        assertEquals(BottomInfoDisplayMode.TITLE_ARTIST, BottomInfoDisplayMode.parse(""))
        assertEquals(BottomInfoDisplayMode.TITLE_ARTIST, BottomInfoDisplayMode.parse("legacy_unknown"))

        val song = SongIdentityState.fromTrack(TrackInfo(id = "s-meta", title = "夜曲", artist = "周杰伦"))
        val words = listOf(LyricWord(1_000L, 1_600L, "为你弹奏"))
        val lyricState = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(1_000L, 2_000L, "为你弹奏", words = words),
            lineIndex = 0,
            hasTimeline = true,
            offsetMs = 50L
        )

        val snapTitleArtist = assertNotNull(
            resolveMiniLyricsSlots(
                song,
                lyricState,
                MiniLyricsConfig(bottomInfoMode = BottomInfoDisplayMode.TITLE_ARTIST, wordByWordHighlight = true),
                scrollPaused = false
            )
        )
        val snapArtistTitle = assertNotNull(
            resolveMiniLyricsSlots(
                song,
                lyricState,
                MiniLyricsConfig(bottomInfoMode = BottomInfoDisplayMode.ARTIST_TITLE, wordByWordHighlight = true),
                scrollPaused = false
            )
        )
        val snapNone = assertNotNull(
            resolveMiniLyricsSlots(
                song,
                lyricState,
                MiniLyricsConfig(bottomInfoMode = BottomInfoDisplayMode.NONE, wordByWordHighlight = true),
                scrollPaused = false
            )
        )

        assertEquals("夜曲 - 周杰伦", snapTitleArtist.secondary.text)
        assertEquals("周杰伦 - 夜曲", snapArtistTitle.secondary.text)
        // NONE 模式下第二行彻底变为 EMPTY，布局空间完全收缩
        assertEquals(SecondarySlotKind.EMPTY, snapNone.secondary.kind)
        assertEquals("", snapNone.secondary.text)

        // 切换底部信息模式时，第一行歌词 contentKey、逐字时间戳与偏移完全不变，绝不重建歌词主体
        assertEquals(snapTitleArtist.primary, snapArtistTitle.primary)
        assertEquals(snapTitleArtist.primary, snapNone.primary)
        assertEquals(AnimationUpdateKind.SONG_META_ONLY, classifyMiniLyricsUpdate(snapTitleArtist, snapArtistTitle))
    }

    @Test
    fun `hover transitions stay decoupled across all six animations and never replay typewriter on remount`() {
        val song = SongIdentityState.fromTrack(TrackInfo(id = "s-hover", title = "稻香", artist = "周杰伦"))
        val words1 = listOf(LyricWord(1_000L, 1_500L, "还"), LyricWord(1_500L, 2_000L, "记得"))
        val line1 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(1_000L, 3_000L, "还记得", words = words1),
            lineIndex = 0,
            hasTimeline = true
        )
        val line2 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(3_000L, 5_000L, "你说家是唯一的城堡"),
            lineIndex = 1,
            hasTimeline = true
        )

        // 覆盖全部 6 种换句动画 × 逐字高亮开关（开启/关闭）
        for (anim in LyricAnimationType.entries) {
            for (karaokeOn in listOf(true, false)) {
                val cfg = MiniLyricsConfig(
                    enabled = true,
                    restoreOnHover = true,
                    animationType = anim,
                    wordByWordHighlight = karaokeOn
                )

                // 1) 鼠标未移入 -> 显示迷你歌词；鼠标移入 -> 统一隐藏迷你歌词恢复控制栏（不受动画类型影响）
                assertTrue(shouldWantMiniLyrics(cfg.enabled, cfg.restoreOnHover, hovered = false, menuPopupOpen = false))
                assertFalse(shouldWantMiniLyrics(cfg.enabled, cfg.restoreOnHover, hovered = true, menuPopupOpen = false))

                // 2) 同一句歌词在鼠标移入/移出前后 contentKey 保持一致，不会触发无效换句动画
                val normalSnap = assertNotNull(resolveMiniLyricsSlots(song, line1, cfg, scrollPaused = false))
                val hoveredSnap = assertNotNull(resolveMiniLyricsSlots(song, line1, cfg, scrollPaused = true))
                val restoredSnap = assertNotNull(resolveMiniLyricsSlots(song, line1, cfg, scrollPaused = false))
                assertEquals(normalSnap.primary.contentKey, hoveredSnap.primary.contentKey)
                assertEquals(normalSnap.primary.contentKey, restoredSnap.primary.contentKey)
                assertEquals(AnimationUpdateKind.NONE, classifyMiniLyricsUpdate(normalSnap, restoredSnap))

                // 3) 真正换到下一句时，所选换句动画正常触发
                val nextSnap = assertNotNull(resolveMiniLyricsSlots(song, line2, cfg, scrollPaused = false))
                assertEquals(AnimationUpdateKind.LYRIC_ONLY, classifyMiniLyricsUpdate(restoredSnap, nextSnap))
                assertEquals(anim, nextSnap.animationType)
                assertEquals(karaokeOn, nextSnap.primary.wordByWordEnabled)
            }
        }

        // 4) 专项验证 TYPEWRITER 跨鼠标悬停卸载/重挂载：同一句歌词绝不重播，连续快速悬停 10 次也稳定不乱
        val twMemory = TypewriterPlayedMemory()
        val twCfg = MiniLyricsConfig(animationType = LyricAnimationType.TYPEWRITER, wordByWordHighlight = true)
        val snap1 = assertNotNull(resolveMiniLyricsSlots(song, line1, twCfg, scrollPaused = false))
        val snap2 = assertNotNull(resolveMiniLyricsSlots(song, line2, twCfg, scrollPaused = false))

        // 首次出现第 1 句：应播放 TYPEWRITER
        assertFalse(twMemory.hasPlayed(snap1.primary.contentKey))
        assertTrue(twMemory.consumeShouldAnimate(snap1.primary.contentKey))
        assertTrue(twMemory.hasPlayed(snap1.primary.contentKey))

        // 连续快速移入、移出 10 次（模拟歌词分支反复卸载再重挂载）：同一句绝不再重播 TYPEWRITER
        repeat(10) {
            assertTrue(twMemory.hasPlayed(snap1.primary.contentKey))
            assertFalse(twMemory.consumeShouldAnimate(snap1.primary.contentKey))
        }

        // 真正进入第 2 句：立即触发新一轮 TYPEWRITER
        assertFalse(twMemory.hasPlayed(snap2.primary.contentKey))
        assertTrue(twMemory.consumeShouldAnimate(snap2.primary.contentKey))
        assertFalse(twMemory.consumeShouldAnimate(snap2.primary.contentKey))
    }
}
