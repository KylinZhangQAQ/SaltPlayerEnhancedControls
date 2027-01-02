package com.spw.enhancedplayback.compat

import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext

/**
 * AMLL 内部富文档的只读投影。只保留与原文字符区间及生成标记有关的数据，
 * 不复制或调用 AMLL 的注音生成算法。
 */
data class AmllSyllable(
    val text: String,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val timed: Boolean = false
)

data class AmllLyricAnnotation(
    val start: Int,
    val end: Int,
    val text: String,
    val generated: Boolean,
    val syllables: List<AmllSyllable> = emptyList(),
    val distribute: Boolean = false
)

/** AMLL 行内词片只读投影；word.ruby / rubySyllables 会经 native Line::ruby() 提升为显示 ruby。 */
data class AmllPreparedWord(
    val text: String,
    val ruby: String = "",
    val rubySyllables: List<AmllSyllable> = emptyList()
)

data class AmllPreparedLine(
    val startMs: Long,
    val endMs: Long,
    val original: String,
    val annotations: List<AmllLyricAnnotation>,
    val translation: String? = null,
    val romanization: String? = null,
    // 大屏 Document.displayLines() 的实际 ruby 投影；缺省兼容仅提供 annotations 的测试/旧调用。
    val displayRuby: List<AmllLyricAnnotation> = annotations,
    val romanizationSyllables: List<AmllSyllable> = emptyList(),
    val romanizationAbove: Boolean = false,
    val words: List<AmllPreparedWord> = emptyList()
)

/**
 * AMLL 当前实际用于渲染的全局显示策略，只投影显示相关布尔值与日语曲目判定。
 * 这些值不会改变歌词生成或缓存；全局开关切换时由展示层据此隐藏/恢复音译。
 */
data class AmllDisplayState(
    val romanization: Boolean,
    val japaneseShowRoman: Boolean,
    val japaneseShowFurigana: Boolean,
    val japaneseDocument: Boolean
)

data class AmllPreparedLyrics(
    val trackKey: String,
    val lines: List<AmllPreparedLine>,
    val display: AmllDisplayState? = null
)

/**
 * AMLL 是否启用与其当前曲目是否已完成准备是两件事：
 * - READY：AMLL 已启用且当前曲目已有可用 prepared 文档；
 * - LOADING：AMLL 已启用但尚未准备当前曲目，此时仍必须保持 AMLL 来源，只是不显示罗马音；
 * - DISABLED：AMLL 未启用，进度条预览改由宿主原生来源负责。
 */
data class AmllSourceState(
    val enabled: Boolean,
    val prepared: AmllPreparedLyrics? = null
)

/** AMLL prepared 文档必须仍属于当前曲目；旧曲目文档即使晚到也只能返回 false。 */
internal fun amllPreparedMatchesTrack(trackKey: String, trackId: String, path: String): Boolean {
    val separator = trackKey.indexOf('|')
    if (separator < 0) return false
    val presentedId = trackKey.substring(0, separator)
    val presentedPath = trackKey.substring(separator + 1)
    if (trackId.isNotBlank() && presentedId.isNotBlank() && trackId != presentedId) return false
    if (path.isNotBlank() && presentedPath.isNotBlank() &&
        !path.trim().replace('\\', '/').equals(presentedPath.trim().replace('\\', '/'), ignoreCase = true)
    ) {
        return false
    }
    return (trackId.isNotBlank() && presentedId.isNotBlank()) ||
        (path.isNotBlank() && presentedPath.isNotBlank())
}

/**
 * 与 AMLL 1.4.4 native `Line::ruby()` 等价的只读投影（用于无法调用 displayLines 时回退）：
 * 1. 先按词片顺序把非空 word.ruby 提升为 Annotation（generated=false）；
 * 2. 再追加有效、不与已提升 word ruby 重叠的原始 line.annotations，保留 generated 标记；
 * 3. 最后按原文起点稳定排序。UTF-16 区间与 Kotlin String.length / Rust encode_utf16 一致。
 * 正常生产优先直接读取 AMLL displayLines().ruby；此函数也作为无运行时依赖的回归基准。
 */
internal fun projectAmllDisplayRuby(
    words: List<AmllPreparedWord>,
    annotations: List<AmllLyricAnnotation>
): List<AmllLyricAnnotation> {
    val out = ArrayList<AmllLyricAnnotation>()
    var position = 0
    for (word in words) {
        val end = position + word.text.length
        if (word.ruby.trim().isNotEmpty() && position < end) {
            val syllables = word.rubySyllables.ifEmpty { listOf(AmllSyllable(word.ruby)) }
            out += AmllLyricAnnotation(
                start = position,
                end = end,
                text = syllables.joinToString("") { it.text },
                generated = false,
                syllables = syllables
            )
        }
        position = end
    }
    for (annotation in annotations) {
        val syllables = annotation.syllables.ifEmpty { listOf(AmllSyllable(annotation.text)) }
        if (annotation.start < 0 || annotation.start >= annotation.end || annotation.end > position ||
            syllables.none { it.text.isNotBlank() }
        ) {
            continue
        }
        val firstAfterStart = out.firstOrNull { it.end > annotation.start }
        if (firstAfterStart != null && firstAfterStart.start < annotation.end && annotation.start < firstAfterStart.end) {
            continue
        }
        out += annotation
    }
    return out.sortedBy { it.start }
}

/**
 * 大屏的罗马音 ruby 投影：native Word ruby 为 authored(generated=false)，自动注音保留 generated=true。
 * 两者只要含拉丁读音且落在原文有效区间，均可按大屏规则显示为罗马音；假名/振假名自然被 Latin 过滤排除。
 */
internal fun flattenAmllDisplayedRomanization(
    original: String,
    annotations: List<AmllLyricAnnotation>
): String? = flattenAmllAnnotations(original, annotations, generatedOnly = false)

/**
 * 按 AMLL `LyricTextLayout.kt` 的真实规则选择整行显示用罗马音：
 * - `line.romanization` 仅在 visibility.showRoman（由预览策略统一控制）且
 *   `line.annotations` 为空，或其 `romanizationSyllables` 有任一 syllable 未被原始 annotations 覆盖时，
 *   才作为完整辅助罗马音行显示；因此此时优先使用该完整行文本（即使 ruby 也同时显示）。
 * - 否则大屏仅显示 Roman ruby：对 displayRuby 中全部 authored/generated Latin annotations 按 UTF-16 区间还原。
 * - Furigana/假名 annotation 不产生罗马音；没有任何可显示罗马音时返回 null。
 */
internal fun AmllPreparedLine.displayedRomanization(): String? {
    val auxiliaryVisible = annotations.isEmpty() || romanizationSyllables.any { syllable ->
        annotations.none { annotation -> syllable in annotation.syllables }
    }
    if (auxiliaryVisible) {
        cleanAmllSecondary(romanization)?.let { return it }
    }
    return flattenAmllDisplayedRomanization(original, displayRuby)
}

internal fun AmllPreparedLyrics?.toDisplayContext(amllEnabled: Boolean = this != null): TransliterationDisplayContext {
    if (!amllEnabled) return TransliterationDisplayContext()
    val display = this?.display ?: return TransliterationDisplayContext(
        amllControlled = true,
        amllRomanizationEnabled = false,
        amllJapaneseRomanEnabled = false,
        amllJapaneseDocument = false
    )
    return TransliterationDisplayContext(
        amllControlled = true,
        amllRomanizationEnabled = display.romanization,
        amllJapaneseRomanEnabled = display.japaneseShowRoman,
        amllJapaneseDocument = display.japaneseDocument
    )
}

/**
 * 清除仅由 AMLL prepared 文档派生的字段，不改原文、翻译、逐字时间、上游 transliteration 或宿主字段。
 * 来源切换到宿主或 AMLL 已启用但尚未准备时必须调用，防止旧 AMLL 数据因对象复用残留。
 */
internal fun clearAmllDerivedFields(lines: List<LyricLine>): List<LyricLine> {
    if (lines.none {
            it.amllGeneratedRomanization != null || it.amllRomanization != null ||
                it.amllDisplayedRomanization != null || it.amllTranslation != null || it.amllRolesResolved
        }
    ) {
        return lines
    }
    return lines.map { line ->
        if (line.amllGeneratedRomanization == null && line.amllRomanization == null &&
            line.amllDisplayedRomanization == null && line.amllTranslation == null && !line.amllRolesResolved
        ) {
            line
        } else {
            line.copy(
                amllGeneratedRomanization = null,
                amllRomanization = null,
                amllDisplayedRomanization = null,
                amllTranslation = null,
                amllRolesResolved = false
            )
        }
    }
}

/**
 * 将 AMLL 已生成的注音还原为可读整行罗马音。
 *
 * AMLL 的生成结果以逐字符区间的 ruby/annotation 保存，并非原始整行 romanization。
 * 这里只读取 generated=true 且内容含拉丁字母的注音，按原文 UTF-16 区间插入并保留原文中的
 * 空格、标点与未注音片段；作者注音、假名振假名不冒充整行罗马音，也不做语言猜测或字段互换。
 */
internal fun flattenAmllGeneratedRomanization(
    original: String,
    annotations: List<AmllLyricAnnotation>
): String? = flattenAmllAnnotations(original, annotations, generatedOnly = true)

private fun flattenAmllAnnotations(
    original: String,
    annotations: List<AmllLyricAnnotation>,
    generatedOnly: Boolean
): String? {
    if (original.isEmpty() || annotations.isEmpty()) return null
    val usable = annotations.asSequence()
        .filter { !generatedOnly || it.generated }
        .filter { it.start >= 0 && it.end > it.start && it.end <= original.length }
        .filter { annotation -> annotation.text.any { hasLatinLetter(it) } }
        .sortedWith(compareBy<AmllLyricAnnotation> { it.start }.thenBy { it.end })
        .toList()
    if (usable.isEmpty()) return null

    val out = StringBuilder(original.length + 16)
    var cursor = 0
    for (annotation in usable) {
        if (annotation.start < cursor) continue
        out.append(original, cursor, annotation.start)
        out.append(annotation.text)
        cursor = annotation.end
    }
    out.append(original, cursor, original.length)
    val flattened = out.toString().replace(WHITESPACE, " ").trim()
    return flattened.takeIf { it.isNotEmpty() && it != original }
}

private fun hasLatinLetter(c: Char): Boolean =
    Character.UnicodeScript.of(c.code) == Character.UnicodeScript.LATIN

/**
 * 将 AMLL 已准备的辅助歌词只读投影回插件自己的原始歌词行。
 *
 * 先按规范化整行原文与最近开始时间建立精确关联（复用 AMLL 接收 SPW 歌词时的 1500 ms 容差）。
 * 重新应用歌词后 SPW 可能把主句与背景和声合并为 `主句 (和声)`，而 AMLL 保存为两行并分别生成
 * 注音：仅对精确未命中的行，再以去掉尾部括号后的主句作同时间匹配，并在该行有效时间窗内收拢
 * AMLL 已为括号内原文生成的罗马音，按原顺序以括号还原。最后一步只读取现成生成结果，不推断
 * 新和声、不按数组下标拼接、不按字段名或字符集猜测轨道。除生成注音外，同时保留 AMLL 已准备
 * 文档中的自带/对齐罗马音，供显示策略优先选择；不覆盖上游原始字段。旧文档或时间窗外不匹配时
 * 保持空缺，缺失、曲目变化或 AMLL 不可用均回退原始 SPW Lyrics 时间轴。
 */
internal fun attachAmllGeneratedRomanizations(
    lines: List<LyricLine>,
    prepared: AmllPreparedLyrics?
): List<LyricLine> {
    if (prepared == null || lines.isEmpty() || prepared.lines.isEmpty()) return lines
    val candidates = prepared.lines.mapIndexed { index, line ->
        AmllProjection(
            index = index,
            startMs = line.startMs,
            normalizedText = normalizeLyricText(line.original),
            generated = flattenAmllGeneratedRomanization(line.original, line.annotations),
            translation = cleanAmllSecondary(line.translation),
            romanization = cleanAmllSecondary(line.romanization),
            displayedRomanization = line.displayedRomanization(),
            rolesResolved = line.translation != null && line.romanization != null
        )
    }
    if (candidates.isEmpty()) return lines
    val byText = candidates.groupBy { it.normalizedText }
    val used = BooleanArray(candidates.size)
    var changed = false
    val attached = arrayOfNulls<AttachedReadings>(lines.size)

    fun nearestUnused(normalized: String, startMs: Long): AmllProjection? {
        val matches = byText[normalized] ?: return null
        var best: AmllProjection? = null
        var bestDelta = Long.MAX_VALUE
        for (candidate in matches) {
            if (used[candidate.index]) continue
            val delta = kotlin.math.abs(startMs - candidate.startMs)
            if (delta <= AMLL_MATCH_TOLERANCE_MS && delta < bestDelta) {
                bestDelta = delta
                best = candidate
            }
        }
        return best
    }

    // 第一遍覆盖全部精确行，避免后面的合并行抢占仍可独立精确匹配的 AMLL 行。
    for ((index, line) in lines.withIndex()) {
        val normalized = normalizeLyricText(line.text)
        if (normalized.isEmpty()) continue
        val best = nearestUnused(normalized, line.startMs) ?: continue
        used[best.index] = true
        attached[index] = AttachedReadings(
            generated = best.generated,
            romanization = best.romanization,
            displayedRomanization = best.displayedRomanization,
            translation = best.translation.takeIf { best.rolesResolved },
            rolesResolved = best.rolesResolved
        )
        changed = true
    }

    // 第二遍仅处理 SPW 合并了背景和声、AMLL 仍分开的重新应用场景。
    for ((index, line) in lines.withIndex()) {
        if (attached[index] != null) continue
        val normalized = normalizeLyricText(line.text)
        if (normalized.isEmpty()) continue
        val suffix = splitTrailingParentheticalGroups(normalized) ?: continue
        val main = nearestUnused(suffix.mainText, line.startMs) ?: continue
        used[main.index] = true
        val nextStart = lines.asSequence()
            .map { it.startMs }
            .filter { it > line.startMs }
            .minOrNull()
        val windowEndExclusive = nextStart ?: line.endMs.takeIf { it > line.startMs }
        val backgrounds = ArrayList<AmllProjection>()
        for (group in suffix.groups) {
            val background = byText[group].orEmpty()
                .filter { !used[it.index] }
                .filter { it.startMs >= line.startMs }
                .filter { windowEndExclusive == null || it.startMs < windowEndExclusive }
                .minByOrNull { it.startMs }
            if (background != null) {
                used[background.index] = true
                backgrounds.add(background)
            }
        }
        val generated = main.generated?.let { reading ->
            composeWithBackgrounds(reading, backgrounds.mapNotNull { it.generated })
        }
        val romanization = main.romanization?.let { reading ->
            composeWithBackgrounds(reading, backgrounds.mapNotNull { it.romanization })
        }
        val displayedRomanization = main.displayedRomanization?.let { reading ->
            composeWithBackgrounds(reading, backgrounds.mapNotNull { it.displayedRomanization })
        }
        attached[index] = AttachedReadings(
            generated = generated,
            romanization = romanization,
            displayedRomanization = displayedRomanization,
            translation = main.translation.takeIf { main.rolesResolved },
            rolesResolved = main.rolesResolved
        )
        changed = true
    }
    if (!changed) return lines
    return lines.mapIndexed { index, line ->
        val reading = attached[index] ?: return@mapIndexed line
        line.copy(
            amllGeneratedRomanization = reading.generated,
            amllRomanization = reading.romanization,
            amllDisplayedRomanization = reading.displayedRomanization,
            amllTranslation = reading.translation,
            amllRolesResolved = reading.rolesResolved
        )
    }
}

private data class AmllProjection(
    val index: Int,
    val startMs: Long,
    val normalizedText: String,
    val generated: String?,
    val translation: String?,
    val romanization: String?,
    val displayedRomanization: String?,
    val rolesResolved: Boolean
)

private data class AttachedReadings(
    val generated: String?,
    val romanization: String?,
    val displayedRomanization: String?,
    val translation: String?,
    val rolesResolved: Boolean
)

private fun composeWithBackgrounds(main: String, backgrounds: List<String>): String = buildString {
    append(main)
    for (background in backgrounds) {
        append(" (")
        append(background)
        append(')')
    }
}

private fun cleanAmllSecondary(raw: String?): String? =
    raw?.trim()?.replace(WHITESPACE, " ")?.takeIf { it.isNotEmpty() }

internal data class ParentheticalSuffix(
    val mainText: String,
    val groups: List<String>
)

/**
 * 只识别句尾括号分组，返回去掉全部分组后的主句。括号内文本同样经过空白规范化，
 * 以便与 AMLL 分开保存的原文行比较；句中没有有效主句时不启用该路径。
 */
internal fun splitTrailingParentheticalGroups(normalized: String): ParentheticalSuffix? {
    var rest = normalized.trim()
    val groups = ArrayList<String>()
    while (true) {
        val match = TRAILING_GROUP.find(rest) ?: break
        val content = match.groupValues[1].trim()
        if (content.isEmpty()) break
        groups.add(0, content)
        rest = rest.substring(0, match.range.first).trimEnd()
    }
    if (groups.isEmpty() || rest.isEmpty()) return null
    return ParentheticalSuffix(mainText = rest, groups = groups)
}

internal fun normalizeLyricText(value: String): String = value.trim().replace(WHITESPACE, " ")

private val WHITESPACE = Regex("\\s+")
private val TRAILING_GROUP = Regex("\\s*[(（]([^()（）]+)[)）]\\s*$")
private const val AMLL_MATCH_TOLERANCE_MS = 1_500L
