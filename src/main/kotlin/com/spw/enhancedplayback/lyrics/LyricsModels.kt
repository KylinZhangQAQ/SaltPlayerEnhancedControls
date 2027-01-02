package com.spw.enhancedplayback.lyrics

data class LyricWord(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/**
 * Salt Player 宿主日文罗马音引擎返回的单个读音区间。
 * start/end 为原文行的 UTF-16 字符偏移（左闭右开），text 为宿主生成的读音文本。
 */
data class HostNativeRubySpan(
    val start: Int,
    val end: Int,
    val text: String
)

/**
 * 绑定在原文上的宿主原生读音注音集合。
 * 保留宿主返回的原文与区间信息，不与其他来源的罗马音字段混用。
 */
data class HostNativeRuby(
    val sourceText: String,
    val spans: List<HostNativeRubySpan>
)

data class LyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val translation: String? = null,
    val transliteration: String? = null,
    val words: List<LyricWord> = emptyList(),
    // AMLL 对当前原文实际生成的罗马音（只读兼容层附加，不参与上游歌词持久化）。
    val amllGeneratedRomanization: String? = null,
    // AMLL 已准备文档保留的自带/对齐罗马音；与生成注音分开保存，避免丢失数据来源。
    val amllRomanization: String? = null,
    // AMLL 已完成角色分类的译文与标记；仅用于校正上游合并副文本的角色，不删除 raw 字段。
    val amllTranslation: String? = null,
    val amllRolesResolved: Boolean = false,
    // AMLL 大屏实际使用的罗马音投影：含 generated/authored ruby、word-level ruby 与可见行级辅助音译。
    // 生产路径由 AMLL attach 写入；默认仅兼容直接构造旧 AMLL 字段的调用方，不参与宿主/上游回退。
    val amllDisplayedRomanization: String? = amllGeneratedRomanization ?: amllRomanization,
    // Salt Player 宿主原生日文罗马音（只读投影），独立于 AMLL 与上游显式 transliteration 保存。
    val hostNativeRuby: HostNativeRuby? = null
)

enum class LyricsSourceKind {
    SPW_LYRICS_JMX,
    WORKSHOP_API,
    NONE
}

/**
 * 进度条预览当前的罗马音来源。来源由 AMLL 是否启用决定，区别于文本/翻译/逐字来源；
 * 两个来源互斥，不允许在 AMLL 来源下用宿主原生读音补全，也不允许宿主来源读取 AMLL 派生数据。
 */
enum class RomanizationSource {
    AMLL,
    HOST_NATIVE
}

data class ActiveLyricsState(
    val trackKey: String = "",
    val sourceKind: LyricsSourceKind = LyricsSourceKind.NONE,
    val sourceLabel: String = "",
    val currentLine: LyricLine? = null,
    val lineIndex: Int = -1,
    val hasTimeline: Boolean = false,
    val offsetMs: Long = 0L,
    val transliterationContext: TransliterationDisplayContext = TransliterationDisplayContext()
)

/**
 * 当前歌曲完整、只读的歌词时间轴，供与播放位置无关的查询使用（例如进度条时间戳预览）。
 * 原文、翻译、音译（罗马音）已在每个 LyricLine 内通过解析器的显式结构完成关联，
 * 消费方不得再按数组下标把不同时间轴的字段拼在一起。
 */
data class LyricsTimeline(
    val trackKey: String = "",
    val lines: List<LyricLine> = emptyList(),
    val offsetMs: Long = 0L,
    val sourceKind: LyricsSourceKind = LyricsSourceKind.NONE,
    val transliterationContext: TransliterationDisplayContext = TransliterationDisplayContext(),
    val romanizationSource: RomanizationSource =
        if (transliterationContext.amllControlled) RomanizationSource.AMLL else RomanizationSource.HOST_NATIVE
)
