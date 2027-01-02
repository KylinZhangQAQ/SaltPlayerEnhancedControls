package com.spw.enhancedplayback.compat

import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.flattenHostNativeRuby
import java.text.Normalizer

/**
 * Salt Player 宿主当前歌词文档中一行的只读投影。
 * startMs/endMs 对齐宿主 LyricsLine 的 display start/end；ruby 来自宿主 DocumentAnalysis。
 */
data class HostNativeLyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val ruby: List<HostNativeRubySpan> = emptyList()
)

/**
 * 宿主当前注音模式与按行生成结果的只读快照。
 * modeName 为宿主 LyricsRomanizationMode 的枚举名（Automatic/On/Off）；Off 或无自动注音时 lines 为空或 ruby 为空。
 */
data class HostNativeRomanizationSnapshot(
    val modeName: String,
    val lines: List<HostNativeLyricLine> = emptyList()
)

/**
 * 将宿主原生 LyricsRuby 投影绑定到插件歌词时间轴。
 *
 * - 精确行按归一化匹配键分组，在组内用全局保序动态规划匹配：先最大化匹配数量，再最小化总时间差；
 *   只有所有最优解都一致的唯一关联才会落地，其余歧义行保持未匹配并让 AMLL/上游回退；
 * - 同一原文在歌曲中重复出现时不会按宿主数组下标或插件遍历顺序抢占后一次出现；
 * - 宿主分开保存主句与背景和声、而插件行已合并为 `主句 (和声)` 时，按同一行有效时间窗收拢和声读取；
 * - snapshot 为空、宿主没有注音或行不匹配时清空旧值，保留上游与 AMLL 字段不被改写。
 */
internal fun attachHostNativeRuby(
    lines: List<LyricLine>,
    snapshot: HostNativeRomanizationSnapshot?
): List<LyricLine> {
    if (lines.isEmpty()) return lines
    if (snapshot == null) return clearHostNativeRuby(lines)

    val candidates = snapshot.lines.mapIndexedNotNull { index, line ->
        val normalized = normalizeHostNativeMatchKey(line.text)
        if (normalized.isEmpty() || line.ruby.isEmpty()) return@mapIndexedNotNull null
        val ruby = HostNativeRuby(line.text, line.ruby)
        if (flattenHostNativeRuby(ruby) == null) return@mapIndexedNotNull null
        HostRubyCandidate(index, line.startMs, normalized, ruby)
    }.sortedWith(compareBy<HostRubyCandidate> { it.startMs }.thenBy { it.index })
    if (candidates.isEmpty()) return clearHostNativeRuby(lines)

    val byText = candidates.groupBy { it.normalizedText }
    val used = BooleanArray(snapshot.lines.size)
    val attached = arrayOfNulls<HostNativeRuby>(lines.size)

    // 第一遍：精确行按文本分组做全局保序最优匹配，不按插件行遍历顺序做局部贪心。
    val pluginByText = lines.mapIndexedNotNull { index, line ->
        val normalized = normalizeHostNativeMatchKey(line.text)
        if (normalized.isEmpty()) null else PluginOccurrence(index, line.startMs, normalized)
    }.groupBy { it.normalizedText }
    for ((normalized, occurrences) in pluginByText) {
        val hostCandidates = byText[normalized] ?: continue
        val pluginOccurrences = occurrences.sortedWith(
            compareBy<PluginOccurrence> { it.startMs }.thenBy { it.lineIndex }
        )
        val alignment = alignSameText(pluginOccurrences, hostCandidates)
        for ((plugin, host) in alignment.matches) {
            used[host.index] = true
            attached[plugin.lineIndex] = host.ruby
        }
        // 歧义行可能对应的宿主候选不再提供给和声第二遍，避免把不确定的主句数据当作和声。
        for (host in alignment.reserved) {
            used[host.index] = true
        }
    }

    // 第二遍：插件合并了句尾括号和声、宿主仍分开保存时，在同时间窗内收拢宿主已生成的读音。
    for ((index, line) in lines.withIndex()) {
        if (attached[index] != null) continue
        val lineStart = line.startMs
        if (lineStart < 0L) continue
        val normalized = normalizeHostNativeMatchKey(line.text)
        if (normalized.isEmpty()) continue
        val suffix = splitTrailingParentheticalGroups(normalized) ?: continue
        val main = nearestUniqueUnused(suffix.mainText, lineStart, byText, used) ?: continue
        val mainReading = flattenHostNativeRuby(main.ruby) ?: continue
        // 先占用主句候选，后续和声片段不得再把同一宿主行当作主句或重复消费。
        used[main.index] = true

        val explicitEnd = line.endMs.takeIf { it > lineStart && it != Long.MAX_VALUE }
        val nextStart = lines.asSequence()
            .map { it.startMs }
            .filter { it > lineStart && it >= 0L && it != Long.MAX_VALUE }
            .minOrNull()
        // 同时受当前行有效 endMs 与下一行 startMs 约束；无任何有效上界时只保留主句读音。
        val windowEndExclusive = listOfNotNull(explicitEnd, nextStart).minOrNull()
        val backgrounds = ArrayList<HostRubyCandidate>()
        if (windowEndExclusive != null) {
            for (group in suffix.groups) {
                val background = candidates.firstOrNull { candidate ->
                    !used[candidate.index] &&
                        candidate.normalizedText == group &&
                        candidate.startMs >= lineStart &&
                        candidate.startMs < windowEndExclusive
                }
                if (background != null) {
                    used[background.index] = true
                    backgrounds.add(background)
                }
            }
        }
        val composed = buildString {
            append(mainReading)
            for (background in backgrounds) {
                val reading = flattenHostNativeRuby(background.ruby) ?: continue
                append(" (")
                append(reading)
                append(')')
            }
        }
        attached[index] = HostNativeRuby(
            sourceText = line.text,
            spans = listOf(HostNativeRubySpan(0, line.text.length, composed))
        )
    }

    var changed = false
    val result = lines.mapIndexed { index, line ->
        val reading = attached[index]
        if (line.hostNativeRuby == reading) {
            line
        } else {
            changed = true
            line.copy(hostNativeRuby = reading)
        }
    }
    return if (changed) result else lines
}

private data class PluginOccurrence(
    val lineIndex: Int,
    val startMs: Long,
    val normalizedText: String
)

private data class HostRubyCandidate(
    val index: Int,
    val startMs: Long,
    val normalizedText: String,
    val ruby: HostNativeRuby
)

private data class AlignmentScore(
    val matches: Int,
    val totalDeltaMs: Long
)

private data class AlignmentOutcome(
    val matches: List<Pair<PluginOccurrence, HostRubyCandidate>>,
    val reserved: List<HostRubyCandidate>
)

private val ZERO_SCORE = AlignmentScore(matches = 0, totalDeltaMs = 0L)

private operator fun AlignmentScore.plus(other: AlignmentScore): AlignmentScore =
    AlignmentScore(matches = matches + other.matches, totalDeltaMs = totalDeltaMs + other.totalDeltaMs)

private fun betterScore(first: AlignmentScore, second: AlignmentScore): AlignmentScore =
    when {
        first.matches != second.matches -> if (first.matches > second.matches) first else second
        first.totalDeltaMs <= second.totalDeltaMs -> first
        else -> second
    }

private fun bestScore(first: AlignmentScore?, second: AlignmentScore?): AlignmentScore? =
    when {
        first == null -> second
        second == null -> first
        else -> betterScore(first, second)
    }

/**
 * 对同一归一化原文的插件行与宿主候选做保序全局匹配。
 *
 * 目标按字典序：
 * 1. 匹配数量最多；
 * 2. 在匹配数量最多的方案中总时间差最小。
 * 前缀/后缀 DP 用于判断每条边是否出现在某个最优解中，以及某个插件行是否在所有最优解中都必须匹配。
 * 只有该行在所有最优解中均匹配且唯一伙伴的边才会提交；任何存在等价伙伴或可被最优跳过、
 * 无法可靠判定的行都不强行绑定。宿主额外候选没有惩罚，允许闲置。
 *
 * 时间复杂度 O(p * h)，空间复杂度 O(p * h)，p/h 为同一原文分组的行数；歌词场景规模很小。
 */
private fun alignSameText(
    plugins: List<PluginOccurrence>,
    hosts: List<HostRubyCandidate>
): AlignmentOutcome {
    val p = plugins.size
    val h = hosts.size
    val forward = Array(p + 1) { Array(h + 1) { ZERO_SCORE } }
    for (i in 1..p) {
        for (j in 1..h) {
            var best = betterScore(forward[i - 1][j], forward[i][j - 1])
            val delta = timeDistance(plugins[i - 1].startMs, hosts[j - 1].startMs)
            if (delta <= HOST_NATIVE_MATCH_TOLERANCE_MS) {
                val matched = forward[i - 1][j - 1] + AlignmentScore(1, delta)
                best = betterScore(best, matched)
            }
            forward[i][j] = best
        }
    }
    val backward = Array(p + 1) { Array(h + 1) { ZERO_SCORE } }
    for (i in p - 1 downTo 0) {
        for (j in h - 1 downTo 0) {
            var best = betterScore(backward[i + 1][j], backward[i][j + 1])
            val delta = timeDistance(plugins[i].startMs, hosts[j].startMs)
            if (delta <= HOST_NATIVE_MATCH_TOLERANCE_MS) {
                val matched = AlignmentScore(1, delta) + backward[i + 1][j + 1]
                best = betterScore(best, matched)
            }
            backward[i][j] = best
        }
    }

    val optimum = forward[p][h]
    val matches = ArrayList<Pair<PluginOccurrence, HostRubyCandidate>>()
    val reserved = ArrayList<HostRubyCandidate>()
    for (i in 0 until p) {
        val feasiblePartners = ArrayList<Int>()
        for (j in 0 until h) {
            val delta = timeDistance(plugins[i].startMs, hosts[j].startMs)
            if (delta > HOST_NATIVE_MATCH_TOLERANCE_MS) continue
            val candidate = forward[i][j] + AlignmentScore(1, delta) + backward[i + 1][j + 1]
            if (candidate == optimum) feasiblePartners.add(j)
        }
        if (feasiblePartners.isEmpty()) continue

        var forcedPartner: Int? = null
        if (feasiblePartners.size == 1) {
            var withoutThisPlugin: AlignmentScore? = null
            for (split in 0..h) {
                val candidate = forward[i][split] + backward[i + 1][split]
                withoutThisPlugin = bestScore(withoutThisPlugin, candidate)
            }
            if (withoutThisPlugin != optimum) forcedPartner = feasiblePartners.single()
        }
        if (forcedPartner != null) {
            matches += plugins[i] to hosts[forcedPartner]
        } else {
            for (partner in feasiblePartners) reserved += hosts[partner]
        }
    }
    return AlignmentOutcome(matches, reserved)
}

private fun nearestUniqueUnused(
    normalized: String,
    startMs: Long,
    byText: Map<String, List<HostRubyCandidate>>,
    used: BooleanArray
): HostRubyCandidate? {
    var best: HostRubyCandidate? = null
    var bestDelta = Long.MAX_VALUE
    var tied = false
    for (candidate in byText[normalized].orEmpty()) {
        if (used[candidate.index]) continue
        val delta = timeDistance(startMs, candidate.startMs)
        if (delta > HOST_NATIVE_MATCH_TOLERANCE_MS) continue
        when {
            delta < bestDelta -> {
                best = candidate
                bestDelta = delta
                tied = false
            }
            delta == bestDelta -> tied = true
        }
    }
    return if (tied) null else best
}

private fun timeDistance(firstMs: Long, secondMs: Long): Long = when {
    firstMs >= secondMs -> if (firstMs - secondMs < 0L) Long.MAX_VALUE else firstMs - secondMs
    else -> if (secondMs - firstMs < 0L) Long.MAX_VALUE else secondMs - firstMs
}

private fun clearHostNativeRuby(lines: List<LyricLine>): List<LyricLine> {
    if (lines.none { it.hostNativeRuby != null }) return lines
    return lines.map { line ->
        if (line.hostNativeRuby == null) line else line.copy(hostNativeRuby = null)
    }
}

/**
 * 仅用于宿主原生/插件歌词关联的匹配键，不写回原文或 ruby 区间。
 *
 * NFKC 统一全半角括号、标点、数字与片假名宽度；再把中文/日文句号、顿号映射为半角标点，
 * 并将所有 Unicode 空白折叠为单空格。它不做去掉标点、大小写折叠或语义级转换，
 * 因此仍保持“保守匹配、不匹配则回退 AMLL/上游”的行为。
 */
internal fun normalizeHostNativeMatchKey(value: String): String {
    val compatibility = Normalizer.normalize(value, Normalizer.Form.NFKC)
    val out = StringBuilder(compatibility.length)
    var pendingSpace = false
    for (raw in compatibility) {
        val mapped = when (raw) {
            '。' -> '.'
            '、' -> ','
            else -> raw
        }
        if (mapped.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
        } else {
            if (pendingSpace) {
                out.append(' ')
                pendingSpace = false
            }
            out.append(mapped)
        }
    }
    return out.toString()
}

private const val HOST_NATIVE_MATCH_TOLERANCE_MS = 1_500L
