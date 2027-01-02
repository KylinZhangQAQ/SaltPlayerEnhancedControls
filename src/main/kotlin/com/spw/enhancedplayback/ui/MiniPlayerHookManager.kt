@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.enhancedplayback.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.spw.enhancedplayback.compat.HostMiniPlayerScanner
import com.spw.enhancedplayback.compat.MiniPlayerTargets
import com.spw.enhancedplayback.config.ConfigStore
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.config.PluginConfig
import kotlinx.coroutines.delay
import java.lang.ref.WeakReference
import kotlin.math.roundToInt
import com.spw.enhancedplayback.logger.LogLevel
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricsParser
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
import com.spw.enhancedplayback.lyrics.TransliterationDisplayContext
import com.spw.enhancedplayback.lyrics.TransliterationDisplayPolicy
import com.spw.enhancedplayback.lyrics.preferredRomanization
import com.spw.enhancedplayback.lyrics.preferredTranslation
import com.spw.enhancedplayback.playback.PlaybackStateHub
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.Text
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi
import com.xuncorp.spw.workshop.api.WorkshopApi
import com.xuncorp.spw.workshop.api.hook.HookHandle
import com.xuncorp.spw.workshop.api.hook.MethodHook
import com.xuncorp.spw.workshop.api.hook.MethodHookParam
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private enum class MiniBarMode {
    MINI_LYRICS,
    TITLE
}

internal fun shouldWantMiniLyrics(
    miniLyricsEnabled: Boolean,
    restoreOnHover: Boolean,
    hovered: Boolean,
    menuPopupOpen: Boolean
): Boolean = miniLyricsEnabled && !menuPopupOpen && !(restoreOnHover && hovered)

/**
 * 判断底栏控制按钮是否已就绪以让位给全宽迷你歌词：
 * - 若宿主无需替换控制栏（hasOriginalControlMethod == false）-> 直接就绪；
 * - 若控制栏当前未挂载（例如 SPW 1.21.0+ 非悬停态下宿主自动卸载了 MiniPlayerControl，
 *   或在淡出中途被宿主提前卸载）-> 视为已隐藏就绪，杜绝 controlsFullyHidden 永久卡死在 false；
 * - 若控制栏已挂载 -> 等待其淡出动画完成（controlsFullyHidden == true）再释放全宽，避免挤压裁切。
 */
internal fun isControlsReadyForMiniLyrics(
    controlsSlotMounted: Boolean,
    controlsFullyHidden: Boolean,
    hasOriginalControlMethod: Boolean
): Boolean = !hasOriginalControlMethod || !controlsSlotMounted || controlsFullyHidden

/**
 * 判断底栏文本区域是否应由插件接管并隐藏宿主原生同级 Column：
 * - 在 Salt Player 1.21.0+（原生底栏内嵌原生迷你歌词）下，仅当插件「启用迷你歌词」开启时接管；
 *   一旦用户关闭插件迷你歌词，立即释放接管并恢复原生 Column 与父 Row Modifier，使原生迷你歌词实时恢复显示；
 * - 在 Salt Player 1.20.x（无原生迷你歌词）下，保持原有「滚动标题或迷你歌词任一开启即接管」行为。
 */
internal fun shouldTakeOverMiniPlayerTextArea(
    miniLyricsEnabled: Boolean,
    scrollingTitleEnabled: Boolean,
    hostHasNativeMiniLyrics: Boolean
): Boolean = if (hostHasNativeMiniLyrics) {
    miniLyricsEnabled
} else {
    miniLyricsEnabled || scrollingTitleEnabled
}

/**
 * 可测试、幂等的宿主 LayoutNode Modifier 抑制与恢复控制器：
 * - 严格记录首次替换前的原始 Modifier，绝不将已隐藏的 Modifier 重复保存为原始值；
 * - 支持多次开关切换、Compose 重组覆盖、窗口重建和组件销毁兜底恢复；
 * - 仅在目标节点当前 Modifier 仍为插件施加的实例时执行恢复，避免误覆写宿主新状态。
 */
internal class NativeColumnSuppressionController<N : Any, M : Any>(
    private val getModifier: (N) -> M?,
    private val setModifier: (N, M) -> Unit,
    private val makeClipped: (M) -> M,
    private val makeHidden: (M) -> M
) {
    private var parentNode: N? = null
    private var parentOriginal: M? = null
    private var parentApplied: M? = null

    private var siblingNode: N? = null
    private var siblingOriginal: M? = null
    private var siblingApplied: M? = null

    val isSuppressed: Boolean
        get() = siblingApplied != null

    /**
     * 幂等施加抑制：返回 true 表示本次实际修改了同级原生 Column（可用于日志采样）。
     */
    fun applySuppression(parent: N, sibling: N?): Boolean {
        if (parentNode !== null && parentNode !== parent) {
            restoreNode(parentNode, parentOriginal, parentApplied)
            parentNode = null
            parentOriginal = null
            parentApplied = null
        }
        val currentParentMod = getModifier(parent)
        if (currentParentMod != null && currentParentMod !== parentApplied) {
            val clipped = makeClipped(currentParentMod)
            parentNode = parent
            parentOriginal = currentParentMod
            parentApplied = clipped
            setModifier(parent, clipped)
        }

        if (sibling == null) return false
        if (siblingNode !== null && siblingNode !== sibling) {
            restoreNode(siblingNode, siblingOriginal, siblingApplied)
            siblingNode = null
            siblingOriginal = null
            siblingApplied = null
        }
        val currentSibMod = getModifier(sibling) ?: return false
        if (currentSibMod === siblingApplied) {
            return false
        }
        val hidden = makeHidden(currentSibMod)
        siblingNode = sibling
        siblingOriginal = currentSibMod
        siblingApplied = hidden
        setModifier(sibling, hidden)
        return true
    }

    /**
     * 幂等恢复父 Row 与同级原生 Column 的原始 Modifier：返回 true 表示本次实际恢复了同级原生 Column。
     */
    fun restoreAll(): Boolean {
        val restoredSibling = restoreNode(siblingNode, siblingOriginal, siblingApplied)
        siblingNode = null
        siblingOriginal = null
        siblingApplied = null

        restoreNode(parentNode, parentOriginal, parentApplied)
        parentNode = null
        parentOriginal = null
        parentApplied = null
        return restoredSibling
    }

    private fun restoreNode(node: N?, original: M?, applied: M?): Boolean {
        if (node == null || original == null || applied == null) return false
        val current = getModifier(node)
        if (current === applied) {
            setModifier(node, original)
            return true
        }
        return false
    }
}

/**
 * 仅追踪在 MiniPlayerMenu 组合期间读取过的 PopupState（WeakHashMap 自动防内存泄漏）：
 * 当底栏三个点菜单或底栏弹窗展开时锁定底栏稳定显示，防止 Popup 接管指针焦点触发
 * 「悬停丢失 -> 卸载菜单 -> 悬停恢复 -> 重新弹出」的无限闪烁闭环。
 */
internal class MenuPopupTracker {
    private val lock = Any()
    private val tracked = java.util.WeakHashMap<Any, Boolean>()

    fun registerAndEvaluate(popup: Any, isExpanded: Boolean): Boolean = synchronized(lock) {
        tracked[popup] = isExpanded
        tracked.values.any { it }
    }

    fun onPopupStateChanged(popup: Any, expanded: Boolean): Boolean? = synchronized(lock) {
        if (!tracked.containsKey(popup)) return null
        tracked[popup] = expanded
        tracked.values.any { it }
    }

    fun clear() = synchronized(lock) {
        tracked.clear()
    }
}

/**
 * 宿主原生悬停模型的一次只读快照：targetTimeMs 已由宿主按当前时长与悬停位置算好；
 * anchorPacked 为指针锚点两个 float 编码的 packed long，仅供复制原生提示框定位。
 */
internal data class NativeSeekbarHoverSnapshot(
    val targetTimeMs: Long,
    val anchorPacked: Long
)

/**
 * 仅当迷你歌词存在原文且第二行展示真实翻译或音译时，才为第二行启用独立跑马灯；
 * 翻译缺失时的回退副标题、纯翻译歌词的副标题以及标题模式下的歌手名均保持普通省略号显示。
 */
internal fun shouldScrollSecondaryLyric(
    line: LyricLine?,
    cfg: MiniLyricsConfig,
    transliterationContext: TransliterationDisplayContext = TransliterationDisplayContext()
): Boolean {
    line ?: return false
    val original = line.text.trim().takeUnless { LyricsParser.isEmptyPlaceholder(it) }.orEmpty()
    if (original.isEmpty()) return false
    val hasTranslation = cfg.showTranslation && !line.preferredTranslation().isNullOrEmpty()
    val policy = TransliterationDisplayPolicy.resolve(cfg, transliterationContext)
    val hasTransliteration = policy.allowsRomanization(original) && !line.preferredRomanization().isNullOrEmpty()
    return hasTranslation || hasTransliteration
}

/**
 * 底部播放栏 UI Hook 管理器：
 * - 统一管理「歌曲名称自动滚动」与「迷你歌词模式」，使用单一文本区域，杜绝重复绘制与文字残留
 * - 严格还原 SPW 原生底栏曲名排版（SaltTheme.textStyles.main.fontSize * 1.1f + FontWeight.Bold + 2.dp 间距）
 * - 封面缩略图完全保留在宿主外层，不做任何替换或尺寸变更
 * - 全底栏悬停 120ms 防抖监听，配合柔和淡入淡出过渡（歌词 250ms/200ms，按钮 200ms/150ms）
 * - 功能关闭或插件停用时立即注销全部 Hook 恢复原生底栏
 */
class MiniPlayerHookManager(
    private val configStore: ConfigStore,
    private val playbackHub: PlaybackStateHub,
    private val lyricsCoordinator: MiniLyricsCoordinator,
    private val logger: PluginLogger
) : AutoCloseable {

    private val lock = Any()
    private val active = AtomicBoolean(false)
    private val handles = mutableListOf<HookHandle>()
    private val isBarHovered = MutableStateFlow(false)
    private val isMenuPopupOpen = MutableStateFlow(false)
    private val controlsSlotMounted = MutableStateFlow(false)
    private val controlsFullyHidden = MutableStateFlow(false)
    private val lyricsStillVisible = MutableStateFlow(false)
    private val animationPreviewNonce = MutableStateFlow(0)
    private val menuPopupTracker = MenuPopupTracker()

    private var targets: MiniPlayerTargets? = null
    private var originalControlMethod: Method? = null
    private var originalMenuWrapperMethod: Method? = null
    private var previewModelObserverHandle: HookHandle? = null
    private var previewPopupHandle: HookHandle? = null
    private var hoverTargetTimeGetter: Method? = null
    private var hoverAnchorStateGetter: Method? = null
    private var hoverAnchorPositionGetter: Method? = null
    private val nativeHoverSnapshot = MutableStateFlow<NativeSeekbarHoverSnapshot?>(null)
    private var hoverExitTask: ScheduledFuture<*>? = null
    @Volatile
    private var lastCollapsedBarState: Boolean? = null
    @Volatile
    private var lastAnimationSignature: String? = null
    @Volatile
    private var activeTitleOverlayRestorer: (() -> Unit)? = null

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "spw-enhanced-ui-hooks").apply { isDaemon = true }
    }

    fun start() {
        active.set(true)
        val initialMini = configStore.config.value.miniLyrics
        lastAnimationSignature = "${initialMini.animationType.value}:${initialMini.animationDurationMs}"
        worker.execute { syncHooks() }
    }

    fun onConfigChanged() {
        if (!active.get()) return
        val mini = configStore.config.value.miniLyrics
        val signature = "${mini.animationType.value}:${mini.animationDurationMs}"
        val prev = lastAnimationSignature
        lastAnimationSignature = signature
        if (prev != null && prev != signature) {
            // 设置中切换动画类型或时长后立即在底栏触发一次不干扰播放状态的实时预览过渡
            animationPreviewNonce.value = animationPreviewNonce.value + 1
        }
        worker.execute { syncHooks() }
    }

    private fun syncHooks() = synchronized(lock) {
        if (!active.get()) return@synchronized
        val cfg = configStore.config.value
        val needUiHooks = cfg.scrollingTitle.enabled || cfg.miniLyrics.enabled ||
            cfg.miniLyrics.seekbarPreviewEnabled

        if (!needUiHooks) {
            if (handles.isNotEmpty() || previewModelObserverHandle != null || previewPopupHandle != null) {
                logger.info(TAG, "滚动标题、迷你歌词与进度条歌词预览均已关闭，注销底栏 UI Hook 恢复原生界面。")
                uninstallHooksLocked()
            }
            return@synchronized
        }

        val hasPermission = runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
        }.getOrDefault(false)
        if (!hasPermission) {
            logger.warn(TAG, "缺少 CLASS_TRANSFORM 权限，跳过底栏 UI Hook 注册。")
            return@synchronized
        }

        if (handles.isEmpty()) {
            val resolved = targets ?: discoverTargetsLocked()
            if (resolved == null) {
                logger.warn(TAG, "未能识别当前宿主版本的底栏组件结构，已安全降级为原生底栏。")
                return@synchronized
            }
            installHooksLocked(resolved)
        }

        syncSeekbarPreviewHookLocked()
    }

    private fun discoverTargetsLocked(): MiniPlayerTargets? {
        return try {
            val archive = HostMiniPlayerScanner.resolveHostArchivePath()
            if (archive == null) {
                logger.warn(TAG, "无法定位宿主程序包路径，跳过底栏字节码扫描。")
                return null
            }
            val found = HostMiniPlayerScanner.scanArchive(archive)
            if (found != null) {
                targets = found
                logger.info(
                    TAG,
                    "宿主底栏结构扫描成功: hoverHook=${found.hoverStateClass != null}, " +
                        "menuWrapper=${found.menuWrapperClass != null}, " +
                        "seekbarPreviewHook=${found.timeHoverMethod != null}, " +
                        "layout=${if (found.trackInfoMethod != null) "1.21+(MiniPlayerTrackInfo)" else "1.20(Collapse)"}"
                )
            }
            found
        } catch (t: Throwable) {
            logger.error(TAG, "扫描宿主底栏结构时发生异常", t)
            null
        }
    }

    private fun installHooksLocked(t: MiniPlayerTargets) {
        try {
            val hostCl = Thread.currentThread().contextClassLoader
            originalControlMethod = Class.forName(t.controlClass, false, hostCl).declaredMethods.firstOrNull { m ->
                m.name == t.controlMethod && m.parameterCount == 4
            }?.apply { isAccessible = true }

            if (t.menuWrapperClass != null && t.menuWrapperMethod != null) {
                originalMenuWrapperMethod = Class.forName(t.menuWrapperClass, false, hostCl).declaredMethods.firstOrNull { m ->
                    m.name == t.menuWrapperMethod && m.parameterCount == 5
                }?.apply { isAccessible = true }
            }

            // 1. 全底栏悬停状态只读观察 Hook
            if (t.hoverStateClass != null && t.hoverSetterMethod != null) {
                handles += WorkshopApi.hookRegistrar.hookMethod(
                    className = t.hoverStateClass,
                    methodName = t.hoverSetterMethod,
                    parameterTypes = listOf("boolean"),
                    callback = object : MethodHook(HOOK_PRIORITY) {
                        override fun after(call: MethodHookParam) {
                            val hovered = call.args.firstOrNull() as? Boolean ?: return
                            onHostHoverChanged(hovered)
                        }
                    }
                )
            }

            // 2. 在 MiniPlayerCoverItem 内唯一（1 call）的 AnimatedVisibility（封面占位）之后插入占满剩余宽度的 Box：
            //    外层固定 Box(Modifier.fillMaxWidth().clipToBounds()) 始终吃满 Row 剩余宽度，
            //    使紧随其后的宿主原生文字 Column 约束宽度恒为 0px，彻底杜绝文字重叠与残影，同时 100% 保留封面与交互。
            handles += WorkshopApi.hookRegistrar.afterComposable(
                className = "androidx.compose.animation.AnimatedVisibilityKt",
                methodName = "AnimatedVisibility",
                inClass = t.coverItemClass,
                parameterTypes = listOf(
                    "androidx.compose.foundation.layout.RowScope",
                    "boolean",
                    "androidx.compose.ui.Modifier",
                    "androidx.compose.animation.EnterTransition",
                    "androidx.compose.animation.ExitTransition",
                    "java.lang.String",
                    "kotlin.jvm.functions.Function3"
                ),
                priority = HOOK_PRIORITY
            ) { call ->
                val isCollapsedBar = call.getArgument(1, Boolean::class.java) ?: true
                val prevCollapsed = lastCollapsedBarState
                if (prevCollapsed != null && prevCollapsed != isCollapsedBar) {
                    // 从播放大屏返回底栏或进入大屏时立即复位悬停态，防止缺失 PointerEventType.Exit 导致迷你歌词卡在曲名模式
                    resetHoverState(if (isCollapsedBar) "return_to_mini_bar" else "enter_fullscreen")
                }
                lastCollapsedBarState = isCollapsedBar
                if (isCollapsedBar) {
                    EnhancedMiniPlayerTextArea()
                }
            }

            // 3. 播放控制按钮区域（柔和淡入淡出：淡入 200ms / 淡出 150ms）
            if (originalControlMethod != null) {
                handles += WorkshopApi.hookRegistrar.replaceComposable(
                    className = t.controlClass,
                    methodName = t.controlMethod,
                    inClass = t.miniPlayerClass,
                    parameterTypes = listOf("androidx.compose.ui.Modifier"),
                    priority = HOOK_PRIORITY
                ) { call ->
                    EnhancedMiniPlayerControlsSlot(call)
                }
            }

            // 4. 右侧菜单按钮区域（迷你歌词非悬停时柔和淡出释放整栏宽度，悬停或菜单展开时稳定保持）
            if (t.menuWrapperClass != null && t.menuWrapperMethod != null && originalMenuWrapperMethod != null) {
                handles += WorkshopApi.hookRegistrar.replaceComposable(
                    className = t.menuWrapperClass,
                    methodName = t.menuWrapperMethod,
                    inClass = t.miniPlayerClass,
                    parameterTypes = listOf("kotlin.jvm.functions.Function0", "androidx.compose.ui.Modifier"),
                    priority = HOOK_PRIORITY
                ) { call ->
                    EnhancedMiniPlayerMenuSlot(call)
                }

                // 5. 只读观察 Salt UI PopupState：仅记录 MiniPlayerMenu 组合期间关联的 PopupState，
                //    在三个点菜单等底栏弹窗展开期间锁定底栏不淡出/不卸载，彻底消除菜单与底栏同步闪烁。
                handles += WorkshopApi.hookRegistrar.hookMethod(
                    className = POPUP_STATE_CLASS,
                    methodName = "getExpend",
                    parameterTypes = emptyList(),
                    callback = object : MethodHook(HOOK_PRIORITY) {
                        override fun after(call: MethodHookParam) {
                            if (IN_MINI_PLAYER_MENU_COMPOSITION.get() != true) return
                            val popup = call.thisObject ?: return
                            val expanded = call.result as? Boolean ?: return
                            val anyOpen = menuPopupTracker.registerAndEvaluate(popup, expanded)
                            if (isMenuPopupOpen.value != anyOpen) {
                                isMenuPopupOpen.value = anyOpen
                            }
                        }
                    }
                )
                handles += WorkshopApi.hookRegistrar.hookMethod(
                    className = POPUP_STATE_CLASS,
                    methodName = "setExpend",
                    parameterTypes = listOf("boolean"),
                    callback = object : MethodHook(HOOK_PRIORITY) {
                        override fun after(call: MethodHookParam) {
                            val popup = call.thisObject ?: return
                            val expanded = call.args.firstOrNull() as? Boolean ?: return
                            val anyOpen = menuPopupTracker.onPopupStateChanged(popup, expanded) ?: return
                            if (isMenuPopupOpen.value != anyOpen) {
                                isMenuPopupOpen.value = anyOpen
                                logger.logSampled(
                                    "menu_popup",
                                    500L,
                                    LogLevel.DEBUG,
                                    TAG,
                                    "底栏菜单弹窗状态变更: open=$anyOpen"
                                )
                            }
                        }
                    }
                )
            }

            logger.info(TAG, "底栏 UI Hook 注册成功，共安装 ${handles.size} 个 Hook。")
        } catch (failure: Throwable) {
            logger.error(TAG, "底栏 UI Hook 注册失败，正在回滚已安装 Hook。", failure)
            uninstallHooksLocked()
        }
    }

    /**
     * 进度条歌词预览使用两个独立的预览专用 Hook，只在预览开启且宿主结构定位成功时安装：
     * 1. 普通方法 after Hook 只读原生悬停模型，取得宿主已计算好的目标毫秒时间与锚点；
     * 2. 在原生提示内部唯一的 Popup 调用之后追加增强卡片。
     *    原生调用使用了 Compose 默认参数，replaceComposable 会被官方 API 跳过；afterComposable 则在
     *    同锚点、同窗口层级最后绘制不透明增强卡片，自然覆盖原生纯时间提示，不修改宿主参数或行为。
     * MiniTimeHoverPopup 自身有两个调用点，不能按整类唯一替换；这种拆分既绕过该限制，又绝不替换
     * MiniTimeSeekbar 的指针手势、时间计算、点击、拖动或 Seek 逻辑。注册失败只降级预览，保留原 6 个 Hook。
     */
    private fun syncSeekbarPreviewHookLocked() {
        val enabled = active.get() && configStore.config.value.miniLyrics.seekbarPreviewEnabled
        val t = targets
        if (!enabled || t == null || t.timeHoverOwnerClass == null ||
            t.timeHoverMethod == null || t.timeHoverModelClass == null) {
            releaseSeekbarPreviewHookLocked()
            return
        }
        if (previewModelObserverHandle != null && previewPopupHandle != null) return
        try {
            val hostCl = Thread.currentThread().contextClassLoader
            val modelClass = Class.forName(t.timeHoverModelClass, false, hostCl)
            val targetTimeGetter = modelClass.declaredMethods.firstOrNull { method ->
                method.name == HOVER_TARGET_TIME_METHOD && method.parameterCount == 0 &&
                    method.returnType == java.lang.Long.TYPE
            }?.apply { isAccessible = true } ?: error("未找到原生悬停目标时间 getter")
            val anchorStateGetter = modelClass.declaredMethods.firstOrNull { method ->
                method.name == HOVER_ANCHOR_STATE_METHOD && method.parameterCount == 0 &&
                    method.returnType.name.startsWith("com.xuncorp.voxzen.ui.player.mini.")
            }?.apply { isAccessible = true } ?: error("未找到原生悬停锚点状态 getter")
            val anchorPositionGetter = anchorStateGetter.returnType.declaredMethods.firstOrNull { method ->
                method.name == HOVER_ANCHOR_POSITION_METHOD && method.parameterCount == 0 &&
                    method.returnType == java.lang.Long.TYPE
            }?.apply { isAccessible = true } ?: error("未找到原生悬停锚点坐标 getter")

            hoverTargetTimeGetter = targetTimeGetter
            hoverAnchorStateGetter = anchorStateGetter
            hoverAnchorPositionGetter = anchorPositionGetter
            previewModelObserverHandle = WorkshopApi.hookRegistrar.hookMethod(
                className = t.timeHoverOwnerClass,
                methodName = HOVER_MODEL_STATE_READER_METHOD,
                parameterTypes = listOf("androidx.compose.runtime.MutableState"),
                callback = object : MethodHook(HOOK_PRIORITY) {
                    override fun after(call: MethodHookParam) {
                        val model = call.result
                        if (model == null) {
                            nativeHoverSnapshot.value = null
                            return
                        }
                        val targetTimeMs = runCatching { targetTimeGetter.invoke(model) as? Long }.getOrNull()
                        val anchorPacked = runCatching {
                            val anchorState = anchorStateGetter.invoke(model)
                            anchorPositionGetter.invoke(anchorState) as? Long
                        }.getOrNull()
                        nativeHoverSnapshot.value = if (targetTimeMs != null && anchorPacked != null) {
                            NativeSeekbarHoverSnapshot(targetTimeMs, anchorPacked)
                        } else {
                            null
                        }
                    }
                }
            )
            previewPopupHandle = WorkshopApi.hookRegistrar.afterComposable(
                className = HOST_POPUP_COMPOSABLE_CLASS,
                methodName = "Popup",
                inClass = t.timeHoverOwnerClass,
                parameterTypes = listOf(
                    "androidx.compose.ui.window.PopupPositionProvider",
                    "kotlin.jvm.functions.Function0",
                    "androidx.compose.ui.window.PopupProperties",
                    "kotlin.jvm.functions.Function2"
                ),
                priority = HOOK_PRIORITY
            ) { call ->
                EnhancedSeekbarHoverPopup(call)
            }
            logger.info(TAG, "进度条歌词预览 Hook 注册成功（只读原生 Hover 模型 + 同锚点覆盖原生时间提示，不修改 Seek 链）。")
        } catch (failure: Throwable) {
            releaseSeekbarPreviewHookLocked()
            logger.warn(TAG, "进度条歌词预览 Hook 注册失败，保留原生时间提示与已有功能: ${failure.message}")
        }
    }

    private fun releaseSeekbarPreviewHookLocked() {
        val popup = previewPopupHandle
        val observer = previewModelObserverHandle
        previewPopupHandle = null
        previewModelObserverHandle = null
        runCatching { popup?.close() }.onFailure {
            logger.warn(TAG, "注销进度条歌词预览绘制 Hook 时出现异常: ${it.message}")
        }
        runCatching { observer?.close() }.onFailure {
            logger.warn(TAG, "注销进度条歌词预览只读观察 Hook 时出现异常: ${it.message}")
        }
        nativeHoverSnapshot.value = null
        hoverTargetTimeGetter = null
        hoverAnchorStateGetter = null
        hoverAnchorPositionGetter = null
    }

    /**
     * 仅绘制增强浮层；同锚点的最后绘制卡片覆盖原生纯时间提示，原生进度条本身保持不变。
     */
    @Composable
    private fun EnhancedSeekbarHoverPopup(@Suppress("UNUSED_PARAMETER") call: UiHookCall) {
        val cfg by configStore.config.collectAsState()
        val timeline by lyricsCoordinator.previewTimeline.collectAsState()
        val track by playbackHub.currentTrack.collectAsState()
        val hover by nativeHoverSnapshot.collectAsState()
        if (!cfg.miniLyrics.seekbarPreviewEnabled) return
        val snapshot = hover ?: return
        val (anchorX, anchorY) = decodeSeekbarPreviewAnchor(snapshot.anchorPacked)
        SideEffect {
            logger.logSampled(
                sampleKey = "seekbar_preview",
                minIntervalMs = 1000L,
                level = LogLevel.DEBUG,
                tag = TAG,
                message = "进度条歌词预览显示: target=${snapshot.targetTimeMs}ms, anchor=($anchorX,$anchorY), " +
                    "timelineTrack=${timeline.trackKey}, currentTrack=${track.stableKey}, lines=${timeline.lines.size}"
            )
        }

        SeekbarLyricPreviewPopup(
            targetTimeMs = snapshot.targetTimeMs,
            anchorOffsetX = anchorX,
            anchorOffsetY = anchorY,
            timeline = timeline,
            currentTrackKey = track.stableKey,
            cfg = cfg.miniLyrics
        )
    }

    private fun resetHoverState(reason: String) {
        synchronized(lock) {
            hoverExitTask?.cancel(false)
            hoverExitTask = null
            if (isBarHovered.value) {
                isBarHovered.value = false
                logger.logSampled("hover_reset", 1000L, LogLevel.DEBUG, TAG, "页面切换复位底栏悬停状态 (reason=$reason)")
            }
        }
    }

    private fun onHostHoverChanged(hovered: Boolean) {
        synchronized(lock) {
            hoverExitTask?.cancel(false)
            hoverExitTask = null
            if (hovered) {
                if (!isBarHovered.value) {
                    isBarHovered.value = true
                    logger.logSampled("hover", 1500L, LogLevel.DEBUG, TAG, "鼠标移入底部播放栏：恢复原始底栏显示")
                }
            } else {
                hoverExitTask = worker.schedule({
                    if (isBarHovered.value) {
                        isBarHovered.value = false
                        logger.logSampled("hover", 1500L, LogLevel.DEBUG, TAG, "鼠标移出底部播放栏：恢复迷你歌词模式")
                    }
                }, 120L, TimeUnit.MILLISECONDS)
            }
        }
    }

    @Composable
    private fun EnhancedMiniPlayerTextArea() {
        val cfg by configStore.config.collectAsState()
        val hostHasNativeMiniLyrics = targets?.trackInfoMethod != null
        val shouldTakeOver = shouldTakeOverMiniPlayerTextArea(
            miniLyricsEnabled = cfg.miniLyrics.enabled,
            scrollingTitleEnabled = cfg.scrollingTitle.enabled,
            hostHasNativeMiniLyrics = hostHasNativeMiniLyrics
        )

        // 幂等 Modifier 抑制与恢复控制器（提升在开关判断之前，确保动态关闭开关时立即恢复原生 Column）
        val suppressionController = remember { createNodeSuppressionController() }
        DisposableEffect(shouldTakeOver) {
            if (!shouldTakeOver) {
                lyricsStillVisible.value = false
                if (suppressionController.restoreAll()) {
                    logger.info(TAG, "插件增强迷你歌词已关闭，已立即恢复宿主原生底栏与原生迷你歌词区域。")
                }
            }
            onDispose {
                if (shouldTakeOver) {
                    lyricsStillVisible.value = false
                    resetHoverState("text_area_release")
                    if (suppressionController.restoreAll()) {
                        logger.info(TAG, "底栏增强文本区已卸载，已恢复宿主原生底栏 Modifier。")
                    }
                }
            }
        }

        if (!shouldTakeOver) {
            if (shouldEnableNativeTitleOverlay(
                    miniLyricsEnabled = cfg.miniLyrics.enabled,
                    scrollingTitleEnabled = cfg.scrollingTitle.enabled,
                    hostHasNativeMiniLyrics = hostHasNativeMiniLyrics
                )
            ) {
                NativeTitleMarqueeOverlay(cfg = cfg)
            }
            return
        }

        val track by playbackHub.currentTrack.collectAsState()
        val lyricsState by lyricsCoordinator.state.collectAsState()
        val hovered by isBarHovered.collectAsState()
        val menuPopupOpen by isMenuPopupOpen.collectAsState()
        val controlsMounted by controlsSlotMounted.collectAsState()
        val controlsHidden by controlsFullyHidden.collectAsState()
        val previewNonce by animationPreviewNonce.collectAsState()

        val lastLyricsSnapshotRef = remember { arrayOfNulls<MiniLyricsSlotSnapshot>(1) }
        // 将原文与翻译两行的滚动进度及打字机已播记录提升至稳定父组件，
        // 防止悬停超过 150ms 歌词分支卸载后滚动进度丢失或返回歌词时误重播 TYPEWRITER
        val primaryLyricProgress = remember { MarqueeProgressMemory() }
        val secondaryLyricProgress = remember { MarqueeProgressMemory() }
        val primaryTypewriterMemory = remember { TypewriterPlayedMemory() }
        val secondaryTypewriterMemory = remember { TypewriterPlayedMemory() }

        val songIdentity = remember(track.stableKey, track.title, track.artist) {
            SongIdentityState.fromTrack(track)
        }
        if (songIdentity.title.isBlank() && songIdentity.artist.isBlank() && lyricsState.currentLine == null) {
            SideEffect {
                if (lyricsStillVisible.value) lyricsStillVisible.value = false
            }
            return
        }

        val wantMiniLyrics = shouldWantMiniLyrics(
            miniLyricsEnabled = cfg.miniLyrics.enabled,
            restoreOnHover = cfg.miniLyrics.restoreOnHover,
            hovered = hovered,
            menuPopupOpen = menuPopupOpen
        )
        val controlsReadyForLyrics = isControlsReadyForMiniLyrics(
            controlsSlotMounted = controlsMounted,
            controlsFullyHidden = controlsHidden,
            hasOriginalControlMethod = originalControlMethod != null
        )
        val liveLyricsSnapshot = resolveMiniLyricsSlots(
            song = songIdentity,
            lyricsState = lyricsState,
            cfg = cfg.miniLyrics,
            scrollPaused = hovered && cfg.miniLyrics.restoreOnHover,
            previewNonce = previewNonce
        )
        val hasRenderableLyrics = liveLyricsSnapshot != null

        // 切歌时立即丢弃上一曲的缓存快照，杜绝旧歌曲残留在淡出层中
        val cachedSnapshot = lastLyricsSnapshotRef[0]
        if (cachedSnapshot != null && songIdentity.trackKey.isNotBlank() && cachedSnapshot.trackKey != songIdentity.trackKey) {
            lastLyricsSnapshotRef[0] = null
        }

        // 双向两段式切换时序：
        // - 鼠标移入（歌词 -> 标题）：先在全宽状态下将歌词纯透明淡出（150ms），待 lyricsAlpha <= 0.01f 后
        //   置 lyricsStillVisible = false，再让控制栏与菜单栏重新进入 Row 布局并与歌曲标题同步淡入（200ms），
        //   彻底杜绝歌词被提前裁切到歌曲标题窄宽度的问题。
        // - 鼠标移出（标题 -> 歌词）：先让标题与控制栏在原三段布局中同步淡出（150ms），待 controlsHidden = true
        //   且控制栏退出布局释放全宽后，再在全宽容器内淡入完整歌词（220ms）。
        val shouldShowLyrics = wantMiniLyrics && controlsReadyForLyrics && liveLyricsSnapshot != null
        if (shouldShowLyrics) {
            lastLyricsSnapshotRef[0] = liveLyricsSnapshot
        }
        val lyricsAlpha by animateFloatAsState(
            targetValue = if (shouldShowLyrics) 1f else 0f,
            animationSpec = tween(
                durationMillis = if (shouldShowLyrics) 220 else 150,
                easing = FastOutSlowInEasing
            )
        )
        val activeLyricsSnapshot = if (shouldShowLyrics) liveLyricsSnapshot else (lastLyricsSnapshotRef[0] ?: liveLyricsSnapshot)
        val isLyricsLayerActive = shouldShowLyrics || (lyricsAlpha > 0.01f && activeLyricsSnapshot != null)
        if (!isLyricsLayerActive && !shouldShowLyrics) {
            lastLyricsSnapshotRef[0] = null
        }
        SideEffect {
            if (lyricsStillVisible.value != isLyricsLayerActive) {
                lyricsStillVisible.value = isLyricsLayerActive
            }
        }

        val titleFadingOutForLyrics = wantMiniLyrics && !controlsReadyForLyrics && hasRenderableLyrics
        val shouldShowTitle = !isLyricsLayerActive && !titleFadingOutForLyrics
        val titleAlpha by animateFloatAsState(
            targetValue = if (shouldShowTitle) 1f else 0f,
            animationSpec = tween(
                durationMillis = if (shouldShowTitle) 200 else 150,
                easing = FastOutSlowInEasing
            )
        )

        val titleSnapshot = resolveTitleBarSlots(
            song = songIdentity,
            wantMiniLyrics = wantMiniLyrics,
            fallbackMode = cfg.miniLyrics.fallbackMode,
            scrollEnabled = cfg.scrollingTitle.enabled,
            speedDpPerSec = cfg.scrollingTitle.speedDpPerSec,
            startPauseMs = cfg.scrollingTitle.startPauseMs,
            endPauseMs = cfg.scrollingTitle.endPauseMs,
            onlyWhenOverflow = cfg.scrollingTitle.onlyWhenOverflow,
            animationType = cfg.miniLyrics.animationType,
            animationDurationMs = cfg.miniLyrics.animationDurationMs,
            previewNonce = if (isLyricsLayerActive) 0 else previewNonce
        )

        // 采样追踪：仅在迷你歌词开关、控制栏挂载/隐藏或渲染模式发生变化时记录一次状态同步
        val activeMode = if (isLyricsLayerActive && activeLyricsSnapshot != null) MiniBarMode.MINI_LYRICS else MiniBarMode.TITLE
        logger.logSampled(
            sampleKey = "sync:${cfg.miniLyrics.enabled}:$wantMiniLyrics:$controlsMounted:$controlsHidden:$hasRenderableLyrics:$activeMode",
            minIntervalMs = 1000L,
            level = LogLevel.INFO,
            tag = TAG,
            message = "迷你歌词状态同步: enabled=${cfg.miniLyrics.enabled}, want=$wantMiniLyrics, " +
                "controlsMounted=$controlsMounted, controlsHidden=$controlsHidden, controlsReady=$controlsReadyForLyrics, " +
                "hasLyrics=$hasRenderableLyrics, mode=$activeMode"
        )
        logger.logSampled(
            sampleKey = "render:${activeLyricsSnapshot?.primary?.contentKey ?: titleSnapshot.contentKey}:$activeMode",
            minIntervalMs = 2000L,
            level = LogLevel.DEBUG,
            tag = TAG,
            message = "底栏渲染追踪: mode=$activeMode, anim=${cfg.miniLyrics.animationType.value}/${cfg.miniLyrics.animationDurationMs}ms, " +
                "hovered=$hovered, lyricsActive=$isLyricsLayerActive, controlsMounted=$controlsMounted, controlsHidden=$controlsHidden, " +
                "primary='${activeLyricsSnapshot?.primary?.text ?: titleSnapshot.primaryText}', " +
                "secondary='${activeLyricsSnapshot?.secondary?.text ?: titleSnapshot.secondaryText}'"
        )

        // 严格还原 SPW 原生 Collapse 排版参数（MiniPlayerCoverItem.kt:233）：
        // 主标题 = SaltTheme.textStyles.main.fontSize * 1.1f + FontWeight.Bold + Spacer(2.dp)
        // 副标题 = SaltTheme.textStyles.sub + SaltTheme.colors.subText
        val mainStyle = SaltTheme.textStyles.main
        val nativeTitleFontSize = mainStyle.fontSize * 1.1f
        val subStyle = SaltTheme.textStyles.sub
        val mainColor = SaltTheme.colors.text
        val subColor = SaltTheme.colors.subText

        // 关键：外层固定 Box(Modifier.fillMaxWidth().clipToBounds()) 确保在 Row 中始终占据 100% 剩余宽度，
        // 避免 AnimatedContent 的固有尺寸测量收缩后露出宿主原生 Column 产生文字残影。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clipToBounds()
                .onGloballyPositioned { coords ->
                    suppressOriginalSiblingColumn(
                        coords = coords,
                        controller = suppressionController,
                        logger = logger
                    )
                },
            contentAlignment = Alignment.CenterStart
        ) {
            // 关键：歌词分支与标题分支彼此独立挂载，绝不共享同一个 AnimatedContent 跨越模式切换，
            // 确保阶段 1 完全淡出后阶段 2 直接卸载旧分支，杜绝旧歌词残留到窄标题槽位中继续淡出。
            if (isLyricsLayerActive && activeLyricsSnapshot != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { alpha = lyricsAlpha }
                ) {
                    MiniLyricsLayeredContent(
                        snapshot = activeLyricsSnapshot,
                        mainColor = mainColor,
                        subColor = subColor,
                        mainStyle = mainStyle,
                        subStyle = subStyle,
                        nativeTitleFontSize = nativeTitleFontSize,
                        primaryProgressMemory = primaryLyricProgress,
                        secondaryProgressMemory = secondaryLyricProgress,
                        primaryTypewriterMemory = primaryTypewriterMemory,
                        secondaryTypewriterMemory = secondaryTypewriterMemory,
                        onMarqueeDebugLog = { msg -> logger.debug(TAG, msg) }
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .graphicsLayer { alpha = titleAlpha }
                ) {
                    MiniBarTitleContent(
                        snapshot = titleSnapshot,
                        mainColor = mainColor,
                        subColor = subColor,
                        mainStyle = mainStyle,
                        subStyle = subStyle,
                        nativeTitleFontSize = nativeTitleFontSize
                    )
                }
            }
        }
    }

    /**
     * 迷你歌词双行独立槽位渲染器：
     * - 第一行（原文歌词）与第二行（翻译/音译 或 底部歌名-歌手）各自拥有独立的 clipToBounds AnimatedContent；
     * - 单语换句（场景 A）：第二行 contentKey 仅绑定曲目与歌名-歌手，恒定不变、像素级静止零闪烁；
     * - 双语同步换句（场景 B）：两行在同一帧原子提交并共享完全一致的 buildUnifiedContentTransform；
     * - 仅翻译变化（场景 C）：第一行 contentKey 不变保持稳定，仅第二行执行局部动画；
     * - 切歌（场景 E）：两行同时感知 trackKey 变化，使用同一套切歌过渡视觉语言。
     */
    @Composable
    private fun MiniLyricsLayeredContent(
        snapshot: MiniLyricsSlotSnapshot,
        mainColor: androidx.compose.ui.graphics.Color,
        subColor: androidx.compose.ui.graphics.Color,
        mainStyle: androidx.compose.ui.text.TextStyle,
        subStyle: androidx.compose.ui.text.TextStyle,
        nativeTitleFontSize: androidx.compose.ui.unit.TextUnit,
        primaryProgressMemory: MarqueeProgressMemory,
        secondaryProgressMemory: MarqueeProgressMemory,
        primaryTypewriterMemory: TypewriterPlayedMemory,
        secondaryTypewriterMemory: TypewriterPlayedMemory,
        onMarqueeDebugLog: (String) -> Unit
    ) {
        val isTypewriter = snapshot.animationType == LyricAnimationType.TYPEWRITER
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(modifier = Modifier.fillMaxWidth().clipToBounds()) {
                AnimatedContent(
                    targetState = snapshot.primary,
                    contentKey = { it.contentKey },
                    transitionSpec = {
                        buildUnifiedContentTransform(
                            animationType = snapshot.animationType,
                            durationMs = snapshot.animationDurationMs,
                            isTrackSwitch = initialState.trackKey != targetState.trackKey
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { primary ->
                    // 将播放态与 Seek 同步版本局部收集在第一行槽位内部，绝不扩散到底部歌名-歌手或外层底栏
                    val isPlaying by playbackHub.isPlaying.collectAsState()
                    val timelineSyncVersion by playbackHub.timelineSyncVersion.collectAsState()
                    MarqueeText(
                        text = primary.text,
                        resetKey = primary.scrollResetKey,
                        enabled = true,
                        paused = snapshot.scrollPaused,
                        speedDpPerSec = snapshot.speedDpPerSec,
                        startPauseMs = snapshot.startPauseMs,
                        endPauseMs = snapshot.endPauseMs,
                        onlyWhenOverflow = true,
                        color = mainColor,
                        style = mainStyle,
                        fontSize = nativeTitleFontSize,
                        fontWeight = FontWeight.Bold,
                        progressMemory = primaryProgressMemory,
                        karaokeWords = primary.words,
                        wordByWordEnabled = primary.wordByWordEnabled,
                        karaokeOffsetMs = primary.offsetMs,
                        isPlaying = isPlaying,
                        timelineSyncVersion = timelineSyncVersion,
                        positionProvider = playbackHub::estimatedPositionMs,
                        typewriterEnabled = isTypewriter,
                        typewriterKey = primary.contentKey,
                        typewriterDurationMs = snapshot.animationDurationMs,
                        typewriterPlayedMemory = primaryTypewriterMemory,
                        debugTag = "PRIMARY",
                        onDebugLog = onMarqueeDebugLog
                    )
                }
            }

            if (snapshot.secondary.kind != SecondarySlotKind.EMPTY) {
                Spacer(modifier = Modifier.height(2.dp))
                Box(modifier = Modifier.fillMaxWidth().clipToBounds()) {
                    AnimatedContent(
                        targetState = snapshot.secondary,
                        contentKey = { it.contentKey },
                        transitionSpec = {
                            buildUnifiedContentTransform(
                                animationType = snapshot.animationType,
                                durationMs = snapshot.animationDurationMs,
                                isTrackSwitch = initialState.trackKey != targetState.trackKey
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { secondary ->
                        when (secondary.kind) {
                            SecondarySlotKind.TRANSLATION -> {
                                MarqueeText(
                                    text = secondary.text,
                                    resetKey = secondary.scrollResetKey,
                                    enabled = true,
                                    paused = snapshot.scrollPaused,
                                    speedDpPerSec = snapshot.speedDpPerSec,
                                    startPauseMs = snapshot.startPauseMs,
                                    endPauseMs = snapshot.endPauseMs,
                                    onlyWhenOverflow = true,
                                    color = subColor,
                                    style = subStyle,
                                    progressMemory = secondaryProgressMemory,
                                    typewriterEnabled = isTypewriter,
                                    typewriterKey = secondary.contentKey,
                                    typewriterDurationMs = snapshot.animationDurationMs,
                                    typewriterPlayedMemory = secondaryTypewriterMemory,
                                    debugTag = "SECONDARY",
                                    onDebugLog = onMarqueeDebugLog
                                )
                            }
                            SecondarySlotKind.SONG_META -> {
                                MarqueeText(
                                    text = secondary.text,
                                    resetKey = secondary.scrollResetKey,
                                    enabled = secondary.scrollEnabled,
                                    paused = snapshot.scrollPaused,
                                    speedDpPerSec = snapshot.speedDpPerSec,
                                    startPauseMs = snapshot.startPauseMs,
                                    endPauseMs = snapshot.endPauseMs,
                                    onlyWhenOverflow = true,
                                    color = subColor,
                                    style = subStyle,
                                    progressMemory = secondaryProgressMemory,
                                    debugTag = "SECONDARY_META",
                                    onDebugLog = onMarqueeDebugLog
                                )
                            }
                            SecondarySlotKind.EMPTY -> Unit
                        }
                    }
                }
            }
        }
    }

    /**
     * 标题/悬停控制栏歌曲信息渲染器：
     * - 鼠标移入/移出底栏始终由外层 titleAlpha/lyricsAlpha 执行原有淡入淡出，绝不触发 TYPEWRITER 逐字展现；
     * - 同处于标题模式内切歌时，仍通过 buildUnifiedContentTransform 保持切歌过渡统一。
     */
    @Composable
    private fun MiniBarTitleContent(
        snapshot: TitleBarSlotSnapshot,
        mainColor: androidx.compose.ui.graphics.Color,
        subColor: androidx.compose.ui.graphics.Color,
        mainStyle: androidx.compose.ui.text.TextStyle,
        subStyle: androidx.compose.ui.text.TextStyle,
        nativeTitleFontSize: androidx.compose.ui.unit.TextUnit
    ) {
        Box(modifier = Modifier.fillMaxWidth().clipToBounds()) {
            AnimatedContent(
                targetState = snapshot,
                contentKey = { it.contentKey },
                transitionSpec = {
                    buildUnifiedContentTransform(
                        animationType = snapshot.animationType,
                        durationMs = snapshot.animationDurationMs,
                        isTrackSwitch = initialState.trackKey != targetState.trackKey
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) { current ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    MarqueeText(
                        text = current.primaryText,
                        resetKey = current.scrollResetKey,
                        enabled = current.scrollEnabled,
                        paused = false,
                        speedDpPerSec = current.speedDpPerSec,
                        startPauseMs = current.startPauseMs,
                        endPauseMs = current.endPauseMs,
                        onlyWhenOverflow = current.onlyWhenOverflow,
                        color = mainColor,
                        style = mainStyle,
                        fontSize = nativeTitleFontSize,
                        fontWeight = FontWeight.Bold
                    )
                    if (current.secondaryText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        MarqueeText(
                            text = current.secondaryText,
                            resetKey = current.secondaryScrollResetKey,
                            enabled = current.scrollEnabled,
                            paused = false,
                            speedDpPerSec = current.speedDpPerSec,
                            startPauseMs = current.startPauseMs,
                            endPauseMs = current.endPauseMs,
                            onlyWhenOverflow = current.onlyWhenOverflow,
                            color = subColor,
                            style = subStyle
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun EnhancedMiniPlayerControlsSlot(call: UiHookCall) {
        DisposableEffect(Unit) {
            controlsSlotMounted.value = true
            onDispose {
                controlsSlotMounted.value = false
                controlsFullyHidden.value = true
            }
        }
        val cfg by configStore.config.collectAsState()
        val hovered by isBarHovered.collectAsState()
        val menuPopupOpen by isMenuPopupOpen.collectAsState()
        val lyricsVisible by lyricsStillVisible.collectAsState()
        val wantMiniLyrics = shouldWantMiniLyrics(
            miniLyricsEnabled = cfg.miniLyrics.enabled,
            restoreOnHover = cfg.miniLyrics.restoreOnHover,
            hovered = hovered,
            menuPopupOpen = menuPopupOpen
        )
        // 仅在不需要迷你歌词且歌词已完全淡出后，控制栏才重新进入 Row 布局，避免挤压仍在淡出的全宽歌词
        val visible = !wantMiniLyrics && !lyricsVisible
        val modifier = call.getArgument(0, Modifier::class.java) ?: Modifier
        val method = originalControlMethod ?: return

        val alpha by animateFloatAsState(
            targetValue = if (visible) 1f else 0f,
            animationSpec = tween(
                durationMillis = if (visible) 200 else 150,
                easing = FastOutSlowInEasing
            )
        )
        val hiddenNow = !visible && alpha <= 0.01f
        SideEffect {
            if (controlsFullyHidden.value != hiddenNow) {
                controlsFullyHidden.value = hiddenNow
            }
        }
        // 淡出完成后不再占位，使迷你歌词模式铺满整个底栏；淡入/显示时保留原生 Modifier 与居中位置
        if (hiddenNow) return
        val composer = currentComposer
        runCatching { method.invoke(null, modifier.graphicsLayer { this.alpha = alpha }, composer, 0, 0) }
            .onFailure { logger.logSampled("ctrl_err", 10_000L, LogLevel.ERROR, TAG, "恢复原生控制栏失败: ${it.message}") }
    }

    @Composable
    private fun EnhancedMiniPlayerMenuSlot(call: UiHookCall) {
        val cfg by configStore.config.collectAsState()
        val hovered by isBarHovered.collectAsState()
        val menuPopupOpen by isMenuPopupOpen.collectAsState()
        val lyricsVisible by lyricsStillVisible.collectAsState()
        val wantMiniLyrics = shouldWantMiniLyrics(
            miniLyricsEnabled = cfg.miniLyrics.enabled,
            restoreOnHover = cfg.miniLyrics.restoreOnHover,
            hovered = hovered,
            menuPopupOpen = menuPopupOpen
        )
        val visible = !wantMiniLyrics && !lyricsVisible
        val onClick = call.getArgument(0) ?: return
        val modifier = call.getArgument(1, Modifier::class.java) ?: Modifier
        val method = originalMenuWrapperMethod ?: return

        val alpha by animateFloatAsState(
            targetValue = if (visible) 1f else 0f,
            animationSpec = tween(
                durationMillis = if (visible) 200 else 150,
                easing = FastOutSlowInEasing
            )
        )
        // 淡出完成后释放右侧 weight(1f) 占位，让迷你歌词铺满整栏；
        // 显示或淡入期间直接透传原 modifier（含 RowScope.weight(1f)），保持原版三段比例不左移。
        if (!visible && alpha <= 0.01f) return
        val composer = currentComposer
        val prevInMenu = IN_MINI_PLAYER_MENU_COMPOSITION.get()
        IN_MINI_PLAYER_MENU_COMPOSITION.set(true)
        try {
            runCatching { method.invoke(null, onClick, modifier.graphicsLayer { this.alpha = alpha }, composer, 0, 0) }
                .onFailure { logger.logSampled("menu_err", 10_000L, LogLevel.ERROR, TAG, "恢复原生底栏菜单失败: ${it.message}") }
        } finally {
            IN_MINI_PLAYER_MENU_COMPOSITION.set(prevInMenu)
        }
    }

    /**
     * SPW 1.21.0+ Combo B（关闭增强迷你歌词 + 开启歌曲名称自动滚动）专用零占位标题跑马灯覆盖层：
     * 仅透明隐藏原生 title LayoutNode 并以 Layout(0, 0) 在原位绘制 MarqueeText，
     * 100% 保留宿主原生歌词、原生歌手、悬停提示与底栏原始布局。
     */
    @Composable
    private fun NativeTitleMarqueeOverlay(cfg: PluginConfig) {
        val track by playbackHub.currentTrack.collectAsState()
        val probeCoordsRef = remember { arrayOfNulls<WeakReference<LayoutCoordinates>>(1) }
        val coordinator = remember { TitleMarqueeOverlayCoordinator(createTitleSuppressionController()) }
        val artistCoordinator = remember { ArtistMarqueeOverlayCoordinator(createTitleSuppressionController()) }
        var renderState by remember { mutableStateOf(coordinator.currentState) }
        var artistRenderState by remember { mutableStateOf(artistCoordinator.currentState) }

        fun syncNow() {
            if (!active.get()) return
            val coords = probeCoordsRef[0]?.get()
            if (coords == null || !coords.isAttached) return
            val probeNode = resolveLayoutNode(coords)
            val parentRowNode = resolveLayoutNode(coords.parentLayoutCoordinates) ?: return
            val loc = locateNativeTitleOverlayInfo(parentRowNode, probeNode, coords, track.artist)
            val effectiveTitle = loc.titleSemanticsText?.takeIf { it.isNotBlank() } ?: track.title
            val effectiveArtist = loc.artistSemanticsText?.trim()?.takeIf { it.isNotEmpty() } ?: track.artist.trim()
            val trackKey = track.stableKey.ifBlank { "${track.title}|${track.artist}" }
            val prev = coordinator.currentState
            val next = runCatching {
                coordinator.evaluate(
                    miniLyricsEnabled = cfg.miniLyrics.enabled,
                    scrollingTitleEnabled = cfg.scrollingTitle.enabled,
                    hostHasNativeMiniLyrics = targets?.trackInfoMethod != null,
                    isCollapsedBar = lastCollapsedBarState != false,
                    inferredExpanded = loc.inferredExpanded,
                    titleNode = loc.titleNode,
                    titleCandidateCount = loc.titleCandidates,
                    titleText = effectiveTitle,
                    trackKey = trackKey,
                    geometry = loc.geometry,
                    titleMeasuredWidthPx = loc.titleMeasuredWidthPx
                )
            }.getOrElse { err ->
                logger.logSampled("title_overlay_err", 10_000L, LogLevel.WARN, TAG, "标题跑马灯覆盖层同步异常: ${err.message}")
                coordinator.restore("eval_exception")
            }
            if (next != prev) {
                if (prev.phase != next.phase) {
                    logger.logSampled(
                        "title_overlay_phase",
                        2000L,
                        LogLevel.DEBUG,
                        TAG,
                        "标题跑马灯覆盖层状态变更: ${prev.phase} -> ${next.phase} (geom=${next.geometry}, detail=${next.detail})"
                    )
                }
                renderState = next
            }
            val prevArtist = artistCoordinator.currentState
            val nextArtist = runCatching {
                artistCoordinator.evaluate(
                    overlayAllowed = next.phase == TitleOverlayPhase.ACTIVE && next.isNativeSuppressed,
                    artistNode = loc.artistNode,
                    artistCandidateCount = loc.artistCandidates,
                    artistText = effectiveArtist,
                    trackKey = trackKey,
                    geometry = loc.artistGeometry,
                    artistMeasuredWidthPx = loc.artistMeasuredWidthPx
                )
            }.getOrElse { err ->
                logger.logSampled("artist_overlay_err", 10_000L, LogLevel.WARN, TAG, "歌手跑马灯覆盖层同步异常: ${err.message}")
                artistCoordinator.restore("eval_exception")
            }
            if (nextArtist != prevArtist) {
                if (prevArtist.phase != nextArtist.phase || prevArtist.detail != nextArtist.detail) {
                    logger.logSampled(
                        "artist_overlay_phase",
                        2000L,
                        LogLevel.DEBUG,
                        TAG,
                        "歌手跑马灯覆盖层状态变更: ${prevArtist.phase} -> ${nextArtist.phase} " +
                            "(geom=${nextArtist.geometry}, detail=${nextArtist.detail})"
                    )
                }
                artistRenderState = nextArtist
            }
        }

        DisposableEffect(Unit) {
            val restorer: () -> Unit = {
                coordinator.restore("hooks_uninstalled")
                artistCoordinator.restore("hooks_uninstalled")
            }
            activeTitleOverlayRestorer = restorer
            onDispose {
                if (activeTitleOverlayRestorer === restorer) {
                    activeTitleOverlayRestorer = null
                }
                probeCoordsRef[0] = null
                val restored = coordinator.restore("overlay_disposed")
                val restoredArtist = artistCoordinator.restore("overlay_disposed")
                logger.logSampled(
                    "title_overlay_dispose",
                    2000L,
                    LogLevel.DEBUG,
                    TAG,
                    "标题/歌手跑马灯覆盖层已卸载并恢复原生节点: title=${restored.detail}, artist=${restoredArtist.detail}"
                )
            }
        }

        LaunchedEffect(track.stableKey, track.title, track.artist, cfg.scrollingTitle.enabled, cfg.miniLyrics.enabled) {
            syncNow()
            delay(32L)
            syncNow()
        }

        // 轻量守护轮询：仅在宿主节点或坐标实际变化时更新 Compose State，稳态零重组
        LaunchedEffect(Unit) {
            while (active.get()) {
                delay(120L)
                syncNow()
            }
        }

        SideEffect {
            syncNow()
        }

        val nativeTitleFontSize = SaltTheme.textStyles.main.fontSize * 1.1f
        val textColor = SaltTheme.colors.text
        val mainStyle = SaltTheme.textStyles.main
        val scrollCfg = cfg.scrollingTitle

        Layout(
            modifier = Modifier
                .size(0.dp)
                .onGloballyPositioned { coords ->
                    probeCoordsRef[0] = WeakReference(coords)
                    syncNow()
                },
            content = {
                val state = renderState
                if (state.phase == TitleOverlayPhase.ACTIVE && state.geometry != null && state.titleText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        MarqueeText(
                            text = state.titleText,
                            resetKey = state.resetKey,
                            enabled = true,
                            paused = false,
                            speedDpPerSec = scrollCfg.speedDpPerSec,
                            startPauseMs = scrollCfg.startPauseMs,
                            endPauseMs = scrollCfg.endPauseMs,
                            onlyWhenOverflow = scrollCfg.onlyWhenOverflow,
                            color = textColor,
                            style = mainStyle,
                            fontSize = nativeTitleFontSize,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        ) { measurables, _ ->
            val state = renderState
            val geom = state.geometry
            val placeable = if (
                measurables.isNotEmpty() &&
                state.phase == TitleOverlayPhase.ACTIVE &&
                geom != null &&
                geom.isValid
            ) {
                measurables.first().measure(Constraints.fixed(geom.widthPx, geom.heightPx))
            } else {
                null
            }
            layout(0, 0) {
                if (placeable != null && geom != null) {
                    placeable.placeRelative(geom.offsetX, geom.offsetY)
                }
            }
        }

        val subStyle = SaltTheme.textStyles.sub
        val subColor = SaltTheme.colors.subText
        Layout(
            modifier = Modifier
                .size(0.dp)
                .onGloballyPositioned { coords ->
                    probeCoordsRef[0] = WeakReference(coords)
                    syncNow()
                },
            content = {
                val state = artistRenderState
                if (state.phase == TitleOverlayPhase.ACTIVE && state.geometry != null && state.artistText.isNotBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds(),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        MarqueeText(
                            text = state.artistText,
                            resetKey = state.resetKey,
                            enabled = true,
                            paused = false,
                            speedDpPerSec = scrollCfg.speedDpPerSec,
                            startPauseMs = scrollCfg.startPauseMs,
                            endPauseMs = scrollCfg.endPauseMs,
                            onlyWhenOverflow = scrollCfg.onlyWhenOverflow,
                            color = subColor,
                            style = subStyle
                        )
                    }
                }
            }
        ) { measurables, _ ->
            val state = artistRenderState
            val geom = state.geometry
            val placeable = if (
                measurables.isNotEmpty() &&
                state.phase == TitleOverlayPhase.ACTIVE &&
                geom != null &&
                geom.isValid
            ) {
                measurables.first().measure(Constraints.fixed(geom.widthPx, geom.heightPx))
            } else {
                null
            }
            layout(0, 0) {
                if (placeable != null && geom != null) {
                    placeable.placeRelative(geom.offsetX, geom.offsetY)
                }
            }
        }
    }

    private fun uninstallHooksLocked() {
        runCatching { activeTitleOverlayRestorer?.invoke() }
        activeTitleOverlayRestorer = null
        releaseSeekbarPreviewHookLocked()
        hoverExitTask?.cancel(false)
        hoverExitTask = null
        val snapshot = handles.asReversed().toList()
        handles.clear()
        for (handle in snapshot) {
            runCatching { handle.close() }.onFailure {
                logger.warn(TAG, "注销 Hook 时出现异常: ${it.message}")
            }
        }
        menuPopupTracker.clear()
        isBarHovered.value = false
        isMenuPopupOpen.value = false
        controlsSlotMounted.value = false
        controlsFullyHidden.value = false
        lyricsStillVisible.value = false
    }

    override fun close() {
        active.set(false)
        synchronized(lock) {
            uninstallHooksLocked()
        }
        worker.shutdownNow()
    }

    companion object {
        private const val TAG = "MiniPlayerUI"
        private const val HOOK_PRIORITY = 60
        private const val POPUP_STATE_CLASS = "com.moriafly.salt.ui.popup.PopupState"
        // SPW 1.21.0 MiniTime.kt 原生悬停模型的两个只读 getter 与锚点坐标 getter，均在扫描阶段验证返回类型。
        private const val HOVER_TARGET_TIME_METHOD = "\u037f"
        private const val HOVER_ANCHOR_STATE_METHOD = "\u0529"
        private const val HOVER_ANCHOR_POSITION_METHOD = "\u0528"
        private const val HOVER_MODEL_STATE_READER_METHOD = "\u052b"
        private const val HOST_POPUP_COMPOSABLE_CLASS = "androidx.compose.ui.window.Popup_skikoKt"
        private val IN_MINI_PLAYER_MENU_COMPOSITION = ThreadLocal.withInitial { false }

        private val nodeCoordinatorClass: Class<*>? by lazy {
            runCatching {
                Class.forName("androidx.compose.ui.node.NodeCoordinator", false, Modifier::class.java.classLoader)
            }.getOrNull()
        }

        private val getLayoutNodeMethod: Method? by lazy {
            runCatching { nodeCoordinatorClass?.getMethod("getLayoutNode") }.getOrNull()
        }

        private val layoutNodeClass: Class<*>? by lazy {
            runCatching {
                Class.forName("androidx.compose.ui.node.LayoutNode", false, Modifier::class.java.classLoader)
            }.getOrNull()
        }

        private val getModifierMethod: Method? by lazy {
            runCatching { layoutNodeClass?.getMethod("getModifier") }.getOrNull()
        }

        private val setModifierMethod: Method? by lazy {
            runCatching { layoutNodeClass?.getMethod("setModifier", Modifier::class.java) }.getOrNull()
        }

        private val getChildrenMethod: Method? by lazy {
            runCatching {
                layoutNodeClass?.declaredMethods?.firstOrNull { m ->
                    m.parameterCount == 0 &&
                        List::class.java.isAssignableFrom(m.returnType) &&
                        (m.name.startsWith("getChildren") || m.name.startsWith("getFoldedChildren"))
                }?.apply { isAccessible = true }
            }.getOrNull()
        }

        private val getChildrenInfoMethod: Method? by lazy {
            runCatching { layoutNodeClass?.getMethod("getChildrenInfo") }.getOrNull()
        }

        private val getSemanticsMethod: Method? by lazy {
            runCatching { layoutNodeClass?.getMethod("getSemanticsConfiguration") }.getOrNull()
        }

        private val isAttachedMethod: Method? by lazy {
            runCatching { layoutNodeClass?.getMethod("isAttached") }.getOrNull()
        }

        private val isDeactivatedMethod: Method? by lazy {
            runCatching { layoutNodeClass?.getMethod("isDeactivated") }.getOrNull()
        }

        private object NativeTitleHiddenMarker : Modifier.Element

        private val fillMaxWidthPrototype: Modifier by lazy { Modifier.fillMaxWidth() }
        private val paintModifierClass: Class<*> by lazy { Modifier.paint(ColorPainter(Color.Black)).javaClass }
        private val clockRegex = Regex("""\d+(?::\d{2})+""")

        private data class NativeTitleOverlayInfo(
            val titleNode: Any?,
            val titleCandidates: Int,
            val titleSemanticsText: String?,
            val geometry: TitleOverlayGeometry?,
            val titleMeasuredWidthPx: Int,
            val inferredExpanded: Boolean?,
            val artistNode: Any? = null,
            val artistCandidates: Int = 0,
            val artistSemanticsText: String? = null,
            val artistGeometry: TitleOverlayGeometry? = null,
            val artistMeasuredWidthPx: Int = 0
        )

        private fun createTitleSuppressionController(): NativeTitleSuppressionController<Any, Modifier> {
            return NativeTitleSuppressionController(
                isAttached = { node ->
                    (node as? LayoutInfo)?.isAttached
                        ?: (runCatching { isAttachedMethod?.invoke(node) as? Boolean }.getOrNull() == true)
                },
                isDeactivated = { node ->
                    (node as? LayoutInfo)?.isDeactivated
                        ?: (runCatching { isDeactivatedMethod?.invoke(node) as? Boolean }.getOrNull() == true)
                },
                getModifier = { node ->
                    runCatching { getModifierMethod?.invoke(node) as? Modifier }.getOrNull()
                },
                setModifier = { node, modifier ->
                    runCatching { setModifierMethod?.invoke(node, modifier) }
                },
                isPluginTagged = { modifier -> modifier.any { it === NativeTitleHiddenMarker } },
                makeHidden = { orig -> wrapTitleModifierHidden(orig, NativeTitleHiddenMarker) }
            )
        }

        private fun isLayoutNodeActive(node: Any): Boolean {
            val info = node as? LayoutInfo ?: return false
            return info.isAttached && !info.isDeactivated
        }

        private fun getNodeChildrenInfo(node: Any): List<Any> {
            return runCatching {
                val list = (getChildrenInfoMethod?.invoke(node) as? List<*>)
                    ?: (getChildrenMethod?.invoke(node) as? List<*>)
                list?.filterNotNull().orEmpty()
            }.getOrDefault(emptyList())
        }

        private fun getNodeSemanticsText(node: Any): String? {
            return runCatching {
                (getSemanticsMethod?.invoke(node) as? SemanticsConfiguration)
                    ?.getOrNull(SemanticsProperties.Text)
                    ?.singleOrNull()
                    ?.text
            }.getOrNull()
        }

        private fun nodeHasFillMaxWidth(node: Any): Boolean {
            return runCatching {
                (getModifierMethod?.invoke(node) as? Modifier)?.any { it == fillMaxWidthPrototype } == true
            }.getOrDefault(false)
        }

        private fun nodeHasPaint(node: Any): Boolean {
            return runCatching {
                (getModifierMethod?.invoke(node) as? Modifier)?.any { paintModifierClass.isInstance(it) } == true
            }.getOrDefault(false)
        }

        private fun isTimeRowNode(node: Any): Boolean {
            val labels = getNodeChildrenInfo(node).mapNotNull { getNodeSemanticsText(it) }
            if (labels.isEmpty()) return false
            return labels.count { it == "/" } == 1 &&
                labels.count { clockRegex.matches(it) } == 2 &&
                labels.all { it == "/" || clockRegex.matches(it) }
        }

        private fun locateNativeTitleOverlayInfo(
            parentRow: Any,
            probeNode: Any?,
            probeCoords: LayoutCoordinates,
            expectedArtist: String
        ): NativeTitleOverlayInfo {
            val rowChildren = getNodeChildrenInfo(parentRow).filter { it !== probeNode }
            val trackCols = mutableListOf<Any>()

            fun findTrackCols(node: Any) {
                val kids = getNodeChildrenInfo(node).filter { isLayoutNodeActive(it) }
                if (kids.any { !getNodeSemanticsText(it).isNullOrEmpty() }) {
                    if (nodeHasFillMaxWidth(node) && kids.any { nodeHasFillMaxWidth(it) && getNodeChildrenInfo(it).isNotEmpty() }) {
                        trackCols += node
                    }
                    return
                }
                kids.forEach(::findTrackCols)
            }

            for (child in rowChildren) {
                if (nodeHasFillMaxWidth(child) || getNodeChildrenInfo(child).any { nodeHasFillMaxWidth(it) }) {
                    findTrackCols(child)
                }
            }

            val trackCol = trackCols.singleOrNull()
                ?: return NativeTitleOverlayInfo(null, 0, null, null, 0, null)

            val items = getNodeChildrenInfo(trackCol).filter { isLayoutNodeActive(it) }
            val titleCandidates = items.filter { !getNodeSemanticsText(it).isNullOrEmpty() }
            val titleNode = titleCandidates.singleOrNull()

            val whitespace = Regex("\\s+")
            val expectedArtistText = expectedArtist.trim().replace(whitespace, " ")
            val artistCandidates = mutableListOf<Any>()
            if (expectedArtistText.isNotEmpty()) {
                fun collectArtistTextNodes(node: Any) {
                    for (child in getNodeChildrenInfo(node)) {
                        if (!isLayoutNodeActive(child) || child === titleNode) continue
                        val semantic = getNodeSemanticsText(child)?.trim().orEmpty()
                        if (semantic.isNotEmpty() &&
                            semantic.replace(whitespace, " ") == expectedArtistText
                        ) {
                            artistCandidates += child
                        }
                        collectArtistTextNodes(child)
                    }
                }
                collectArtistTextNodes(trackCol)
            }
            val artistNode = artistCandidates.singleOrNull()

            val slots = items.filter { nodeHasFillMaxWidth(it) && getNodeSemanticsText(it).isNullOrEmpty() }
                .flatMap { getNodeChildrenInfo(it) }
                .filter { isLayoutNodeActive(it) }
            val slotContents = slots.flatMap { getNodeChildrenInfo(it) }.filter { isLayoutNodeActive(it) }

            val hasTime = slotContents.any { isTimeRowNode(it) }
            val hasArtist = slotContents.any { !getNodeSemanticsText(it).isNullOrEmpty() && !isTimeRowNode(it) }
            val hasLyrics = slotContents.any {
                nodeHasFillMaxWidth(it) && getNodeSemanticsText(it).isNullOrEmpty() && getNodeChildrenInfo(it).isNotEmpty()
            }
            val hasHints = slotContents.any { cand ->
                val parts = getNodeChildrenInfo(cand)
                !nodeHasFillMaxWidth(cand) && parts.any { nodeHasPaint(it) } && parts.any { !getNodeSemanticsText(it).isNullOrEmpty() }
            }

            val inferredExpanded = when {
                hasTime && !hasLyrics -> true
                !hasTime && (hasArtist || hasLyrics || hasHints) -> false
                else -> null
            }

            val trackColCoords = (trackCol as? LayoutInfo)?.coordinates
            val titleCoords = (titleNode as? LayoutInfo)?.coordinates
            var geom: TitleOverlayGeometry? = null
            var titleW = 0
            if (trackColCoords != null && trackColCoords.isAttached &&
                titleCoords != null && titleCoords.isAttached &&
                probeCoords.isAttached
            ) {
                runCatching {
                    val rel = probeCoords.localPositionOf(titleCoords, Offset.Zero)
                    titleW = titleCoords.size.width
                    geom = TitleOverlayGeometry(
                        offsetX = rel.x.roundToInt(),
                        offsetY = rel.y.roundToInt(),
                        widthPx = trackColCoords.size.width,
                        heightPx = titleCoords.size.height
                    )
                }
            }
            val artistCoords = (artistNode as? LayoutInfo)?.coordinates
            var artistGeom: TitleOverlayGeometry? = null
            var artistW = 0
            if (trackColCoords != null && trackColCoords.isAttached &&
                artistCoords != null && artistCoords.isAttached &&
                probeCoords.isAttached
            ) {
                runCatching {
                    val rel = probeCoords.localPositionOf(artistCoords, Offset.Zero)
                    artistW = artistCoords.size.width
                    artistGeom = TitleOverlayGeometry(
                        offsetX = rel.x.roundToInt(),
                        offsetY = rel.y.roundToInt(),
                        widthPx = trackColCoords.size.width,
                        heightPx = artistCoords.size.height
                    )
                }
            }

            return NativeTitleOverlayInfo(
                titleNode = titleNode,
                titleCandidates = titleCandidates.size,
                titleSemanticsText = titleNode?.let { getNodeSemanticsText(it) },
                geometry = geom,
                titleMeasuredWidthPx = titleW,
                inferredExpanded = inferredExpanded,
                artistNode = artistNode,
                artistCandidates = artistCandidates.size,
                artistSemanticsText = artistNode?.let { getNodeSemanticsText(it) },
                artistGeometry = artistGeom,
                artistMeasuredWidthPx = artistW
            )
        }

        private fun resolveLayoutNode(coords: LayoutCoordinates?): Any? {
            coords ?: return null
            val coordClass = nodeCoordinatorClass ?: return null
            if (!coordClass.isInstance(coords)) return null
            return runCatching { getLayoutNodeMethod?.invoke(coords) }.getOrNull()
        }

        private fun createNodeSuppressionController(): NativeColumnSuppressionController<Any, Modifier> {
            return NativeColumnSuppressionController(
                getModifier = { node ->
                    runCatching { getModifierMethod?.invoke(node) as? Modifier }.getOrNull()
                },
                setModifier = { node, modifier ->
                    runCatching { setModifierMethod?.invoke(node, modifier) }
                },
                makeClipped = { it.clipToBounds() },
                makeHidden = { it.graphicsLayer { alpha = 0f } }
            )
        }

        private fun suppressOriginalSiblingColumn(
            coords: LayoutCoordinates,
            controller: NativeColumnSuppressionController<Any, Modifier>,
            logger: PluginLogger
        ) {
            val thisNode = resolveLayoutNode(coords) ?: return
            val parentCoords = coords.parentLayoutCoordinates ?: return
            val parentNode = resolveLayoutNode(parentCoords) ?: return

            runCatching {
                val children = getChildrenMethod?.invoke(parentNode) as? List<*> ?: return
                val myIdx = children.indexOf(thisNode)
                val sibling = if (myIdx >= 0 && myIdx + 1 < children.size) children[myIdx + 1] else null
                val appliedNow = controller.applySuppression(parentNode, sibling)
                if (appliedNow) {
                    logger.logSampled(
                        "sibling_suppressed",
                        5000L,
                        LogLevel.INFO,
                        TAG,
                        "已定位真实父 Row (size=${parentCoords.size}, myBoxSize=${coords.size}) " +
                            "并隐藏同级原生 Column (index=${myIdx + 1}/${children.size})，消除重复文字绘制。"
                    )
                }
            }.onFailure {
                logger.logSampled("sibling_err", 10_000L, LogLevel.WARN, TAG, "同级原生 Column 抑制失败: ${it.message}")
            }
        }
    }
}
