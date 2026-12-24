package ui.screens.med17

import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertEquals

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
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        onAllNodesWithText("Not configured").assertCountEquals(0)
    }

    @Test
    fun kfmiopScreen2DModeShowsSelectMap() = runComposeUiTest {
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        // 2D mode: Select Map button is visible for manual map selection
        onAllNodesWithText("Select Map").assertCountEquals(1)
    }

    @Test
    fun kfmiopScreen2DModeShowsPressureCalculator() = runComposeUiTest {
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        // 2D mode shows the MAP sensor / boost pressure fields (current + target columns)
        assertTrue(
            onAllNodesWithText("MAP Sensor Max:", substring = true).fetchSemanticsNodes().isNotEmpty(),
            "Should show MAP Sensor Max fields"
        )
        assertTrue(
            onAllNodesWithText("Boost Pressure Max:", substring = true).fetchSemanticsNodes().isNotEmpty(),
            "Should show Boost Pressure Max fields"
        )
    }

    @Test
    fun kfmiopWriteButtonEnabledFor2DMode() = runComposeUiTest {
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        // 2D mode: write button uses the platform-aware label
        onNodeWithText("Write KFLMIOP + KFLMIRL to Rev. 1").assertIsEnabled()
    }

    @Test
    fun kfmiopWriteProducesValidBinaryOutput() = runComposeUiTest {
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }

        val kfmiopPair = selectedMap(CalibrationMapSlot.KFMIOP)!!

        // Click Write KFLMIOP + KFLMIRL
        onNodeWithText("Write KFLMIOP + KFLMIRL to Rev. 1").performClick()
        onNodeWithText("Are you sure you want to write KFLMIOP and KFLMIRL to the binary?").assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()

        // Binary diff: only the address ranges of KFMIOP and the KFMIRL that follows it should be modified
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, listOf(kfmiopPair.first, selectedMap(CalibrationMapSlot.KFMIRL)!!.first)
        )
    }

    @Test
    fun kfmiopScreenUnconfiguredShowsNotConfigured() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFMIOP)
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        onNodeWithText("Not configured").assertExists()
        onNodeWithText("Write KFLMIOP + KFLMIRL to Rev. 1").assertIsNotEnabled()
    }

    @Test
    fun kfmiopScreenDoesNotExplainDs1() = runComposeUiTest {
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        onNodeWithText("DS1 Note", substring = true).assertDoesNotExist()
    }

    @Test
    fun kfmiopScreenShowsPlatformAwareLabel() = runComposeUiTest {
        setFixtureContent { ui.screens.kfmiop.KfmiopScreen() }
        // MED17 platform shows KFLMIOP in banner, write section, etc.
        val nodes = onAllNodesWithText("KFLMIOP", substring = true)
        // At least: DS1 banner mention, write prereq label, write button
        assertTrue(
            nodes.fetchSemanticsNodes().size >= 3,
            "Expected at least 3 nodes containing 'KFLMIOP', got ${nodes.fetchSemanticsNodes().size}"
        )
    }
}
