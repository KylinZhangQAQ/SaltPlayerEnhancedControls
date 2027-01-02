package com.spw.enhancedplayback

import com.spw.enhancedplayback.config.BottomInfoDisplayMode
import com.spw.enhancedplayback.config.LyricsFallbackMode
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.MarqueeProgressMemory
import com.spw.enhancedplayback.ui.SecondarySlotKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.computeMarqueeDurationMs
import com.spw.enhancedplayback.ui.computeResumeSegment
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import com.spw.enhancedplayback.ui.resolveTitleBarSlots
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull

class ArtistMarqueeBehaviorTest {
    private val longArtist = "畸形儿-DeformedBoi/法老/Saber梁维嘉/黄硕N-Bomb/徐骁宇DEAN K/哀四杏（S.SIN）"
    private val longTitle = "大笨钟 + 暗号 + 彩虹 + 龙卷风 + 一路向北（超长歌曲标题测试）"

    private fun song(id: String, title: String, artist: String) =
        SongIdentityState.fromTrack(TrackInfo(id = id, title = title, artist = artist))

    private fun titleSlots(
        song: SongIdentityState,
        scrollingEnabled: Boolean = true,
        wantMiniLyrics: Boolean = false
    ) = resolveTitleBarSlots(
        song = song,
        wantMiniLyrics = wantMiniLyrics,
        fallbackMode = LyricsFallbackMode.SONG_AND_ARTIST,
        scrollEnabled = scrollingEnabled,
        speedDpPerSec = 30f,
        startPauseMs = 1200L,
        endPauseMs = 1200L,
        onlyWhenOverflow = true,
        animationType = LyricAnimationType.FADE,
        animationDurationMs = 260
    )

    private fun lyricsSlots(
        song: SongIdentityState,
        line: LyricLine,
        cfg: MiniLyricsConfig
    ) = resolveMiniLyricsSlots(
        song = song,
        lyricsState = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = line,
            lineIndex = 0,
            hasTimeline = true
        ),
        cfg = cfg,
        scrollPaused = false
    )

    @Test
    fun `both mini lyric states expose independent title and artist tracks`() {
        val song = song("artist-modes", longTitle, longArtist)

        // 开启迷你歌词后的标题/悬停态：第一行标题、第二行歌手分别使用独立 MarqueeText 与 resetKey。
        val lyricsModeTitle = titleSlots(song, scrollingEnabled = true, wantMiniLyrics = true)
        assertEquals(longTitle, lyricsModeTitle.primaryText)
        assertEquals(longArtist, lyricsModeTitle.secondaryText)
        assertEquals("TITLE:${song.trackKey}:$longTitle", lyricsModeTitle.scrollResetKey)
        assertEquals("ARTIST:${song.trackKey}:$longArtist", lyricsModeTitle.secondaryScrollResetKey)
        assertNotEquals(lyricsModeTitle.scrollResetKey, lyricsModeTitle.secondaryScrollResetKey)
        assertTrue(lyricsModeTitle.scrollEnabled)

        // 关闭迷你歌词的原生覆盖层同样使用该标题槽位，并复用同一滚动配置绘制独立歌手行。
        val nativeModeTitle = titleSlots(song, scrollingEnabled = true, wantMiniLyrics = false)
        assertEquals(lyricsModeTitle.scrollResetKey, nativeModeTitle.scrollResetKey)
        assertEquals(lyricsModeTitle.secondaryScrollResetKey, nativeModeTitle.secondaryScrollResetKey)

        // 禁用自动滚动时两行均切回静态省略号模式，不各自偷偷滚动。
        val disabled = titleSlots(song, scrollingEnabled = false)
        assertFalse(disabled.scrollEnabled)
    }

    @Test
    fun `short text stays static and overflowing text gets bounded forward and return durations`() {
        fun maxScroll(contentWidthPx: Int, viewportPx: Int): Int =
            (contentWidthPx - viewportPx).coerceAtLeast(0)
        fun scrollDuration(contentWidthPx: Int, viewportPx: Int): Int =
            computeResumeSegment(
                currentPos = 0,
                maxScroll = maxScroll(contentWidthPx, viewportPx),
                scrollingForward = true,
                speedPxPerSec = 34f
            ).durationMs

        // 短歌手名/短标题不溢出 -> 0，MarqueeText 不启动滚动。
        assertEquals(0, scrollDuration(contentWidthPx = 56, viewportPx = 115))
        assertEquals(0, scrollDuration(contentWidthPx = 115, viewportPx = 115))
        assertEquals(0, computeMarqueeDurationMs(0, 34f))

        // 长歌手名溢出 -> 按实际测得 maxScroll 与配置速度计算一个有界时长。
        val shortTitleLongArtist = scrollDuration(contentWidthPx = 56, viewportPx = 115)
        val longArtistWidth = scrollDuration(contentWidthPx = 360, viewportPx = 115)
        val longTitleWidth = scrollDuration(contentWidthPx = 420, viewportPx = 115)
        assertEquals(0, shortTitleLongArtist)
        assertTrue(longArtistWidth in 600..45_000)
        assertTrue(longTitleWidth in 600..45_000)

        // 到达末尾后按 endPause -> 平滑回滚开头 -> startPause 再正向循环。
        val atEnd = computeResumeSegment(
            currentPos = 245,
            maxScroll = 245,
            scrollingForward = true,
            speedPxPerSec = 34f
        )
        assertTrue(atEnd.atEnd)
        assertEquals(0, atEnd.targetPos)
        assertTrue(atEnd.durationMs >= 600)
    }

    @Test
    fun `same track artist change resets artist only while title scroll state stays independent`() {
        val songA = song("same-track", longTitle, "Original Artist")
        val songB = songA.copy(artist = longArtist)
        val shortBefore = titleSlots(songA)
        val longAfter = titleSlots(songB)

        // 标题文本与标题 resetKey 不变，歌手 resetKey 随新歌手文本变化，避免串用旧滚动状态。
        assertEquals(shortBefore.scrollResetKey, longAfter.scrollResetKey)
        assertNotEquals(shortBefore.secondaryScrollResetKey, longAfter.secondaryScrollResetKey)
        assertEquals("ARTIST:${songB.trackKey}:$longArtist", longAfter.secondaryScrollResetKey)

        // 切到另一首歌后标题与歌手状态都使用新 trackKey 重置。
        val otherSong = song("other-track", "Short", "Short Artist")
        val switched = titleSlots(otherSong)
        assertNotEquals(longAfter.scrollResetKey, switched.scrollResetKey)
        assertNotEquals(longAfter.secondaryScrollResetKey, switched.secondaryScrollResetKey)
    }

    @Test
    fun `title and artist marquee progress memories save different offsets and never overwrite each other`() {
        val titleMemory = MarqueeProgressMemory()
        val artistMemory = MarqueeProgressMemory()
        val titleKey = "TITLE:t1:$longTitle"
        val artistKey = "ARTIST:t1:$longArtist"

        titleMemory.resetFor(titleKey, longTitle)
        artistMemory.resetFor(artistKey, longArtist)
        assertTrue(titleMemory.saveIfMatching(titleKey, longTitle, 180, forward = true))
        assertTrue(artistMemory.saveIfMatching(artistKey, longArtist, 95, forward = false))

        val titleRestore = titleMemory.restoreOrReset(titleKey, longTitle, maxScroll = 300)
        val artistRestore = artistMemory.restoreOrReset(artistKey, longArtist, maxScroll = 245)
        assertEquals(Triple(180, true, false), titleRestore)
        assertEquals(Triple(95, false, false), artistRestore)

        // 切歌后旧歌手协程不得回写新歌状态。
        val newArtistKey = "ARTIST:t2:New Artist"
        artistMemory.resetFor(newArtistKey, "New Artist")
        assertFalse(artistMemory.saveIfMatching(artistKey, longArtist, 220, true))
        assertTrue(titleMemory.matches(titleKey, longTitle))
    }

    @Test
    fun `mini lyric song-meta fallback scrolls as one row without disturbing lyric primary or translation rules`() {
        val song = song("meta-track", longTitle, longArtist)
        val cfg = MiniLyricsConfig(
            showTranslation = true,
            showTransliteration = false,
            bottomInfoMode = BottomInfoDisplayMode.TITLE_ARTIST
        )
        val line1 = LyricLine(0, 4_000, "没有翻译的第一句")
        val line2 = LyricLine(4_000, 8_000, "没有翻译的第二句")
        val first = assertNotNull(lyricsSlots(song, line1, cfg))
        val second = assertNotNull(lyricsSlots(song, line2, cfg))
        val expectedMeta = "$longTitle - $longArtist"

        assertEquals(SecondarySlotKind.SONG_META, first.secondary.kind)
        assertTrue(first.secondary.scrollEnabled)
        assertEquals(expectedMeta, first.secondary.text)
        assertEquals("LYRIC_META:${song.trackKey}:$expectedMeta", first.secondary.scrollResetKey)
        assertNotEquals(first.primary.scrollResetKey, first.secondary.scrollResetKey)
        // 普通换句时歌曲信息文本与滚动 resetKey 保持稳定，不随每句歌词重置跑马灯。
        assertEquals(first.secondary.contentKey, second.secondary.contentKey)
        assertEquals(first.secondary.scrollResetKey, second.secondary.scrollResetKey)
        assertNotEquals(first.primary.contentKey, second.primary.contentKey)
    }

    @Test
    fun `mini lyric translation and lyric primary keep their own keys while artist metadata resets on track switch`() {
        val songA = song("track-a", "晴天", "短歌手")
        val songB = song("track-b", longTitle, longArtist)
        val cfg = MiniLyricsConfig(showTranslation = true, showTransliteration = false)
        val translated = LyricLine(0, 4_000, "故事的小黄花", translation = "一段很长的中文翻译歌词")
        val snapA = assertNotNull(lyricsSlots(songA, translated, cfg))
        val snapB = assertNotNull(lyricsSlots(songB, translated, cfg))

        assertEquals(SecondarySlotKind.TRANSLATION, snapA.secondary.kind)
        assertEquals("LYRICS_SUB:${songA.trackKey}:0:一段很长的中文翻译歌词", snapA.secondary.scrollResetKey)
        assertEquals("LYRICS_SUB:${songB.trackKey}:0:一段很长的中文翻译歌词", snapB.secondary.scrollResetKey)
        assertNotEquals(snapA.primary.scrollResetKey, snapB.primary.scrollResetKey)
        assertNotEquals(snapA.primary.scrollResetKey, snapA.secondary.scrollResetKey)
    }
}
