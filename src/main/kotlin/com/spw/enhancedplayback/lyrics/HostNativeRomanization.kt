package com.spw.enhancedplayback.lyrics

import java.text.BreakIterator
import java.util.Locale

/**
 * 将 Salt Player 宿主 JapaneseLyricsRomanizer 返回的 LyricsRuby 区间投影为可读整行罗马音。
 *
 * 宿主数据是“原文区间 → 读音”的 ruby 关联，而非整行 romanization 字符串。这里只按 UTF-16
 * 区间把读音替换回原位置，保留未注音的假名/汉字、空格、括号与标点；不重新分词、不生成或猜测
 * 读音，也不把 AMLL 或其他来源的注音拼接进来。macron（ō/ā 等）按宿主文本原样保留。
 *
 * 区间必须是原文的合法字素簇边界：至少不能切开代理对、组合字符、变体选择符或 ZWJ 序列。
 * 不满足边界的单个 ruby 区间会被跳过，不让它对整行或未注音文本造成破坏。
 */
internal fun flattenHostNativeRuby(ruby: HostNativeRuby?): String? {
    if (ruby == null) return null
    val original = ruby.sourceText
    if (original.isEmpty() || ruby.spans.isEmpty()) return null
    if (hasUnpairedSurrogate(original)) return null
    val rangeValid = ruby.spans.asSequence()
        .filter { it.start >= 0 && it.end > it.start && it.end <= original.length }
        .filter { it.text.isNotBlank() }
        .toList()
    if (rangeValid.isEmpty()) return null
    val boundaries = graphemeBoundaries(original)
    val usable = rangeValid.asSequence()
        .filter { isSafeRubyBoundary(original, it.start, boundaries) }
        .filter { isSafeRubyBoundary(original, it.end, boundaries) }
        .sortedWith(compareBy<HostNativeRubySpan> { it.start }.thenBy { it.end })
        .toList()
    if (usable.isEmpty()) return null

    val out = StringBuilder(original.length + 16)
    var cursor = 0
    for (span in usable) {
        if (span.start < cursor) continue
        out.append(original, cursor, span.start)
        out.append(span.text.trim())
        cursor = span.end
    }
    out.append(original, cursor, original.length)
    val flattened = out.toString().replace(HOST_WHITESPACE, " ").trim()
    return flattened.takeIf { it.isNotEmpty() && it != original }
}

internal fun LyricLine.hostNativeRomanizationText(): String? = flattenHostNativeRuby(hostNativeRuby)

private fun graphemeBoundaries(text: String): BooleanArray {
    val boundaries = BooleanArray(text.length + 1)
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    var boundary = iterator.first()
    while (boundary != BreakIterator.DONE) {
        if (boundary in 0..text.length) boundaries[boundary] = true
        boundary = iterator.next()
    }
    return boundaries
}

private fun isSafeRubyBoundary(text: String, index: Int, boundaries: BooleanArray): Boolean {
    if (index !in 0..text.length) return false
    if (boundaries[index]) {
        // BreakIterator 已按扩展字素簇给出边界；显式代理对检查作为额外防线，避免实现差异切坏 emoji。
        if (index in 1 until text.length &&
            text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()
        ) {
            return false
        }
        return true
    }
    return false
}

private fun hasUnpairedSurrogate(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        val c = text[index]
        if (c.isHighSurrogate()) {
            if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return true
            index += 2
        } else if (c.isLowSurrogate()) {
            return true
        } else {
            index++
        }
    }
    return false
}

private val HOST_WHITESPACE = Regex("\\s+")
