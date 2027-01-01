@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.enhancedplayback.config

import com.spw.enhancedplayback.logger.LogLevel
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.config.ConfigHelper
import com.xuncorp.spw.workshop.api.config.ConfigManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.file.Path
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt

class ConfigStore(
    private val configManager: ConfigManager = WorkshopApi.manager.createConfigManager()
) : AutoCloseable {

    private val helper: ConfigHelper = configManager.getConfig()
    private val _config: MutableStateFlow<PluginConfig>
    val config: StateFlow<PluginConfig>

    val dataDir: Path
        get() = helper.getConfigPath().parent

    private val changeListener = Consumer<ConfigHelper> { updated ->
        runCatching { updated.reload() }
        _config.value = readSnapshot(updated)
    }

    init {
        migrateLegacyFloatConfigs(helper)
        _config = MutableStateFlow(readSnapshot(helper))
        config = _config.asStateFlow()
        configManager.addConfigChangeListener(changeListener)
    }

    fun reload(): PluginConfig {
        runCatching { helper.reload() }
        val snap = readSnapshot(helper)
        _config.value = snap
        return snap
    }

    override fun close() {
        runCatching { configManager.removeConfigChangeListener(changeListener) }
    }

    companion object {
        private val INTEGER_OPTION_MAP: Map<String, List<Int>> = mapOf(
            "playback_memory.save_interval_seconds" to listOf(2, 3, 5, 10, 15, 30),
            "playback_memory.min_restore_position_seconds" to listOf(0, 3, 5, 10, 15, 30),
            "scrolling_title.speed_dp_per_sec" to listOf(15, 24, 30, 40, 55, 70),
            "scrolling_title.start_pause_ms" to listOf(500, 800, 1000, 1200, 1500, 2000, 3000),
            "scrolling_title.end_pause_ms" to listOf(500, 800, 1000, 1200, 1500, 2000, 3000),
            "mini_lyrics.scroll_speed_dp_per_sec" to listOf(18, 26, 34, 45, 60, 75),
            "mini_lyrics.start_pause_ms" to listOf(400, 600, 800, 1000, 1500, 2000, 3000),
            "mini_lyrics.end_pause_ms" to listOf(400, 600, 800, 1000, 1500, 2000, 3000),
            "mini_lyrics.animation_duration_ms" to listOf(160, 220, 260, 340, 450)
        )

        /**
         * 兼容旧版 seekbar 保存的浮点值（如 5.123456 / 1200.000000），自动取整并迁移为整数字符串。
         */
        fun migrateLegacyFloatConfigs(helper: ConfigHelper) {
            var dirty = false
            for ((key, allowed) in INTEGER_OPTION_MAP) {
                val raw = runCatching<Any?> { helper.get<Any>(key, "__MISSING__") }.getOrNull() ?: continue
                if (raw == "__MISSING__") continue
                when (raw) {
                    is Number -> {
                        val snapped = snapToAllowed(raw.toDouble().roundToInt(), allowed)
                        runCatching {
                            helper.set(key, snapped.toString())
                            dirty = true
                        }
                    }
                    is String -> {
                        if (raw.contains('.')) {
                            val parsed = raw.toDoubleOrNull()?.roundToInt() ?: continue
                            val snapped = snapToAllowed(parsed, allowed)
                            runCatching {
                                helper.set(key, snapped.toString())
                                dirty = true
                            }
                        }
                    }
                }
            }
            if (dirty) {
                runCatching { helper.save() }
            }
        }

        private fun snapToAllowed(value: Int, allowed: List<Int>): Int =
            allowed.minByOrNull { abs(it - value) } ?: value

        fun readSnapshot(helper: ConfigHelper): PluginConfig {
            val memory = PlaybackMemoryConfig(
                enabled = helper.getBool("playback_memory.enabled", true),
                autoSave = helper.getBool("playback_memory.auto_save", true),
                saveIntervalSeconds = helper.getInt("playback_memory.save_interval_seconds", 5).coerceIn(2, 30),
                restoreOnStartup = helper.getBool("playback_memory.restore_on_startup", true),
                minRestorePositionSeconds = helper.getInt("playback_memory.min_restore_position_seconds", 3).coerceIn(0, 30),
                restartAfterFinished = helper.getBool("playback_memory.restart_after_finished", true)
            )

            val scroll = ScrollingTitleConfig(
                enabled = helper.getBool("scrolling_title.enabled", true),
                speedDpPerSec = helper.getInt("scrolling_title.speed_dp_per_sec", 30).coerceIn(12, 80).toFloat(),
                startPauseMs = helper.getInt("scrolling_title.start_pause_ms", 1200).coerceIn(200, 4000).toLong(),
                endPauseMs = helper.getInt("scrolling_title.end_pause_ms", 1200).coerceIn(200, 4000).toLong(),
                onlyWhenOverflow = helper.getBool("scrolling_title.only_when_overflow", true)
            )

            val miniLyrics = MiniLyricsConfig(
                enabled = helper.getBool("mini_lyrics.enabled", true),
                seekbarPreviewEnabled = helper.getBool("mini_lyrics.seekbar_preview_enabled", true),
                showTranslation = helper.getBool("mini_lyrics.show_translation", true),
                showTransliteration = helper.getBool("mini_lyrics.show_transliteration", false),
                wordByWordHighlight = helper.getBool("mini_lyrics.word_by_word_highlight", true),
                bottomInfoMode = BottomInfoDisplayMode.parse(
                    helper.getString("mini_lyrics.bottom_info_mode", BottomInfoDisplayMode.TITLE_ARTIST.value)
                ),
                animationType = LyricAnimationType.parse(
                    helper.getString("mini_lyrics.animation_type", LyricAnimationType.FADE.value)
                ),
                animationDurationMs = helper.getInt("mini_lyrics.animation_duration_ms", 260).coerceIn(100, 600),
                scrollSpeedDpPerSec = helper.getInt("mini_lyrics.scroll_speed_dp_per_sec", 34).coerceIn(14, 90).toFloat(),
                startPauseMs = helper.getInt("mini_lyrics.start_pause_ms", 1000).coerceIn(200, 3500).toLong(),
                endPauseMs = helper.getInt("mini_lyrics.end_pause_ms", 1000).coerceIn(200, 3500).toLong(),
                restoreOnHover = helper.getBool("mini_lyrics.restore_on_hover", true),
                fallbackMode = LyricsFallbackMode.parse(
                    helper.getString("mini_lyrics.fallback_mode", "song_and_artist")
                )
            )

            val level = LogLevel.parse(helper.getString("logging.level", "INFO"))
            return PluginConfig(
                playbackMemory = memory,
                scrollingTitle = scroll,
                miniLyrics = miniLyrics,
                logLevel = level
            )
        }

        private fun ConfigHelper.getBool(key: String, defaultValue: Boolean): Boolean =
            runCatching { get(key, defaultValue) }.getOrDefault(defaultValue)

        private fun ConfigHelper.getInt(key: String, defaultValue: Int): Int =
            runCatching {
                val raw: Any = get(key, defaultValue.toString())
                when (raw) {
                    is Int -> raw
                    is Number -> raw.toDouble().roundToInt()
                    is String -> raw.trim().toIntOrNull() ?: raw.trim().toDoubleOrNull()?.roundToInt() ?: defaultValue
                    else -> defaultValue
                }
            }.getOrDefault(defaultValue)

        private fun ConfigHelper.getString(key: String, defaultValue: String): String =
            runCatching { get(key, defaultValue) }.getOrDefault(defaultValue)
    }
}
