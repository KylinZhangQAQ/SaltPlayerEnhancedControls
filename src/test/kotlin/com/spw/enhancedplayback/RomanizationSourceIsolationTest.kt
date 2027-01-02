package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.AmllDisplayState
import com.spw.enhancedplayback.compat.AmllLyricAnnotation
import com.spw.enhancedplayback.compat.AmllPreparedLine
import com.spw.enhancedplayback.compat.AmllPreparedLyrics
import com.spw.enhancedplayback.compat.HostNativeLyricLine
import com.spw.enhancedplayback.compat.HostNativeRomanizationSnapshot
import com.spw.enhancedplayback.compat.SpwLyricsJmxClient
import com.spw.enhancedplayback.compat.resolveAmllEnabledState
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.config.PlaybackMemoryConfig
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricPreviewRowKind
import com.spw.enhancedplayback.lyrics.LyricsTimeline
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.lyrics.RomanizationSource
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext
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
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * A-H 专项来源隔离矩阵：来源先于优先级，AMLL 开启时绝不使用宿主 fallback，关闭时清除 AMLL 派生数据。
 */
class RomanizationSourceIsolationTest {
    private val cfg = MiniLyricsConfig(
        enabled = true, showTranslation = true, showTransliteration = true, wordByWordHighlight = true
    )
    private val original = "今日は晴れです"
    private val amllOn = TransliterationDisplayContext(
        amllControlled = true,
        amllRomanizationEnabled = true,
        amllJapaneseRomanEnabled = true,
        amllJapaneseDocument = true
    )

    private fun hostRuby(text: String, reading: String) =
        HostNativeRuby(text, listOf(HostNativeRubySpan(0, text.length, reading)))

    private fun preview(line: LyricLine, source: RomanizationSource, context: TransliterationDisplayContext) =
        resolveSeekbarLyricPreview(
            LyricsTimeline(lines = listOf(line), transliterationContext = context, romanizationSource = source),
            1_500L,
            cfg
        )

    @Test
    fun `scenarios A to D preview sources are mutually exclusive with host presence and gates`() {
        val all = LyricLine(
            1_000L, 3_000L, original,
            translation = "今天是晴天",
            transliteration = "upstream raw",
            amllGeneratedRomanization = "amll generated",
            amllRomanization = "amll authored",
            hostNativeRuby = hostRuby(original, "host native")
        )

        // A/B：AMLL 来源只读 AMLL 大屏显示投影（generated/authored 已由投影选定）；宿主 On/Off 与 AMLL 总闸共同影响结果。
        assertEquals("amll generated", preview(all, RomanizationSource.AMLL, amllOn).rows.last().text)
        assertEquals("amll generated", preview(all.copy(hostNativeRuby = null), RomanizationSource.AMLL, amllOn).rows.last().text)
        assertEquals(
            "amll authored",
            preview(
                all.copy(amllGeneratedRomanization = null, amllDisplayedRomanization = "amll authored"),
                RomanizationSource.AMLL,
                amllOn
            ).rows.last().text
        )
        val noAmll = all.copy(
            amllGeneratedRomanization = null,
            amllRomanization = null,
            amllDisplayedRomanization = null
        )
        val noAmllRows = preview(noAmll, RomanizationSource.AMLL, amllOn).rows
        assertEquals(listOf(original, "今天是晴天"), noAmllRows.map { it.text })
        assertTrue(noAmllRows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        val globalOff = amllOn.copy(amllRomanizationEnabled = false)
        assertEquals(listOf(original, "今天是晴天"), preview(all, RomanizationSource.AMLL, globalOff).rows.map { it.text })

        // C/D：宿主来源只取 hostNativeRuby，绝不读取 AMLL/上游 transliteration。
        assertEquals("host native", preview(all, RomanizationSource.HOST_NATIVE, TransliterationDisplayContext()).rows.last().text)
        val hostMissing = all.copy(hostNativeRuby = null)
        val hostMissingRows = preview(hostMissing, RomanizationSource.HOST_NATIVE, TransliterationDisplayContext()).rows
        assertEquals(listOf(original, "今天是晴天"), hostMissingRows.map { it.text })
        assertTrue(hostMissingRows.none { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        val hiddenByPlugin = preview(all, RomanizationSource.HOST_NATIVE, TransliterationDisplayContext())
        assertEquals(
            listOf(original, "今天是晴天"),
            resolveSeekbarLyricPreview(
                LyricsTimeline(
                    lines = listOf(all),
                    transliterationContext = TransliterationDisplayContext(),
                    romanizationSource = RomanizationSource.HOST_NATIVE
                ),
                1_500L,
                cfg.copy(showTransliteration = false)
            ).rows.map { it.text }
        )
        assertEquals(1, preview(all, RomanizationSource.AMLL, amllOn).rows.count { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        assertTrue(hiddenByPlugin.rows.any { it.kind == LyricPreviewRowKind.TRANSLITERATION })
        // 原始字段永远保持独立，不被任一路径改写。
        assertEquals("amll generated", all.amllGeneratedRomanization)
        assertEquals("amll authored", all.amllRomanization)
        assertEquals("upstream raw", all.transliteration)
        assertEquals("host native", flattenHostNativeRuby(all.hostNativeRuby))
    }

    @Test
    fun `scenarios E to H coordinator switches live per line without host fallback or stale AMLL track`(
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

        fun raw(trackId: String, first: String = original, roman: String = "新音译", revision: Long = 1) =
            SpwLyricsJmxClient.Snapshot(
            sessionId = "s1", revision = revision, trackRevision = revision, trackKey = trackId, trackId = trackId,
            path = "", title = "", artist = "", album = "", durationMs = 200_000L,
            origin = "plugin", source = "QQ", sourceName = "QQ音乐", format = "spl", ttml = "",
            spl = "[00:10.000]$first\n[00:10.000]今天翻译\n[00:20.000]第二句原文\n[00:20.000]第二句译文",
            offsetMs = 0, status = "ready", updating = false, updatedAtNanos = 1
        )
        fun doc(trackKey: String, text: String, reading: String) = AmllPreparedLyrics(
            trackKey,
            listOf(
                AmllPreparedLine(
                    10_000L, 19_000L, text,
                    listOf(AmllLyricAnnotation(0, text.length, reading, true)),
                    translation = "AMLL译文"
                )
            ),
            AmllDisplayState(true, true, false, true)
        )

        var rawSnapshot: SpwLyricsJmxClient.Snapshot? = raw("t1")
        var amllEnabled = false
        var prepared: AmllPreparedLyrics? = doc("t1|", original, "amll reading")
        var hostReads = 0
        var hostSnapshot: HostNativeRomanizationSnapshot? = HostNativeRomanizationSnapshot(
            "On",
            listOf(
                HostNativeLyricLine(10_000L, 19_000L, original, listOf(HostNativeRubySpan(0, original.length, "host first"))),
                HostNativeLyricLine(20_000L, 29_000L, "第二句原文", listOf(HostNativeRubySpan(0, 5, "host second")))
            )
        )
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub, logger = logger, configProvider = { cfg },
            jmxReader = { rawSnapshot },
            amllPreparedProvider = { prepared },
            hostNativeRomanizationProvider = { hostReads++; hostSnapshot },
            amllEnabledProvider = { amllEnabled }
        )
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)

            // E：AMLL 关闭显示宿主；运行时开启立即切到 AMLL，宿主不再读取且 AMLL 未覆盖行不显示宿主。
            coordinator.tick()
            var timeline = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.HOST_NATIVE, timeline.romanizationSource)
            assertEquals("host first", resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.last().text)
            assertEquals("host second", resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.last().text)
            assertEquals(1, hostReads)

            amllEnabled = true
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertEquals(1, hostReads)
            assertEquals("amll reading", resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.last().text)
            val secondAmll = resolveSeekbarLyricPreview(timeline, 21_000L, cfg)
            assertEquals(listOf("第二句原文", "第二句译文"), secondAmll.rows.map { it.text })
            assertTrue(timeline.lines.none { it.hostNativeRuby != null })
            assertTrue(timeline.lines.all { it.amllGeneratedRomanization == null || it.startMs == 10_000L })

            // B：宿主切换 On/Off 不改变 AMLL 当前来源与结果。
            hostSnapshot = HostNativeRomanizationSnapshot("Off")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("amll reading", resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.last().text)
            assertEquals(listOf("第二句原文", "第二句译文"), resolveSeekbarLyricPreview(timeline, 21_000L, cfg).rows.map { it.text })
            assertEquals(1, hostReads)

            // H：AMLL 已启用但当前曲目无任何 AMLL 罗马音（即使宿主已生成完整命中）也必须无罗马音。
            prepared = AmllPreparedLyrics("t1|", emptyList(), AmllDisplayState(true, true, false, true))
            hostSnapshot = HostNativeRomanizationSnapshot(
                "On",
                listOf(HostNativeLyricLine(10_000L, 19_000L, original, listOf(HostNativeRubySpan(0, original.length, "host must not show"))))
            )
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertTrue(timeline.transliterationContext.amllControlled)
            assertEquals(listOf(original, "今天翻译"), resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text })
            assertEquals(1, hostReads)

            // F：AMLL 运行时关闭，立即清除 AMLL 字段并重新读取宿主结果。
            amllEnabled = false
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.HOST_NATIVE, timeline.romanizationSource)
            assertEquals(2, hostReads)
            assertTrue(timeline.lines.none { it.amllGeneratedRomanization != null || it.amllRomanization != null || it.amllRolesResolved })
            assertEquals("host must not show", resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.last().text)

            // D：AMLL 关闭且宿主关闭 -> 无罗马音，原文和 SPW 翻译保留。
            hostSnapshot = HostNativeRomanizationSnapshot("Off")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals(listOf(original, "今天翻译"), resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text })

            // G：快速连续切换来源，每次 tick 只产生当前来源；旧 AMLL 文档不保留、宿主异步数据不回写。
            amllEnabled = true
            hostSnapshot = HostNativeRomanizationSnapshot(
                "On",
                listOf(HostNativeLyricLine(10_000L, 19_000L, original, listOf(HostNativeRubySpan(0, original.length, "host delayed"))))
            )
            val readsBeforeRapid = hostReads
            for (enabled in listOf(false, true, false, true, true, false, true)) {
                amllEnabled = enabled
                coordinator.tick()
                val current = coordinator.previewTimeline.value
                if (enabled) {
                    assertEquals(RomanizationSource.AMLL, current.romanizationSource)
                    assertTrue(current.lines.none { it.hostNativeRuby != null })
                } else {
                    assertEquals(RomanizationSource.HOST_NATIVE, current.romanizationSource)
                    assertTrue(current.lines.none { it.amllGeneratedRomanization != null || it.amllRomanization != null })
                    assertTrue(current.lines.first { it.startMs == 10_000L }.hostNativeRuby != null)
                }
            }
            assertTrue(hostReads > readsBeforeRapid)
            val readsAfterRapid = hostReads
            coordinator.tick()
            assertEquals(readsAfterRapid, hostReads)

            // G：切歌同时保留旧 AMLL 文档回调 -> AMLL 来源仍成立，但旧曲目文档被身份校验丢弃，不显示任何旧读音。
            rawSnapshot = raw("t2", first = "新しい歌", revision = 2)
            trackFlow.value = TrackInfo(id = "t2", title = "Next", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)
            amllEnabled = true
            prepared = doc("t1|", original, "old song amll")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("id:t2", timeline.trackKey)
            assertEquals(RomanizationSource.AMLL, timeline.romanizationSource)
            assertNull(timeline.lines.first { it.startMs == 10_000L }.amllGeneratedRomanization)
            assertNull(timeline.lines.first { it.startMs == 10_000L }.hostNativeRuby)
            assertEquals(listOf("新しい歌", "今天翻译"), resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.map { it.text })

            // 新曲目 AMLL 结果到达后只显示新读音；再次关闭 AMLL 时切回宿主且不残留旧 AMLL。
            prepared = doc("t2|", "新しい歌", "new song amll")
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("new song amll", resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.last().text)
            hostSnapshot = HostNativeRomanizationSnapshot(
                "On",
                listOf(HostNativeLyricLine(
                    10_000L, 19_000L, "新しい歌",
                    listOf(HostNativeRubySpan(0, "新しい歌".length, "new host"))
                ))
            )
            amllEnabled = false
            coordinator.tick()
            timeline = coordinator.previewTimeline.value
            assertEquals("new host", resolveSeekbarLyricPreview(timeline, 11_000L, cfg).rows.last().text)
            assertNull(timeline.lines.first { it.startMs == 10_000L }.amllGeneratedRomanization)
        } finally {
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }

    @Test
    fun `AMLL enabled state prefers PF4J lifecycle and falls back to receiver active`() {
        for (state in listOf("STARTED", "RESOLVED", "CREATED")) {
            assertTrue(resolveAmllEnabledState(state, ttmlReceiverActive = false), state)
        }
        for (state in listOf("DISABLED", "STOPPED", "FAILED", "UNLOADED")) {
            assertFalse(resolveAmllEnabledState(state, ttmlReceiverActive = true), state)
        }
        assertTrue(resolveAmllEnabledState(null, ttmlReceiverActive = true))
        assertFalse(resolveAmllEnabledState(null, ttmlReceiverActive = false))
    }

    @Test
    fun `scenario G late async results cannot write back after the active source changes`(@TempDir tempDir: Path) {
        val logger = PluginLogger(tempDir.resolve("logs"))
        val memory = PlaybackMemoryManager(
            stateFile = tempDir.resolve("memory.json"), logger = logger,
            configProvider = { PlaybackMemoryConfig(enabled = false) }, seekExecutor = {}
        )
        val hub = PlaybackStateHub(logger, memory)
        val trackField = PlaybackStateHub::class.java.getDeclaredField("_currentTrack").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val trackFlow = trackField.get(hub) as MutableStateFlow<TrackInfo>
        val callbackExecutor = Executors.newSingleThreadExecutor()

        fun raw(trackId: String, first: String, revision: Long) = SpwLyricsJmxClient.Snapshot(
            sessionId = "s1", revision = revision, trackRevision = revision, trackKey = trackId, trackId = trackId,
            path = "", title = "", artist = "", album = "", durationMs = 200_000L,
            origin = "plugin", source = "QQ", sourceName = "QQ音乐", format = "spl", ttml = "",
            spl = "[00:10.000]$first\n[00:10.000]今天翻译",
            offsetMs = 0, status = "ready", updating = false, updatedAtNanos = 1
        )
        fun doc(trackKey: String, text: String, reading: String) = AmllPreparedLyrics(
            trackKey,
            listOf(
                AmllPreparedLine(
                    10_000L, 19_000L, text,
                    listOf(AmllLyricAnnotation(0, text.length, reading, true)),
                    translation = "AMLL译文"
                )
            ),
            AmllDisplayState(true, true, false, true)
        )
        fun host(text: String, reading: String) = HostNativeRomanizationSnapshot(
            "On",
            listOf(HostNativeLyricLine(
                10_000L, 19_000L, text,
                listOf(HostNativeRubySpan(0, text.length, reading))
            ))
        )

        val rawSnapshot = AtomicReference(raw("t1", original, 1))
        val amllEnabled = AtomicBoolean(true)
        val prepared = AtomicReference<AmllPreparedLyrics?>(doc("t1|", original, "amll current generation"))
        val hostSnapshot = AtomicReference<HostNativeRomanizationSnapshot?>(null)
        val hostReads = AtomicInteger(0)
        val coordinator = MiniLyricsCoordinator(
            playbackHub = hub, logger = logger, configProvider = { cfg },
            jmxReader = { rawSnapshot.get() },
            amllPreparedProvider = { prepared.get() },
            hostNativeRomanizationProvider = { hostReads.incrementAndGet(); hostSnapshot.get() },
            amllEnabledProvider = { amllEnabled.get() }
        )
        fun await(task: java.util.concurrent.Future<*>, done: CountDownLatch) {
            assertTrue(done.await(2, TimeUnit.SECONDS), "background callback did not finish")
            task.get(2, TimeUnit.SECONDS)
        }
        try {
            trackFlow.value = TrackInfo(id = "t1", title = "Song", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)

            // AMLL 已接管时，一个更早启动的宿主异步 prepare 才完成并发布完整原生结果。
            coordinator.tick()
            assertEquals(RomanizationSource.AMLL, coordinator.previewTimeline.value.romanizationSource)
            assertEquals("amll current generation", resolveSeekbarLyricPreview(
                coordinator.previewTimeline.value, 11_000L, cfg
            ).rows.last().text)
            assertEquals(0, hostReads.get())
            val hostReady = CountDownLatch(1)
            val hostTask = callbackExecutor.submit {
                Thread.sleep(80L)
                hostSnapshot.set(host(original, "late host prepare"))
                hostReady.countDown()
            }
            await(hostTask, hostReady)
            coordinator.tick()
            val whileAmllOwns = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, whileAmllOwns.romanizationSource)
            assertEquals("amll current generation", resolveSeekbarLyricPreview(whileAmllOwns, 11_000L, cfg).rows.last().text)
            assertTrue(whileAmllOwns.lines.none { it.hostNativeRuby != null })
            assertEquals(0, hostReads.get(), "AMLL source must not invoke host reader after delayed host prepare")

            // 关闭 AMLL 后切到宿主；此前完成的宿主结果此时才允许被读取，旧 AMLL 回调不能回写。
            amllEnabled.set(false)
            coordinator.tick()
            val hostOwned = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.HOST_NATIVE, hostOwned.romanizationSource)
            assertEquals("late host prepare", resolveSeekbarLyricPreview(hostOwned, 11_000L, cfg).rows.last().text)
            assertEquals(1, hostReads.get())
            val staleAmllArrived = CountDownLatch(1)
            val staleAmllTask = callbackExecutor.submit {
                Thread.sleep(80L)
                prepared.set(doc("t1|", original, "late stale AMLL callback"))
                staleAmllArrived.countDown()
            }
            await(staleAmllTask, staleAmllArrived)
            coordinator.tick()
            val hostStillOwns = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.HOST_NATIVE, hostStillOwns.romanizationSource)
            assertEquals("late host prepare", resolveSeekbarLyricPreview(hostStillOwns, 11_000L, cfg).rows.last().text)
            assertTrue(hostStillOwns.lines.none {
                it.amllGeneratedRomanization != null || it.amllRomanization != null || it.amllRolesResolved
            })
            val readsWhileHostOwns = hostReads.get()
            assertTrue(readsWhileHostOwns >= 2)

            // 再次开启 AMLL：新来源代次生效，随后旧宿主代次的延迟任务即使回写也被当前来源忽略。
            prepared.set(doc("t1|", original, "fresh AMLL generation"))
            amllEnabled.set(true)
            coordinator.tick()
            val lateHost = CountDownLatch(1)
            val staleHostTask = callbackExecutor.submit {
                Thread.sleep(80L)
                hostSnapshot.set(host(original, "late host old generation"))
                lateHost.countDown()
            }
            await(staleHostTask, lateHost)
            coordinator.tick()
            val freshAmllOwns = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, freshAmllOwns.romanizationSource)
            assertEquals("fresh AMLL generation", resolveSeekbarLyricPreview(
                freshAmllOwns, 11_000L, cfg
            ).rows.last().text)
            assertEquals(
                readsWhileHostOwns, hostReads.get(),
                "stale host completion must not be read in fresh AMLL generation"
            )

            // 切歌与 AMLL 启停在同一 tick 边界相遇：新曲目立即采用新来源，旧曲目 AMLL 文档不能写入。
            rawSnapshot.set(raw("t2", "新しい歌", 2))
            trackFlow.value = TrackInfo(id = "t2", title = "Next", artist = "Artist", durationMs = 200_000L)
            hub.onPositionUpdated(11_000L)
            prepared.set(doc("t1|", original, "old track late AMLL callback"))
            amllEnabled.set(false)
            coordinator.tick()
            val switchedToHost = coordinator.previewTimeline.value
            assertEquals("id:t2", switchedToHost.trackKey)
            assertEquals(RomanizationSource.HOST_NATIVE, switchedToHost.romanizationSource)
            assertTrue(switchedToHost.lines.none { it.amllGeneratedRomanization != null || it.hostNativeRuby != null })
            assertEquals(listOf("新しい歌", "今天翻译"), resolveSeekbarLyricPreview(
                switchedToHost, 11_000L, cfg
            ).rows.map { it.text })
            amllEnabled.set(true)
            coordinator.tick()
            val newTrackAmll = coordinator.previewTimeline.value
            assertEquals(RomanizationSource.AMLL, newTrackAmll.romanizationSource)
            assertTrue(newTrackAmll.lines.none { it.amllGeneratedRomanization != null || it.hostNativeRuby != null })
            assertEquals(listOf("新しい歌", "今天翻译"), resolveSeekbarLyricPreview(
                newTrackAmll, 11_000L, cfg
            ).rows.map { it.text })
        } finally {
            callbackExecutor.shutdownNow()
            coordinator.close()
            hub.close()
            memory.stop()
            logger.close()
        }
    }
}
