package com.spw.enhancedplayback.lyrics

data class LyricWord(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

data class LyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translation: String? = null,
    val transliteration: String? = null,
    val words: List<LyricWord> = emptyList()
)

enum class LyricsSourceKind {
    SPW_LYRICS_JMX,
    WORKSHOP_API,
    NONE
}

data class ActiveLyricsState(
    val trackKey: String = "",
    val sourceKind: LyricsSourceKind = LyricsSourceKind.NONE,
    val sourceLabel: String = "",
    val currentLine: LyricLine? = null,
    val lineIndex: Int = -1,
    val hasTimeline: Boolean = false,
    val offsetMs: Long = 0L
)
