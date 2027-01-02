package com.spw.enhancedplayback.lyrics

import com.spw.enhancedplayback.config.MiniLyricsConfig

/**
 * 音译显示的只读运行态上下文。
 *
 * 插件自己的显示开关保存在 MiniLyricsConfig；AMLL 可用时再叠加其全局显示音译与
 * 日语注音方式。该上下文不参与歌词生成或持久化，只描述当前应由 UI 执行的显示策略。
 */
data class TransliterationDisplayContext(
    val amllControlled: Boolean = false,
    val amllRomanizationEnabled: Boolean = true,
    val amllJapaneseRomanEnabled: Boolean = true,
    val amllJapaneseDocument: Boolean = false
)

/**
 * AMLL 与上游显式音译来源在增强迷你歌词/预览中共享的显示判断。
 *
 * 优先级：插件显示开关与 AMLL 全局「显示音译」共同作为总闸；总闸开启时再应用
 * AMLL 的日语注音方式。总闸关闭只返回“不显示音译”，不修改任何歌词数据。
 * AMLL 是否启用决定进度条预览的罗马音来源。此策略只约束 AMLL/上游辅助音译的显示；
 * 宿主原生来源分支由插件「显示罗马音」与宿主自身注音模式控制，不套用 AMLL 总闸。
 * 详见 SeekbarLyricPreview 的互斥来源分支。
 */
data class TransliterationDisplayPolicy(
    val enabled: Boolean,
    val japaneseRomanEnabled: Boolean,
    val japaneseDocument: Boolean
) {
    /**
     * 日语振假名与罗马音分开：此方法只判断整行音译/拉丁罗马音是否显示。
     * 日语行在「不显示」「仅振假名」模式下隐藏罗马音；振假名由 AMLL 主界面按自身
     * 规则继续显示，插件不伪造、不隐藏原文假名，也不把生成为假名的注音当罗马音。
     */
    fun allowsRomanization(lineText: String): Boolean {
        if (!enabled) return false
        if (japaneseRomanEnabled || !japaneseDocument) return true
        if (lineText.any(::isHangul)) return true
        return !(hasHan(lineText) || lineText.any(::isKana))
    }

    companion object {
        fun resolve(
            cfg: MiniLyricsConfig,
            context: TransliterationDisplayContext = TransliterationDisplayContext()
        ): TransliterationDisplayPolicy {
            val globalEnabled = !context.amllControlled || context.amllRomanizationEnabled
            return TransliterationDisplayPolicy(
                enabled = cfg.showTransliteration && globalEnabled,
                japaneseRomanEnabled = !context.amllControlled || context.amllJapaneseRomanEnabled,
                japaneseDocument = context.amllControlled && context.amllJapaneseDocument
            )
        }
    }
}

/**
 * 增强迷你歌词当前使用的辅助音译来源优先级（宿主原生罗马音仅接入进度条预览，并在预览中优先展示）：
 * AMLL 已生成注音 → AMLL 已准备文档保留的罗马音 → SPW-Lyrics/歌词文件原始音译。
 * 仅选择已有数据，不按内容猜测语言，也不将译文当罗马音。
 */
internal fun LyricLine.preferredRomanization(): String? =
    LyricsParser.sanitizeSecondaryText(amllGeneratedRomanization)
        ?: LyricsParser.sanitizeSecondaryText(amllRomanization)
        ?: LyricsParser.sanitizeSecondaryText(transliteration)

/**
 * AMLL 已完成翻译/罗马音/谐音角色拆分时，以该分类校正宿主合并副文本的显示角色；
 * 普通译文仍保留，被 AMLL 归入罗马音的副文本不再冒充翻译。未取得 AMLL 分类时
 * 始终保留上游 translation，绝不按内容猜测。
 */
internal fun LyricLine.preferredTranslation(): String? {
    val raw = LyricsParser.sanitizeSecondaryText(translation)
    if (!amllRolesResolved) return raw
    LyricsParser.sanitizeSecondaryText(amllTranslation)?.let { return it }
    val hasRomanAux = LyricsParser.sanitizeSecondaryText(amllRomanization) != null ||
        LyricsParser.sanitizeSecondaryText(amllGeneratedRomanization) != null
    return if (hasRomanAux) null else raw
}

private fun isHangul(c: Char): Boolean =
    c in '가'..'힣' || c in '\u1100'..'\u11ff' || c in '\u3130'..'\u318f'

private fun isKana(c: Char): Boolean =
    c in 'ぁ'..'ゖ' || c in 'ァ'..'ヺ' || c in 'ｦ'..'ﾝ'

private fun hasHan(text: String): Boolean = text.codePoints().anyMatch { c ->
    c == '〇'.code || c in 0x3400..0x4dbf || c in 0x4e00..0x9fff ||
        c in 0xf900..0xfaff || c in 0x20000..0x323af
}
