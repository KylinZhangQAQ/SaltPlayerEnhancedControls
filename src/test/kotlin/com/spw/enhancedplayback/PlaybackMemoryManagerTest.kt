package com.spw.enhancedplayback

import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.playback.PlaybackMemoryManager
import com.spw.enhancedplayback.playback.PlaybackMemoryStore
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PlaybackMemoryManagerTest {

    @TempDir
    lateinit var tempDir: Path

    private val json = Json { ignoreUnknownKeys = true }

    private fun readPersistedStore(stateFile: Path): PlaybackMemoryStore {
        assertTrue(Files.exists(stateFile), "Expected persisted state file to exist: $stateFile")
        val raw = Files.readString(stateFile, StandardCharsets.UTF_8)
        return json.decodeFromString<PlaybackMemoryStore>(raw)
    }

    private fun seedSavedPosition(
        stateFile: Path,
        trackId: String = "id-seed",
        path: String = "D:\\Music\\seed.flac",
        title: String = "Seed Song",
        artist: String = "Artist",
        durationMs: Long = 260_000L,
        positionMs: Long = 196_274L,
        clockRef: LongArray = longArrayOf(10_000L)
    ) {
        PluginLogger(tempDir.resolve("logs-seed-${clockRef[0]}")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5) },
                seekExecutor = {},
                clockMs = { clockRef[0] },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged(trackId, path, title, artist, "Album", durationMs)
            mgr.onIsPlayingChanged(true)
            clockRef[0] += 6_000L
            mgr.onPositionUpdated(positionMs)
            mgr.stop()
        }
    }

    @Test
    fun `disabled feature never saves or seeks`() {
        val seeks = mutableListOf<Long>()
        val stateFile = tempDir.resolve("memory.json")
        PluginLogger(tempDir.resolve("logs")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = false) },
                seekExecutor = { seeks.add(it) }
            )
            mgr.start()
            mgr.onTrackChanged("1", "C:\\music\\a.flac", "Song A", "Artist", "Album", 200_000L)
            mgr.onPositionUpdated(45_000L)
            mgr.stop()
        }
        assertTrue(seeks.isEmpty())
        assertFalse(Files.exists(stateFile))
    }

    @Test
    fun `saves on stop and restores once on next startup without 0ms overwrite`() {
        val stateFile = tempDir.resolve("memory.json")
        var now = 10_000L

        // Session 1: play and stop at 62s
        PluginLogger(tempDir.resolve("logs1")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5) },
                seekExecutor = {},
                clockMs = { now },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-1", "D:\\Music\\test.flac", "Test Song", "Singer", "Alb", 240_000L)
            mgr.onIsPlayingChanged(true)
            now += 6_000L
            mgr.onPositionUpdated(62_000L)
            mgr.stop()
        }

        // Session 2: restart, receives 0ms first before track/ready -> must restore 62_000L once!
        val seeks = mutableListOf<Long>()
        PluginLogger(tempDir.resolve("logs2")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, minRestorePositionSeconds = 3) },
                seekExecutor = { seeks.add(it) },
                clockMs = { now },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onPositionUpdated(0L) // startup 0ms must NOT overwrite saved progress
            mgr.onTrackChanged("id-1", "D:\\Music\\test.flac", "Test Song", "Singer", "Alb", 240_000L)
            mgr.onPlayerReady()
            mgr.onPositionUpdated(63_000L)
            mgr.onPlayerReady() // duplicate ready must NOT seek again
        }

        assertEquals(listOf(62_000L), seeks)
    }

    @Test
    fun `skips restore when song ended or near end`() {
        val stateFile = tempDir.resolve("memory.json")
        PluginLogger(tempDir.resolve("logs1")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, restartAfterFinished = true) },
                seekExecutor = {},
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-2", "D:\\Music\\end.flac", "Ending Song", "Singer", "Alb", 180_000L)
            mgr.onPositionUpdated(178_000L) // within 5s of end
            mgr.stop()
        }

        val seeks = mutableListOf<Long>()
        PluginLogger(tempDir.resolve("logs2")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, restartAfterFinished = true) },
                seekExecutor = { seeks.add(it) },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-2", "D:\\Music\\end.flac", "Ending Song", "Singer", "Alb", 180_000L)
            mgr.onPlayerReady()
        }

        assertTrue(seeks.isEmpty())
    }

    @Test
    fun `skips restore when file missing or different song`() {
        val stateFile = tempDir.resolve("memory.json")
        PluginLogger(tempDir.resolve("logs1")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true) },
                seekExecutor = {},
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-3", "D:\\Music\\old.flac", "Old", "A", "Alb", 200_000L)
            mgr.onPositionUpdated(50_000L)
            mgr.stop()
        }

        val seeks = mutableListOf<Long>()
        PluginLogger(tempDir.resolve("logs2")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true) },
                seekExecutor = { seeks.add(it) },
                fileExistsChecker = { false } // file removed!
            )
            mgr.start()
            mgr.onTrackChanged("id-3", "D:\\Music\\old.flac", "Old", "A", "Alb", 200_000L)
            mgr.onPlayerReady()
        }
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun `immediate and repeated 0ms callbacks after restore never overwrite persisted non-zero position`() {
        val stateFile = tempDir.resolve("memory-zero-guard.json")
        val clock = longArrayOf(10_000L)
        seedSavedPosition(stateFile, positionMs = 196_274L, clockRef = clock)

        val seeks = mutableListOf<Long>()
        PluginLogger(tempDir.resolve("logs-guard")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5, minRestorePositionSeconds = 0) },
                seekExecutor = { seeks.add(it) },
                clockMs = { clock[0] },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-seed", "D:\\Music\\seed.flac", "Seed Song", "Artist", "Album", 260_000L)
            // 恢复后立即及跨越多个 5s 保存周期连续收到 0ms 回调
            mgr.onPositionUpdated(0L)
            clock[0] += 6_000L
            mgr.onPositionUpdated(0L)
            clock[0] += 12_000L
            mgr.onPositionUpdated(0L)
            mgr.stop()
        }

        assertEquals(listOf(196_274L), seeks)
        val persisted = readPersistedStore(stateFile)
        assertEquals(196_274L, persisted.lastTrack?.positionMs)
    }

    @Test
    fun `onPlayerReady compensates once idempotently when initial seek was ignored by unready player`() {
        val stateFile = tempDir.resolve("memory-ready-comp.json")
        val clock = longArrayOf(10_000L)
        seedSavedPosition(stateFile, positionMs = 150_000L, clockRef = clock)

        val seeks = mutableListOf<Long>()
        PluginLogger(tempDir.resolve("logs-comp")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5) },
                seekExecutor = { seeks.add(it) },
                clockMs = { clock[0] },
                fileExistsChecker = { true }
            )
            mgr.start()
            // 首次 Seek 在音频引擎未就绪时被忽略，宿主随后报告 0ms
            mgr.onTrackChanged("id-seed", "D:\\Music\\seed.flac", "Seed Song", "Artist", "Album", 260_000L)
            mgr.onPositionUpdated(0L)
            // 播放器就绪后应精确补偿恢复一次
            mgr.onPlayerReady()
            // 再次收到 onPlayerReady() 不得重复 Seek
            mgr.onPlayerReady()
            mgr.stop()
        }

        assertEquals(listOf(150_000L, 150_000L), seeks)
        assertEquals(150_000L, readPersistedStore(stateFile).lastTrack?.positionMs)
    }

    @Test
    fun `exits restore guard on real playback and saves progress, pause, and resume accurately`() {
        val stateFile = tempDir.resolve("memory-play-pause.json")
        val clock = longArrayOf(10_000L)
        seedSavedPosition(stateFile, positionMs = 80_000L, clockRef = clock)

        PluginLogger(tempDir.resolve("logs-play-pause")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5) },
                seekExecutor = {},
                clockMs = { clock[0] },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-seed", "D:\\Music\\seed.flac", "Seed Song", "Artist", "Album", 260_000L)
            // 正常开始播放并推进进度 -> 退出保护期并保存
            mgr.onIsPlayingChanged(true)
            clock[0] += 6_000L
            mgr.onPositionUpdated(86_000L)
            assertEquals(86_000L, readPersistedStore(stateFile).lastTrack?.positionMs)

            // 用户主动暂停 -> 立即保存暂停位置
            clock[0] += 2_000L
            mgr.onPositionUpdated(88_000L)
            mgr.onIsPlayingChanged(false)
            assertEquals(88_000L, readPersistedStore(stateFile).lastTrack?.positionMs)

            // 暂停后恢复播放 -> 继续推进并保存
            mgr.onIsPlayingChanged(true)
            clock[0] += 6_000L
            mgr.onPositionUpdated(94_500L)
            assertEquals(94_500L, readPersistedStore(stateFile).lastTrack?.positionMs)
            mgr.stop()
        }
    }

    @Test
    fun `explicit user seek to 0ms overrides restore guard and persists 0ms even while paused`() {
        val stateFile = tempDir.resolve("memory-seek-zero.json")
        val clock = longArrayOf(10_000L)
        seedSavedPosition(stateFile, positionMs = 120_000L, clockRef = clock)

        PluginLogger(tempDir.resolve("logs-seek-zero")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5) },
                seekExecutor = {},
                clockMs = { clock[0] },
                fileExistsChecker = { true }
            )
            mgr.start()
            mgr.onTrackChanged("id-seed", "D:\\Music\\seed.flac", "Seed Song", "Artist", "Album", 260_000L)
            // 启动恢复后处于暂停保护态，用户主动拖回 0ms -> 必须允许保存 0ms
            mgr.onUserSeek(0L)
            assertEquals(0L, readPersistedStore(stateFile).lastTrack?.positionMs)
            mgr.stop()
        }

        assertEquals(0L, readPersistedStore(stateFile).lastTrack?.positionMs)
    }

    @Test
    fun `track switch and rapid track switches clear old restore guard and never leak old position`() {
        val stateFile = tempDir.resolve("memory-rapid-switch.json")
        val clock = longArrayOf(10_000L)
        seedSavedPosition(stateFile, trackId = "id-1", path = "D:\\Music\\1.flac", title = "Song 1", positionMs = 130_000L, clockRef = clock)

        val seeks = mutableListOf<Long>()
        PluginLogger(tempDir.resolve("logs-rapid")).use { logger ->
            val mgr = PlaybackMemoryManager(
                stateFile = stateFile,
                logger = logger,
                configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5) },
                seekExecutor = { seeks.add(it) },
                clockMs = { clock[0] },
                fileExistsChecker = { true }
            )
            mgr.start()
            // 启动恢复 Song 1（130s），但未播放即快速连续切到 Song 2 -> Song 3
            mgr.onTrackChanged("id-1", "D:\\Music\\1.flac", "Song 1", "Artist", "Album", 260_000L)
            mgr.onTrackChanged("id-2", "D:\\Music\\2.flac", "Song 2", "Artist", "Album", 220_000L)
            mgr.onPositionUpdated(0L)
            mgr.onPlayerReady() // 绝不能把 Song 1 的 130s 补偿 Seek 到 Song 2
            mgr.onTrackChanged("id-3", "D:\\Music\\3.flac", "Song 3", "Artist", "Album", 240_000L)
            mgr.onIsPlayingChanged(true)
            clock[0] += 6_000L
            mgr.onPositionUpdated(15_000L)
            mgr.stop()
        }

        assertEquals(listOf(130_000L), seeks)
        val persisted = readPersistedStore(stateFile)
        assertEquals("Song 3", persisted.lastTrack?.track?.title)
        assertEquals(15_000L, persisted.lastTrack?.positionMs)
    }

    @Test
    fun `multiple restarts without playing and plugin-center auto-restart preserve saved progress`() {
        val stateFile = tempDir.resolve("memory-multi-restart.json")
        val clock = longArrayOf(10_000L)
        seedSavedPosition(stateFile, positionMs = 196_274L, clockRef = clock)

        // 模拟连续 3 次「启动不播放 + 初始化 0ms 回调 + 插件中心更新自动重启 / 直接关闭」
        repeat(3) { cycle ->
            val seeks = mutableListOf<Long>()
            PluginLogger(tempDir.resolve("logs-restart-$cycle")).use { logger ->
                val mgr = PlaybackMemoryManager(
                    stateFile = stateFile,
                    logger = logger,
                    configProvider = { PlaybackMemoryConfig(enabled = true, saveIntervalSeconds = 5, minRestorePositionSeconds = 0) },
                    seekExecutor = { seeks.add(it) },
                    clockMs = { clock[0] },
                    fileExistsChecker = { true }
                )
                mgr.start()
                mgr.onTrackChanged("id-seed", "D:\\Music\\seed.flac", "Seed Song", "Artist", "Album", 260_000L)
                clock[0] += 7_000L
                mgr.onPositionUpdated(0L) // 未点击播放时宿主发出的 0ms
                // 模拟插件更新中心触发 stop() 并自动重启
                mgr.stop()
            }
            assertEquals(listOf(196_274L), seeks, "Cycle $cycle must restore original 196274ms")
            val persisted = readPersistedStore(stateFile)
            assertNotNull(persisted.lastTrack)
            assertEquals(196_274L, persisted.lastTrack.positionMs, "Cycle $cycle must keep 196274ms on disk")
        }
    }
}
