package com.antigravity.spw.enhanced

import com.antigravity.spw.enhanced.config.PlaybackMemoryConfig
import com.antigravity.spw.enhanced.logger.PluginLogger
import com.antigravity.spw.enhanced.playback.PlaybackMemoryManager
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackMemoryManagerTest {

    @TempDir
    lateinit var tempDir: Path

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
}
