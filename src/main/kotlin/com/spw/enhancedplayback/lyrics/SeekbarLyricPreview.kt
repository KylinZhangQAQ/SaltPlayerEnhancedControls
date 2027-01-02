package com.spw.enhancedplayback.lyrics

import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.ui.alignWordsToText
import com.spw.enhancedplayback.ui.computeKaraokeProgress
import java.util.Locale

/**
 * 进度条歌词预览中的内容角色。角色由歌词解析结果决定，而不是由界面位置决定。
 */
internal enum class LyricPreviewRowKind {
    ORIGINAL,
    TRANSLATION,
    TRANSLITERATION
}

/**
 * 一行实际可展示的预览内容。
 * highlightCharRange 仅可能出现在原文行，且必须来自目标时间点命中的真实词片时间戳。
 */
internal data class LyricPreviewRow(
    val kind: LyricPreviewRowKind,
    val text: String,
    val highlightCharRange: IntRange? = null
)

/**
 * 与播放进度相互独立的进度条歌词预览快照。
 * targetTimeMs 是进度条指向的歌曲时间；effectiveTimeMs 是只应用一次 offsetMs 后的歌词查询时间。
 */
internal data class SeekbarLyricPreview(
    val targetTimeMs: Long,
    val effectiveTimeMs: Long,
    val lineIndex: Int,
    val rows: List<LyricPreviewRow>
) {
    val hasLyrics: Boolean get() = rows.isNotEmpty()

    companion object {
        fun empty(targetTimeMs: Long, offsetMs: Long = 0L): SeekbarLyricPreview {
            val safeTarget = targetTimeMs.coerceAtLeast(0L)
            return SeekbarLyricPreview(
                targetTimeMs = safeTarget,
                effectiveTimeMs = safeTarget - offsetMs,
                lineIndex = -1,
                rows = emptyList()
            )
        }
    }
}

/**
 * 将歌曲时间戳映射为对应歌词及可见的原文/翻译/音译（罗马音）。
 *
 * - 时间轴按开始时间稳定排序；同时间戳先归并，避免把同点多条记录误当成多个时间段。
 * - 非末句遵循 [start_i, start_(i+1))；末句使用自身有效结束时间，尾奏结束后返回无歌词。
 * - 原文、翻译、音译只读取同一个 LyricLine 内已经建立的角色关联，绝不按数组下标拼接。
 * - 正 offsetMs 表示歌词延后，因此查询时间 = 歌曲时间 - offsetMs，且仅应用一次。
 * - 译文与罗马音只有整句时间，不生成伪造的逐字高亮。
 */
internal fun resolveSeekbarLyricPreview(
    timeline: LyricsTimeline,
    targetTimeMs: Long,
    cfg: MiniLyricsConfig
): SeekbarLyricPreview {
    val safeTarget = targetTimeMs.coerceAtLeast(0L)
    val effective = safeTarget - timeline.offsetMs
    val lines = normalizePreviewTimeline(timeline.lines)
    if (lines.isEmpty()) return SeekbarLyricPreview.empty(safeTarget, timeline.offsetMs)

    var lo = 0
    var hi = lines.lastIndex
    var index = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (lines[mid].startMs <= effective) {
            index = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    if (index < 0) return SeekbarLyricPreview.empty(safeTarget, timeline.offsetMs)

    val line = lines[index]
    if (index == lines.lastIndex) {
        val explicitEnd = line.endMs
        if (explicitEnd > line.startMs && effective >= explicitEnd) {
            return SeekbarLyricPreview.empty(safeTarget, timeline.offsetMs)
        }
    }

    val rows = ArrayList<LyricPreviewRow>(3)
    line.original?.let { original ->
        val activeWordRange = if (cfg.wordByWordHighlight && line.words.isNotEmpty()) {
            val aligned = alignWordsToText(original, line.words)
            val progress = computeKaraokeProgress(aligned, effective)
            aligned.getOrNull(progress.wordIndex)?.let { word ->
                word.startChar until word.endChar
            }?.takeIf { it.last < original.length && it.first >= 0 }
        } else {
            null
        }
        rows += LyricPreviewRow(
            kind = LyricPreviewRowKind.ORIGINAL,
            text = original,
            highlightCharRange = activeWordRange
        )
    }
    if (cfg.showTranslation) {
        line.translation?.let { rows += LyricPreviewRow(LyricPreviewRowKind.TRANSLATION, it) }
    }
    val transliterationPolicy = TransliterationDisplayPolicy.resolve(cfg, timeline.transliterationContext)
    val allowedTransliteration = transliterationPolicy.allowsRomanization(line.original.orEmpty())
    val amllRomanization = if (allowedTransliteration) {
        line.generatedRomanization ?: line.amllRomanization
    } else {
        null
    }
    val upstreamRomanization = if (allowedTransliteration) line.transliteration else null
    // Salt Player 原生罗马音是独立来源：只遵循插件显示开关与宿主注音模式，不受 AMLL 总闸影响；
    // 宿主原生可用时优先展示（与原生歌词区域一致），缺失或宿主关闭时才回退 AMLL/上游显式来源；
    // 所有来源只产生一个 TRANSLITERATION 行，绝不覆盖原始字段或重复追加。
    val hostNativeRomanization = line.hostNativeRomanization.takeIf { cfg.showTransliteration }
    val romanization = hostNativeRomanization ?: amllRomanization ?: upstreamRomanization
    romanization?.let { rows += LyricPreviewRow(LyricPreviewRowKind.TRANSLITERATION, it) }
    return SeekbarLyricPreview(
        targetTimeMs = safeTarget,
        effectiveTimeMs = effective,
        lineIndex = index,
        rows = rows
    )
}

/**
 * 提示框时间标签：按整秒向下取整，避免把目标毫秒误显示为下一秒。
 * 一小时以内保持常见的 mm:ss（如 02:00）；超过一小时才增加小时段。
 */
internal fun formatSeekbarPreviewTime(timeMs: Long): String {
    val totalSeconds = timeMs.coerceAtLeast(0L) / 1_000L
    val hours = totalSeconds / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }
}

private data class NormalizedPreviewLine(
    val startMs: Long,
    val endMs: Long,
    val original: String?,
    val translation: String?,
    val transliteration: String?,
    val amllRomanization: String?,
    val generatedRomanization: String?,
    val hostNativeRomanization: String?,
    val words: List<LyricWord>
)

/**
 * 防御性规范化：即使调用方给出乱序、重复时间戳、负时间或空占位数据，也只产生可查询的稳定时间轴。
 */
private fun normalizePreviewTimeline(rawLines: List<LyricLine>): List<NormalizedPreviewLine> {
    if (rawLines.isEmpty()) return emptyList()
    data class Entry(
        val startMs: Long,
        val endMs: Long,
        val original: String?,
        val translation: String?,
        val transliteration: String?,
        val amllRomanization: String?,
        val generatedRomanization: String?,
        val hostNativeRomanization: String?,
        val words: List<LyricWord>
    )

    val entries = rawLines.mapNotNull { line ->
        val start = line.startMs.coerceAtLeast(0L)
        val original = line.text.trim().takeUnless { LyricsParser.isEmptyPlaceholder(it) }
        val translation = line.preferredTranslation()
        val transliteration = LyricsParser.sanitizeSecondaryText(line.transliteration)
        val amllRomanization = LyricsParser.sanitizeSecondaryText(line.amllRomanization)
        val hostNativeRomanization = line.hostNativeRomanizationText()
        if (original == null && translation == null && transliteration == null &&
            amllRomanization == null && hostNativeRomanization == null) return@mapNotNull null
        Entry(
            startMs = start,
            endMs = line.endMs.coerceAtLeast(start),
            original = original,
            translation = translation,
            transliteration = transliteration,
            amllRomanization = amllRomanization,
            generatedRomanization = line.amllGeneratedRomanization?.trim()?.takeIf { it.isNotEmpty() },
            hostNativeRomanization = hostNativeRomanization,
            words = line.words
        )
    }.sortedBy { it.startMs }

    if (entries.isEmpty()) return emptyList()
    val merged = ArrayList<NormalizedPreviewLine>(entries.size)
    var cursor = 0
    while (cursor < entries.size) {
        val first = entries[cursor]
        val start = first.startMs
        var end = first.endMs
        var original: String? = null
        var translation: String? = null
        var transliteration: String? = null
        var amllRomanization: String? = null
        var generatedRomanization: String? = null
        var hostNativeRomanization: String? = null
        var words: List<LyricWord> = emptyList()
        var index = cursor
        while (index < entries.size && entries[index].startMs == start) {
            val entry = entries[index]
            end = maxOf(end, entry.endMs)
            if (original == null && entry.original != null) {
                original = entry.original
                words = entry.words
            }
            // 同一时间戳若被拆成多条记录，只接收与已选原文同一行或未标原文的辅助角色，
            // 不把另一条不同原文的译文错配到当前原文上。
            if (original == null || entry.original == null || entry.original == original) {
                if (translation == null) translation = entry.translation
                if (transliteration == null) transliteration = entry.transliteration
                if (amllRomanization == null) amllRomanization = entry.amllRomanization
                if (generatedRomanization == null) generatedRomanization = entry.generatedRomanization
                if (hostNativeRomanization == null) hostNativeRomanization = entry.hostNativeRomanization
            }
            index++
        }
        if (original != null || translation != null || transliteration != null ||
            amllRomanization != null || generatedRomanization != null || hostNativeRomanization != null) {
            merged += NormalizedPreviewLine(
                startMs = start,
                endMs = end,
                original = original,
                translation = translation,
                transliteration = transliteration,
                amllRomanization = amllRomanization,
                generatedRomanization = generatedRomanization,
                hostNativeRomanization = hostNativeRomanization,
                words = words
            )
        }
        cursor = index
    }
    return merged
}
