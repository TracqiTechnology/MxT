package ui.screens.med17

import androidx.compose.ui.test.*
import domain.port.CalibrationMapSlot
import support.runComposeUiTest
import ui.screens.dualinjection.Med17InjectorsScreen
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end Compose UI test for KRKATE on the MED17 Injectors page.
 *
 * Verifies:
 *  - Profile application resolves KRKTE_PFI calibration slot
 *  - Screen renders without "Not configured" when profile is applied
 *  - Write button is enabled when prerequisites are met
 *
 * The bytes a write stores, and a definition without the injector constant, are Med17InjectorsCapabilityAndWriteTest's
 * and Med17InjectorSwitchReplayTest's.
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
        setFixtureContent { Med17InjectorsScreen() }

        onAllNodesWithText("Not configured").assertCountEquals(0)
        onAllNodesWithTag("med17-missing-definition").assertCountEquals(0)

        // The map the profile resolved is the one the page's band names and writes.
        onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).assertExists()
    }

    @Test
    fun krkteWriteButtonIsEnabledWhenConfigured() = runComposeUiTest {
        setFixtureContent { Med17InjectorsScreen() }

        onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).assertIsEnabled()
    }

    @Test
    fun krkteScreenShowsCalculatedValue() = runComposeUiTest {
        setFixtureContent { Med17InjectorsScreen() }

        onAllNodesWithText("ms/%", substring = true)[0].assertExists()

        // Engine, fuel and injector inputs carry the profile's values
        onNodeWithText("Engine").assertExists()
        onNodeWithTag("med17-cylinder-displacement").assertExists()
        onNodeWithText("Fuel").assertExists()
        onNodeWithTag("med17-injector-flow").assertExists()
    }

    @Test
    fun injectorsPageOffersThePortAndDirectInjectorOnMed17() = runComposeUiTest {
        setFixtureContent { Med17InjectorsScreen() }

        onNodeWithTag("med17-injectors-view-port").assertExists()
        onNodeWithTag("med17-injectors-view-direct").assertExists()
    }
}
