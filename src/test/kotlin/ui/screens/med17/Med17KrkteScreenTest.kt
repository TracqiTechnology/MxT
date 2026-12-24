package ui.screens.med17

import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end Compose UI test for the KRKTE screen on MED17.
 *
 * Verifies:
 *  - Profile application resolves KRKTE_PFI calibration slot
 *  - Screen renders without "Not configured" when profile is applied
 *  - Write button is enabled when prerequisites are met
 *  - Clicking Write + Yes writes to BIN and changes bytes
 *  - Unconfigured state correctly shows "Not configured"
 */
@OptIn(ExperimentalTestApi::class)
class Med17KrkteScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesKrktePfiPreference() {
        val selected = selectedMap(CalibrationMapSlot.KRKTE_PFI)
        assertNotNull(selected, "Profile should resolve KRKTE PFI map preference")
        assertTrue(
            selected.first.tableName.contains("inj time", ignoreCase = true),
            "KRKTE PFI table name should relate to injection time"
        )
    }

    @Test
    fun krkteScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        setFixtureContent {
            ui.screens.krkte.KrkteScreen()
        }

        // "Not configured" should NOT appear when profile is applied
        onAllNodesWithText("Not configured").assertCountEquals(0)

        // Map name should appear in the prerequisites
        onAllNodesWithText(KRKTE_PFI_TITLE, substring = true)
            .fetchSemanticsNodes().let { nodes ->
                assertTrue(nodes.isNotEmpty(), "KRKTE PFI map name should appear in UI")
            }
    }

    @Test
    fun krkteWriteButtonIsEnabledWhenConfigured() = runComposeUiTest {
        setFixtureContent {
            ui.screens.krkte.KrkteScreen()
        }

        onNodeWithText("Write KRKATE to Rev. 1").assertIsEnabled()
    }

    @Test
    fun krkteWriteProducesValidBinaryOutput() = runComposeUiTest {
        setFixtureContent {
            ui.screens.krkte.KrkteScreen()
        }

        val krktePair = selectedMap(CalibrationMapSlot.KRKTE_PFI)!!

        // Click Write KRKATE button
        onNodeWithText("Write KRKATE to Rev. 1").performScrollTo().performClick()
        onNodeWithText("Are you sure you want to write KRKATE to the binary?").assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()

        // Binary diff: only KRKTE address range should be modified
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, krktePair.first
        )
    }

    @Test
    fun krkteScreenUnconfiguredShowsNotConfigured() = runComposeUiTest {
        // Clear the KRKTE preference to simulate unconfigured state
        clearMap(CalibrationMapSlot.KRKTE_PFI)

        setFixtureContent {
            ui.screens.krkte.KrkteScreen()
        }

        // "Not configured" should appear
        onNodeWithText("Not configured").assertExists()

        // Write button should be disabled
        onNodeWithText("Write KRKATE to Rev. 1").assertIsNotEnabled()
    }

    @Test
    fun krkteScreenShowsCalculatedValue() = runComposeUiTest {
        setFixtureContent {
            ui.screens.krkte.KrkteScreen()
        }

        // Result card should show the calculated KRKATE on MED17
        onNodeWithText("Calculated KRKATE").assertExists()
        onNodeWithText("ms/%").assertExists()

        // Engine parameters should show profile values
        onNodeWithText("Engine Parameters").assertExists()
        onNodeWithText("Fuel Properties").assertExists()
        onNodeWithText("Fuel Injector").assertExists()
    }

    @Test
    fun fuelingScreenShowsKrkateTabOnMed17() = runComposeUiTest {
        // Platform is MED17 (set by Med17ScreenTestBase)
        setFixtureContent {
            ui.screens.fueling.FuelingScreen()
        }

        // On MED17, the tab should say "KRKATE" not "KRKTE"
        onNodeWithText("KRKATE").assertExists()
        onNodeWithText("Injector Scaling").assertExists()
    }
}
