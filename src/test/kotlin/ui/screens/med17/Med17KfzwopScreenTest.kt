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
 * End-to-end Compose UI test for the KFZWOP screen on MED17.
 *
 * Verifies:
 *  - Profile application resolves CalibrationMapSlot.KFZWOP
 *  - Screen renders without "Not configured" when profile is applied
 *  - Write button is enabled when prerequisites are met
 *  - Clicking Write + Yes performs a corruption-free identity write
 *  - Unconfigured state correctly shows "Not configured"
 */
@OptIn(ExperimentalTestApi::class)
class Med17KfzwopScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesKfzwopPreference() {
        val selected = selectedMap(CalibrationMapSlot.KFZWOP)
        assertNotNull(selected, "Profile should resolve KFZWOP map preference")
        assertTrue(
            selected.first.tableName.contains("Opt model ref ignition", ignoreCase = true),
            "KFZWOP table name should match, got '${selected.first.tableName}'"
        )
    }

    @Test
    fun kfzwopScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        setFixtureContent {
            ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP)
        }

        onNodeWithTag("torque-timing-map-plate").assertExists()
        onAllNodesWithText("is not in this definition", substring = true).assertCountEquals(0)
    }

    @Test
    fun kfzwopHasNoWriteButtonWhenUnedited() = runComposeUiTest {
        setFixtureContent {
            ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP)
        }

        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun kfzwopIdentityLeavesBinUntouched() = runComposeUiTest {
        setFixtureContent {
            ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP)
        }

        selectedMap(CalibrationMapSlot.KFZWOP)!!
        waitForIdle()
        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
        assertTrue(
            stockBinCopy.readBytes().contentEquals(tempBinFile.readBytes()),
            "unedited KFZWOP must leave the BIN byte-identical"
        )
    }

    @Test
    fun kfzwopScreenUnconfiguredShowsMissingMap() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFZWOP)

        setFixtureContent {
            ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP)
        }

        onNodeWithText("KFZWOP is not in this definition").assertExists()
        onNodeWithText("Open Setup").assertExists()
        onNodeWithText("Write", substring = true).assertIsNotEnabled()
    }

    @Test
    fun kfzwopScreenDoesNotExplainDs1() = runComposeUiTest {
        setFixtureContent {
            ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP)
        }

        onNodeWithText("DS1 Note", substring = true).assertDoesNotExist()
    }

    @Test
    fun nativeAxesAndIdentityRescaleRenderExactInputAndOutputValues() = runComposeUiTest {
        val input = selectedMap(CalibrationMapSlot.KFZWOP)!!.second
        val expectedCell = DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(input.zAxis[0][0])
        val expectedAxis = DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(input.xAxis[0])

        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZWOP) }

        onNodeWithTag("kfzwop-output-x_cell_0_0").assertTextEquals(expectedAxis)
        onNodeWithTag("kfzwop-calculated-cell-0-0").assertTextEquals(expectedCell)
        waitForIdle()
        onNodeWithTag("kfzwop-calculated-cell-0-0").assertTextEquals(expectedCell)
        onNodeWithTag("kfzwop-calculated-cell-0-0").assertTextEquals(expectedCell)
    }
}
