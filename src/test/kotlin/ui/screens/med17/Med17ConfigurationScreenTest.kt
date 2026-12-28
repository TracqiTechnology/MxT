package ui.screens.med17

import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.Test
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * Compose UI test for the Configuration screen in MED17 mode.
 */
@OptIn(ExperimentalTestApi::class)
class Med17ConfigurationScreenTest : Med17ScreenTestBase() {

    companion object {
        // MED17-only slot labels
        val MED17_ONLY_DEFS = listOf("KRKATE (Port)", "KRKATE (Direct)", "TVUB (Port)", "rk_w (Fuel Trim)")

        // Shared slot labels
        val SHARED_DEFS = listOf(
            "KFMIOP", "KFMIRL", "KFZWOP", "KFZW",
            "KFLDRL", "KFLDIMX", "KFLDIOPU",
            "KFLDRQ0", "KFLDRQ1", "KFLDRQ2"
        )

        // ME7-only entries (should NOT appear for MED17)
        val ME7_ONLY_DEFS = listOf("MLHFM", "KFVPDKSD", "WDKUGDN")
    }

    @Test
    fun configurationScreenShowsMed17MapDefinitions() = runComposeUiTest {
        setFixtureContent {
            ui.screens.configuration.ConfigurationScreen(navState = ui.navigation.NavigationState())
        }

        // All MED17-only definitions should be present
        for (def in MED17_ONLY_DEFS) {
            assertTrue(
                onAllNodesWithTag("config-map-row-$def", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                "MED17-only definition '$def' should be visible"
            )
        }

        // All shared definitions should be present
        for (def in SHARED_DEFS) {
            assertTrue(
                onAllNodesWithTag("config-map-row-$def", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                "Shared definition '$def' should be visible"
            )
        }
    }

    @Test
    fun configurationScreenHidesMe7OnlyDefinitions() = runComposeUiTest {
        setFixtureContent {
            ui.screens.configuration.ConfigurationScreen(navState = ui.navigation.NavigationState())
        }

        // ME7-only definitions should NOT be visible
        for (def in ME7_ONLY_DEFS) {
            onNodeWithText(def, substring = false, useUnmergedTree = true)
                .assertDoesNotExist()
        }
    }

    @Test
    fun configurationScreenShowsMapDefinitionsSection() = runComposeUiTest {
        setFixtureContent {
            ui.screens.configuration.ConfigurationScreen(navState = ui.navigation.NavigationState())
        }

        // Map definitions section title
        onNodeWithText("Maps in the definition").assertExists()
    }

    @Test
    fun configurationScreenShowsSelectDefinitionButtons() = runComposeUiTest {
        setFixtureContent {
            ui.screens.configuration.ConfigurationScreen(navState = ui.navigation.NavigationState())
        }

        // Every visible slot offers its map picker: "Change" when assigned, "Choose" when not found
        for (def in MED17_ONLY_DEFS + SHARED_DEFS) {
            onNodeWithTag("config-map-select-$def").assertExists().assertHasClickAction()
        }
        onAllNodes(
            SemanticsMatcher("a map picker link") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("config-map-select-") == true
            },
            useUnmergedTree = true,
        ).assertCountEquals(MED17_ONLY_DEFS.size + SHARED_DEFS.size)
    }
}
