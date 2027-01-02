package com.spw.enhancedplayback.compat

import kotlinx.coroutines.flow.StateFlow
import org.pf4j.PluginManager
import org.pf4j.PluginState
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import javax.management.ObjectName

/**
 * 对 AMLL into SPW 1.4.4 已准备富文档的只读兼容读取器。
 *
 * AMLL 的公开 JMX 协议只接收 TTML，不导出自动生成的注解；生成结果存在于
 * AmllRuntime.presentation.document 的 lines/words/annotations，并经现有 displayLines()
 * 投影为显示 ruby。这里通过 MBean 的类加载器定位当前运行实例，只调用现有 getter 与只读
 * displayLines() 读取不可变快照，不调用生成器、不写状态、不修改 AMLL 文件。任何结构差异、
 * 停用或读取失败均返回 null，由调用方保留原 SPW 时间轴。
 */
internal object AmllPreparedLyricsReader {
    private const val TTML_RECEIVER = "io.github.gaboron.amllspw:type=TtmlReceiver,version=1"
    private const val PLUGIN_CLASS = "io.github.gaboron.amllspw.host.AmllPlugin"
    private const val AMLL_PLUGIN_ID = "io.github.gaboron.amllspw"

    private val lock = Any()
    private var cachedRuntime: WeakReference<Any>? = null
    private var cachedDocument: WeakReference<Any>? = null
    private var cachedTrackKey: String = ""
    private var cachedDisplay: AmllDisplayState? = null
    private var cachedSnapshot: AmllPreparedLyrics? = null

    /**
     * 同时返回 AMLL 是否启用与当前曲目 prepared 文档；两者不能再用可空 prepared 表示。
     * AMLL 启用但当前曲目未准备/未生成时返回 enabled=true、prepared=null，调用方必须保持 AMLL 来源且不显示罗马音。
     */
    fun readSource(
        trackId: String,
        path: String,
        onFailure: (Throwable) -> Unit = {}
    ): AmllSourceState {
        if (!isEnabled()) {
            synchronized(lock) {
                cachedRuntime = null
                cachedDocument = null
                cachedTrackKey = ""
                cachedDisplay = null
                cachedSnapshot = null
            }
            return AmllSourceState(enabled = false)
        }
        if (trackId.isBlank() && path.isBlank()) return AmllSourceState(enabled = true)
        val runtime = try {
            resolveRuntime()
        } catch (failure: Throwable) {
            onFailure(failure)
            null
        }
        if (runtime == null) {
            // PF4J 仍为启用但 AMLL 运行实例尚未就绪：保持 AMLL 来源，本轮无罗马音可显示。
            return AmllSourceState(enabled = isEnabled(), prepared = null)
        }
        val prepared = try {
            readRuntime(runtime, trackId, path, onFailure)
        } catch (failure: Throwable) {
            onFailure(failure)
            null
        }
        return AmllSourceState(enabled = true, prepared = prepared)
    }

    fun readCurrent(
        trackId: String,
        path: String,
        onFailure: (Throwable) -> Unit = {}
    ): AmllPreparedLyrics? = readSource(trackId, path, onFailure).prepared

    /**
     * AMLL 启停以同一宿主 PF4J PluginManager 中的插件状态为主要依据；无法读取包装器时回退到
     * TtmlReceiver MBean 协议是否注册且 Active。状态每轮只做只读查询，不额外启动高频线程。
     */
    fun isEnabled(): Boolean {
        val stateName = runCatching {
            resolvePf4jPluginManager()?.getPlugin(AMLL_PLUGIN_ID)?.pluginState?.name
        }.getOrNull()
        return resolveAmllEnabledState(stateName, isTtmlReceiverActive())
    }

    private fun resolveRuntime(): Any? {
        val server = ManagementFactory.getPlatformMBeanServer()
        val name = ObjectName(TTML_RECEIVER)
        if (!server.isRegistered(name)) return null
        if (Integer.valueOf(1) != server.getAttribute(name, "ProtocolVersion")) return null
        if (java.lang.Boolean.TRUE != server.getAttribute(name, "Active")) return null

        val candidates = buildList {
            resolvePf4jPluginLoader()?.let(::add)
            runCatching { server.getClassLoaderFor(name) }.getOrNull()?.let(::add)
            Thread.getAllStackTraces().keys.firstOrNull { it.name == "amll-lyrics-io" }
                ?.contextClassLoader?.let(::add)
            Thread.currentThread().contextClassLoader?.let(::add)
        }.distinct()
        val pluginClass = candidates.firstNotNullOfOrNull { loader ->
            runCatching { Class.forName(PLUGIN_CLASS, false, loader) }.getOrNull()
        } ?: error("AMLL runtime classloader unavailable")
        val field = pluginClass.getDeclaredField("current").apply { isAccessible = true }
        return field.get(null) ?: return null
    }

    /**
     * PF4J 为每个插件创建隔离的 PluginClassLoader；从本插件同一个宿主 PluginManager 查询
     * AMLL 已加载的类加载器，避免依赖宿主全局 Class.forName 或线程上下文。
     */
    private fun resolvePf4jPluginManager(): PluginManager? = runCatching {
        val ownLoader = AmllPreparedLyricsReader::class.java.classLoader
        val field = ownLoader.javaClass.getDeclaredField("pluginManager").apply { isAccessible = true }
        field.get(ownLoader) as? PluginManager
    }.getOrNull()

    private fun resolvePf4jPluginLoader(): ClassLoader? = runCatching {
        val manager = resolvePf4jPluginManager() ?: return@runCatching null
        manager.getPluginClassLoader(AMLL_PLUGIN_ID) ?: manager.getPlugin(AMLL_PLUGIN_ID)?.pluginClassLoader
    }.getOrNull()

    private fun isTtmlReceiverActive(): Boolean = runCatching {
        val server = ManagementFactory.getPlatformMBeanServer()
        val name = ObjectName(TTML_RECEIVER)
        server.isRegistered(name) &&
            Integer.valueOf(1) == server.getAttribute(name, "ProtocolVersion") &&
            java.lang.Boolean.TRUE == server.getAttribute(name, "Active")
    }.getOrDefault(false)

    private fun readRuntime(
        runtime: Any,
        trackId: String,
        path: String,
        onFailure: (Throwable) -> Unit
    ): AmllPreparedLyrics? {
        val flow = runtime.javaClass.getMethod("getPresentation").invoke(runtime) as? StateFlow<*>
            ?: error("AMLL presentation flow unavailable")
        val presentation = flow.value ?: return null
        val trackKey = presentation.callGetter("getTrackKey") as? String ?: return null
        if (!amllPreparedMatchesTrack(trackKey, trackId, path)) return null
        val document = presentation.callGetter("getDocument") ?: return null
        val display = readDisplayState(runtime, document)

        synchronized(lock) {
            if (cachedRuntime?.get() === runtime && cachedDocument?.get() === document &&
                cachedTrackKey == trackKey && cachedDisplay == display) {
                return cachedSnapshot
            }
        }
        val parsed = try {
            extract(trackKey, document, display)
        } catch (failure: Throwable) {
            onFailure(failure)
            null
        }
        synchronized(lock) {
            cachedRuntime = WeakReference(runtime)
            cachedDocument = WeakReference(document)
            cachedTrackKey = trackKey
            cachedDisplay = display
            cachedSnapshot = parsed
        }
        return parsed
    }

    /**
     * 读取 AMLL 当前渲染实际采用的显示选项。全局 romanization 与日语注音方式只影响显示，
     * 切换时 AMLL 可能不重建 document，因此它们必须参与投影快照的缓存键，而不能只按文档缓存。
     */
    private fun readDisplayState(runtime: Any, document: Any): AmllDisplayState {
        val preferences = runtime.callGetter("getPreferences")
            ?: error("AMLL preferences unavailable")
        val options = (preferences.callGetter("getOptions") as? StateFlow<*>)?.value
            ?: error("AMLL render options unavailable")
        val japaneseMode = options.callGetter("getJapaneseRubyMode")
            ?: error("AMLL Japanese ruby mode unavailable")
        val japaneseDocument = !(document.callGetter("getCantonese") == true) &&
            (documentHasJapaneseMetadata(document) || documentHasKana(document))
        return AmllDisplayState(
            romanization = options.callGetter("getRomanization") as? Boolean
                ?: error("AMLL romanization option unavailable"),
            japaneseShowRoman = japaneseMode.callGetter("getShowRoman") as? Boolean
                ?: error("AMLL Japanese roman mode unavailable"),
            japaneseShowFurigana = japaneseMode.callGetter("getShowFurigana") as? Boolean
                ?: error("AMLL Japanese furigana mode unavailable"),
            japaneseDocument = japaneseDocument
        )
    }

    private fun documentHasJapaneseMetadata(document: Any): Boolean {
        val metadata = document.callGetter("getMetadata") as? List<*> ?: return false
        return metadata.any { raw ->
            val meta = raw ?: return@any false
            if (meta.callGetter("getKey") != "language") return@any false
            val values = meta.callGetter("getValues") as? List<*> ?: return@any false
            values.any { value ->
                (value as? String)?.trim()?.lowercase()
                    ?.split('-', '_')?.firstOrNull() in setOf("ja", "jpn")
            }
        }
    }

    private fun documentHasKana(document: Any): Boolean {
        val lines = document.callGetter("getLines") as? List<*> ?: return false
        return lines.any { raw ->
            val line = raw ?: return@any false
            val original = line.callGetter("getText") as? String ?: return@any false
            original.any { c -> c in 'ぁ'..'ゖ' || c in 'ァ'..'ヺ' || c in 'ｦ'..'ﾝ' }
        }
    }

    /**
     * 只读投影 AMLL prepared 文档；internal 以便 JVM 夹具走与生产完全相同的反射映射。
     * 大屏实际显示罗马音来自 `document.displayLines().ruby`（native Line::ruby() = word ruby + annotations）。
     * 优先读取该真实投影；若内部方法不可用/返回结构不符，才使用与 native 同规则的
     * [projectAmllDisplayRuby] 回退。原始 annotations 与 line.romanization 继续独立保留。
     */
    internal fun extract(trackKey: String, document: Any, display: AmllDisplayState): AmllPreparedLyrics {
        val lines = document.callGetter("getLines") as? List<*> ?: error("AMLL document lines unavailable")
        val displayRubyRows = readDisplayRubyRows(document, lines.size)
        val projected = lines.mapIndexedNotNull { index, item ->
            val line = item ?: return@mapIndexedNotNull null
            val original = line.callGetter("getText") as? String ?: return@mapIndexedNotNull null
            val annotations = line.callGetter("getAnnotations") as? List<*> ?: emptyList<Any>()
            val mapped = annotations.mapNotNull(::readAnnotation)
            val words = (line.callGetter("getWords") as? List<*>)?.mapNotNull(::readWord).orEmpty()
            val displayRuby = displayRubyRows?.getOrNull(index)
                ?: projectAmllDisplayRuby(words, mapped)
            val romanizationSyllables = (line.callGetter("getRomanizationSyllables") as? List<*>)
                ?.mapNotNull(::readSyllable).orEmpty()
            AmllPreparedLine(
                startMs = (line.callGetter("getStartMs") as? Number)?.toLong() ?: 0L,
                endMs = (line.callGetter("getEndMs") as? Number)?.toLong() ?: 0L,
                original = original,
                annotations = mapped,
                translation = line.callGetter("getTranslation") as? String ?: "",
                romanization = line.callGetter("getRomanization") as? String ?: "",
                displayRuby = displayRuby,
                romanizationSyllables = romanizationSyllables,
                romanizationAbove = line.callGetter("getRomanizationAbove") == true,
                words = words
            )
        }
        return AmllPreparedLyrics(trackKey = trackKey, lines = projected, display = display)
    }

    private fun readDisplayRubyRows(document: Any, expectedLines: Int): List<List<AmllLyricAnnotation>>? {
        val method = document.javaClass.declaredMethods.firstOrNull { candidate ->
            candidate.name.startsWith("displayLines\$") &&
                candidate.parameterTypes.size == 1 &&
                candidate.parameterTypes[0] == String::class.java
        } ?: return null
        return runCatching {
            if (!method.trySetAccessible()) return@runCatching null
            val rows = method.invoke(document, "zh-CN") as? List<*> ?: return@runCatching null
            if (rows.size != expectedLines) return@runCatching null
            rows.map { row ->
                val ruby = (row ?: return@runCatching null).callGetter("getRuby") as? List<*>
                    ?: return@runCatching null
                ruby.mapNotNull(::readAnnotation)
            }
        }.getOrNull()
    }

    private fun readAnnotation(value: Any?): AmllLyricAnnotation? {
        val annotation = value ?: return null
        val start = (annotation.callGetter("getStart") as? Number)?.toInt() ?: return null
        val end = (annotation.callGetter("getEnd") as? Number)?.toInt() ?: return null
        val rawSyllables = annotation.callGetter("getSyllables") as? List<*> ?: emptyList<Any>()
        val syllables = rawSyllables.mapNotNull(::readSyllable)
        return AmllLyricAnnotation(
            start = start,
            end = end,
            text = syllables.joinToString("") { it.text },
            generated = annotation.callGetter("getGenerated") == true,
            syllables = syllables,
            distribute = annotation.callGetter("getDistribute") == true
        )
    }

    private fun readSyllable(value: Any?): AmllSyllable? {
        val syllable = value ?: return null
        val text = syllable.callGetter("getText") as? String ?: return null
        return AmllSyllable(
            text = text,
            startMs = (syllable.callGetter("getStartMs") as? Number)?.toLong() ?: 0L,
            endMs = (syllable.callGetter("getEndMs") as? Number)?.toLong() ?: 0L,
            timed = syllable.callGetter("getTimed") == true
        )
    }

    private fun readWord(value: Any?): AmllPreparedWord? {
        val word = value ?: return null
        val text = word.callGetter("getText") as? String ?: return null
        val ruby = word.callGetter("getRuby") as? String ?: ""
        val syllables = (word.callGetter("getRubySyllables") as? List<*>)
            ?.mapNotNull(::readSyllable).orEmpty()
        return AmllPreparedWord(text = text, ruby = ruby, rubySyllables = syllables)
    }

    private fun Any.callGetter(name: String): Any? =
        javaClass.getMethod(name).invoke(this)
}

/**
 * PF4J 状态优先：STARTED 为运行中；RESOLVED/CREATED 为已加载待启动阶段，仍视为 AMLL 启用以避免
 * 加载窗口回退到宿主来源；DISABLED/STOPPED/FAILED/UNLOADED 视为关闭。读取不到包装器时使用
 * TtmlReceiver 的 Active 信号回退。
 */
internal fun resolveAmllEnabledState(pluginStateName: String?, ttmlReceiverActive: Boolean): Boolean = when (pluginStateName) {
    PluginState.STARTED.name, PluginState.RESOLVED.name, PluginState.CREATED.name -> true
    PluginState.DISABLED.name, PluginState.STOPPED.name, PluginState.FAILED.name, PluginState.UNLOADED.name -> false
    else -> ttmlReceiverActive
}
