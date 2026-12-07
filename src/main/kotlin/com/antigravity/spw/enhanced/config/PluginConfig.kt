package com.antigravity.spw.enhanced.config

import com.antigravity.spw.enhanced.logger.LogLevel

enum class LyricsFallbackMode(val value: String) {
    SONG_AND_ARTIST("song_and_artist"),
    COMBINED_LINE("combined_line");

    companion object {
        fun parse(raw: String?): LyricsFallbackMode =
            entries.firstOrNull { it.value.equals(raw, ignoreCase = true) } ?: SONG_AND_ARTIST
    }
}

data class PlaybackMemoryConfig(
    val enabled: Boolean = true,
    val autoSave: Boolean = true,
    val saveIntervalSeconds: Int = 5,
    val restoreOnStartup: Boolean = true,
    val minRestorePositionSeconds: Int = 3,
    val restartAfterFinished: Boolean = true
)

data class ScrollingTitleConfig(
    val enabled: Boolean = true,
    val speedDpPerSec: Float = 30f,
    val startPauseMs: Long = 1200L,
    val endPauseMs: Long = 1200L,
    val onlyWhenOverflow: Boolean = true
)

data class MiniLyricsConfig(
    val enabled: Boolean = true,
    val showTranslation: Boolean = true,
    val showTransliteration: Boolean = false,
    val scrollSpeedDpPerSec: Float = 34f,
    val startPauseMs: Long = 1000L,
    val endPauseMs: Long = 1000L,
    val restoreOnHover: Boolean = true,
    val fallbackMode: LyricsFallbackMode = LyricsFallbackMode.SONG_AND_ARTIST
)

data class PluginConfig(
    val playbackMemory: PlaybackMemoryConfig = PlaybackMemoryConfig(),
    val scrollingTitle: ScrollingTitleConfig = ScrollingTitleConfig(),
    val miniLyrics: MiniLyricsConfig = MiniLyricsConfig(),
    val logLevel: LogLevel = LogLevel.INFO
)
