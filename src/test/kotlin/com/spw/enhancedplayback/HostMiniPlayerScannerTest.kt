package com.spw.enhancedplayback

import com.spw.enhancedplayback.compat.HostMiniPlayerScanner
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostMiniPlayerScannerTest {

    @Test
    fun `scans real local installed SPW archive across 1_20 and 1_21+ layouts`() {
        val candidates = listOf(
            Path.of("C:\\Program Files\\WindowsApps\\Sakawish.SaltPlayerforWindows_1.21.0.0_x64__q65q631pyh094\\app\\ffmpeg-x64.dll"),
            Path.of("C:\\Program Files\\WindowsApps\\Sakawish.SaltPlayerforWindows_1.20.0.0_x64__q65q631pyh094\\app\\ffmpeg-x64.dll")
        )
        val spwArchive = candidates.firstOrNull { Files.isRegularFile(it) }
        assumeTrue(spwArchive != null, "Local Salt Player archive not accessible in this environment")

        val targets = HostMiniPlayerScanner.scanArchive(spwArchive!!)
        assertNotNull(targets, "HostMiniPlayerScanner must locate MiniPlayer hooks in $spwArchive")
        assertNotNull(targets.miniPlayerClass, "Should discover MiniPlayerContent class")
        assertNotNull(targets.coverItemClass, "Should discover MiniPlayerCoverItem class")
        assertNotNull(targets.controlClass, "Should discover MiniPlayerControl class")
        assertNotNull(targets.hoverStateClass, "Should discover MiniPlayer hover state class")
        assertNotNull(targets.hoverSetterMethod, "Should discover MiniPlayer hover setter method")
        assertNotNull(targets.menuWrapperClass, "Should discover MiniPlayerMenu wrapper class")
        assertNotNull(targets.timeHoverOwnerClass, "Should discover native MiniTime hover tooltip owner")
        assertNotNull(targets.timeHoverMethod, "Should discover native MiniTimeHoverPopup call target")
        assertNotNull(targets.timeHoverModelClass, "Should discover hover timestamp/anchor model class")
        assertTrue(
            targets.trackInfoMethod != null || targets.collapseMethod != null,
            "Should identify either 1.21+ MiniPlayerTrackInfo or 1.20 Collapse layout"
        )
    }
}
