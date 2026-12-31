package com.spw.enhancedplayback

import androidx.compose.ui.Modifier
import com.spw.enhancedplayback.ui.NativeTitleSuppressionController
import com.spw.enhancedplayback.ui.TitleMarqueeOverlayCoordinator
import com.spw.enhancedplayback.ui.TitleOverlayGeometry
import com.spw.enhancedplayback.ui.TitleOverlayPhase
import com.spw.enhancedplayback.ui.shouldEnableNativeTitleOverlay
import com.spw.enhancedplayback.ui.shouldTakeOverMiniPlayerTextArea
import com.spw.enhancedplayback.ui.wrapTitleModifierHidden
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeTitleMarqueeOverlayTest {

    private data class FakeMod(
        val label: String,
        val hiddenTag: Boolean = false,
        val nestDepth: Int = 0
    )

    private class FakeNode(
        var mod: FakeMod,
        var attached: Boolean = true,
        var deactivated: Boolean = false
    )

    private fun newPair(): Pair<NativeTitleSuppressionController<FakeNode, FakeMod>, TitleMarqueeOverlayCoordinator<FakeNode, FakeMod>> {
        val ctrl = NativeTitleSuppressionController<FakeNode, FakeMod>(
            isAttached = { it.attached },
            isDeactivated = { it.deactivated },
            getModifier = { it.mod },
            setModifier = { n, m -> n.mod = m },
            isPluginTagged = { it.hiddenTag },
            makeHidden = { orig -> FakeMod("${orig.label}+alpha0", hiddenTag = true, nestDepth = orig.nestDepth + 1) }
        )
        return ctrl to TitleMarqueeOverlayCoordinator(ctrl)
    }

    @Test
    fun `1_2_3_4_four_config_combinations_and_120x_compatibility`() {
        // SPW 1.21.0+ 四组合：仅 Combo B 启用标题覆盖层；Combo A/C 走整栏接管；Combo D 全原生
        assertFalse(shouldEnableNativeTitleOverlay(miniLyricsEnabled = true, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = true))
        assertTrue(shouldEnableNativeTitleOverlay(miniLyricsEnabled = false, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = true))
        assertFalse(shouldEnableNativeTitleOverlay(miniLyricsEnabled = true, scrollingTitleEnabled = false, hostHasNativeMiniLyrics = true))
        assertFalse(shouldEnableNativeTitleOverlay(miniLyricsEnabled = false, scrollingTitleEnabled = false, hostHasNativeMiniLyrics = true))

        // SPW 1.20.x：永远不触发 1.21 覆盖层，保持原有整栏接管判定不变
        assertFalse(shouldEnableNativeTitleOverlay(miniLyricsEnabled = false, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = false))
        assertTrue(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = false, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = false))
    }

    @Test
    fun `5_6_invalid_first_frame_size_waits_then_activates_on_valid_size`() {
        val (_, coord) = newPair()
        val orig = FakeMod("Text(水星记)")
        val node = FakeNode(orig)

        val s0 = coord.evaluate(
            miniLyricsEnabled = false,
            scrollingTitleEnabled = true,
            hostHasNativeMiniLyrics = true,
            isCollapsedBar = true,
            inferredExpanded = false,
            titleNode = node,
            titleCandidateCount = 1,
            titleText = "水星记",
            trackKey = "k1",
            geometry = TitleOverlayGeometry(0, -20, 115, 0),
            titleMeasuredWidthPx = 0
        )
        assertEquals(TitleOverlayPhase.SUPPRESSED_WAITING_FOR_SIZE, s0.phase)
        assertTrue(s0.isNativeSuppressed)
        assertNull(s0.geometry)

        val geom = TitleOverlayGeometry(0, -20, 115, 22)
        val s1 = coord.evaluate(false, true, true, true, false, node, 1, "水星记", "k1", geom, 47)
        assertEquals(TitleOverlayPhase.ACTIVE, s1.phase)
        assertTrue(s1.isNativeSuppressed)
        assertEquals(geom, s1.geometry)
        assertEquals("水星记", s1.titleText)
    }

    @Test
    fun `7_8_host_modifier_update_and_12_rapid_track_switches_never_nest_or_leave_stale_title`() {
        val (_, coord) = newPair()
        val node = FakeNode(FakeMod("Text(Song0)"))
        val lyricsContainerMod = FakeMod("NativeLyricsContainer")
        val lyricsNode = FakeNode(lyricsContainerMod)
        val geom = TitleOverlayGeometry(0, -20, 115, 22)

        coord.evaluate(false, true, true, true, false, node, 1, "Song0", "k0", geom, 50)

        lateinit var lastMod: FakeMod
        var prevKey = "k0|Song0"
        for (i in 1..12) {
            lastMod = FakeMod("Text(Song$i - Super Long Title)")
            node.mod = lastMod
            val s = coord.evaluate(false, true, true, true, false, node, 1, "Song$i - Super Long Title", "k$i", geom, 180)
            assertEquals(TitleOverlayPhase.ACTIVE, s.phase)
            assertEquals("Song$i - Super Long Title", s.titleText)
            assertNotEquals(prevKey, s.resetKey)
            assertEquals(1, node.mod.nestDepth)
            prevKey = s.resetKey
        }

        // 原生歌词容器全程不受触碰
        assertSame(lyricsContainerMod, lyricsNode.mod)

        coord.restore("after_switches")
        assertSame(lastMod, node.mod)
        assertFalse(node.mod.hiddenTag)
    }

    @Test
    fun `9_dynamic_config_transitions_B_D_B_A_C_B_restore_and_activate_cleanly`() {
        val (_, coord) = newPair()
        val orig = FakeMod("Text(水星记)")
        val node = FakeNode(orig)
        val geom = TitleOverlayGeometry(0, -20, 115, 22)

        // B -> D -> B -> A -> C -> B
        assertEquals(TitleOverlayPhase.ACTIVE, coord.evaluate(false, true, true, true, false, node, 1, "水星记", "k1", geom, 47).phase)
        assertEquals(TitleOverlayPhase.DISABLED, coord.evaluate(false, false, true, true, false, node, 1, "水星记", "k1", geom, 47).phase)
        assertSame(orig, node.mod)

        assertEquals(TitleOverlayPhase.ACTIVE, coord.evaluate(false, true, true, true, false, node, 1, "水星记", "k1", geom, 47).phase)
        assertEquals(TitleOverlayPhase.DISABLED, coord.evaluate(true, true, true, true, false, node, 1, "水星记", "k1", geom, 47).phase)
        assertSame(orig, node.mod)

        assertEquals(TitleOverlayPhase.DISABLED, coord.evaluate(true, false, true, true, false, node, 1, "水星记", "k1", geom, 47).phase)
        assertSame(orig, node.mod)

        assertEquals(TitleOverlayPhase.ACTIVE, coord.evaluate(false, true, true, true, false, node, 1, "水星记", "k1", geom, 47).phase)
        assertTrue(node.mod.hiddenTag)
    }

    @Test
    fun `10_11_12_13_detach_recreate_expand_and_plugin_stop_lifecycle`() {
        val (_, coord) = newPair()
        val orig1 = FakeMod("Text(水星记)")
        val n1 = FakeNode(orig1)
        val geom = TitleOverlayGeometry(0, -20, 115, 22)

        assertEquals(TitleOverlayPhase.ACTIVE, coord.evaluate(false, true, true, true, false, n1, 1, "水星记", "k1", geom, 47).phase)

        // 展开播放器 -> 立即卸载并恢复原生标题
        assertEquals(TitleOverlayPhase.DISABLED, coord.evaluate(false, true, true, false, true, n1, 1, "水星记", "k1", geom, 47).phase)
        assertSame(orig1, n1.mod)

        // 重新折叠激活后脱离 -> 清理状态
        assertEquals(TitleOverlayPhase.ACTIVE, coord.evaluate(false, true, true, true, false, n1, 1, "水星记", "k1", geom, 47).phase)
        n1.attached = false
        assertEquals(TitleOverlayPhase.DISABLED, coord.evaluate(false, true, true, true, false, n1, 1, "水星记", "k1", geom, 47).phase)

        // 节点重建 -> 新节点干净挂载
        val orig2 = FakeMod("Text(水星记)")
        val n2 = FakeNode(orig2)
        assertEquals(TitleOverlayPhase.ACTIVE, coord.evaluate(false, true, true, true, false, n2, 1, "水星记", "k1", geom, 47).phase)
        assertTrue(n2.mod.hiddenTag)

        // 插件停用 -> 恢复新节点原始 Modifier
        coord.restore("plugin_stop")
        assertSame(orig2, n2.mod)
        assertFalse(n2.mod.hiddenTag)
    }

    @Test
    fun `14_15_16_17_18_idempotent_single_overlay_ambiguous_guard_and_width_overflow_adaptation`() {
        val (_, coord) = newPair()
        val orig = FakeMod("Text(Long Song Title Demo)")
        val node = FakeNode(orig)

        // 窄宽 -> 超长标题溢出（180 > 115）
        val narrow = TitleOverlayGeometry(0, -20, 115, 22)
        val a1 = coord.evaluate(false, true, true, true, false, node, 1, "Long Song Title Demo", "k1", narrow, 180)
        val modAfterFirst = node.mod
        val a2 = coord.evaluate(false, true, true, true, false, node, 1, "Long Song Title Demo", "k1", narrow, 180)
        assertEquals(a1, a2)
        assertSame(modAfterFirst, node.mod)
        assertTrue(180 > a1.geometry!!.widthPx)

        // 窗口拉宽 -> 宽度实时更新，短于容器宽（180 < 240）保持静态
        val wide = TitleOverlayGeometry(0, -20, 240, 22)
        val a3 = coord.evaluate(false, true, true, true, false, node, 1, "Long Song Title Demo", "k1", wide, 180)
        assertEquals(240, a3.geometry?.widthPx)
        assertFalse(180 > a3.geometry!!.widthPx)

        // 多候选歧义 -> 拒绝挂载并恢复原生标题
        val ambig = coord.evaluate(false, true, true, true, false, node, 2, "Long Song Title Demo", "k1", wide, 180)
        assertEquals(TitleOverlayPhase.WAITING_FOR_LAYOUT, ambig.phase)
        assertSame(orig, node.mod)

        // 异常外源插件标记 -> 熔断不嵌套、不激活覆盖层
        val foreignTagged = FakeMod("ForeignTagged", hiddenTag = true, nestDepth = 1)
        val nForeign = FakeNode(foreignTagged)
        val aborted = coord.evaluate(false, true, true, true, false, nForeign, 1, "水星记", "k1", narrow, 47)
        assertEquals(TitleOverlayPhase.DISABLED, aborted.phase)
        assertSame(foreignTagged, nForeign.mod)
        assertEquals(1, nForeign.mod.nestDepth)
    }

    @Test
    fun `19_hidden_modifier_places_graphicsLayer_before_original_draw_modifier_in_compose_chain`() {
        val marker = object : Modifier.Element {}
        val fakeHostTextDrawElement = object : Modifier.Element {}

        val wrapped = wrapTitleModifierHidden(fakeHostTextDrawElement, marker)
        val elements = mutableListOf<Modifier.Element>()
        wrapped.foldIn(Unit) { _, element -> elements += element }

        val graphicsLayerIdx = elements.indexOfFirst { it.javaClass.simpleName.contains("GraphicsLayer") }
        val markerIdx = elements.indexOfFirst { it === marker }
        val hostTextIdx = elements.indexOfFirst { it === fakeHostTextDrawElement }

        assertTrue(graphicsLayerIdx >= 0, "隐藏 Modifier 必须包含 GraphicsLayer 元素")
        assertTrue(markerIdx > graphicsLayerIdx, "插件标记应紧随 GraphicsLayer 之后")
        assertTrue(
            hostTextIdx > graphicsLayerIdx,
            "GraphicsLayer(alpha=0f) 必须位于宿主 TextStringSimpleElement 之前（外侧），否则原生文字仍以 alpha=1f 绘制"
        )
    }
}
