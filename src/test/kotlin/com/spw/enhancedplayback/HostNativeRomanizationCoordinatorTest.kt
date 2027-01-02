package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.AmllDisplayState
import com.spw.enhancedplayback.compat.AmllLyricAnnotation
import com.spw.enhancedplayback.compat.AmllPreparedLine
import com.spw.enhancedplayback.compat.AmllPreparedLyrics
import com.spw.enhancedplayback.compat.HostNativeLyricLine
import com.spw.enhancedplayback.compat.HostNativeRomanizationSnapshot
import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.lyrics.RomanizationSource
import com.spw.enhancedplayback.lyrics.flattenHostNativeRuby
import com.spw.enhancedplayback.lyrics.resolveSeekbarLyricPreview
import com.spw.enhancedplayback.playback.PlaybackMemoryManager
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.spw.enhancedplayback.playback.TrackInfo
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.InvocationTargetException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

class HostNativeRomanizationCoordinatorTest {
    private val cfg = MiniLyricsConfig(
        enabled = true, showTranslation = true, showTransliteration = true, wordByWordHighlight = true
    )

    private fun hostSpans(text: String): List<HostNativeRubySpan> = when (text) {
        "今日は晴れです" -> listOf(
            HostNativeRubySpan(0, 2, "kyou"), HostNativeRubySpan(2, 3, "wa"),
            HostNativeRubySpan(3, 5, "hare"), HostNativeRubySpan(5, 7, "desu")
        )
        "ありがとう" -> listOf(HostNativeRubySpan(0, 5, "arigatou"))
        "君の名前を呼ぶ声が聞こえる" -> listOf(
            HostNativeRubySpan(0, 1, "kimi"), HostNativeRubySpan(1, 2, "no"),
            HostNativeRubySpan(2, 4, "namae"), HostNativeRubySpan(4, 5, "o"),
            HostNativeRubySpan(5, 7, "yobu"), HostNativeRubySpan(7, 8, "koe"),
            HostNativeRubySpan(8, 9, "ga"), HostNativeRubySpan(9, 13, "kikoeru")
        )
        "コーヒーを飲む" -> listOf(
            HostNativeRubySpan(0, 4, "kōhī"), HostNativeRubySpan(4, 5, "o"),
            HostNativeRubySpan(5, 7, "nomu")
        )
        else -> emptyList()
    }

    private fun hostLine(startMs: Long, text: String, endMs: Long = startMs + 5_000L) =
        HostNativeLyricLine(startMs, endMs, text, hostSpans(text))

    private fun snapshot(mode: String, vararg textsAt: Pair<Long, String>) =
        HostNativeRomanizationSnapshot(mode, textsAt.map { hostLine(it.first, it.second) })

    private fun jmx(
        revision: Long = 1L,
        firstOriginal: String = "今日は晴れです",
        firstTranslation: String = "今天是晴天",
        secondOriginal: String = "ありがとう",
        secondTranslation: String = "谢谢"
    ) = SpwLyricsJmxClient.Snapshot(
        sessionId = "s1", revision = revision, trackRevision = revision, trackKey = "t1", trackId = "t1",
        path = "", title = "", artist = "", album = "", durationMs = 200_000L,
        origin = "plugin", source = "QQ音乐", sourceName = "QQ音乐", format = "spl", ttml = "",
        spl = "[00:10.000]$firstOriginal\n[00:10.000]$firstTranslation\n" +
            "[00:20.000]$secondOriginal\n[00:20.000]$secondTranslation",
        offsetMs = 0L, status = "ready", updating = false, updatedAtNanos = revision
    )

    @Test
    fun `coordinator follows host romanization mode changes live and preview toggles without mutating timeline`(
        @TempDir tempDir: Path
    ) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"), logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) }, seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memory)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>
        var hostSnapshot: HostNativeRomanizationSnapshot? = snapshot("On", 10_000L to "今日は晴れです", 20_000L to "ありがとう")
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub, logger = logger,
            configProvider = { cfg },
            jmxReader = { jmx() },
            hostNativeRomanizationProvider = { hostSnapshot }
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            val first = timeline.lines.first { it.startMs == 10_000L }
            val second = timeline.lines.first { it.startMs == 20_000L }
            assertEquals("kyouwaharedesu", flattenHostNativeRuby(first.hostNativeRuby))
            assertEquals("arigatou", flattenHostNativeRuby(second.hostNativeRuby))
            var preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(
                listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"),
                preview.rows.map { it.text }
            )
            assertEquals(1, preview.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })

            // 宿主切换注音设置（On → Off）：下一同步周期宿主原生行必须被清空并隐藏。
            hostSnapshot = snapshot("Off")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertNull(timeline.lines.first { it.startMs == 10_000L }.hostNativeRuby)
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天"), preview.rows.map { it.text })
            assertFalse(preview.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })

            // 宿主重新开启罗马音：恢复展示。
            hostSnapshot = snapshot("On", 10_000L to "今日は晴れです", 20_000L to "ありがとう")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(
                listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"),
                preview.rows.map { it.text }
            )

            // 插件“显示罗马音”关闭时只在展示层过滤，不改写时间轴里的宿主注音数据。
            val before = timeline
            val hidden = resolveSeekbarLyricPreview(timeline, 11_000L, cfg.copy(showTransliteration = false))
            assertEquals(listOf("今日は晴れです", "今天是晴天"), hidden.rows.map { it.text })
            assertEquals(before, coordinator.previewTimeline.value)
            assertTrue(before.lines.first { it.startMs == 10_000L }.hostNativeRuby != null)

            // 宿主 Automatic 模式（日语自动判定）同样透传；不把 Off 误当 Automatic。
            hostSnapshot = snapshot("Automatic", 10_000L to "今日は晴れです")
            coordinator.tick()
            assertTrue(
                resolveSeekbarLyricPreview(coordinator.previewTimeline.value, 11_000L, cfg)
                    .rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION && it.text == "kyouwaharedesu" }
            )

            // 宿主 Automatic 对非日文/无读音结果可能返回 0 行：这是合法的无原生注音，应清空并保留纯原文。
            hostSnapshot = HostNativeRomanizationSnapshot("Automatic", emptyList())
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertTrue(timeline.lines.all { it.hostNativeRuby == null })
            val noNative = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天"), noNative.rows.map { it.text })
            assertFalse(noNative.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }

    @Test
    fun `coordinator refreshes host native ruby on lyric reapply and clears it on track switch`(
        @TempDir tempDir: Path
    ) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"), logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) }, seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memory)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>
        var rawSnapshot: SpwLyricsJmxClient.Snapshot? = jmx(1)
        var hostSnapshot: HostNativeRomanizationSnapshot? =
            snapshot("On", 10_000L to "今日は晴れです", 20_000L to "ありがとう")
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub, logger = logger,
            configProvider = { cfg },
            jmxReader = { rawSnapshot },
            hostNativeRomanizationProvider = { hostSnapshot }
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            assertEquals("kyouwaharedesu", timeline.lines.first { it.startMs == 10_000L }.hostNativeRuby?.let(::flattenHostNativeRuby))

            // 重新应用歌词：插件原文先变化；宿主仍返回旧文档行时绝不能按旧下标/旧内容复用旧注音。
            rawSnapshot = jmx(
                2,
                firstOriginal = "君の名前を呼ぶ声が聞こえる", firstTranslation = "能听见呼唤你名字的声音",
                secondOriginal = "コーヒーを飲む", secondTranslation = "喝咖啡"
            )
            hostSnapshot = snapshot("On", 10_000L to "今日は晴れです", 20_000L to "ありがとう")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            var first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("君の名前を呼ぶ声が聞こえる", first.text)
            assertNull(first.hostNativeRuby)
            assertTrue(
                resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows
                    .none { it.kind == LyricPreviewRowKind.TRANSLITERATION }
            )

            // 宿主刷新到新歌词文档后，新读音绑定新原文；旧读音不再出现。
            hostSnapshot = snapshot("On", 10_000L to "君の名前を呼ぶ声が聞こえる", 20_000L to "コーヒーを飲む")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("kiminonamaeoyobukoegakikoeru", flattenHostNativeRuby(first.hostNativeRuby))
            assertEquals(
                listOf("君の名前を呼ぶ声が聞こえる", "能听见呼唤你名字的声音", "kiminonamaeoyobukoegakikoeru"),
                resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text }
            )
            assertEquals(
                "kōhīonomu",
                resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.last().text
            )

            // 切歌：立即清空旧时间轴与旧宿主注音；新曲文档到位后只显示新曲读音。
            trackFlow.value = TrackInfo(id = "t2", title = "Next", artist = "Artist", durationMs = 180_000L)
            rawSnapshot = null
            hub.onPositionUpdated(11_000L)
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("id:t2", timeline.trackKey)
            assertTrue(timeline.lines.isEmpty())
            assertFalse(resolveSeekbarLyricPreview(timeline, 11_000L, cfg).hasLyrics)

            rawSnapshot = jmx(3, "ありがとう", "谢谢", "コーヒーを飲む", "喝咖啡").copy(trackId = "t2")
            hostSnapshot = snapshot("On", 10_000L to "ありがとう", 20_000L to "コーヒーを飲む")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            val firstOfNext = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("ありがとう", firstOfNext.text)
            assertEquals("arigatou", flattenHostNativeRuby(firstOfNext.hostNativeRuby))
            assertTrue(timeline.lines.none { it.text == "君の名前を呼ぶ声が聞こえる" })
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }

    @Test
    fun `coordinator keeps AMLL source exclusive while enabled and switches to host only after disable`(
        @TempDir tempDir: Path
    ) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"), logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) }, seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memory)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>
        val original = "今日は晴れです"
        fun amllDoc(globalOn: Boolean) = AmllPreparedLyrics(
            trackKey = "t1|",
            lines = listOf(
                AmllPreparedLine(
                    startMs = 10_000L, endMs = 15_000L, original = original,
                    annotations = listOf(AmllLyricAnnotation(0, original.length, "amll generated", true)),
                    translation = "今天是晴天",
                    romanization = "amll authored"
                )
            ),
            display = AmllDisplayState(
                romanization = globalOn, japaneseShowRoman = true,
                japaneseShowFurigana = false, japaneseDocument = true
            )
        )
        var prepared: AmllPreparedLyrics? = amllDoc(globalOn = true)
        var hostSnapshot: HostNativeRomanizationSnapshot? =
            snapshot("On", 10_000L to original, 20_000L to "ありがとう")
        var amllEnabled = true
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub, logger = logger,
            configProvider = { cfg },
            jmxReader = { jmx() },
            amllPreparedProvider = { prepared },
            hostNativeRomanizationProvider = { hostSnapshot },
            amllEnabledProvider = { amllEnabled }
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            var first = timeline.lines.first { it.startMs == 10_000L }
            // AMLL 来源下只附加 AMLL 派生字段，宿主快照不注入，即使宿主两行都已有完整 ruby。
            assertEquals("amll generated", first.amllGeneratedRomanization)
            assertEquals("amll authored", first.amllRomanization)
            assertNull(first.hostNativeRuby)
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            var preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(
                listOf("今日は晴れです", "今天是晴天", "amll generated"),
                preview.rows.map { it.text }
            )
            assertEquals(1, preview.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })

            // 第二行没有 AMLL 罗马音，不得由宿主原生补位。
            val secondPreview = resolveSeekbarLyricPreview(timeline, 21_000L, cfg)
            assertEquals(listOf("ありがとう", "谢谢"), secondPreview.rows.map { it.text })

            // 宿主关闭注音、AMLL 总开关开启：宿主原生被清空，预览回退到既有 AMLL 同步结果。
            hostSnapshot = snapshot("Off")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("amll generated", first.amllGeneratedRomanization)
            assertEquals("amll authored", first.amllRomanization)
            assertNull(first.hostNativeRuby)
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天", "amll generated"), preview.rows.map { it.text })
            assertEquals(1, preview.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
            assertEquals(listOf("ありがとう", "谢谢"), resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text })

            // AMLL 总开关关闭但 AMLL 仍启用：AMLL 字段保留但不显示；宿主即使开启也不得补位。
            prepared = amllDoc(globalOn = false)
            hostSnapshot = snapshot("On", 10_000L to original, 20_000L to "ありがとう")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("amll generated", first.amllGeneratedRomanization)
            assertEquals("amll authored", first.amllRomanization)
            assertNull(first.hostNativeRuby)
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天"), preview.rows.map { it.text })
            assertEquals(listOf("ありがとう", "谢谢"), resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text })

            // 重新开启 AMLL 总闸：AMLL 自己恢复，宿主原生字段仍未注入。
            prepared = amllDoc(globalOn = true)
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals("amll generated", first.amllGeneratedRomanization)
            assertEquals("amll authored", first.amllRomanization)
            assertNull(first.hostNativeRuby)
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天", "amll generated"), preview.rows.map { it.text })
            assertEquals(1, preview.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
            assertEquals(listOf("ありがとう", "谢谢"), resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text })

            // AMLL 运行时关闭：同一首歌曲立即切回宿主来源，旧 AMLL 派生字段全部清除。
            amllEnabled = false
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals(RomanizationSource.HOST_NATIVE, timeline.romanizationSource)
            assertNull(first.amllGeneratedRomanization)
            assertNull(first.amllRomanization)
            assertFalse(first.amllRolesResolved)
            assertEquals("kyouwaharedesu", flattenHostNativeRuby(first.hostNativeRuby))
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"), preview.rows.map { it.text })
            assertEquals(1, preview.rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
            assertEquals(
                listOf("ありがとう", "谢谢", "arigatou"),
                resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text }
            )

            // AMLL 关闭且宿主关闭：不显示任何自动罗马音，原文/翻译保留。
            hostSnapshot = snapshot("Off")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            preview = resolveSeekbarLyricPreview(timeline, 11_000L, cfg)
            assertEquals(listOf("今日は晴れです", "今天是晴天"), preview.rows.map { it.text })
            assertTrue(preview.rows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })

            // AMLL 重新开启（宿主仍 On）：AMLL 自己的读音立即恢复，宿主字段保持空。
            hostSnapshot = snapshot("On", 10_000L to original, 20_000L to "ありがとう")
            amllEnabled = true
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertEquals("amll generated", first.amllGeneratedRomanization)
            assertNull(first.hostNativeRuby)
            assertEquals(
                listOf("今日は晴れです", "今天是晴天", "amll generated"),
                resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text }
            )
            assertEquals(listOf("ありがとう", "谢谢"), resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text })

            // AMLL 启用但当前曲目尚未准备/自动识别无结果：保持 AMLL 来源且完全无罗马音，即使宿主 On。
            prepared = null
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            first = timeline.lines.first { it.startMs == 10_000L }
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertTrue(timeline.transliterationContext.amllControlled)
            assertNull(first.amllGeneratedRomanization)
            assertNull(first.amllRomanization)
            assertNull(first.hostNativeRuby)
            assertEquals(
                listOf("今日は晴れです", "今天是晴天"),
                resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text }
            )
            assertEquals(listOf("ありがとう", "谢谢"), resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text })
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }

    @Test
    fun `host native read failure warns once without leaking host message while AMLL source is disabled`(
        @TempDir tempDir: Path
    ) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"), logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) }, seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memory)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>
        val original = "今日は晴れです"
        val prepared = AmllPreparedLyrics(
            trackKey = "t1|",
            lines = listOf(
                AmllPreparedLine(
                    startMs = 10_000L, endMs = 15_000L, original = original,
                    annotations = listOf(AmllLyricAnnotation(0, original.length, "amll generated", true)),
                    translation = "今天是晴天"
                )
            ),
            display = AmllDisplayState(
                romanization = true, japaneseShowRoman = true,
                japaneseShowFurigana = false, japaneseDocument = true
            )
        )
        var fail = true
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub, logger = logger,
            configProvider = { cfg },
            jmxReader = { jmx() },
            amllPreparedProvider = { prepared },
            amllEnabledProvider = { false },
            hostNativeRomanizationProvider = {
                if (fail) {
                    throw InvocationTargetException(IllegalStateException("sensitive host message"))
                }
                snapshot("On", 10_000L to original)
            }
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)
            coordinator.tick()
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            assertNull(timeline.lines.first { it.startMs == 10_000L }.hostNativeRuby)
            assertNull(timeline.lines.first { it.startMs == 10_000L }.amllGeneratedRomanization)
            assertEquals(
                listOf("今日は晴れです", "今天是晴天"),
                resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text }
            )

            fail = false
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals(
                listOf("今日は晴れです", "今天是晴天", "kyouwaharedesu"),
                resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text }
            )

            logger.flush()
            var logText = if (Files.exists(logger.logFilePath)) {
                Files.readString(logger.logFilePath, StandardCharsets.UTF_8)
            } else {
                ""
            }
            val logDeadline = System.nanoTime() + 2_000_000_000L
            while (!logText.contains("宿主原生罗马音只读兼容不可用，保留 AMLL/上游歌词数据:") &&
                System.nanoTime() < logDeadline
            ) {
                Thread.sleep(10L)
                logger.flush()
                if (Files.exists(logger.logFilePath)) {
                    logText = Files.readString(logger.logFilePath, StandardCharsets.UTF_8)
                }
            }
            assertEquals(
                1,
                logText.split("宿主原生罗马音只读兼容不可用，保留 AMLL/上游歌词数据:").size - 1
            )
            assertTrue(logText.contains("宿主方法执行异常: java.lang.IllegalStateException"))
            assertFalse(logText.contains("sensitive host message"))
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }
}
