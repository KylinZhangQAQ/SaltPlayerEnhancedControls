package com.spw.enhancedplayback

import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.lyrics.ActiveLyricsState
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricsSourceKind
import com.spw.enhancedplayback.ui.SongIdentityState
import com.spw.enhancedplayback.ui.isControlsReadyForMiniLyrics
import com.spw.enhancedplayback.ui.resolveMiniLyricsSlots
import com.spw.enhancedplayback.ui.shouldEnableNativeTitleOverlay
import com.spw.enhancedplayback.ui.shouldTakeOverMiniPlayerTextArea
import com.spw.enhancedplayback.ui.shouldWantMiniLyrics
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MiniLyricsStateSyncTest {

    @Test
    fun `unmounted_controls_slot_on_spw_121_is_immediately_ready_for_mini_lyrics`() {
        // SPW 1.21.0 非悬停态下宿主卸载了 MiniPlayerControl，即使 controlsFullyHidden 尚未翻转为 true 也必须就绪
        assertTrue(
            isControlsReadyForMiniLyrics(
                controlsSlotMounted = false,
                controlsFullyHidden = false,
                hasOriginalControlMethod = true
            )
        )
    }

    @Test
    fun `mounted_controls_slot_waits_for_fade_out_then_releases_when_hidden_or_unmounted`() {
        // 控制栏仍在挂载且尚未淡出完成 -> 等待两段式淡出
        assertFalse(
            isControlsReadyForMiniLyrics(
                controlsSlotMounted = true,
                controlsFullyHidden = false,
                hasOriginalControlMethod = true
            )
        )
        // 淡出完成 -> 就绪
        assertTrue(
            isControlsReadyForMiniLyrics(
                controlsSlotMounted = true,
                controlsFullyHidden = true,
                hasOriginalControlMethod = true
            )
        )
        // 淡出中途被宿主提前卸载 -> 立即就绪不卡死
        assertTrue(
            isControlsReadyForMiniLyrics(
                controlsSlotMounted = false,
                controlsFullyHidden = false,
                hasOriginalControlMethod = true
            )
        )
    }

    @Test
    fun `mini_lyrics_enabled_keeps_takeover_style_even_when_lyrics_content_temporarily_empty`() {
        // 迷你歌词已开启，但歌词尚未加载完成（currentLine == null）时：
        // 1. 接管状态与 wantMiniLyrics 仍保持开启样式（不会错误回退到原生标题覆盖层模式）
        assertTrue(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = true, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = true))
        assertFalse(shouldEnableNativeTitleOverlay(miniLyricsEnabled = true, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = true))
        assertTrue(shouldWantMiniLyrics(miniLyricsEnabled = true, restoreOnHover = true, hovered = false, menuPopupOpen = false))

        val song = SongIdentityState(trackKey = "t1", title = "当冬夜渐暖", artist = "孙燕姿", fallbackSubtitle = "当冬夜渐暖 - 孙燕姿")
        val loadingState = ActiveLyricsState(trackKey = "t1", sourceKind = LyricsSourceKind.NONE, currentLine = null)
        assertNull(resolveMiniLyricsSlots(song, loadingState, MiniLyricsConfig(enabled = true), scrollPaused = false))

        // 2. 歌词到达后立即生成有效快照
        val readyState = ActiveLyricsState(
            trackKey = "t1",
            sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
            currentLine = LyricLine(startMs = 1000L, endMs = 4000L, text = "当冬夜渐暖")
        )
        assertNotNull(resolveMiniLyricsSlots(song, readyState, MiniLyricsConfig(enabled = true), scrollPaused = false))
    }

    @Test
    fun `rapid_toggle_and_track_switch_keep_final_state_consistent_and_reject_stale_lyrics`() {
        val songA = SongIdentityState(trackKey = "trackA", title = "水星记", artist = "郭顶", fallbackSubtitle = "水星记 - 郭顶")
        val songB = SongIdentityState(trackKey = "trackB", title = "当冬夜渐暖", artist = "孙燕姿", fallbackSubtitle = "当冬夜渐暖 - 孙燕姿")
        val staleLyricsFromA = ActiveLyricsState(
            trackKey = "trackA",
            sourceKind = LyricsSourceKind.SPW_LYRICS_JMX,
            currentLine = LyricLine(startMs = 5000L, endMs = 9000L, text = "还要多远才能进入你的心")
        )

        // 切到曲目 B 时，旧曲目 A 的迟到歌词被拦截，不会覆盖新曲状态
        assertNull(resolveMiniLyricsSlots(songB, staleLyricsFromA, MiniLyricsConfig(enabled = true), scrollPaused = false))
        assertNotNull(resolveMiniLyricsSlots(songA, staleLyricsFromA, MiniLyricsConfig(enabled = true), scrollPaused = false))

        // 连续快速开关 6 次，最终与真实开关严格一致
        repeat(6) { idx ->
            val enabled = idx % 2 == 1
            assertEqualsBoolean(enabled, shouldTakeOverMiniPlayerTextArea(enabled, true, hostHasNativeMiniLyrics = true))
            assertEqualsBoolean(!enabled, shouldEnableNativeTitleOverlay(enabled, true, hostHasNativeMiniLyrics = true))
        }
    }

    private fun assertEqualsBoolean(expected: Boolean, actual: Boolean) {
        if (expected) assertTrue(actual) else assertFalse(actual)
    }
}
