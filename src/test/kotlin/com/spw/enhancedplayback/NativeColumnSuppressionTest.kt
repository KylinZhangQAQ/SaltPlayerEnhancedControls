package com.spw.enhancedplayback

import com.spw.enhancedplayback.ui.NativeColumnSuppressionController
import com.spw.enhancedplayback.ui.shouldTakeOverMiniPlayerTextArea
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeColumnSuppressionTest {

    private class FakeNode(var modifier: FakeMod)
    private data class FakeMod(val tag: String, val clipped: Boolean = false, val hidden: Boolean = false)

    private fun createController() = NativeColumnSuppressionController<FakeNode, FakeMod>(
        getModifier = { it.modifier },
        setModifier = { node, mod -> node.modifier = mod },
        makeClipped = { it.copy(clipped = true) },
        makeHidden = { it.copy(hidden = true) }
    )

    @Test
    fun `takeover policy releases native column immediately when miniLyrics disabled on SPW 1_21+`() {
        // SPW 1.21.0+（原生底栏含原生迷你歌词）：即使 scrollingTitle 仍为 true，关闭 miniLyrics 也必须立即释放接管
        assertTrue(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = true, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = true))
        assertTrue(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = true, scrollingTitleEnabled = false, hostHasNativeMiniLyrics = true))
        assertFalse(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = false, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = true))
        assertFalse(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = false, scrollingTitleEnabled = false, hostHasNativeMiniLyrics = true))

        // SPW 1.20.x（无原生迷你歌词）：保持原有任一开启即接管策略
        assertTrue(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = false, scrollingTitleEnabled = true, hostHasNativeMiniLyrics = false))
        assertTrue(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = true, scrollingTitleEnabled = false, hostHasNativeMiniLyrics = false))
        assertFalse(shouldTakeOverMiniPlayerTextArea(miniLyricsEnabled = false, scrollingTitleEnabled = false, hostHasNativeMiniLyrics = false))
    }

    @Test
    fun `repeated enable and disable cycles are idempotent and always restore true original modifier`() {
        val origParent = FakeMod("parent-orig")
        val origSibling = FakeMod("sibling-orig")
        val parent = FakeNode(origParent)
        val sibling = FakeNode(origSibling)
        val controller = createController()

        repeat(6) { cycle ->
            // 开启：隐藏原生 Column
            assertTrue(controller.applySuppression(parent, sibling), "Cycle $cycle apply should suppress")
            assertTrue(controller.isSuppressed)
            assertTrue(parent.modifier.clipped)
            assertTrue(sibling.modifier.hidden)

            // 重复布局回调：幂等无副作用，绝不把已隐藏 Modifier 保存为原始值
            assertFalse(controller.applySuppression(parent, sibling))
            assertTrue(sibling.modifier.hidden)

            // 关闭：立即恢复真正的原始 Modifier（引用一致且非隐藏）
            assertTrue(controller.restoreAll(), "Cycle $cycle restore should succeed")
            assertFalse(controller.isSuppressed)
            assertSame(origParent, parent.modifier)
            assertSame(origSibling, sibling.modifier)
            assertFalse(sibling.modifier.hidden)

            // 重复恢复：幂等无副作用
            assertFalse(controller.restoreAll())
        }
    }

    @Test
    fun `handles Compose recomposition replacing modifier and window rebuild with new node instances`() {
        val origParent1 = FakeMod("p1")
        val origSibling1 = FakeMod("s1")
        val parent1 = FakeNode(origParent1)
        val sibling1 = FakeNode(origSibling1)
        val controller = createController()

        // 1) 首次抑制
        assertTrue(controller.applySuppression(parent1, sibling1))
        assertTrue(sibling1.modifier.hidden)

        // 2) 模拟 Compose 重组把原生 Column 的 Modifier 刷新为新实例 s1-recomposed
        val recomposedSiblingMod = FakeMod("s1-recomposed")
        sibling1.modifier = recomposedSiblingMod
        assertTrue(controller.applySuppression(parent1, sibling1))
        assertTrue(sibling1.modifier.hidden)
        assertEquals("s1-recomposed", sibling1.modifier.tag)

        // 3) 关闭后应恢复为最新合法原始值 s1-recomposed，而非过期旧值
        assertTrue(controller.restoreAll())
        assertSame(recomposedSiblingMod, sibling1.modifier)
        assertFalse(sibling1.modifier.hidden)

        // 4) 模拟窗口重建：新的 parent2 / sibling2 接入时自动释放旧节点并抑制新节点
        assertTrue(controller.applySuppression(parent1, sibling1))
        val origParent2 = FakeMod("p2")
        val origSibling2 = FakeMod("s2")
        val parent2 = FakeNode(origParent2)
        val sibling2 = FakeNode(origSibling2)
        assertTrue(controller.applySuppression(parent2, sibling2))
        assertSame(recomposedSiblingMod, sibling1.modifier) // 旧窗口节点已恢复
        assertTrue(sibling2.modifier.hidden)                // 新窗口节点已隐藏

        // 5) 插件停用/销毁兜底恢复新节点
        assertTrue(controller.restoreAll())
        assertSame(origParent2, parent2.modifier)
        assertSame(origSibling2, sibling2.modifier)
    }

    @Test
    fun `restore never overwrites newer host modifier if host already replaced it`() {
        val parent = FakeNode(FakeMod("p"))
        val sibling = FakeNode(FakeMod("s-old"))
        val controller = createController()

        assertTrue(controller.applySuppression(parent, sibling))
        val newerHostMod = FakeMod("s-new-from-host")
        sibling.modifier = newerHostMod

        assertFalse(controller.restoreAll())
        assertSame(newerHostMod, sibling.modifier)
        assertFalse(controller.isSuppressed)
    }
}
