package com.spw.enhancedplayback.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import java.lang.ref.WeakReference

/**
 * 将透明隐藏层置于宿主原始 Modifier（包含 TextStringSimpleElement 等 DrawModifierNode）外侧（左侧）：
 * 在 Jetpack Compose 的 NodeCoordinator 绘制链中，graphicsLayer { alpha = 0f } 必须位于
 * TextStringSimpleElement 之前，才能包裹并真正隐藏原生文字绘制；若追加在右侧（内侧），
 * TextStringSimpleElement 会先于 graphicsLayer 以 alpha=1f 绘制，导致原生标题与跑马灯重叠。
 */
internal fun wrapTitleModifierHidden(
    original: Modifier,
    marker: Modifier.Element
): Modifier = Modifier
    .graphicsLayer { alpha = 0f }
    .then(marker)
    .then(original)

/**
 * 判断是否启用 SPW 1.21.0+ 原生标题单节点隐藏 + 零占位跑马灯覆盖层模式：
 * 仅在宿主内嵌原生迷你歌词（SPW 1.21.0+）且用户关闭插件增强迷你歌词、开启歌曲名称自动滚动（Combo B）时启用。
 * SPW 1.20.x 及 Combo A/C/D 均返回 false，完全保持原有行为。
 */
internal fun shouldEnableNativeTitleOverlay(
    miniLyricsEnabled: Boolean,
    scrollingTitleEnabled: Boolean,
    hostHasNativeMiniLyrics: Boolean
): Boolean = hostHasNativeMiniLyrics && !miniLyricsEnabled && scrollingTitleEnabled

/**
 * 原生标题单节点透明隐藏与恢复控制器：
 * - 仅操作唯一命中的 title LayoutNode，绝不触碰 infoColumn、trackColumn 或 lyricsContainer；
 * - 通过引用判等 + 插件专属标记（isPluginTagged）双重校验，严格区分宿主原始 Modifier 与插件隐藏 Modifier；
 * - 切歌/重组导致宿主替换 TextStringSimpleElement 时，自动以最新宿主 Modifier 更新恢复基准再重新包裹，杜绝嵌套与旧歌名回滚；
 * - 仅以 WeakReference 追踪节点，不持有已脱离布局树的强引用。
 */
internal class NativeTitleSuppressionController<N : Any, M : Any>(
    private val isAttached: (N) -> Boolean,
    private val isDeactivated: (N) -> Boolean,
    private val getModifier: (N) -> M?,
    private val setModifier: (N, M) -> Unit,
    private val isPluginTagged: (M) -> Boolean,
    private val makeHidden: (M) -> M
) {
    enum class Action {
        APPLIED_INITIAL,
        NO_OP_ALREADY_HIDDEN,
        REAPPLIED_AFTER_HOST_MOD_UPDATE,
        SWITCHED_NODE_AND_APPLIED,
        RESTORED,
        NO_OP_NOT_SUPPRESSED,
        RESTORED_ON_PRECONDITION_FAILED,
        CLEARED_DETACHED_OR_DEACTIVATED,
        ABORTED_UNEXPECTED_PLUGIN_TAG
    }

    data class Decision(
        val action: Action,
        val detail: String
    )

    private var trackedNodeRef: WeakReference<N>? = null
    private var savedOriginalMod: M? = null
    private var appliedHiddenMod: M? = null

    val isSuppressed: Boolean
        get() = appliedHiddenMod != null && trackedNodeRef?.get() != null

    val trackedOriginalModifier: M?
        get() = savedOriginalMod

    val trackedAppliedModifier: M?
        get() = appliedHiddenMod

    fun sync(
        shouldSuppress: Boolean,
        titleNode: N?,
        candidateCount: Int
    ): Decision {
        if (!shouldSuppress || candidateCount != 1 || titleNode == null) {
            val reason = when {
                !shouldSuppress -> "precondition_false"
                candidateCount != 1 -> "ambiguous_candidates=$candidateCount"
                else -> "title_node_null"
            }
            return restoreInternal(reason, isPreconditionFailure = true)
        }

        if (!isAttached(titleNode) || isDeactivated(titleNode)) {
            return restoreInternal("node_not_attached_or_deactivated", isPreconditionFailure = true)
        }

        val prevNode = trackedNodeRef?.get()
        var switchedNode = false
        if (prevNode != null && prevNode !== titleNode) {
            restoreNodeSafe(prevNode, savedOriginalMod, appliedHiddenMod)
            clearState()
            switchedNode = true
        } else if (trackedNodeRef != null && prevNode == null) {
            clearState()
        }

        val currentMod = getModifier(titleNode)
            ?: return restoreInternal("current_modifier_null", isPreconditionFailure = true)

        if (trackedNodeRef?.get() === titleNode && appliedHiddenMod != null && currentMod === appliedHiddenMod) {
            return Decision(Action.NO_OP_ALREADY_HIDDEN, "already_hidden_idempotent")
        }

        // 防嵌套保护：未记录为本控制器实例却带有插件标记 -> 拒绝二次叠加并清空状态
        if (isPluginTagged(currentMod)) {
            clearState()
            return Decision(Action.ABORTED_UNEXPECTED_PLUGIN_TAG, "refused_to_nest_already_tagged_modifier")
        }

        val wasHostUpdate = !switchedNode && trackedNodeRef?.get() === titleNode && appliedHiddenMod != null
        val hiddenMod = makeHidden(currentMod)
        trackedNodeRef = WeakReference(titleNode)
        savedOriginalMod = currentMod
        appliedHiddenMod = hiddenMod
        setModifier(titleNode, hiddenMod)

        val action = when {
            switchedNode -> Action.SWITCHED_NODE_AND_APPLIED
            wasHostUpdate -> Action.REAPPLIED_AFTER_HOST_MOD_UPDATE
            else -> Action.APPLIED_INITIAL
        }
        return Decision(
            action = action,
            detail = if (wasHostUpdate) "host_modifier_updated_reapplied" else "applied_alpha_zero"
        )
    }

    fun restore(reason: String = "explicit_restore"): Decision =
        restoreInternal(reason, isPreconditionFailure = false)

    private fun restoreInternal(reason: String, isPreconditionFailure: Boolean): Decision {
        val node = trackedNodeRef?.get()
        val orig = savedOriginalMod
        val applied = appliedHiddenMod
        if (node == null || orig == null || applied == null) {
            val hadStaleRef = trackedNodeRef != null
            clearState()
            return Decision(
                action = if (hadStaleRef) Action.CLEARED_DETACHED_OR_DEACTIVATED else Action.NO_OP_NOT_SUPPRESSED,
                detail = reason
            )
        }

        val restored = restoreNodeSafe(node, orig, applied)
        clearState()
        val action = when {
            !restored -> Action.CLEARED_DETACHED_OR_DEACTIVATED
            isPreconditionFailure -> Action.RESTORED_ON_PRECONDITION_FAILED
            else -> Action.RESTORED
        }
        return Decision(action = action, detail = "$reason(restored=$restored)")
    }

    private fun restoreNodeSafe(node: N, original: M?, applied: M?): Boolean {
        if (original == null || applied == null) return false
        if (!isAttached(node) || isDeactivated(node)) return false
        val current = getModifier(node) ?: return false
        if (current === applied) {
            setModifier(node, original)
            return true
        }
        return false
    }

    private fun clearState() {
        trackedNodeRef = null
        savedOriginalMod = null
        appliedHiddenMod = null
    }
}

internal enum class TitleOverlayPhase {
    DISABLED,
    WAITING_FOR_LAYOUT,
    SUPPRESSED_WAITING_FOR_SIZE,
    ACTIVE,
    RESTORING
}

internal data class TitleOverlayGeometry(
    val offsetX: Int,
    val offsetY: Int,
    val widthPx: Int,
    val heightPx: Int
) {
    val isValid: Boolean
        get() = widthPx > 0 && heightPx > 0
}

internal data class TitleOverlayState(
    val phase: TitleOverlayPhase,
    val geometry: TitleOverlayGeometry?,
    val titleText: String,
    val resetKey: String,
    val isNativeSuppressed: Boolean,
    val detail: String
)

/**
 * 原生标题单节点隐藏与零占位跑马灯覆盖层的生命周期协调器：
 * - 只有原生标题隐藏成功且有效几何尺寸（trackColumn.width > 0 && title.height > 0 && title.width > 0）就绪后才允许进入 ACTIVE；
 * - 任何前置条件失效（配置切换、展开大屏、节点脱离/停用/缺失/多候选歧义、插件停用、异常）均立即撤销覆盖层并恢复最新宿主 Modifier。
 */
internal class TitleMarqueeOverlayCoordinator<N : Any, M : Any>(
    private val suppressionController: NativeTitleSuppressionController<N, M>
) {
    var currentState: TitleOverlayState = TitleOverlayState(
        phase = TitleOverlayPhase.DISABLED,
        geometry = null,
        titleText = "",
        resetKey = "",
        isNativeSuppressed = false,
        detail = "init"
    )
        private set

    fun evaluate(
        miniLyricsEnabled: Boolean,
        scrollingTitleEnabled: Boolean,
        hostHasNativeMiniLyrics: Boolean,
        isCollapsedBar: Boolean,
        inferredExpanded: Boolean?,
        titleNode: N?,
        titleCandidateCount: Int,
        titleText: String,
        trackKey: String,
        geometry: TitleOverlayGeometry?,
        titleMeasuredWidthPx: Int
    ): TitleOverlayState {
        val featureActive = shouldEnableNativeTitleOverlay(
            miniLyricsEnabled = miniLyricsEnabled,
            scrollingTitleEnabled = scrollingTitleEnabled,
            hostHasNativeMiniLyrics = hostHasNativeMiniLyrics
        ) && isCollapsedBar && inferredExpanded != true

        if (!featureActive) {
            return restoreTo(TitleOverlayPhase.DISABLED, "feature_inactive")
        }

        if (titleNode == null || titleCandidateCount != 1) {
            return restoreTo(
                TitleOverlayPhase.WAITING_FOR_LAYOUT,
                if (titleNode == null) "waiting_title_node" else "ambiguous_candidates=$titleCandidateCount"
            )
        }

        val cleanTitle = titleText.trim()
        if (cleanTitle.isEmpty()) {
            return restoreTo(TitleOverlayPhase.WAITING_FOR_LAYOUT, "empty_title_text")
        }

        val decision = suppressionController.sync(
            shouldSuppress = true,
            titleNode = titleNode,
            candidateCount = titleCandidateCount
        )

        if (!suppressionController.isSuppressed) {
            currentState = TitleOverlayState(
                phase = TitleOverlayPhase.DISABLED,
                geometry = null,
                titleText = "",
                resetKey = "",
                isNativeSuppressed = false,
                detail = "suppression_failed:${decision.action}"
            )
            return currentState
        }

        val hasValidSize = geometry != null && geometry.isValid && titleMeasuredWidthPx > 0
        if (!hasValidSize) {
            currentState = TitleOverlayState(
                phase = TitleOverlayPhase.SUPPRESSED_WAITING_FOR_SIZE,
                geometry = null,
                titleText = cleanTitle,
                resetKey = "$trackKey|$cleanTitle",
                isNativeSuppressed = true,
                detail = "suppressed_waiting_size"
            )
            return currentState
        }

        currentState = TitleOverlayState(
            phase = TitleOverlayPhase.ACTIVE,
            geometry = geometry,
            titleText = cleanTitle,
            resetKey = "$trackKey|$cleanTitle",
            isNativeSuppressed = true,
            detail = "active"
        )
        return currentState
    }

    fun restore(reason: String = "explicit_restore"): TitleOverlayState =
        restoreTo(TitleOverlayPhase.DISABLED, reason)

    private fun restoreTo(targetPhase: TitleOverlayPhase, reason: String): TitleOverlayState {
        if (suppressionController.isSuppressed ||
            currentState.phase == TitleOverlayPhase.ACTIVE ||
            currentState.phase == TitleOverlayPhase.SUPPRESSED_WAITING_FOR_SIZE
        ) {
            currentState = currentState.copy(
                phase = TitleOverlayPhase.RESTORING,
                geometry = null,
                detail = "restoring:$reason"
            )
        }
        val decision = suppressionController.restore(reason)
        currentState = TitleOverlayState(
            phase = targetPhase,
            geometry = null,
            titleText = "",
            resetKey = "",
            isNativeSuppressed = false,
            detail = "$reason(${decision.action})"
        )
        return currentState
    }
}

internal data class ArtistOverlayState(
    val phase: TitleOverlayPhase,
    val geometry: TitleOverlayGeometry?,
    val artistText: String,
    val resetKey: String,
    val isNativeSuppressed: Boolean,
    val detail: String
)

/**
 * Combo B 下第二行原生歌手文本的独立覆盖层协调器：
 * - 只有标题覆盖层已成功隐藏原生标题并激活时才允许接管歌手节点；
 * - 原生第二行正在显示歌词、时间或展开态提示时不匹配歌手文本，完全不触碰原生节点；
 * - 仅在唯一命中、节点有效且已完成实际文本测量后隐藏原生歌手并绘制独立 MarqueeText；
 * - 切歌、窗口变化或第二行切换为歌词时即时恢复/更新，任何异常或歧义立即撤销覆盖层。
 */
internal class ArtistMarqueeOverlayCoordinator<N : Any, M : Any>(
    private val suppressionController: NativeTitleSuppressionController<N, M>
) {
    var currentState: ArtistOverlayState = ArtistOverlayState(
        phase = TitleOverlayPhase.DISABLED,
        geometry = null,
        artistText = "",
        resetKey = "",
        isNativeSuppressed = false,
        detail = "init"
    )
        private set

    fun evaluate(
        overlayAllowed: Boolean,
        artistNode: N?,
        artistCandidateCount: Int,
        artistText: String,
        trackKey: String,
        geometry: TitleOverlayGeometry?,
        artistMeasuredWidthPx: Int
    ): ArtistOverlayState {
        if (!overlayAllowed) {
            return restoreTo(TitleOverlayPhase.DISABLED, "overlay_inactive")
        }
        if (artistNode == null || artistCandidateCount != 1) {
            return restoreTo(
                TitleOverlayPhase.DISABLED,
                if (artistNode == null) "no_artist_node" else "ambiguous_artist_candidates=$artistCandidateCount"
            )
        }
        val cleanArtist = artistText.trim()
        if (cleanArtist.isEmpty()) {
            return restoreTo(TitleOverlayPhase.DISABLED, "empty_artist_text")
        }

        val decision = suppressionController.sync(
            shouldSuppress = true,
            titleNode = artistNode,
            candidateCount = artistCandidateCount
        )
        if (!suppressionController.isSuppressed) {
            currentState = ArtistOverlayState(
                phase = TitleOverlayPhase.DISABLED,
                geometry = null,
                artistText = "",
                resetKey = "",
                isNativeSuppressed = false,
                detail = "suppression_failed:${decision.action}"
            )
            return currentState
        }

        val hasValidSize = geometry != null && geometry.isValid && artistMeasuredWidthPx > 0
        if (!hasValidSize) {
            currentState = ArtistOverlayState(
                phase = TitleOverlayPhase.SUPPRESSED_WAITING_FOR_SIZE,
                geometry = null,
                artistText = cleanArtist,
                resetKey = "ARTIST:$trackKey|$cleanArtist",
                isNativeSuppressed = true,
                detail = "suppressed_waiting_size"
            )
            return currentState
        }

        currentState = ArtistOverlayState(
            phase = TitleOverlayPhase.ACTIVE,
            geometry = geometry,
            artistText = cleanArtist,
            resetKey = "ARTIST:$trackKey|$cleanArtist",
            isNativeSuppressed = true,
            detail = "active"
        )
        return currentState
    }

    fun restore(reason: String = "explicit_restore"): ArtistOverlayState =
        restoreTo(TitleOverlayPhase.DISABLED, reason)

    private fun restoreTo(targetPhase: TitleOverlayPhase, reason: String): ArtistOverlayState {
        if (suppressionController.isSuppressed ||
            currentState.phase == TitleOverlayPhase.ACTIVE ||
            currentState.phase == TitleOverlayPhase.SUPPRESSED_WAITING_FOR_SIZE
        ) {
            currentState = currentState.copy(
                phase = TitleOverlayPhase.RESTORING,
                geometry = null,
                detail = "restoring:$reason"
            )
        }
        val decision = suppressionController.restore(reason)
        currentState = ArtistOverlayState(
            phase = targetPhase,
            geometry = null,
            artistText = "",
            resetKey = "",
            isNativeSuppressed = false,
            detail = "$reason(${decision.action})"
        )
        return currentState
    }
}
