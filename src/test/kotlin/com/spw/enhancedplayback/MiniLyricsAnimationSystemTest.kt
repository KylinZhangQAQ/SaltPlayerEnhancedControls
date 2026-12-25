package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.LyricsFallbackMode
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricsSourceKind
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.playback.TrackInfo
import com.spw.enhancedplayback.ui.AnimationUpdateKind
import com.spw.enhancedplayback.ui.SecondarySlotKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.buildUnifiedContentTransform
import com.spw.enhancedplayback.ui.classifyMiniLyricsUpdate
import com.spw.enhancedplayback.ui.isLyricsStateValidForTrack
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import com.spw.enhancedplayback.ui.resolveTitleBarSlots
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiniLyricsAnimationSystemTest {

    private val defaultCfg = MiniLyricsConfig(
        enabled = true,
        showTranslation = true,
        showTransliteration = false,
        animationType = LyricAnimationType.VERTICAL_SCROLL,
        animationDurationMs = 260
    )

    @Test
    fun `scene A - monolingual lyric update keeps bottom song title and artist completely static`() {
        val song = SongIdentityState.fromTrack(
            TrackInfo(id = "song-1", title = "晴天", artist = "周杰伦")
        )
        val line1 = ActiveLyricsState(
            trackKey = song.trackKey,
            sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
            currentLine = LyricLine(0L, 4_000L, "风吹过了你的头发"),
            lineIndex = 0,
            hasTimeline = true
        )
        val line2 = ActiveLyricsState(
            trackKey = song.trackKey,
            sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
            currentLine = LyricLine(4_000L, 8_000L, "我还记得那个夏天"),
            lineIndex = 1,
            hasTimeline = true
        )

        val snap1 = assertNotNull(resolveMiniLyricsSlots(song, line1, defaultCfg, scrollPaused = false))
        val snap2 = assertNotNull(resolveMiniLyricsSlots(song, line2, defaultCfg, scrollPaused = false))

        assertNotEquals(snap1.primary.contentKey, snap2.primary.contentKey)
        assertEquals(SecondarySlotKind.SONG_META, snap1.secondary.kind)
        assertEquals(SecondarySlotKind.SONG_META, snap2.secondary.kind)
        assertEquals("晴天 - 周杰伦", snap2.secondary.text)
        // 关键：第二行底部歌名-歌手 contentKey 恒定不变，普通换句绝不触发刷新或闪烁
        assertEquals(snap1.secondary.contentKey, snap2.secondary.contentKey)
        assertEquals(AnimationUpdateKind.LYRIC_ONLY, classifyMiniLyricsUpdate(snap1, snap2))
    }

    @Test
    fun `scene B - bilingual lyric and translation update atomically as a synchronized unit`() {
        val song = SongIdentityState.fromTrack(
            TrackInfo(id = "song-2", title = "Lemon", artist = "米津玄师")
        )
        val line1 = ActiveLyricsState(
            trackKey = song.trackKey,
            sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
            currentLine = LyricLine(0L, 4_000L, "夢ならばどれほどよかったでしょう", translation = "如果这是一场梦该有多好"),
            lineIndex = 0,
            hasTimeline = true
        )
        val line2 = ActiveLyricsState(
            trackKey = song.trackKey,
            sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
            currentLine = LyricLine(4_000L, 8_000L, "未だにあなたのことを夢にみる", translation = "至今仍会在梦中见到你的身影"),
            lineIndex = 1,
            hasTimeline = true
        )

        val snap1 = assertNotNull(resolveMiniLyricsSlots(song, line1, defaultCfg, scrollPaused = false))
        val snap2 = assertNotNull(resolveMiniLyricsSlots(song, line2, defaultCfg, scrollPaused = false))

        assertEquals(SecondarySlotKind.TRANSLATION, snap1.secondary.kind)
        assertEquals(SecondarySlotKind.TRANSLATION, snap2.secondary.kind)
        assertTrue(snap2.secondary.scrollEnabled)
        assertNotEquals(snap1.primary.contentKey, snap2.primary.contentKey)
        assertNotEquals(snap1.secondary.contentKey, snap2.secondary.contentKey)
        assertEquals(AnimationUpdateKind.BILINGUAL_UNIT, classifyMiniLyricsUpdate(snap1, snap2))
    }

    @Test
    fun `scene C - translation-only update keeps primary lyric stable and animates only translation`() {
        val song = SongIdentityState.fromTrack(
            TrackInfo(id = "song-3", title = "Song", artist = "Artist")
        )
        val state1 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(0L, 4_000L, "Same original lyric", translation = "初版翻译"),
            lineIndex = 0,
            hasTimeline = true
        )
        val state2 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(0L, 4_000L, "Same original lyric", translation = "修订后的中文翻译"),
            lineIndex = 0,
            hasTimeline = true
        )

        val snap1 = assertNotNull(resolveMiniLyricsSlots(song, state1, defaultCfg, scrollPaused = false))
        val snap2 = assertNotNull(resolveMiniLyricsSlots(song, state2, defaultCfg, scrollPaused = false))

        assertEquals(snap1.primary.contentKey, snap2.primary.contentKey)
        assertNotEquals(snap1.secondary.contentKey, snap2.secondary.contentKey)
        assertEquals(AnimationUpdateKind.TRANSLATION_ONLY, classifyMiniLyricsUpdate(snap1, snap2))
    }

    @Test
    fun `scene D - song metadata change updates only bottom info without recreating lyric slot`() {
        val songBefore = SongIdentityState.fromTrack(
            TrackInfo(id = "song-4", title = "Old Title", artist = "Artist A")
        )
        val songAfter = SongIdentityState.fromTrack(
            TrackInfo(id = "song-4", title = "Updated Title", artist = "Artist A")
        )
        val lyric = ActiveLyricsState(
            trackKey = songBefore.trackKey,
            currentLine = LyricLine(0L, 4_000L, "当前歌词保持不变"),
            lineIndex = 2,
            hasTimeline = true
        )

        val snap1 = assertNotNull(resolveMiniLyricsSlots(songBefore, lyric, defaultCfg, scrollPaused = false))
        val snap2 = assertNotNull(resolveMiniLyricsSlots(songAfter, lyric, defaultCfg, scrollPaused = false))

        assertEquals(snap1.primary.contentKey, snap2.primary.contentKey)
        assertNotEquals(snap1.secondary.contentKey, snap2.secondary.contentKey)
        assertEquals(AnimationUpdateKind.SONG_META_ONLY, classifyMiniLyricsUpdate(snap1, snap2))
    }

    @Test
    fun `scene E - track switch has priority and rejects delayed lyrics from previous song`() {
        val song1 = SongIdentityState.fromTrack(
            TrackInfo(id = "track-A", path = "D:\\Music\\A.flac", title = "Song A", artist = "Artist A")
        )
        val song2 = SongIdentityState.fromTrack(
            TrackInfo(id = "track-B", path = "D:\\Music\\B.flac", title = "Song B", artist = "Artist B")
        )
        val lyricA = ActiveLyricsState(
            trackKey = song1.trackKey,
            currentLine = LyricLine(0L, 4_000L, "旧歌曲遗留歌词"),
            lineIndex = 5,
            hasTimeline = true
        )
        val lyricB = ActiveLyricsState(
            trackKey = song2.trackKey,
            currentLine = LyricLine(0L, 4_000L, "新歌曲第一句歌词"),
            lineIndex = 0,
            hasTimeline = true
        )

        // 切歌后，旧曲迟到歌词必须被拦截，不得渲染到新曲底栏
        assertFalse(isLyricsStateValidForTrack(song2, lyricA))
        assertNull(resolveMiniLyricsSlots(song2, lyricA, defaultCfg, scrollPaused = false))

        // JMX 快照跨曲目交叉校验
        val staleJmx = SpwLyricsJmxClient.Snapshot(
            sessionId = "s1",
            revision = 10L,
            trackRevision = 1L,
            trackKey = "k1",
            trackId = "track-A",
            path = "D:\\Music\\A.flac",
            title = "Song A",
            artist = "Artist A",
            album = "",
            durationMs = 200_000L,
            origin = "spw",
            source = "qq",
            sourceName = "QQ",
            format = "lrc",
            ttml = "",
            spl = "",
            offsetMs = 0L,
            status = "ready",
            updating = false,
            updatedAtNanos = 1L
        )
        assertTrue(MiniLyricsCoordinator.isJmxSnapshotMismatched(staleJmx, TrackInfo(id = "track-B", path = "D:\\Music\\B.flac")))
        assertFalse(MiniLyricsCoordinator.isJmxSnapshotMismatched(staleJmx, TrackInfo(id = "track-A", path = "D:\\Music\\A.flac")))

        // 正常切歌过渡分类为 TRACK_SWITCH
        val snapA = assertNotNull(resolveMiniLyricsSlots(song1, lyricA, defaultCfg, scrollPaused = false))
        val snapB = assertNotNull(resolveMiniLyricsSlots(song2, lyricB, defaultCfg, scrollPaused = false))
        assertEquals(AnimationUpdateKind.TRACK_SWITCH, classifyMiniLyricsUpdate(snapA, snapB))
    }

    @Test
    fun `deduplicates identical lyric updates and handles empty lyrics cleanly`() {
        val song = SongIdentityState.fromTrack(TrackInfo(id = "song-5", title = "T", artist = "A"))
        val l1 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(0L, 3_000L, "Repeat line"),
            lineIndex = 0
        )
        val l2 = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(3_000L, 6_000L, "Repeat line"),
            lineIndex = 1
        )
        val snap1 = assertNotNull(resolveMiniLyricsSlots(song, l1, defaultCfg, scrollPaused = false))
        val snap2 = assertNotNull(resolveMiniLyricsSlots(song, l2, defaultCfg, scrollPaused = false))
        assertEquals(AnimationUpdateKind.NONE, classifyMiniLyricsUpdate(snap1, snap2))

        // 空歌词返回 null，避免旧歌词残留
        val emptyState = ActiveLyricsState(trackKey = song.trackKey, currentLine = null, lineIndex = -1)
        assertNull(resolveMiniLyricsSlots(song, emptyState, defaultCfg, scrollPaused = false))
    }

    @Test
    fun `preview nonce triggers lyric preview without disturbing static bottom song meta`() {
        val song = SongIdentityState.fromTrack(TrackInfo(id = "song-6", title = "夜曲", artist = "周杰伦"))
        val lyric = ActiveLyricsState(
            trackKey = song.trackKey,
            currentLine = LyricLine(0L, 4_000L, "一群嗜血的蚂蚁被腐肉所吸引"),
            lineIndex = 0
        )
        val before = assertNotNull(resolveMiniLyricsSlots(song, lyric, defaultCfg, scrollPaused = false, previewNonce = 0))
        val preview = assertNotNull(resolveMiniLyricsSlots(song, lyric, defaultCfg, scrollPaused = false, previewNonce = 1))

        assertNotEquals(before.primary.contentKey, preview.primary.contentKey)
        assertEquals(before.secondary.contentKey, preview.secondary.contentKey)
        assertEquals(AnimationUpdateKind.LYRIC_ONLY, classifyMiniLyricsUpdate(before, preview))
    }

    @Test
    fun `animation config parsing falls back safely and all unified transforms disable size transform`() {
        assertEquals(LyricAnimationType.NONE, LyricAnimationType.parse("none"))
        assertEquals(LyricAnimationType.VERTICAL_SCROLL, LyricAnimationType.parse("VERTICAL_SCROLL"))
        assertEquals(LyricAnimationType.TYPEWRITER, LyricAnimationType.parse("typewriter"))
        // 旧配置缺失或未知枚举值 -> 安全回退至默认 FADE
        assertEquals(LyricAnimationType.FADE, LyricAnimationType.parse(null))
        assertEquals(LyricAnimationType.FADE, LyricAnimationType.parse(""))
        assertEquals(LyricAnimationType.FADE, LyricAnimationType.parse("unknown_legacy_value"))

        for (type in LyricAnimationType.entries) {
            val lyricTransform = buildUnifiedContentTransform(type, durationMs = 260, isTrackSwitch = false)
            val trackTransform = buildUnifiedContentTransform(type, durationMs = 260, isTrackSwitch = true)
            assertNull(lyricTransform.sizeTransform, "SizeTransform must be null for $type lyric update")
            assertNull(trackTransform.sizeTransform, "SizeTransform must be null for $type track switch")
        }

        val song = SongIdentityState.fromTrack(TrackInfo(id = "s1", title = "Title", artist = "Artist"))
        val titleSnap = resolveTitleBarSlots(
            song = song,
            wantMiniLyrics = true,
            fallbackMode = LyricsFallbackMode.COMBINED_LINE,
            scrollEnabled = true,
            speedDpPerSec = 30f,
            startPauseMs = 1200L,
            endPauseMs = 1200L,
            onlyWhenOverflow = true,
            animationType = LyricAnimationType.SCALE_FADE,
            animationDurationMs = 260
        )
        assertEquals("Title - Artist", titleSnap.primaryText)
        assertEquals("", titleSnap.secondaryText)
        assertEquals(LyricAnimationType.SCALE_FADE, titleSnap.animationType)
    }
}
