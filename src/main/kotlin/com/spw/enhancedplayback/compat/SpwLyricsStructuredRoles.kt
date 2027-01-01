package com.spw.enhancedplayback.compat

import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricsParser
import kotlin.math.abs

/**
 * 以 SPW-Lyrics JMX 的结构化 translation/romanization 角色为准，校正 TTML/SPL 解析出的
 * 辅助轨归属。只按规范化原文与最近时间一对一匹配，不按数组下标、不按内容语言猜测；
 * 未匹配的行保持原解析结果，原始歌词缓存本身不被修改。
 */
internal fun applySpwStructuredRoles(
    lines: List<LyricLine>,
    roles: List<SpwLyricsJmxClient.StructuredLine>,
    offsetMs: Long = 0L
): List<LyricLine> {
    if (lines.isEmpty() || roles.isEmpty()) return lines
    val used = BooleanArray(roles.size)
    var changed = false
    val result = lines.map { line ->
        val key = normalize(line.text)
        if (key.isEmpty()) return@map line
        var bestIndex = -1
        var bestDelta = Long.MAX_VALUE
        for ((index, candidate) in roles.withIndex()) {
            if (used[index] || normalize(candidate.text) != key) continue
            val delta = minOf(
                abs(line.startMs - (candidate.startMs + offsetMs)),
                abs(line.startMs - candidate.startMs)
            )
            if (delta <= MATCH_TOLERANCE_MS && delta < bestDelta) {
                bestDelta = delta
                bestIndex = index
            }
        }
        if (bestIndex < 0) return@map line
        used[bestIndex] = true
        val role = roles[bestIndex]
        val translation = LyricsParser.sanitizeSecondaryText(role.translation)
        val transliteration = LyricsParser.sanitizeSecondaryText(role.romanization)
        if (line.translation == translation && line.transliteration == transliteration) {
            line
        } else {
            changed = true
            line.copy(translation = translation, transliteration = transliteration)
        }
    }
    return if (changed) result else lines
}

private fun normalize(value: String): String = value.trim().replace(WHITESPACE, " ")

private val WHITESPACE = Regex("\\s+")
private const val MATCH_TOLERANCE_MS = 1_500L
