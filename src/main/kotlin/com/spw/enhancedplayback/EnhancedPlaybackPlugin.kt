@file:OptIn(UnstableSpwWorkshopApi::class)
@file:Suppress("unused")

package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.CompatDetector
import com.spw.enhancedplayback.config.ConfigStore
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.playback.PlaybackMemoryManager
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.spw.enhancedplayback.storage.LegacyDataDirMigrator
import com.spw.enhancedplayback.storage.MigrationStatus
import com.spw.enhancedplayback.ui.MiniPlayerHookManager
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
        val configManager = WorkshopApi.manager.createConfigManager()
        val dataDir: Path = runCatching { configManager.getConfig().getConfigPath().parent }
            .getOrElse { Path.of(pluginContext.pluginPath).resolve("data") }

        // 在首次读取配置、创建日志和加载播放进度之前，优先执行旧数据目录安全迁移
        val migrationReport = LegacyDataDirMigrator.migrateIfNeeded(dataDir)

        val configStore = ConfigStore(configManager)
        if (migrationReport.status == MigrationStatus.MIGRATED_ATOMIC ||
            migrationReport.status == MigrationStatus.MIGRATED_COPIED ||
            migrationReport.status == MigrationStatus.MERGED_BOTH_EXISTED
        ) {
            configStore.reload()
        }

        val logger = PluginLogger(logDir = dataDir.resolve("logs"))
        logger.minLevel = configStore.config.value.logLevel
        logger.info(
            "Plugin",
            "SPW Enhanced Playback 启动中: version=${pluginContext.pluginVersion}, " +
                "spw=${pluginContext.spwVersion}, logFile=${logger.logFilePath.fileName}"
        )
        when (migrationReport.status) {
            MigrationStatus.FAILED_LEGACY_PRESERVED -> logger.error("Migration", migrationReport.toLogSummary())
            MigrationStatus.PARTIAL_CLEANUP_PENDING -> logger.warn("Migration", migrationReport.toLogSummary())
            MigrationStatus.NO_OP_NEW_ONLY, MigrationStatus.INITIALIZED_FRESH -> logger.debug("Migration", migrationReport.toLogSummary())
            else -> logger.info("Migration", migrationReport.toLogSummary())
        }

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
                    "miniLyrics=${updated.miniLyrics.enabled}, " +
                    "seekbarPreview=${updated.miniLyrics.seekbarPreviewEnabled}, " +
                    "karaoke=${updated.miniLyrics.wordByWordHighlight}, " +
                        "bottomInfo=${updated.miniLyrics.bottomInfoMode.value}, " +
                        "anim=${updated.miniLyrics.animationType.value}/${updated.miniLyrics.animationDurationMs}ms, " +
                        "logLevel=${updated.logLevel}"
                )
                lyricsCoordinator.onConfigChanged()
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
