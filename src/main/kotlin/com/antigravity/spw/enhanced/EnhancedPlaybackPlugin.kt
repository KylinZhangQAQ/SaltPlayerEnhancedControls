@file:OptIn(UnstableSpwWorkshopApi::class)
@file:Suppress("unused")

package com.antigravity.spw.enhanced

import com.antigravity.spw.enhanced.compat.CompatDetector
import com.antigravity.spw.enhanced.config.ConfigStore
import com.antigravity.spw.enhanced.logger.PluginLogger
import com.antigravity.spw.enhanced.lyrics.MiniLyricsCoordinator
import com.antigravity.spw.enhanced.playback.PlaybackMemoryManager
import com.antigravity.spw.enhanced.playback.PlaybackStateHub
import com.antigravity.spw.enhanced.ui.MiniPlayerHookManager
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * SPW Enhanced Playback 主插件入口。
 * 统一管理配置、日志、播放进度记忆、底栏滚动标题、底栏迷你歌词及多插件兼容性。
 */
class EnhancedPlaybackPlugin(
    pluginContext: PluginContext
) : SpwPlugin(pluginContext) {

    class RuntimeSession(
        val configStore: ConfigStore,
        val logger: PluginLogger,
        val memoryManager: PlaybackMemoryManager,
        val playbackHub: PlaybackStateHub,
        val lyricsCoordinator: MiniLyricsCoordinator,
        val hookManager: MiniPlayerHookManager,
        val scope: CoroutineScope
    ) : AutoCloseable {
        override fun close() {
            runCatching { scope.cancel() }
            runCatching { hookManager.close() }
            runCatching { lyricsCoordinator.close() }
            runCatching { playbackHub.close() }
            runCatching { configStore.close() }
            runCatching { logger.info("Plugin", "SPW Enhanced Playback 已停止并完成资源清理。") }
            runCatching { logger.close() }
        }
    }

    override fun start() {
        val configStore = ConfigStore()
        val dataDir: Path = runCatching { configStore.dataDir }
            .getOrElse { Path.of(pluginContext.pluginPath).resolve("data") }

        val logger = PluginLogger(logDir = dataDir.resolve("logs"))
        logger.minLevel = configStore.config.value.logLevel
        logger.info(
            "Plugin",
            "SPW Enhanced Playback 启动中: version=${pluginContext.pluginVersion}, " +
                "spw=${pluginContext.spwVersion}, logFile=${logger.logFilePath.fileName}"
        )

        CompatDetector.inspect(pluginContext, logger)

        val memoryManager = PlaybackMemoryManager(
            stateFile = dataDir.resolve("playback_memory.json"),
            logger = logger,
            configProvider = { configStore.config.value.playbackMemory },
            seekExecutor = { targetMs -> WorkshopApi.playback.seekTo(targetMs) }
        )

        val playbackHub = PlaybackStateHub(
            logger = logger,
            memoryManager = memoryManager
        )

        val lyricsCoordinator = MiniLyricsCoordinator(
            playbackHub = playbackHub,
            logger = logger,
            configProvider = { configStore.config.value.miniLyrics }
        )

        val hookManager = MiniPlayerHookManager(
            configStore = configStore,
            playbackHub = playbackHub,
            lyricsCoordinator = lyricsCoordinator,
            logger = logger
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            configStore.config.drop(1).collect { updated ->
                logger.minLevel = updated.logLevel
                logger.info(
                    "Config",
                    "配置已更新: memory=${updated.playbackMemory.enabled}, " +
                        "scroll=${updated.scrollingTitle.enabled}, " +
                        "miniLyrics=${updated.miniLyrics.enabled}, logLevel=${updated.logLevel}"
                )
                hookManager.onConfigChanged()
            }
        }

        val session = RuntimeSession(
            configStore = configStore,
            logger = logger,
            memoryManager = memoryManager,
            playbackHub = playbackHub,
            lyricsCoordinator = lyricsCoordinator,
            hookManager = hookManager,
            scope = scope
        )

        val previous = activeSessionRef.getAndSet(session)
        previous?.close()

        playbackHub.start()
        lyricsCoordinator.start()
        hookManager.start()
        logger.info("Plugin", "SPW Enhanced Playback 启动完成。")
    }

    override fun stop() {
        activeSessionRef.getAndSet(null)?.close()
    }

    override fun delete() {
        activeSessionRef.getAndSet(null)?.close()
    }

    companion object {
        private val activeSessionRef = AtomicReference<RuntimeSession?>(null)

        fun activeRuntime(): RuntimeSession? = activeSessionRef.get()
    }
}
