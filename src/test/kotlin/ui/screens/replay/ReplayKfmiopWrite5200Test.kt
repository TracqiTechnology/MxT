package ui.screens.replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import org.junit.jupiter.api.Tag
import replay.RawXdf
import replay.med17TorqueBoundary
import replay.typeMed17MaxLoad
import support.Med17RealWiringTestBase
import support.runDesktopComposeUiTest
import ui.screens.torquetiming.TorqueTimingPill
import ui.screens.torquetiming.TorqueTimingScreen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The torque evaluator names each out-of-range cell and never leaves a partial write. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfmiopWrite5200Test : Med17RealWiringTestBase() {
    @Test
    fun torqueOverflowRefusesTheMaxLoadWrite() {
        val preWriteHash = sha256(tempBinFile)
        val fixture = RawXdf(xdfFile)
        val target = fixture.med17TorqueBoundary(tempBinFile.readBytes(), 30.0..200.0)

        runDesktopComposeUiTest(width = 1600, height = 1200) {
            setFixtureContent { TorqueTimingScreen(navState = null, initialPill = TorqueTimingPill.KFMIOP) }
            waitForIdle()
            typeMed17MaxLoad(target.target)
            val shown = onAllNodes(hasText("exceeds the maximum encodable", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
            assertEquals(1, shown.size, "the screen must give a reason for the refused write")
            val reason = shown.single().config[SemanticsProperties.Text].joinToString("") { it.text }
            for (cell in target.cells) assertTrue(cell.description in reason, "reason must list ${cell.description}")
            assertEquals(target.cells.size, Regex("rpm, ").findAll(reason).count(), "the complete overflow cell count")
            assertTrue("99.998 %" in reason && "Reduce Max Load" in reason, reason)
            assertFalse("more)" in reason || "…" in reason || "capped" in reason, reason)
            assertTrue(onAllNodes(hasText("Write", substring = true) and hasClickAction() and isEnabled()).fetchSemanticsNodes().isEmpty())
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write leaves the BIN byte-identical")
    }
}
