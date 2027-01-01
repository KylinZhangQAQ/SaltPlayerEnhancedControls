package com.spw.enhancedplayback.config

import com.spw.enhancedplayback.logger.LogLevel

enum class LyricsFallbackMode(val value: String) {
    SONG_AND_ARTIST("song_and_artist"),
    COMBINED_LINE("combined_line");

    companion object {
        fun parse(raw: String?): LyricsFallbackMode =
            entries.firstOrNull { it.value.equals(raw, ignoreCase = true) } ?: SONG_AND_ARTIST
    }
}

enum class BottomInfoDisplayMode(val value: String, val displayName: String) {
    TITLE_ONLY("title_only", "仅歌名"),
    TITLE_ARTIST("title_artist", "歌名 - 歌手"),
    ARTIST_TITLE("artist_title", "歌手 - 歌名"),
    NONE("none", "不显示");

    companion object {
        fun parse(raw: String?): BottomInfoDisplayMode {
            val normalized = raw?.trim().orEmpty()
            return entries.firstOrNull {
                it.value.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            } ?: TITLE_ARTIST
        }
    }
}

enum class LyricAnimationType(val value: String, val displayName: String) {
    NONE("none", "无动画"),
    FADE("fade", "淡入淡出"),
    VERTICAL_SCROLL("vertical_scroll", "垂直滚动"),
    SLIDE("slide", "平滑滑动"),
    SCALE_FADE("scale_fade", "缩放淡入"),
    TYPEWRITER("typewriter", "逐字显示");

    companion object {
        fun parse(raw: String?): LyricAnimationType {
            val normalized = raw?.trim().orEmpty()
            return entries.firstOrNull {
                it.value.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            } ?: FADE
        }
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
    val seekbarPreviewEnabled: Boolean = true,
    val showTranslation: Boolean = true,
    val showTransliteration: Boolean = false,
    val wordByWordHighlight: Boolean = true,
    val bottomInfoMode: BottomInfoDisplayMode = BottomInfoDisplayMode.TITLE_ARTIST,
    val animationType: LyricAnimationType = LyricAnimationType.FADE,
    val animationDurationMs: Int = 260,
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
