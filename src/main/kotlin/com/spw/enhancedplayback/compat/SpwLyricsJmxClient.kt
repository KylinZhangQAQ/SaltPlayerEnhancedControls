package com.spw.enhancedplayback.compat

import java.lang.management.ManagementFactory
import javax.management.MBeanServer
import javax.management.ObjectName
import javax.management.openmbean.CompositeData

/**
 * 纯 JDK JMX v1 只读客户端，遵循 SPW-Lyrics 公开的 Current Lyrics API v1 契约：
 * ObjectName: dev.gaboron.spw:type=Lyrics,version=1
 * 零类加载器耦合，不反射任何 SPW-Lyrics 内部类，不干扰其歌词加载与缓存流程。
 */
object SpwLyricsJmxClient {
    private val server: MBeanServer = ManagementFactory.getPlatformMBeanServer()
    private val lyricsObjectName: ObjectName = ObjectName("dev.gaboron.spw:type=Lyrics,version=1")

    /**
     * SPW-Lyrics JMX 结构化行类型，与 AMLL 读取的权威 translation/romanization 字段一致。
     * TTML/SPL 仍用于保留逐字与原始时间结构，此投影用于校正辅助轨角色而不按字段内容猜测。
     */
    data class StructuredLine(
        val startMs: Long = 0L,
        val endMs: Long = 0L,
        val text: String = "",
        val translation: String = "",
        val romanization: String = "",
        val background: Boolean = false,
        val agent: String = ""
    )

    data class Snapshot(
        val sessionId: String,
        val revision: Long,
        val trackRevision: Long,
        val trackKey: String,
        val trackId: String,
        val path: String,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val origin: String,
        val source: String,
        val sourceName: String,
        val format: String,
        val ttml: String,
        val spl: String,
        val offsetMs: Long,
        val status: String,
        val updating: Boolean,
        val updatedAtNanos: Long,
        val lines: List<StructuredLine> = emptyList()
    ) {
        val isReady: Boolean get() = status == "ready"
        val isExplicitEmpty: Boolean get() = status == "empty"
        val isFollowingHost: Boolean get() = status == "following_host"
    }

    fun isEndpointActive(): Boolean = try {
        server.isRegistered(lyricsObjectName) &&
            Integer.valueOf(1) == server.getAttribute(lyricsObjectName, "ProtocolVersion") &&
            java.lang.Boolean.TRUE == server.getAttribute(lyricsObjectName, "Active")
    } catch (_: Throwable) {
        false
    }

    fun readSnapshot(): Snapshot? = try {
        if (!server.isRegistered(lyricsObjectName)) return null
        if (Integer.valueOf(1) != server.getAttribute(lyricsObjectName, "ProtocolVersion")) return null
        if (java.lang.Boolean.TRUE != server.getAttribute(lyricsObjectName, "Active")) return null

        val raw = server.getAttribute(lyricsObjectName, "Snapshot") as? CompositeData ?: return null
        val sessionId = raw.readString("sessionId")
        val trackRevision = raw.readLong("trackRevision")
        val trackKey = raw.readString("trackKey")
        if (sessionId.isEmpty() || trackRevision <= 0L || trackKey.isEmpty()) return null
        if (sessionId != server.getAttribute(lyricsObjectName, "SessionId")) return null
        if (java.lang.Boolean.TRUE != server.getAttribute(lyricsObjectName, "Active")) return null

        Snapshot(
            sessionId = sessionId,
            revision = raw.readLong("revision"),
            trackRevision = trackRevision,
            trackKey = trackKey,
            trackId = raw.readString("trackId"),
            path = raw.readString("path"),
            title = raw.readString("title"),
            artist = raw.readString("artist"),
            album = raw.readString("album"),
            durationMs = raw.readLong("durationMs"),
            origin = raw.readString("origin"),
            source = raw.readString("source"),
            sourceName = raw.readString("sourceName"),
            format = raw.readString("format"),
            ttml = raw.readString("ttml"),
            spl = raw.readString("spl"),
            offsetMs = raw.readLong("offsetMs").coerceIn(-600_000L, 600_000L),
            status = raw.readString("status"),
            updating = raw.get("updating") == true,
            updatedAtNanos = raw.readLong("updatedAtNanos"),
            lines = raw.readStructuredLines()
        )
    } catch (_: Throwable) {
        null
    }

    private fun CompositeData.readString(key: String): String =
        if (containsKey(key)) (get(key) as? String).orEmpty() else ""

    private fun CompositeData.readLong(key: String): Long =
        if (containsKey(key)) (get(key) as? Number)?.toLong() ?: 0L else 0L

    private fun CompositeData.readBoolean(key: String): Boolean =
        if (containsKey(key)) get(key) == true else false

    private fun CompositeData.readStructuredLines(): List<StructuredLine> {
        if (!containsKey("lines")) return emptyList()
        val rawLines = when (val value = get("lines")) {
            is Array<*> -> value.asList()
            is Iterable<*> -> value.toList()
            else -> return emptyList()
        }
        return rawLines.mapNotNull { item ->
            val row = item as? CompositeData ?: return@mapNotNull null
            val text = row.readString("text")
            if (text.isBlank()) return@mapNotNull null
            StructuredLine(
                startMs = row.readLong("startMs"),
                endMs = row.readLong("endMs"),
                text = text,
                translation = row.readString("translation"),
                romanization = row.readString("romanization"),
                background = row.readBoolean("background"),
                agent = row.readString("agent")
            )
        }
    }
}
