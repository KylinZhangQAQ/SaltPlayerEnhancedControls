package com.antigravity.spw.enhanced

import com.antigravity.spw.enhanced.logger.LogLevel
import com.antigravity.spw.enhanced.logger.PluginLogger
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginLoggerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `filters by level, rotates files, and sanitizes paths`() {
        val logDir = tempDir.resolve("logs")
        PluginLogger(logDir = logDir, maxFileBytes = 256L, maxBackups = 2).use { logger ->
            logger.minLevel = LogLevel.INFO
            logger.debug("Test", "SHOULD_NOT_APPEAR")
            repeat(12) { idx ->
                logger.info("Test", "Message #$idx payload_padding_0123456789abcdef")
            }
            logger.flush()
        }

        val current = Files.readString(logDir.resolve("enhanced-playback.log"))
        assertFalse(current.contains("SHOULD_NOT_APPEAR"))
        assertTrue(Files.exists(logDir.resolve("enhanced-playback.log.1")))

        val sanitized = PluginLogger.sanitizePath("C:\\Users\\SecretUser\\Music\\PrivateSong.flac")
        assertFalse(sanitized.contains("SecretUser"))
        assertFalse(sanitized.contains("PrivateSong"))
        assertTrue(sanitized.startsWith("file#") && sanitized.endsWith(".flac"))
    }
}
