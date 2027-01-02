package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.HostNativeRomanizationReaderCore
import com.spw.enhancedplayback.compat.HostReflectionNames
import com.spw.enhancedplayback.compat.ReflectionHostNativeRomanizationAccess
import com.spw.enhancedplayback.compat.describeHostNativeRomanizationFailure
import com.spw.enhancedplayback.lyrics.HostNativeRuby
import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import com.spw.enhancedplayback.lyrics.flattenHostNativeRuby
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation

enum class FakeHostRomanizationMode { Automatic, On, Off }

class FakeHostRubyData(val start: Int, val end: Int, val text: String) {
    fun getRubyStart(): Int = start
    fun getRubyEnd(): Int = end
    fun getRubyText(): String = text
}

class FakeHostLineData(val start: Long, val end: Long, val text: String) {
    fun getStartTime(): Long = start
    fun getEndTime(): Long = end
    fun getPureMainText(): String = text
}

class FakeHostAnalysis(val source: List<String>) {
    val cache = HashMap<FakeHostRomanizationMode, MutableList<List<FakeHostRubyData>>>()
    val cachedModes = ArrayList<FakeHostRomanizationMode>()
    val prepareModes = ArrayList<FakeHostRomanizationMode>()
    var lastPrepareContinuation: Continuation<Any?>? = null

    fun getSourceLines(): List<String> = source

    fun cached(mode: FakeHostRomanizationMode): List<List<FakeHostRubyData>>? {
        cachedModes += mode
        return cache[mode]
    }

    fun cached(mode: FakeHostRomanizationMode, continuation: Continuation<Any?>): Any? {
        prepareModes += mode
        lastPrepareContinuation = continuation
        return Unit
    }
}

class FakeHostDocument(
    val lines: List<FakeHostLineData>,
    val analysis: FakeHostAnalysis
) {
    fun getLyricsLines(): List<FakeHostLineData> = lines
    fun getLyricsRomanization(): FakeHostAnalysis = analysis
}

class FakeHostMonitor {
    val documentFlow = MutableStateFlow<Any?>(null)
    fun getLyricsDocument(): StateFlow<Any?> = documentFlow

    companion object {
        @JvmField
        val INSTANCE = FakeHostMonitor()
    }
}

class FakeHostAppConfig {
    var mode: FakeHostRomanizationMode = FakeHostRomanizationMode.On
    fun getLyricsRomanizationMode(): FakeHostRomanizationMode = mode

    companion object {
        @JvmField
        val INSTANCE = FakeHostAppConfig()
    }
}

class HostNativeRomanizationReaderTest {
    private val fakeNames = HostReflectionNames(
        playbackMonitorInstanceField = "INSTANCE",
        playbackMonitorDocumentGetter = "getLyricsDocument",
        appConfigInstanceField = "INSTANCE",
        appConfigModeGetter = "getLyricsRomanizationMode",
        documentLinesGetter = "getLyricsLines",
        documentAnalysisGetter = "getLyricsRomanization",
        analysisSourceLinesGetter = "getSourceLines",
        analysisCachedGetter = "cached",
        lineStartGetter = "getStartTime",
        lineEndGetter = "getEndTime",
        lineTextGetter = "getPureMainText",
        rubyStartGetter = "getRubyStart",
        rubyEndGetter = "getRubyEnd",
        rubyTextGetter = "getRubyText"
    )

    private fun access(
        monitorClass: String = FakeHostMonitor::class.java.name,
        names: HostReflectionNames = fakeNames
    ) = ReflectionHostNativeRomanizationAccess(
        playbackMonitorClassName = monitorClass,
        appConfigClassName = FakeHostAppConfig::class.java.name,
        names = names,
        classLoaderProvider = { listOf(FakeHostMonitor::class.java.classLoader) }
    )

    private fun newCore(
        names: HostReflectionNames = fakeNames,
        monitorClass: String = FakeHostMonitor::class.java.name,
        clock: () -> Long = { 0L }
    ) = HostNativeRomanizationReaderCore(access(monitorClass, names), clock)

    private fun doc(vararg lines: FakeHostLineData): FakeHostDocument {
        val list = lines.toList()
        return FakeHostDocument(list, FakeHostAnalysis(list.map { it.text }))
    }

    private fun ruby(start: Int, end: Int, text: String) = FakeHostRubyData(start, end, text)

    @BeforeEach
    fun resetFakeHost() {
        FakeHostMonitor.INSTANCE.documentFlow.value = null
        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.On
    }

    @Test
    fun `reflection adapter reads On snapshot through the production reader path`() {
        val document = doc(FakeHostLineData(1_000L, 2_000L, "今日は"))
        document.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(
            listOf(ruby(0, 2, "kyou"), ruby(2, 3, "wa"))
        )
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        val failures = ArrayList<Throwable>()
        val snapshot = newCore().readCurrent { failures += it }

        assertTrue(failures.isEmpty())
        assertEquals("On", snapshot?.modeName)
        val line = snapshot!!.lines.single()
        assertEquals("今日は", line.text)
        assertEquals(listOf("kyou", "wa"), line.ruby.map { it.text })
        assertEquals(
            "kyouwa",
            flattenHostNativeRuby(HostNativeRuby(line.text, line.ruby))
        )
    }

    @Test
    fun `Off short-circuits before reading analysis or old On cache`() {
        val document = doc(FakeHostLineData(1_000L, 2_000L, "今日は"))
        document.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(
            listOf(ruby(0, 2, "kyou"), ruby(2, 3, "wa"))
        )
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        val core = newCore()
        val failures = ArrayList<Throwable>()

        val on = core.readCurrent { failures += it }
        assertEquals("kyouwa", on?.lines?.single()?.ruby?.joinToString("") { it.text })
        val cachedReadsBeforeOff = document.analysis.cachedModes.size
        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.Off

        val off = core.readCurrent { failures += it }
        assertEquals("Off", off?.modeName)
        assertTrue(off!!.lines.isEmpty())
        assertTrue(failures.isEmpty())
        // Off 在 documentAnalysis/cached 之前返回，不读取旧 On 缓存。
        assertEquals(cachedReadsBeforeOff, document.analysis.cachedModes.size)
        assertTrue(document.analysis.prepareModes.isEmpty())

        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.On
        assertEquals("kyouwa", core.readCurrent { failures += it }?.lines?.single()?.ruby?.joinToString("") { it.text })
    }

    @Test
    fun `cached null requests host prepare once and uses cache once prepared`() {
        val document = doc(FakeHostLineData(1_000L, 2_000L, "今日は"))
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        val core = newCore()
        val failures = ArrayList<Throwable>()

        val first = core.readCurrent { failures += it }
        val second = core.readCurrent { failures += it }
        assertEquals("On", first?.modeName)
        assertEquals("今日は", first!!.lines.single().text)
        assertTrue(first.lines.single().ruby.isEmpty())
        assertEquals(first, second)
        assertEquals(listOf(FakeHostRomanizationMode.On), document.analysis.prepareModes)
        assertTrue(failures.isEmpty())

        document.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(
            listOf(ruby(0, 2, "kyou"), ruby(2, 3, "wa"))
        )
        document.analysis.lastPrepareContinuation!!.resumeWith(Result.success(Unit))
        val ready = core.readCurrent { failures += it }
        assertEquals(listOf("kyou", "wa"), ready?.lines?.single()?.ruby?.map { it.text })
        assertEquals(listOf(FakeHostRomanizationMode.On), document.analysis.prepareModes)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `prepare failure retries immediately while completed request is deduplicated within interval`() {
        var now = 0L
        val document = doc(FakeHostLineData(1_000L, 2_000L, "今日は"))
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        val core = newCore { now }
        val failures = ArrayList<Throwable>()

        core.readCurrent { failures += it }
        assertEquals(1, document.analysis.prepareModes.size)
        val firstPrepare = document.analysis.lastPrepareContinuation!!
        firstPrepare.resumeWith(Result.failure(IllegalStateException("host prepare failed")))
        assertEquals(1, failures.size)

        core.readCurrent { failures += it }
        assertEquals(2, document.analysis.prepareModes.size)
        val secondPrepare = document.analysis.lastPrepareContinuation!!
        secondPrepare.resumeWith(Result.success(Unit))

        // 完成后缓存仍未出现：同一 analysis + mode 在 30 秒内不重复请求。
        now = 1_000_000L
        core.readCurrent { failures += it }
        assertEquals(2, document.analysis.prepareModes.size)

        now = 30_000_000_001L
        core.readCurrent { failures += it }
        assertEquals(3, document.analysis.prepareModes.size)
    }

    @Test
    fun `legal empty cache is not an error and an in-place filled same list is observed next read`() {
        val document = doc(FakeHostLineData(1_000L, 2_000L, "今日は"))
        val mutableCache = mutableListOf<List<FakeHostRubyData>>()
        document.analysis.cache[FakeHostRomanizationMode.Automatic] = mutableCache
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.Automatic
        val core = newCore()
        val failures = ArrayList<Throwable>()

        val empty = core.readCurrent { failures += it }
        assertEquals("Automatic", empty?.modeName)
        assertTrue(empty!!.lines.isEmpty())
        assertTrue(failures.isEmpty())
        assertTrue(document.analysis.prepareModes.isEmpty())

        // 模拟宿主保留同一 List 对象并原地填入异步结果；空结果不能按对象身份长期复用。
        mutableCache += listOf(ruby(0, 2, "kyou"), ruby(2, 3, "wa"))
        val filled = core.readCurrent { failures += it }
        assertEquals("今日は", filled?.lines?.single()?.text)
        assertEquals(listOf("kyou", "wa"), filled?.lines?.single()?.ruby?.map { it.text })
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `document and mode changes invalidate cached snapshot`() {
        val oldDocument = doc(FakeHostLineData(1_000L, 2_000L, "旧歌"))
        oldDocument.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 2, "old")))
        val newDocument = doc(FakeHostLineData(1_000L, 2_000L, "新歌"))
        newDocument.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 2, "new")))
        newDocument.analysis.cache[FakeHostRomanizationMode.Automatic] = mutableListOf(listOf(ruby(0, 2, "auto")))
        val core = newCore()
        val failures = ArrayList<Throwable>()

        FakeHostMonitor.INSTANCE.documentFlow.value = oldDocument
        assertEquals("old", core.readCurrent { failures += it }?.lines?.single()?.ruby?.single()?.text)

        FakeHostMonitor.INSTANCE.documentFlow.value = newDocument
        assertEquals("new", core.readCurrent { failures += it }?.lines?.single()?.ruby?.single()?.text)

        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.Automatic
        val automatic = core.readCurrent { failures += it }
        assertEquals("Automatic", automatic?.modeName)
        assertEquals("auto", automatic?.lines?.single()?.ruby?.single()?.text)

        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.Off
        assertTrue(core.readCurrent { failures += it }!!.lines.isEmpty())

        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.On
        assertEquals("new", core.readCurrent { failures += it }?.lines?.single()?.ruby?.single()?.text)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `source line count mismatch and text mismatch degrade through onFailure`() {
        val countDoc = FakeHostDocument(
            listOf(FakeHostLineData(1_000L, 2_000L, "a"), FakeHostLineData(2_000L, 3_000L, "b")),
            FakeHostAnalysis(listOf("a"))
        )
        countDoc.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(
            listOf(ruby(0, 1, "a")), listOf(ruby(0, 1, "b"))
        )
        FakeHostMonitor.INSTANCE.documentFlow.value = countDoc
        val countFailures = ArrayList<Throwable>()
        assertNull(newCore().readCurrent { countFailures += it })
        assertEquals(1, countFailures.size)
        assertTrue(countFailures.single().message.orEmpty().contains("数量不一致"))

        val textDoc = doc(FakeHostLineData(1_000L, 2_000L, "actual"))
        // analysis 的 source 文本与文档行不同，模拟宿主映射错位。
        val mismatched = FakeHostDocument(textDoc.lines, FakeHostAnalysis(listOf("different")))
        mismatched.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 1, "x")))
        FakeHostMonitor.INSTANCE.documentFlow.value = mismatched
        val textFailures = ArrayList<Throwable>()
        assertNull(newCore().readCurrent { textFailures += it })
        assertEquals(1, textFailures.size)
        assertTrue(textFailures.single().message.orEmpty().contains("内容不一致"))
    }

    @Test
    fun `invalid ruby ranges are filtered while valid spans remain`() {
        val document = doc(FakeHostLineData(1_000L, 2_000L, "abc"))
        document.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(
            listOf(
                ruby(-1, 2, "negative"),
                ruby(1, 1, "zero"),
                ruby(2, 9, "beyond"),
                ruby(0, 1, "ok"),
                ruby(1, 2, "   "),
                ruby(2, 1, "reversed")
            )
        )
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        val failures = ArrayList<Throwable>()
        val snapshot = newCore().readCurrent { failures += it }
        assertTrue(failures.isEmpty())
        assertEquals(listOf("ok"), snapshot?.lines?.single()?.ruby?.map { it.text })
    }

    @Test
    fun `missing host class or method degrades to null without throwing`() {
        val missingClassFailures = ArrayList<Throwable>()
        val missingClass = newCore(monitorClass = "no.such.host.PlaybackMonitor").readCurrent {
            missingClassFailures += it
        }
        assertNull(missingClass)
        assertEquals(1, missingClassFailures.size)
        assertTrue(describeHostNativeRomanizationFailure(missingClassFailures.single()).startsWith("宿主兼容类缺失"))

        val document = doc(FakeHostLineData(1_000L, 2_000L, "今日は"))
        document.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 1, "k")))
        FakeHostMonitor.INSTANCE.documentFlow.value = document
        val missingMethodFailures = ArrayList<Throwable>()
        val missingMethod = newCore(names = fakeNames.copy(lineTextGetter = "missingTextGetter")).readCurrent {
            missingMethodFailures += it
        }
        assertNull(missingMethod)
        assertEquals(1, missingMethodFailures.size)
        assertTrue(describeHostNativeRomanizationFailure(missingMethodFailures.single()).startsWith("宿主方法签名不匹配"))
    }

    @Test
    fun `stale document prepare completion cannot overwrite or reset the new document`() {
        var now = 0L
        val core = newCore { now }
        val failures = ArrayList<Throwable>()

        // 旧文档异步成功后不能覆盖新文档已经可用的快照。
        val oldDocument = doc(FakeHostLineData(1_000L, 2_000L, "旧歌"))
        FakeHostMonitor.INSTANCE.documentFlow.value = oldDocument
        core.readCurrent { failures += it }
        val oldPrepare = oldDocument.analysis.lastPrepareContinuation!!
        val newDocument = doc(FakeHostLineData(1_000L, 2_000L, "新歌"))
        newDocument.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 2, "new")))
        FakeHostMonitor.INSTANCE.documentFlow.value = newDocument
        assertEquals("new", core.readCurrent { failures += it }?.lines?.single()?.ruby?.single()?.text)

        oldDocument.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 2, "old")))
        oldPrepare.resumeWith(Result.success(Unit))
        val stillNew = core.readCurrent { failures += it }
        assertEquals("新歌", stillNew?.lines?.single()?.text)
        assertEquals("new", stillNew?.lines?.single()?.ruby?.single()?.text)
        assertTrue(failures.isEmpty())

        // 另一组独立读取器：旧文档异步失败不得清除新文档的 prepare 请求标记。
        FakeHostMonitor.INSTANCE.documentFlow.value = null
        FakeHostAppConfig.INSTANCE.mode = FakeHostRomanizationMode.On
        val secondCore = newCore { now }
        val secondFailures = ArrayList<Throwable>()
        val firstDoc = doc(FakeHostLineData(1_000L, 2_000L, "first"))
        val secondDoc = doc(FakeHostLineData(1_000L, 2_000L, "second"))
        FakeHostMonitor.INSTANCE.documentFlow.value = firstDoc
        secondCore.readCurrent { secondFailures += it }
        val firstContinuation = firstDoc.analysis.lastPrepareContinuation!!
        FakeHostMonitor.INSTANCE.documentFlow.value = secondDoc
        secondCore.readCurrent { secondFailures += it }
        assertEquals(1, secondDoc.analysis.prepareModes.size)
        val secondContinuation = secondDoc.analysis.lastPrepareContinuation!!

        firstContinuation.resumeWith(Result.failure(IllegalStateException("old prepare failed")))
        assertEquals(1, secondFailures.size)
        now = 100L
        secondCore.readCurrent { secondFailures += it }
        // 旧失败只重置旧请求；新文档同一 analysis + mode 仍被视为正在准备，不重复调用 prepare。
        assertEquals(1, secondDoc.analysis.prepareModes.size)

        secondDoc.analysis.cache[FakeHostRomanizationMode.On] = mutableListOf(listOf(ruby(0, 6, "second-ok")))
        secondContinuation.resumeWith(Result.success(Unit))
        val ready = secondCore.readCurrent { secondFailures += it }
        assertEquals("second-ok", ready?.lines?.single()?.ruby?.single()?.text)
    }

    @Test
    fun `failure summary unwraps invocation target and never leaks host exception message`() {
        val secretMessage = "sensitive host lyric/config text"
        val wrapped = InvocationTargetException(IllegalStateException(secretMessage))
        val summary = describeHostNativeRomanizationFailure(wrapped)
        assertEquals("宿主方法执行异常: java.lang.IllegalStateException", summary)
        assertFalse(summary.contains(secretMessage))
        assertTrue(describeHostNativeRomanizationFailure(ClassNotFoundException("com.example.MissingHost")).startsWith("宿主兼容类缺失"))
        assertTrue(describeHostNativeRomanizationFailure(NoSuchMethodException("com.example.Host.method")).startsWith("宿主方法签名不匹配"))
        assertTrue(
            describeHostNativeRomanizationFailure(IllegalStateException("宿主导音行映射数量不一致: doc=2, source=1, result=2"))
                .startsWith("宿主数据结构不匹配")
        )
    }
}
