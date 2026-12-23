package ui.screens.med17

import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import java.text.DecimalFormat
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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
            ui.screens.kfzwop.KfzwopScreen()
        }

        onAllNodesWithText("Not configured").assertCountEquals(0)
    }

    @Test
    fun kfzwopWriteButtonIsEnabledWhenConfigured() = runComposeUiTest {
        setFixtureContent {
            ui.screens.kfzwop.KfzwopScreen()
        }

        // canWrite = binLoaded && kfzwopMapConfigured && outputKfzwop != null
        onNodeWithText("Write KFZWOP to R1").assertIsEnabled()
    }

    @Test
    fun kfzwopWriteProducesValidBinaryOutput() = runComposeUiTest {
        setFixtureContent {
            ui.screens.kfzwop.KfzwopScreen()
        }

        selectedMap(CalibrationMapSlot.KFZWOP)!!

        // Click Write
        onNodeWithText("Write KFZWOP to R1").performClick()
        onNodeWithText("Are you sure you want to write KFZWOP to the binary?").assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()

        // With no axis edits the rescale is identity, so the write must be a
        // byte-perfect identity round-trip. (Before the linked-axis buffer fix
        // this "passed" only because oversized axis writes zeroed the shared
        // linked axis tables — i.e. the corruption itself registered as change.)
        assertTrue(
            stockBinCopy.readBytes().contentEquals(tempBinFile.readBytes()),
            "unedited KFZWOP write must leave the BIN byte-identical (no axis-spill corruption)"
        )
    }

    @Test
    fun kfzwopScreenUnconfiguredShowsNotConfigured() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFZWOP)

        setFixtureContent {
            ui.screens.kfzwop.KfzwopScreen()
        }

        onNodeWithText("Not configured").assertExists()
        onNodeWithText("Write KFZWOP to R1").assertIsNotEnabled()
    }

    @Test
    fun kfzwopScreenDoesNotExplainDs1() = runComposeUiTest {
        setFixtureContent {
            ui.screens.kfzwop.KfzwopScreen()
        }

        onNodeWithText("DS1 Note", substring = true).assertDoesNotExist()
    }

    @Test
    fun nativeAxesAndIdentityRescaleRenderExactInputAndOutputValues() = runComposeUiTest {
        val input = selectedMap(CalibrationMapSlot.KFZWOP)!!.second
        val expectedCell = DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(input.zAxis[0][0])
        // #187: a zero breakpoint reads "0.00", the old "#.00" pattern showed ".00".
        val expectedAxis = DecimalFormat("0.00", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(input.xAxis[0])

        setFixtureContent { ui.screens.kfzwop.KfzwopScreen() }

        onNodeWithTag("kfzwop-output-x_cell_0_0").assertTextEquals(expectedAxis)
        onNodeWithTag("kfzwop-input-cell-0-0").assertTextEquals(expectedCell)
        onNodeWithText("KFZWOP (Comparison)").performClick()
        waitForIdle()
        onNodeWithTag("kfzwop-original-cell-0-0").assertTextEquals(expectedCell)
        onNodeWithTag("kfzwop-calculated-cell-0-0").assertTextEquals(expectedCell)
    }
}
