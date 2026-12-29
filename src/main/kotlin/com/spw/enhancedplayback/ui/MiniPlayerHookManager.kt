@file:OptIn(UnstableSpwWorkshopApi::class)

package com.spw.enhancedplayback.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.spw.enhancedplayback.compat.HostMiniPlayerScanner
import com.spw.enhancedplayback.compat.MiniPlayerTargets
import com.spw.enhancedplayback.config.ConfigStore
import com.spw.enhancedplayback.config.LyricAnimationType
import com.spw.enhancedplayback.config.MiniLyricsConfig
import com.spw.enhancedplayback.logger.LogLevel
import com.spw.enhancedplayback.logger.PluginLogger
import com.spw.enhancedplayback.lyrics.LyricLine
import com.spw.enhancedplayback.lyrics.LyricsParser
import com.spw.enhancedplayback.lyrics.MiniLyricsCoordinator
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
 * 仅当迷你歌词存在原文且第二行展示真实翻译或音译时，才为第二行启用独立跑马灯；
 * 翻译缺失时的回退副标题、纯翻译歌词的副标题以及标题模式下的歌手名均保持普通省略号显示。
 */
internal fun shouldScrollSecondaryLyric(line: LyricLine?, cfg: MiniLyricsConfig): Boolean {
    line ?: return false
    val original = line.text.trim().takeUnless { LyricsParser.isEmptyPlaceholder(it) }.orEmpty()
    if (original.isEmpty()) return false
    val hasTranslation = cfg.showTranslation && !LyricsParser.sanitizeSecondaryText(line.translation).isNullOrEmpty()
    val hasTransliteration = cfg.showTransliteration && !LyricsParser.sanitizeSecondaryText(line.transliteration).isNullOrEmpty()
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
    private val controlsFullyHidden = MutableStateFlow(false)
    private val lyricsStillVisible = MutableStateFlow(false)
    private val animationPreviewNonce = MutableStateFlow(0)
    private val menuPopupTracker = MenuPopupTracker()

    private var targets: MiniPlayerTargets? = null
    private var originalControlMethod: Method? = null
    private var originalMenuWrapperMethod: Method? = null
    private var hoverExitTask: ScheduledFuture<*>? = null
    @Volatile
    private var lastCollapsedBarState: Boolean? = null
    @Volatile
    private var lastAnimationSignature: String? = null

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
        val needUiHooks = cfg.scrollingTitle.enabled || cfg.miniLyrics.enabled

        if (!needUiHooks) {
            if (handles.isNotEmpty()) {
                logger.info(TAG, "滚动标题与迷你歌词均已关闭，注销底栏 UI Hook 恢复原生界面。")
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

        if (handles.isNotEmpty()) return@synchronized

        val resolved = targets ?: discoverTargetsLocked()
        if (resolved == null) {
            logger.warn(TAG, "未能识别当前宿主版本的底栏组件结构，已安全降级为原生底栏。")
            return@synchronized
        }

        installHooksLocked(resolved)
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
        if (!cfg.scrollingTitle.enabled && !cfg.miniLyrics.enabled) return

        val track by playbackHub.currentTrack.collectAsState()
        val lyricsState by lyricsCoordinator.state.collectAsState()
        val hovered by isBarHovered.collectAsState()
        val menuPopupOpen by isMenuPopupOpen.collectAsState()
        val controlsHidden by controlsFullyHidden.collectAsState()
        val previewNonce by animationPreviewNonce.collectAsState()

        // 保存真实父 Row 与原宿主同级 Column 的原始/已应用 Modifier，退出时自动恢复
        val clippedParentRef = remember { arrayOfNulls<Any>(3) }
        val hiddenSiblingRef = remember { arrayOfNulls<Any>(3) }
        val lastLyricsSnapshotRef = remember { arrayOfNulls<MiniLyricsSlotSnapshot>(1) }
        // 将原文与翻译两行的滚动进度及打字机已播记录提升至稳定父组件，
        // 防止悬停超过 150ms 歌词分支卸载后滚动进度丢失或返回歌词时误重播 TYPEWRITER
        val primaryLyricProgress = remember { MarqueeProgressMemory() }
        val secondaryLyricProgress = remember { MarqueeProgressMemory() }
        val primaryTypewriterMemory = remember { TypewriterPlayedMemory() }
        val secondaryTypewriterMemory = remember { TypewriterPlayedMemory() }
        DisposableEffect(Unit) {
            onDispose {
                lyricsStillVisible.value = false
                resetHoverState("text_area_dispose")
                restoreNodeModifier(hiddenSiblingRef)
                restoreNodeModifier(clippedParentRef)
            }
        }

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
        val controlsReadyForLyrics = controlsHidden || originalControlMethod == null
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

        // 采样 DEBUG 追踪：记录双向两段式切换状态与局部槽位内容
        val activeMode = if (isLyricsLayerActive && activeLyricsSnapshot != null) MiniBarMode.MINI_LYRICS else MiniBarMode.TITLE
        logger.logSampled(
            sampleKey = "render:${activeLyricsSnapshot?.primary?.contentKey ?: titleSnapshot.contentKey}:$activeMode",
            minIntervalMs = 2000L,
            level = LogLevel.DEBUG,
            tag = TAG,
            message = "底栏渲染追踪: mode=$activeMode, anim=${cfg.miniLyrics.animationType.value}/${cfg.miniLyrics.animationDurationMs}ms, " +
                "hovered=$hovered, lyricsActive=$isLyricsLayerActive, controlsHidden=$controlsHidden, " +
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
                        clippedParentRef = clippedParentRef,
                        hiddenSiblingRef = hiddenSiblingRef,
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
                                Text(
                                    text = secondary.text,
                                    modifier = Modifier.fillMaxWidth(),
                                    color = subColor,
                                    style = subStyle,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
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
                        Text(
                            text = current.secondaryText,
                            modifier = Modifier.fillMaxWidth(),
                            color = subColor,
                            style = subStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun EnhancedMiniPlayerControlsSlot(call: UiHookCall) {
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

    private fun uninstallHooksLocked() {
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

        private fun resolveLayoutNode(coords: LayoutCoordinates?): Any? {
            coords ?: return null
            val coordClass = nodeCoordinatorClass ?: return null
            if (!coordClass.isInstance(coords)) return null
            return runCatching { getLayoutNodeMethod?.invoke(coords) }.getOrNull()
        }

        /**
         * 通过已布局完成的真实 LayoutCoordinates 定位 MiniPlayerCoverItem 外层 Row 及其同级原生 Column：
         * 1. 为真实父 Row 附加 clipToBounds()；
         * 2. 将紧随本插件 Box 之后的同级原生 Column 置为 alpha = 0f，彻底杜绝其首字形（背/林、N/周）绘制残留。
         */
        private fun suppressOriginalSiblingColumn(
            coords: LayoutCoordinates,
            clippedParentRef: Array<Any?>,
            hiddenSiblingRef: Array<Any?>,
            logger: PluginLogger
        ) {
            val getter = getModifierMethod ?: return
            val setter = setModifierMethod ?: return
            val thisNode = resolveLayoutNode(coords) ?: return
            val parentCoords = coords.parentLayoutCoordinates ?: return
            val parentNode = resolveLayoutNode(parentCoords) ?: return

            runCatching {
                val parentMod = getter.invoke(parentNode) as? Modifier
                if (parentMod != null && parentMod !== clippedParentRef[2]) {
                    val clipped = parentMod.clipToBounds()
                    clippedParentRef[0] = parentNode
                    clippedParentRef[1] = parentMod
                    clippedParentRef[2] = clipped
                    setter.invoke(parentNode, clipped)
                }

                val children = getChildrenMethod?.invoke(parentNode) as? List<*> ?: return
                val myIdx = children.indexOf(thisNode)
                if (myIdx >= 0 && myIdx + 1 < children.size) {
                    val sibling = children[myIdx + 1] ?: return
                    val sibMod = getter.invoke(sibling) as? Modifier ?: return
                    if (sibMod !== hiddenSiblingRef[2]) {
                        val hidden = sibMod.graphicsLayer { alpha = 0f }
                        hiddenSiblingRef[0] = sibling
                        hiddenSiblingRef[1] = sibMod
                        hiddenSiblingRef[2] = hidden
                        setter.invoke(sibling, hidden)
                        logger.logSampled(
                            "sibling_suppressed",
                            5000L,
                            LogLevel.INFO,
                            TAG,
                            "已定位真实父 Row (size=${parentCoords.size}, myBoxSize=${coords.size}) " +
                                "并隐藏同级原生 Column (index=${myIdx + 1}/${children.size})，消除重复文字绘制。"
                        )
                    }
                }
            }.onFailure {
                logger.logSampled("sibling_err", 10_000L, LogLevel.WARN, TAG, "同级原生 Column 抑制失败: ${it.message}")
            }
        }

        private fun restoreNodeModifier(ref: Array<Any?>) {
            val node = ref[0] ?: return
            val orig = ref[1] as? Modifier ?: return
            val applied = ref[2] as? Modifier
            val getter = getModifierMethod ?: return
            val setter = setModifierMethod ?: return
            runCatching {
                val current = getter.invoke(node) as? Modifier
                if (current === applied) {
                    setter.invoke(node, orig)
                }
            }
            ref[0] = null
            ref[1] = null
            ref[2] = null
        }
    }
}
