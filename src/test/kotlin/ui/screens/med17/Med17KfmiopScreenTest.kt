package ui.screens.med17

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import replay.confirmTorqueWrite
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import support.runComposeUiTest

/**
 * End-to-end Compose UI test for the KFMIOP screen on MED17.
 *
 * With the corrected profile mapping (KFMIOP → "Opt eng tq"), KFMIOP is a
 * 14×16 2D table on standard (non-DS1) XDFs.  The full pressure calculator
 * and comparison area are shown, just like ME7.
 *
 * When a DS1 XDF is loaded where DS1 has collapsed KFMIOP to a 1×1 scalar,
 * the isScalar detection still triggers the simplified scalar UI automatically.
 */
@OptIn(ExperimentalTestApi::class)
class Med17KfmiopScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesKfmiopPreference() {
        val selected = selectedMap(CalibrationMapSlot.KFMIOP)
        assertNotNull(selected, "Profile should resolve KFMIOP map preference")
        assertEquals(
            KFMIOP_TITLE, selected.first.tableName,
            "KFMIOP table name should be '$KFMIOP_TITLE', got '${selected.first.tableName}'"
        )
    }

    @Test
    fun kfmiopMapIs2DOnStandardXdf() {
        val selected = selectedMap(CalibrationMapSlot.KFMIOP)!!
        val map = selected.second
        assertTrue(
            map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty(),
            "KFMIOP on a standard (non-DS1) XDF should be 2D, got x=${map.xAxis.size} y=${map.yAxis.size}"
        )
        // 404E has 14 x-axis breakpoints (load) and 16 y-axis breakpoints (RPM)
        assertEquals(14, map.xAxis.size, "KFMIOP x-axis (load) should have 14 breakpoints")
        assertEquals(16, map.yAxis.size, "KFMIOP y-axis (RPM) should have 16 breakpoints")
    }

    @Test
    fun kfmiopScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithTag("torque-timing-map-plate").assertExists()
        onAllNodesWithText("is not in this definition", substring = true).assertCountEquals(0)
    }

    @Test
    fun kfmiopScreen2DModeShowsSelectMap() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        // 2D mode: Select Map button is visible for manual map selection
        onAllNodesWithText("Select Map").assertCountEquals(1)
    }

    @Test
    fun kfmiopScreen2DModeShowsPressureCalculator() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        // 2D mode shows the MAP sensor / boost pressure fields (current + target columns)
        assertTrue(
            onAllNodesWithText("MAP Sensor Max", substring = true).fetchSemanticsNodes().isNotEmpty(),
            "Should show MAP Sensor Max fields"
        )
        assertTrue(
            onAllNodesWithText("Boost Pressure Max", substring = true).fetchSemanticsNodes().isNotEmpty(),
            "Should show Boost Pressure Max fields"
        )
    }

    @Test
    fun kfmiopHasNoWriteButtonUntilTargetChanged() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNode(hasText("Write ", substring = true) and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun kfmiopWriteProducesValidBinaryOutput() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3500")
        onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2800")
        waitForIdle()

        val kfmiopPair = selectedMap(CalibrationMapSlot.KFMIOP)!!
        val kfmirlPair = selectedMap(CalibrationMapSlot.KFMIRL)!!

        onNodeWithText("Write", substring = true).performClick()
        waitForIdle()
        onNodeWithText("Are you sure you want to write KFLMIOP, KFLMIRL, KFZWOP and KFZW to the binary?").assertExists()
        // The new target takes the timing maps with it: what they took is held to the definition, not to the app.
        val taken = confirmTorqueWrite(XDF_FILE, { selectedMap(it)?.first }) { tempBinFile.readBytes() }

        val stockImage = stockBinCopy.readBytes()
        val writtenImage = tempBinFile.readBytes()
        for ((def, _) in listOf(kfmiopPair, kfmirlPair)) {
            val z = def.zAxis
            val cells = z.address until z.address + z.rowCount * z.columnCount * z.sizeBits / 8
            assertTrue(cells.any { stockImage[it] != writtenImage[it] }, "${def.tableName} must be written")
        }
        // Binary diff: beside what the timing maps took, only KFMIOP and the KFMIRL that follows it are modified.
        stockBinCopy.writeBytes(taken.into(stockImage))
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, listOf(kfmiopPair.first, kfmirlPair.first))
    }

    @Test
    fun kfmiopScreenUnconfiguredShowsMissingMap() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFMIOP)
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithText("KFLMIOP is not in this definition").assertExists()
        onNodeWithText("Open Setup").assertExists()
        onNodeWithText("Write", substring = true).assertIsNotEnabled()
    }

    @Test
    fun kfmiopScreenDoesNotExplainDs1() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        onNodeWithText("DS1 Note", substring = true).assertDoesNotExist()
    }

    @Test
    fun kfmiopScreenShowsPlatformAwareLabel() = runComposeUiTest {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
        val nodes = onAllNodesWithText("KFLMIOP", substring = true)
        assertTrue(
            nodes.fetchSemanticsNodes().size >= 3,
            "Expected at least 3 nodes containing 'KFLMIOP', got ${nodes.fetchSemanticsNodes().size}"
        )
    }
}
