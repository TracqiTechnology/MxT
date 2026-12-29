package ui.screens.med17

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import java.text.DecimalFormat
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * End-to-end Compose UI test for the KFZW screen on MED17.
 *
 * With the corrected profile (KFMIOP → "Opt eng tq"), KFMIOP is a full 14×16
 * 2D table on standard (non-DS1) XDFs.  KFZW uses the ME7-style calculator
 * path: it reads KFMIOP's x-axis (load axis) and computes rescaled ignition
 * timing values for the new load range.
 */
@OptIn(ExperimentalTestApi::class)
class Med17KfzwScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesBothPreferences() {
        val kfzw = selectedMap(CalibrationMapSlot.KFZW)
        val kfmiop = selectedMap(CalibrationMapSlot.KFMIOP)
        assertNotNull(kfzw, "Profile should resolve KFZW map preference")
        assertNotNull(kfmiop, "Profile should resolve KFMIOP map preference")
        assertTrue(
            kfzw.first.tableName.contains("Ignition GDI", ignoreCase = true),
            "KFZW table name should match DS1 ignition switch map, got '${kfzw.first.tableName}'"
        )
    }

    @Test
    fun kfzwMapIs2dOnMed17() {
        val selected = selectedMap(CalibrationMapSlot.KFZW)!!
        val map = selected.second
        assertTrue(map.xAxis.size > 1 && map.yAxis.size > 1,
            "KFZW should be a 2D map, got x=${map.xAxis.size} y=${map.yAxis.size}")
    }

    @Test
    fun kfzwScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
        onNodeWithTag("torque-timing-map-plate").assertExists()
        onAllNodesWithText("is not in this definition", substring = true).assertCountEquals(0)
    }

    @Test
    fun kfzwScreenShowsSelectMap() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
        val selectMapNodes = onAllNodesWithText("Select Map").fetchSemanticsNodes()
        assertTrue(
            selectMapNodes.size >= 1,
            "Expected at least 1 'Select Map' button, got ${selectMapNodes.size}"
        )
    }

    @Test
    fun kfzwHasNoWriteButtonWhenUnedited() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun kfzwIdentityLeavesBinUntouched() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
        selectedMap(CalibrationMapSlot.KFZW)!!
        waitForIdle()
        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
        assertTrue(
            stockBinCopy.readBytes().contentEquals(tempBinFile.readBytes()),
            "unedited KFZW must leave the BIN byte-identical"
        )
    }

    @Test
    fun kfzwScreenUnconfiguredShowsMissingMap() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFZW)
        clearMap(CalibrationMapSlot.KFMIOP)
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }

        onNodeWithText("KFZW is not in this definition").assertExists()
        onNodeWithText("Open Setup").assertExists()
        onNodeWithText("Write", substring = true).assertIsNotEnabled()
    }

    @Test
    fun kfzwScreenShowsDs1Banner() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
        onNodeWithText("DS1 reads its switch maps, not native KFZW.").assertExists()
    }

    @Test
    fun nativeAxesAndIdentityRescaleRenderExactInputAndOutputValues() = runComposeUiTest {
        val input = selectedMap(CalibrationMapSlot.KFZW)!!.second
        val expectedCell = DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(input.zAxis[0][0])
        val expectedAxis = DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(input.xAxis[0])

        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }

        onNodeWithTag("kfzw-input-x_cell_0_0").assertTextEquals(expectedAxis)
        onNodeWithTag("kfzw-calculated-cell-0-0").assertTextEquals(expectedCell)
        waitForIdle()
        onNodeWithTag("kfzw-calculated-cell-0-0").assertTextEquals(expectedCell)
        onNodeWithTag("kfzw-calculated-cell-0-0").assertTextEquals(expectedCell)
    }
}
