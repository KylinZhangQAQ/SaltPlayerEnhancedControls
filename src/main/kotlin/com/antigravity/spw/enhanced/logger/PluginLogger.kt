package com.antigravity.spw.enhanced.logger

import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class LogLevel(val priority: Int) {
    DEBUG(10),
    INFO(20),
    WARN(30),
    ERROR(40);

    companion object {
        fun parse(raw: String?): LogLevel = when (raw?.trim()?.uppercase()) {
            "DEBUG" -> DEBUG
            "WARN", "WARNING" -> WARN
            "ERROR" -> ERROR
            else -> INFO
        }
    }
}

/**
 * 异步分级日志器：支持日志轮转、高频去重/采样、异常堆栈记录与路径脱敏。
 * 所有磁盘写入在独立后台守护线程完成，绝不阻塞 UI 或音频回调线程。
 */
class PluginLogger(
    private val logDir: Path,
    private val logFileName: String = "enhanced-playback.log",
    private val maxFileBytes: Long = 2L * 1024L * 1024L,
    private val maxBackups: Int = 3
) : AutoCloseable {

    @Volatile
    var minLevel: LogLevel = LogLevel.INFO

    private val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val queue = LinkedBlockingQueue<String>(2048)
    private val running = AtomicBoolean(true)
    private val sampleTimestamps = ConcurrentHashMap<String, Long>()
    private val dedupLastMessage = ConcurrentHashMap<String, String>()

    val logFilePath: Path = logDir.resolve(logFileName)

    private val writerThread = Thread({
        runWriterLoop()
    }, "spw-enhanced-logger").apply {
        isDaemon = true
        start()
    }

    fun debug(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.DEBUG, tag, message, throwable)

    fun info(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.INFO, tag, message, throwable)

    fun warn(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.WARN, tag, message, throwable)

    fun error(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.ERROR, tag, message, throwable)

    fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null) {
        if (!running.get() || level.priority < minLevel.priority) return
        val timestamp = LocalDateTime.now().format(formatter)
        val line = buildString {
            append(timestamp)
            append(" [")
            append(level.name)
            append("] [")
            append(tag)
            append("] ")
            append(message)
            if (throwable != null) {
                append('\n')
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                append(sw.toString().trimEnd())
            }
            append('\n')
        }
        // 队列满时丢弃最旧的非关键日志，防止反压阻塞播放线程
        if (!queue.offer(line)) {
            queue.poll()
            queue.offer(line)
        }
    }

    /**
     * 对高频事件（如歌词行变化、进度采样）按 key 去重并限频，避免磁盘高频写入。
     */
    fun logSampled(
        sampleKey: String,
        minIntervalMs: Long,
        level: LogLevel,
        tag: String,
        message: String
    ) {
        if (!running.get() || level.priority < minLevel.priority) return
        val now = System.currentTimeMillis()
        val prevMsg = dedupLastMessage[sampleKey]
        val prevTime = sampleTimestamps[sampleKey] ?: 0L
        if (prevMsg == message && now - prevTime < minIntervalMs) {
            return
        }
        if (now - prevTime < minIntervalMs && level == LogLevel.DEBUG) {
            return
        }
        dedupLastMessage[sampleKey] = message
        sampleTimestamps[sampleKey] = now
        log(level, tag, message)
    }

    fun flush(timeoutMs: Long = 1000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (queue.isNotEmpty() && System.currentTimeMillis() < deadline && writerThread.isAlive) {
            Thread.sleep(10L)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        writerThread.interrupt()
        try {
            writerThread.join(1500L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        drainRemaining()
    }

    private fun runWriterLoop() {
        try {
            Files.createDirectories(logDir)
        } catch (_: Throwable) {
            return
        }
        val batch = ArrayList<String>(64)
        while (running.get() || queue.isNotEmpty()) {
            try {
                val first = queue.poll(500L, TimeUnit.MILLISECONDS) ?: continue
                batch.add(first)
                queue.drainTo(batch, 63)
                writeBatch(batch)
                batch.clear()
            } catch (_: InterruptedException) {
                if (!running.get()) break
            } catch (_: Throwable) {
                batch.clear()
            }
        }
        drainRemaining()
    }

    private fun drainRemaining() {
        val batch = ArrayList<String>()
        queue.drainTo(batch)
        if (batch.isNotEmpty()) {
            runCatching { writeBatch(batch) }
        }
    }

    private fun writeBatch(lines: List<String>) {
        Files.createDirectories(logDir)
        var currentSize = if (Files.exists(logFilePath)) {
            runCatching { Files.size(logFilePath) }.getOrDefault(0L)
        } else {
            0L
        }
        val chunk = StringBuilder()
        for (line in lines) {
            val lineBytes = line.toByteArray(StandardCharsets.UTF_8).size.toLong()
            if (currentSize + chunk.length + lineBytes > maxFileBytes && (currentSize > 0L || chunk.isNotEmpty())) {
                if (chunk.isNotEmpty()) {
                    appendPayload(chunk.toString())
                    chunk.setLength(0)
                }
                rotateFiles()
                currentSize = 0L
            }
            chunk.append(line)
        }
        if (chunk.isNotEmpty()) {
            appendPayload(chunk.toString())
        }
    }

    private fun appendPayload(payload: String) {
        Files.writeString(
            logFilePath,
            payload,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
            StandardOpenOption.WRITE
        )
    }

    private fun rotateFiles() {
        if (!Files.exists(logFilePath)) return
        for (index in maxBackups downTo 1) {
            val target = logDir.resolve("$logFileName.$index")
            val source = if (index == 1) logFilePath else logDir.resolve("$logFileName.${index - 1}")
            if (Files.exists(source)) {
                runCatching {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    companion object {
        /**
         * 隐私脱敏：不记录用户完整音乐文件路径，仅保留扩展名与路径短哈希。
         */
        fun sanitizePath(path: String?): String {
            if (path.isNullOrBlank()) return "<none>"
            val ext = path.substringAfterLast('.', "").take(8).lowercase()
            val hash = sha256Short(path.trim().lowercase())
            return if (ext.isNotEmpty()) "file#$hash.$ext" else "file#$hash"
        }

        fun sha256Short(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            return digest.take(6).joinToString("") { "%02x".format(it) }
        }
    }
}
