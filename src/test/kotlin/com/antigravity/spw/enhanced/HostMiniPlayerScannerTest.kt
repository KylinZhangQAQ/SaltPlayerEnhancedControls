package com.antigravity.spw.enhanced

import com.antigravity.spw.enhanced.compat.HostMiniPlayerScanner
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertNotNull

class HostMiniPlayerScannerTest {

    @Test
    fun `scans real local SPW 1_20_0 archive when installed`() {
        val spwArchive = Path.of(
            "C:\\Program Files\\WindowsApps\\Sakawish.SaltPlayerforWindows_1.20.0.0_x64__q65q631pyh094\\app\\ffmpeg-x64.dll"
        )
        assumeTrue(Files.isRegularFile(spwArchive), "Local SPW 1.20.0.0 archive not accessible in this environment")

        val targets = HostMiniPlayerScanner.scanArchive(spwArchive)
        assertNotNull(targets, "HostMiniPlayerScanner must locate MiniPlayer hooks in SPW 1.20.0.0")
        assertNotNull(targets.hoverStateClass, "Should discover MiniPlayer hover state class")
        assertNotNull(targets.hoverSetterMethod, "Should discover MiniPlayer hover setter method")
        assertNotNull(targets.menuWrapperClass, "Should discover MiniPlayerMenu wrapper class")
    }
}
