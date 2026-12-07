package com.antigravity.spw.enhanced.lyrics

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.xml.sax.InputSource

/**
 * 轻量级只读歌词解析器：
 * - 支持 TTML（逐字 <span>、翻译 ttm:role="x-translation"、音译 ttm:role="x-roman"）
 * - 支持普通 LRC 与增强逐字 LRC/SPL（[mm:ss.xx] 与 <mm:ss.xxx>）
 * - 支持官方 PlaybackExtensionPoint.LyricsLine 直接转换
 */
object LyricsParser {

    private val LRC_TAG_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val WORD_TAG_REGEX = Regex("""<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>""")

    fun fromWorkshopLines(lines: List<PlaybackExtensionPoint.LyricsLine>): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        return lines.mapNotNull { line ->
            val main = line.pureMainText.trim()
            if (main.isEmpty() && line.lyricsCells.isEmpty()) return@mapNotNull null
            val words = line.lyricsCells.map { cell ->
                LyricWord(cell.startTime, cell.endTime, cell.text)
            }
            val resolvedText = main.ifEmpty { words.joinToString("") { it.text }.trim() }
            LyricLine(
                startMs = line.startTime.coerceAtLeast(0L),
                endMs = line.endTime.coerceAtLeast(line.startTime),
                text = resolvedText,
                translation = line.pureSubText?.trim()?.takeIf { it.isNotEmpty() },
                transliteration = null,
                words = words
            )
        }.sortedBy { it.startMs }
    }

    fun fromWorkshopLine(line: PlaybackExtensionPoint.LyricsLine?): LyricLine? {
        line ?: return null
        val words = line.lyricsCells.map { LyricWord(it.startTime, it.endTime, it.text) }
        val main = line.pureMainText.trim().ifEmpty { words.joinToString("") { it.text }.trim() }
        if (main.isEmpty()) return null
        return LyricLine(
            startMs = line.startTime.coerceAtLeast(0L),
            endMs = line.endTime.coerceAtLeast(line.startTime),
            text = main,
            translation = line.pureSubText?.trim()?.takeIf { it.isNotEmpty() },
            transliteration = null,
            words = words
        )
    }

    fun parseTtml(ttml: String): List<LyricLine> {
        if (ttml.isBlank()) return emptyList()
        return try {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(ttml)))
            val paragraphs = doc.getElementsByTagNameNS("*", "p")
            val result = ArrayList<LyricLine>(paragraphs.length)

            for (i in 0 until paragraphs.length) {
                val p = paragraphs.item(i) as? Element ?: continue
                val startMs = parseTtmlTime(p.getAttribute("begin")) ?: continue
                val endMs = parseTtmlTime(p.getAttribute("end")) ?: (startMs + 5_000L)

                val mainBuilder = StringBuilder()
                val words = ArrayList<LyricWord>()
                var translation: String? = null
                var transliteration: String? = null

                val children = p.childNodes
                for (j in 0 until children.length) {
                    val child = children.item(j)
                    when (child.nodeType) {
                        Node.TEXT_NODE -> {
                            val txt = child.textContent ?: ""
                            if (txt.isNotEmpty()) mainBuilder.append(txt)
                        }
                        Node.ELEMENT_NODE -> {
                            val el = child as Element
                            if (!el.localName.equals("span", ignoreCase = true)) continue
                            val role = el.getAttributeNS("*", "role")
                                .ifBlank { el.getAttribute("ttm:role") }
                                .trim()
                                .lowercase()
                            val content = el.textContent.orEmpty()
                            when (role) {
                                "x-translation" -> {
                                    val t = content.trim()
                                    if (t.isNotEmpty()) translation = t
                                }
                                "x-roman" -> {
                                    val r = content.trim()
                                    if (r.isNotEmpty()) transliteration = r
                                }
                                "x-bg" -> {
                                    // 背景人声不混入主行文本，保持底栏简洁可读
                                }
                                else -> {
                                    if (content.isNotEmpty()) {
                                        mainBuilder.append(content)
                                        val wStart = parseTtmlTime(el.getAttribute("begin"))
                                        val wEnd = parseTtmlTime(el.getAttribute("end"))
                                        if (wStart != null) {
                                            words.add(
                                                LyricWord(
                                                    startMs = wStart,
                                                    endMs = (wEnd ?: wStart).coerceAtLeast(wStart),
                                                    text = content
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val text = mainBuilder.toString().replace(Regex("\\s+"), " ").trim()
                if (text.isNotEmpty()) {
                    result.add(
                        LyricLine(
                            startMs = startMs,
                            endMs = endMs.coerceAtLeast(startMs),
                            text = text,
                            translation = translation,
                            transliteration = transliteration,
                            words = words
                        )
                    )
                }
            }
            result.sortedBy { it.startMs }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun parseLrc(lrc: String): List<LyricLine> {
        if (lrc.isBlank()) return emptyList()
        data class RawEntry(
            val startMs: Long,
            val explicitEndMs: Long?,
            val text: String,
            val words: List<LyricWord>
        )
        val rawEntries = ArrayList<RawEntry>()

        for (rawLine in lrc.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // 1. 仅提取行首连续出现的 [mm:ss.xxx] 时间戳（不误吞行尾 SPL 结束时间戳）
            val leadingStarts = ArrayList<Long>(2)
            var cursor = 0
            while (cursor < line.length) {
                val m = LRC_TAG_REGEX.matchAt(line, cursor) ?: break
                val ts = parseLrcTimestamp(m)
                if (ts != null) leadingStarts.add(ts)
                cursor = m.range.last + 1
            }
            if (leadingStarts.isEmpty()) continue

            var body = line.substring(cursor).trim()
            if (body.isEmpty()) continue

            // 2. 提取并剥离 SPW SPL 行尾结束时间戳 [mm:ss.xxx]
            var explicitEndMs: Long? = null
            val allBodyBrackets = LRC_TAG_REGEX.findAll(body).toList()
            if (allBodyBrackets.isNotEmpty() && allBodyBrackets.last().range.last == body.lastIndex) {
                explicitEndMs = parseLrcTimestamp(allBodyBrackets.last())
                body = body.substring(0, allBodyBrackets.last().range.first).trimEnd()
            }
            if (body.isEmpty()) continue

            for (ts in leadingStarts) {
                val (plainText, words) = parseEnhancedWords(body, ts)
                if (plainText.isNotEmpty()) {
                    rawEntries.add(RawEntry(ts, explicitEndMs, plainText, words))
                }
            }
        }

        if (rawEntries.isEmpty()) return emptyList()
        rawEntries.sortBy { it.startMs }

        // 3. 合并同时间戳的多行（SPW SPL 规范：首行为原文，次行为翻译，第三行为音译）
        val merged = ArrayList<LyricLine>()
        var i = 0
        while (i < rawEntries.size) {
            val ts = rawEntries[i].startMs
            var j = i + 1
            while (j < rawEntries.size && rawEntries[j].startMs == ts) {
                j++
            }
            val group = rawEntries.subList(i, j)
            // 优先选带逐字或带显式结束时间的作为原文主行，否则取首行
            val primary = group.firstOrNull { it.words.isNotEmpty() || it.explicitEndMs != null } ?: group[0]
            val extras = group.filter { it !== primary && it.text != primary.text }
            val translation = extras.getOrNull(0)?.text
            val transliteration = extras.getOrNull(1)?.text
            val nextTs = if (j < rawEntries.size) rawEntries[j].startMs else ts + 5_000L
            val resolvedEnd = primary.explicitEndMs?.coerceAtLeast(ts) ?: nextTs.coerceAtLeast(ts)
            merged.add(
                LyricLine(
                    startMs = ts,
                    endMs = resolvedEnd,
                    text = primary.text,
                    translation = translation,
                    transliteration = transliteration,
                    words = primary.words
                )
            )
            i = j
        }
        return merged
    }

    /**
     * 查找当前播放位置对应的歌词行。
     * @param positionMs 播放器当前位置（ms）
     * @param offsetMs 单曲/来源偏移（ms），正值表示延后显示（仅在此处应用一次）
     */
    fun findActiveLineIndex(lines: List<LyricLine>, positionMs: Long, offsetMs: Long = 0L): Int {
        if (lines.isEmpty()) return -1
        val effectivePos = positionMs - offsetMs
        if (effectivePos < lines.first().startMs) return -1

        var lo = 0
        var hi = lines.lastIndex
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].startMs <= effectivePos) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun parseEnhancedWords(body: String, lineStartMs: Long): Pair<String, List<LyricWord>> {
        val matches = WORD_TAG_REGEX.findAll(body).toList()
        if (matches.isEmpty()) return body.trim() to emptyList()
        val words = ArrayList<LyricWord>(matches.size + 1)
        val sb = StringBuilder()

        // SPW SPL 逐字规范：首词位于行首 [lineStart] 与第一个 <wordStart> 之间，不能丢弃
        val firstTagStart = matches[0].range.first
        if (firstTagStart > 0) {
            val leadSeg = body.substring(0, firstTagStart)
            val firstTagTs = parseLrcTimestamp(matches[0]) ?: (lineStartMs + 300L)
            if (leadSeg.isNotEmpty()) {
                sb.append(leadSeg)
                words.add(LyricWord(lineStartMs, firstTagTs.coerceAtLeast(lineStartMs), leadSeg))
            }
        }

        for (idx in matches.indices) {
            val m = matches[idx]
            val start = parseLrcTimestamp(m) ?: continue
            val textStart = m.range.last + 1
            val textEnd = if (idx + 1 < matches.size) matches[idx + 1].range.first else body.length
            val seg = body.substring(textStart, textEnd)
            val nextStart = if (idx + 1 < matches.size) parseLrcTimestamp(matches[idx + 1]) ?: start else start + 300L
            if (seg.isNotEmpty()) {
                sb.append(seg)
                words.add(LyricWord(start, nextStart.coerceAtLeast(start), seg))
            }
        }
        return sb.toString().trim() to words
    }

    private fun parseLrcTimestamp(match: MatchResult): Long? {
        val min = match.groupValues[1].toLongOrNull() ?: return null
        val sec = match.groupValues[2].toLongOrNull() ?: return null
        val fracRaw = match.groupValues[3]
        val ms = when (fracRaw.length) {
            0 -> 0L
            1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
            2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
            else -> fracRaw.take(3).toLongOrNull() ?: 0L
        }
        return min * 60_000L + sec * 1_000L + ms
    }

    internal fun parseTtmlTime(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s.endsWith("ms")) {
            return s.removeSuffix("ms").toDoubleOrNull()?.toLong()
        }
        if (s.endsWith("s")) {
            return s.removeSuffix("s").toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }
        val parts = s.split(':')
        return when (parts.size) {
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val sec = parts[1].toDoubleOrNull() ?: return null
                (m * 60_000L) + (sec * 1000.0).toLong()
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val sec = parts[2].toDoubleOrNull() ?: return null
                (h * 3_600_000L) + (m * 60_000L) + (sec * 1000.0).toLong()
            }
            else -> s.toDoubleOrNull()?.let { (it * 1000.0).toLong() }
        }
    }
}
