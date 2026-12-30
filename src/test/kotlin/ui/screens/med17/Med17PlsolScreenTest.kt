package ui.screens.med17

import androidx.compose.ui.test.*
import data.model.EcuPlatform
import support.TestCarFixture
import kotlin.test.Test
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * Compose UI test for the PLSOL screen with real MED17 data.
 */
@OptIn(ExperimentalTestApi::class)
class Med17PlsolScreenTest : Med17ScreenTestBase() {

    @Test
    fun plsolScreenRendersWithTabs() = runComposeUiTest {
        setFixtureContent {
            ui.screens.plsol.PlsolScreen()
        }

        // Three pills: Request, Airflow, Horsepower
        onNodeWithTag("plsol-pill-REQUEST").assertTextEquals("Request")
        onNodeWithTag("plsol-pill-AIRFLOW").assertTextEquals("Airflow")
        onNodeWithTag("plsol-pill-HORSEPOWER").assertTextEquals("Horsepower")
        assertTrue(
            onAllNodesWithTag("plsol-unit-toggle").fetchSemanticsNodes().isEmpty(),
            "MED17 Boost Request must be mbar absolute only with no PSI toggle"
        )
    }

    @Test
    fun plsolScreenShowsMed17Label() = runComposeUiTest {
        setFixtureContent {
            ui.screens.plsol.PlsolScreen()
        }

        // MED17-specific BGRLSOL label for KFURL (exact text from semantics tree)
        assertTrue(
            onAllNodesWithText("fupsrls_w", substring = true).fetchSemanticsNodes().isNotEmpty(),
            "MED17-specific fupsrls_w label should be visible"
        )
    }

    @Test
    fun plsolScreenShowsParameterFields() = runComposeUiTest {
        setFixtureContent {
            ui.screens.plsol.PlsolScreen()
        }

        // Parameter fields (with colons, as shown in semantics tree)
        onNodeWithText("Barometric Pressure:").assertExists()
        onNodeWithText("Intake Air Temperature:").assertExists()
        onNodeWithText("Displacement:").assertExists()
        onNodeWithText("RPM:").assertExists()
    }

    @Test
    fun plsolScreenTabSwitchWorks() = runComposeUiTest {
        setFixtureContent {
            ui.screens.plsol.PlsolScreen()
        }

        // Click Airflow pill
        onNodeWithText("Airflow").performClick()
        waitForIdle()

        // Click Horsepower pill
        onNodeWithText("Horsepower").performClick()
        waitForIdle()

        // Click Request pill (back to start)
        onNodeWithText("Request").performClick()
        waitForIdle()
    }

    @Test
    fun plsolScreenShowsKfurlForMe7() {
        TestCarFixture.unconfined().use { me7 ->
            me7.openCar(family = EcuPlatform.ME7, bin = null)
            runComposeUiTest {
                setContent {
                    me7.ProvideKoin {
                        ui.screens.plsol.PlsolScreen()
                    }
                }

                // ME7 label should be "KFURL:" not "fupsrl_w"
                onNodeWithText("KFURL:", substring = true).assertExists()
            }
        }
    }
}
