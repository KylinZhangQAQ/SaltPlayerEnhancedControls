package com.spw.enhancedplayback.compat

import com.spw.enhancedplayback.lyrics.HostNativeRubySpan
import kotlinx.coroutines.flow.StateFlow
import java.lang.ref.WeakReference
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Salt Player 1.21.0.0 自带日文罗马音（JapaneseLyricsRomanizer）的只读运行时读取器。
 *
 * 数据来源是宿主自身，而不是插件重新生成或 AMLL：
 * - PlaybackMonitor.INSTANCE.getLyricsDocument(): StateFlow<LyricsDocument>
 * - AppConfig.INSTANCE.getLyricsRomanizationMode(): LyricsRomanizationMode（Automatic / On / Off）
 * - LyricsDocument 行上的 pureMainText/start/end，以及文档惰性持有的
 *   DocumentAnalysis.lines: List<List<LyricsRuby(start,end,text)>>
 *
 * 宿主 1.21.0.0 经 R8 混淆了内部方法/字段名；这里只调用经验证过的只读 getter 与宿主自己的
 * suspend prepare（首次计算缺失时触发，不在插件内复制/改写注音算法）。任何类、方法或结构
 * 不匹配都返回 null，由调用方保留现有 AMLL/上游歌词数据，不影响播放与预览。
 */
internal object HostNativeRomanizationReader {
    private val state = HostNativeRomanizationReaderCore(ReflectionHostNativeRomanizationAccess())

    fun readCurrent(onFailure: (Throwable) -> Unit = {}): HostNativeRomanizationSnapshot? =
        state.readCurrent(onFailure)
}

internal data class HostNativeRawLine(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

/**
 * 最小宿主访问边界：只表达“读取当前文档/模式/分析缓存、按需请求宿主 prepare、投影 ruby 区间”。
 * 生产实现使用反射；测试可注入同一边界的实现，从而直接验证生产读取器的缓存、模式与异步逻辑。
 */
internal interface HostNativeRomanizationAccess {
    fun currentDocument(): Any?
    fun currentMode(): Any?
    fun documentLines(document: Any): List<HostNativeRawLine>?
    fun documentAnalysis(document: Any): Any?
    fun sourceLines(analysis: Any): List<String>?
    fun cachedResult(analysis: Any, mode: Any): List<*>?
    fun requestPrepare(analysis: Any, mode: Any, onFinished: (Throwable?) -> Unit)
    fun readRubySpans(rawRubies: List<*>?): List<HostNativeRubySpan>
}

/**
 * 生产读取器核心：宿主对象的反射差异全部隔离在 [HostNativeRomanizationAccess] 之后。
 * reader 本身不持有宿主歌词文本之外的状态；缓存只用于避免每个 tick 重复解析同一份宿主分析结果。
 */
internal class HostNativeRomanizationReaderCore(
    private val access: HostNativeRomanizationAccess,
    private val clockNanos: () -> Long = { System.nanoTime() }
) {
    private val lock = Any()
    private var cachedDoc: WeakReference<Any>? = null
    private var cachedMode: Any? = null
    private var cachedResult: Any? = null
    private var cachedSnapshot: HostNativeRomanizationSnapshot? = null

    private var prepareAnalysis: WeakReference<Any>? = null
    private var prepareMode: Any? = null
    private var prepareRequestedAtNanos: Long = 0L

    fun readCurrent(onFailure: (Throwable) -> Unit = {}): HostNativeRomanizationSnapshot? {
        return try {
            synchronized(lock) { readLocked(onFailure) }
        } catch (failure: Throwable) {
            onFailure(failure)
            null
        }
    }

    private fun readLocked(onFailure: (Throwable) -> Unit): HostNativeRomanizationSnapshot? {
        val document = access.currentDocument() ?: return null
        val mode = access.currentMode() ?: return null

        val modeName = (mode as? Enum<*>)?.name ?: mode.toString()
        if (modeName == "Off") {
            clearCache()
            return HostNativeRomanizationSnapshot(modeName = modeName, lines = emptyList())
        }

        val analysis = access.documentAnalysis(document) ?: return null
        val cached = access.cachedResult(analysis, mode)

        if (cached == null) {
            val rawLines = access.documentLines(document) ?: return null
            if (rawLines.isEmpty()) {
                clearCache()
                return HostNativeRomanizationSnapshot(modeName = modeName, lines = emptyList())
            }
            requestPrepareLocked(analysis, mode, onFailure)
            // 宿主正在后台生成；本轮先清空旧值，稍后由下一个同步周期读取真实缓存结果。
            return HostNativeRomanizationSnapshot(
                modeName = modeName,
                lines = rawLines.map { HostNativeLyricLine(it.startMs, it.endMs, it.text, emptyList()) }
            )
        }

        // 空列表不作为长期身份缓存：即使宿主原地把同一列表由空填满，下一轮也会重新读取实际内容。
        if (cached.isEmpty()) {
            if (cachedResult === cached) clearCache()
            return HostNativeRomanizationSnapshot(modeName = modeName, lines = emptyList())
        }

        // 稳定路径先判缓存身份，命中时无需逐行 getter、sourceLines 构造或 ruby 映射。
        if (cachedDoc?.get() === document && cachedMode === mode && cachedResult === cached) {
            cachedSnapshot?.let { return it }
        }

        val rawLines = access.documentLines(document) ?: return null
        if (rawLines.isEmpty()) {
            clearCache()
            return HostNativeRomanizationSnapshot(modeName = modeName, lines = emptyList())
        }
        val sourceLines = access.sourceLines(analysis) ?: return null

        if (sourceLines.size != rawLines.size || cached.size != rawLines.size) {
            throw IllegalStateException(
                "宿主导音行映射数量不一致: doc=${rawLines.size}, source=${sourceLines.size}, result=${cached.size}"
            )
        }
        for (i in rawLines.indices) {
            if (normalizeLyricText(sourceLines[i]) != normalizeLyricText(rawLines[i].text)) {
                throw IllegalStateException("宿主导音行映射内容不一致: index=$i")
            }
        }

        val lines = rawLines.mapIndexed { index, line ->
            val rawRubies = cached[index] as? List<*> ?: emptyList<Any?>()
            val spans = access.readRubySpans(rawRubies).filter { span ->
                span.start >= 0 && span.end > span.start && span.end <= line.text.length && span.text.isNotBlank()
            }
            HostNativeLyricLine(startMs = line.startMs, endMs = line.endMs, text = line.text, ruby = spans)
        }

        cachedDoc = WeakReference(document)
        cachedMode = mode
        cachedResult = cached
        val snapshot = HostNativeRomanizationSnapshot(modeName = modeName, lines = lines)
        cachedSnapshot = snapshot
        return snapshot
    }

    private fun requestPrepareLocked(
        analysis: Any,
        mode: Any,
        onFailure: (Throwable) -> Unit
    ) {
        val now = clockNanos()
        val sameRequest = prepareAnalysis?.get() === analysis && prepareMode === mode
        if (sameRequest && now - prepareRequestedAtNanos < PREPARE_RETRY_INTERVAL_NANOS) return

        prepareAnalysis = WeakReference(analysis)
        prepareMode = mode
        prepareRequestedAtNanos = now
        try {
            access.requestPrepare(analysis, mode) { failure ->
                if (failure != null) {
                    synchronized(lock) {
                        if (prepareAnalysis?.get() === analysis && prepareMode === mode) {
                            prepareAnalysis = null
                            prepareMode = null
                        }
                    }
                    onFailure(failure)
                }
            }
        } catch (failure: Throwable) {
            prepareAnalysis = null
            prepareMode = null
            onFailure(failure)
        }
    }

    private fun clearCache() {
        cachedDoc = null
        cachedMode = null
        cachedResult = null
        cachedSnapshot = null
    }

    private companion object {
        const val PREPARE_RETRY_INTERVAL_NANOS = 30_000_000_000L
    }
}

/**
 * 宿主 1.21.0.0 的反射名称集合。设为可替换只为了在 JVM 测试中复用同一反射适配器验证真实调用路径；
 * 生产默认值全部来自已验证宿主字节码与运行态。
 */
internal data class HostReflectionNames(
    val playbackMonitorInstanceField: String = "INSTANCE",
    val playbackMonitorDocumentGetter: String = "getLyricsDocument",
    val appConfigInstanceField: String = "INSTANCE",
    val appConfigModeGetter: String = "getLyricsRomanizationMode",
    val documentLinesGetter: String = "\u0528",
    val documentAnalysisGetter: String = "\u058f",
    val analysisSourceLinesGetter: String = "\u037f",
    val analysisCachedGetter: String = "\u037f",
    val lineStartGetter: String = "\u037f",
    val lineEndGetter: String = "\u0528",
    val lineTextGetter: String = "\u0789",
    val rubyStartGetter: String = "\u037f",
    val rubyEndGetter: String = "\u0528",
    val rubyTextGetter: String = "\u0529"
)

/**
 * 生产反射适配器：只读当前宿主对象。测试可通过可替换的类名、名称集合和类加载器提供方
 * 使用普通测试夹具类验证同一查找/调用/异常传播路径，不复制生产读取逻辑。
 */
internal class ReflectionHostNativeRomanizationAccess(
    private val playbackMonitorClassName: String = "com.xuncorp.voxzen.service.PlaybackMonitor",
    private val appConfigClassName: String = "com.xuncorp.voxzen.util.AppConfig",
    private val names: HostReflectionNames = HostReflectionNames(),
    private val classLoaderProvider: () -> List<ClassLoader> = ::defaultHostClassLoaders
) : HostNativeRomanizationAccess {

    override fun currentDocument(): Any? {
        val monitorClass = loadHostClass(playbackMonitorClassName)
        val monitor = monitorClass.getField(names.playbackMonitorInstanceField).get(null)
            ?: throw IllegalStateException("PlaybackMonitor.INSTANCE is null")
        val raw = monitorClass.getMethod(names.playbackMonitorDocumentGetter).invoke(monitor)
        val flow = raw as? StateFlow<*>
            ?: throw IllegalStateException("PlaybackMonitor lyrics document is not a StateFlow")
        return flow.value
    }

    override fun currentMode(): Any? {
        val appConfigClass = loadHostClass(appConfigClassName)
        val appConfig = appConfigClass.getField(names.appConfigInstanceField).get(null)
            ?: throw IllegalStateException("AppConfig.INSTANCE is null")
        return appConfigClass.getMethod(names.appConfigModeGetter).invoke(appConfig)
            ?: throw IllegalStateException("AppConfig lyrics romanization mode is null")
    }

    override fun documentLines(document: Any): List<HostNativeRawLine>? {
        val raw = document.javaClass.getMethod(names.documentLinesGetter).invoke(document)
        val rows = raw as? List<*>
            ?: throw IllegalStateException("LyricsDocument lyrics lines are not a List")
        return rows.mapNotNull { rawLine ->
            val line = rawLine ?: return@mapNotNull null
            val start = (line.javaClass.getMethod(names.lineStartGetter).invoke(line) as? Number)?.toLong()
                ?: return@mapNotNull null
            val end = (line.javaClass.getMethod(names.lineEndGetter).invoke(line) as? Number)?.toLong() ?: start
            val text = line.javaClass.getMethod(names.lineTextGetter).invoke(line) as? String ?: ""
            HostNativeRawLine(start.coerceAtLeast(0L), end.coerceAtLeast(start), text)
        }
    }

    override fun documentAnalysis(document: Any): Any? {
        return document.javaClass.getMethod(names.documentAnalysisGetter).invoke(document)
            ?: throw IllegalStateException("LyricsDocument analysis is null")
    }

    override fun sourceLines(analysis: Any): List<String>? {
        val raw = analysis.javaClass.getMethod(names.analysisSourceLinesGetter).invoke(analysis)
        val lines = raw as? List<*>
            ?: throw IllegalStateException("DocumentAnalysis source lines are not a List")
        return lines.map { it?.toString().orEmpty() }
    }

    override fun cachedResult(analysis: Any, mode: Any): List<*>? {
        val raw = analysis.javaClass.getMethod(names.analysisCachedGetter, mode.javaClass).invoke(analysis, mode)
            ?: return null
        return raw as? List<*> ?: throw IllegalStateException("DocumentAnalysis cached result is not a List")
    }

    override fun requestPrepare(analysis: Any, mode: Any, onFinished: (Throwable?) -> Unit) {
        val prepare = analysis.javaClass.getMethod(
            names.analysisCachedGetter,
            mode.javaClass,
            Continuation::class.java
        )
        prepare.invoke(analysis, mode, PrepareContinuation(onFinished))
    }

    override fun readRubySpans(rawRubies: List<*>?): List<HostNativeRubySpan> {
        return rawRubies.orEmpty().mapNotNull { raw ->
            val ruby = raw ?: return@mapNotNull null
            val start = (ruby.javaClass.getMethod(names.rubyStartGetter).invoke(ruby) as? Number)?.toInt()
                ?: return@mapNotNull null
            val end = (ruby.javaClass.getMethod(names.rubyEndGetter).invoke(ruby) as? Number)?.toInt()
                ?: return@mapNotNull null
            val text = ruby.javaClass.getMethod(names.rubyTextGetter).invoke(ruby) as? String
                ?: return@mapNotNull null
            HostNativeRubySpan(start, end, text)
        }
    }

    private fun loadHostClass(name: String): Class<*> {
        val loaders = classLoaderProvider().distinct()
        var lastFailure: ClassNotFoundException? = null
        for (loader in loaders) {
            try {
                return Class.forName(name, false, loader)
            } catch (failure: ClassNotFoundException) {
                lastFailure = failure
            }
        }
        throw lastFailure ?: ClassNotFoundException(name)
    }

    private class PrepareContinuation(
        private val onFinished: (Throwable?) -> Unit
    ) : Continuation<Any?> {
        override val context: CoroutineContext = EmptyCoroutineContext

        override fun resumeWith(result: Result<Any?>) {
            onFinished(result.exceptionOrNull())
        }
    }
}

private fun defaultHostClassLoaders(): List<ClassLoader> = listOfNotNull(
    HostNativeRomanizationReader::class.java.classLoader,
    Thread.currentThread().contextClassLoader,
    ClassLoader.getSystemClassLoader()
)

/**
 * 将反射/宿主方法异常转为可诊断但不含歌词全文、配置或路径的安全摘要。
 * InvocationTargetException 会被解包；宿主方法执行异常只输出目标异常类型，避免把任意宿主消息写入日志。
 */
internal fun describeHostNativeRomanizationFailure(failure: Throwable): String {
    val invokedThroughReflection = failure is InvocationTargetException
    val root = unwrapInvocationTarget(failure)
    if (invokedThroughReflection) {
        return "宿主方法执行异常: ${root.javaClass.name}"
    }
    return when (root) {
        is ClassNotFoundException -> "宿主兼容类缺失: ${root.message?.take(160).orEmpty()}"
        is NoSuchMethodException -> "宿主方法签名不匹配: ${root.message?.substringBefore('(')?.take(160).orEmpty()}"
        is NoSuchFieldException -> "宿主字段不匹配: ${root.message?.take(160).orEmpty()}"
        is IllegalStateException -> "宿主数据结构不匹配: ${root.message?.lineSequence()?.firstOrNull()?.take(200).orEmpty()}"
        is SecurityException -> "反射访问被拒绝: ${root.javaClass.name}"
        is LinkageError -> "宿主兼容类链接失败: ${root.javaClass.name}"
        else -> "宿主原生罗马音读取失败: ${root.javaClass.name}"
    }
}

private fun unwrapInvocationTarget(failure: Throwable): Throwable {
    var current = failure
    val seen = HashSet<Throwable>()
    while (current is InvocationTargetException && seen.add(current)) {
        current = current.targetException ?: break
    }
    return current
}
