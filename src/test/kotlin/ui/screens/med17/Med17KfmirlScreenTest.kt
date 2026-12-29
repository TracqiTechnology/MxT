package ui.screens.med17

import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * End-to-end Compose UI test for the KFMIRL half of the torque page on MED17.
 *
 * With the corrected profile (KFMIOP → "Opt eng tq"), KFMIOP is a full 14×16
 * 2D table on standard (non-DS1) XDFs.  KFMIRL uses the ME7-style inverse
 * calculator path: it reads KFMIOP's x-axis (load axis) and computes the
 * inverse relationship to generate output KFMIRL values.
 *
 * When a DS1 XDF is loaded where KFMIOP is collapsed to a 1×1 scalar,
 * the scalar detection automatically switches to the self-axis rescale path.
 */
@OptIn(ExperimentalTestApi::class)
class Med17KfmirlScreenTest : Med17ScreenTestBase() {

    /** The torque page on its KFLMIRL view, with KFLMIOP left as the file holds it. */
    private fun androidx.compose.ui.test.ComposeUiTest.openKfmirl() {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIRL) }
        waitForIdle()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.moveARequestRpmBreakpoint() {
        val y = selectedMap(CalibrationMapSlot.KFMIRL)!!.second.yAxis
        with(replay.ComposeInteractions) { editCell("kfmirl-output-y_cell_0_1", ((y[0] + y[1]) / 2.0).toString()) }
    }

    @Test
    fun profileResolvesBothPreferences() {
        val kfmiop = selectedMap(CalibrationMapSlot.KFMIOP)
        val kfmirl = selectedMap(CalibrationMapSlot.KFMIRL)
        assertNotNull(kfmiop, "Profile should resolve KFMIOP map preference")
        assertNotNull(kfmirl, "Profile should resolve KFMIRL map preference")
        assertTrue(
            kfmirl.first.tableName.contains("Tgt filling", ignoreCase = true),
            "KFMIRL table name should contain 'Tgt filling', got '${kfmirl.first.tableName}'"
        )
    }

    @Test
    fun kfmirlMapIs2dOnMed17() {
        val selected = selectedMap(CalibrationMapSlot.KFMIRL)!!
        val map = selected.second
        assertTrue(map.xAxis.size > 1 && map.yAxis.size > 1,
            "KFMIRL should be a 2D map, got x=${map.xAxis.size} y=${map.yAxis.size}")
    }

    @Test
    fun kfmirlScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        openKfmirl()
        onNodeWithTag("torque-timing-map-plate").assertExists()
        onAllNodesWithText("is not in this definition", substring = true).assertCountEquals(0)
    }

    @Test
    fun kfmirlScreenShowsSelectMap() = runComposeUiTest {
        openKfmirl()
        // 2D mode: Select Map buttons are visible for KFMIOP and KFMIRL
        val selectMapNodes = onAllNodesWithText("Select Map").fetchSemanticsNodes()
        assertTrue(
            selectMapNodes.size >= 1,
            "Expected at least 1 'Select Map' button, got ${selectMapNodes.size}"
        )
    }

    @Test
    fun kfmirlWriteButtonEnabled() = runComposeUiTest {
        openKfmirl()
        moveARequestRpmBreakpoint()
        onNodeWithText("Write KFLMIRL to Rev. 1").assertIsEnabled()
    }

    @Test
    fun kfmirlWriteProducesValidBinaryOutput() = runComposeUiTest {
        openKfmirl()

        val kfmirlPair = selectedMap(CalibrationMapSlot.KFMIRL)!!
        moveARequestRpmBreakpoint()

        // Click Write
        onNodeWithText("Write KFLMIRL to Rev. 1").performClick()
        onNodeWithText("Are you sure you want to write KFLMIRL to the binary?").assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()

        // Binary diff: only KFMIRL address range should be modified
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, kfmirlPair.first
        )
    }

    @Test
    fun kfmirlScreenUnconfiguredShowsNotConfigured() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFMIOP)
        clearMap(CalibrationMapSlot.KFMIRL)
        openKfmirl()

        onNodeWithText("KFLMIRL is not in this definition").assertExists()
        onNodeWithText("Write", substring = true).assertIsNotEnabled()
    }

    @Test
    fun kfmirlScreenDoesNotExplainDs1() = runComposeUiTest {
        openKfmirl()
        onNodeWithText("DS1 Note", substring = true).assertDoesNotExist()
    }

    @Test
    fun kfmirlScreenShowsPlatformAwareLabel() = runComposeUiTest {
        openKfmirl()
        // MED17 platform should show KFLMIRL consistently
        onAllNodesWithText("KFLMIRL", substring = true)
            .fetchSemanticsNodes().isNotEmpty().let {
                assertTrue(it, "MED17 KFMIRL screen should display KFLMIRL labels")
            }
    }
}
