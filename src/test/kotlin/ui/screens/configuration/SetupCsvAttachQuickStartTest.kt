package ui.screens.configuration

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import data.project.draft.DraftCar
import replay.FakeFileChooser
import support.TestCarFixture
import support.runDesktopComposeUiTest
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.projects.nextStep
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Quick Start path for a WinOLS CSV (#538): a car started from a BIN with no definition beside it
 * attaches a CSV through Setup's "Attach KP / A2L / CSV…", gains a library entry, offers no Clear for its
 * sole definition, advances the card's next step, and records the CSV when the draft finishes.
 */
@OptIn(ExperimentalTestApi::class)
class SetupCsvAttachQuickStartTest {

    @Test
    fun `attaching a CSV in Setup to a car started without a definition registers it on the library and draft`() {
        TestCarFixture.unconfined().use { fixture ->
            val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(fixture.root, "stock.bin"))
            val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(fixture.root, "551m.csv"))
            val started = fixture.controller.startCarFromBin(
                bin = bin,
                name = "2001 Audi S4",
                family = EcuPlatform.ME7,
                definitions = CarDefinitions(),
                profileName = Car.NO_PROFILE,
                partNumber = null,
                setup = CarSetup(),
                profileSource = null,
            )
            fixture.controller.openCar(started.id)
            assertEquals("Add an XDF", nextStep(requireNotNull(fixture.openCar)))

            runDesktopComposeUiTest(width = 1440, height = 4000) {
                setContent {
                    MxTTheme {
                        CompositionLocalProvider(LocalFileChooser provides FakeFileChooser(openAnswers = listOf(csv))) {
                            fixture.ProvideKoin { ConfigurationScreen(NavigationState()) }
                        }
                    }
                }
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodes(hasTestTag("setup-attach-overlay"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }

                fun walk(n: SemanticsNode): List<String> =
                    n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.children.flatMap(::walk)
                val attachLabel = walk(onNodeWithTag("setup-attach-overlay", useUnmergedTree = true).fetchSemanticsNode())
                    .joinToString("")
                assertEquals("Attach KP / A2L / CSV\u2026", attachLabel)

                onNodeWithTag("setup-attach-overlay").performScrollTo().performClick()
                waitForIdle()

                val rowText = walk(onNodeWithTag("setup-definition-row-0", useUnmergedTree = true).fetchSemanticsNode())
                    .joinToString(" | ")
                assertTrue(csv.name in rowText, rowText)
                onNodeWithTag("setup-clear-csv").assertDoesNotExist()
            }

            val updated = requireNotNull(fixture.openCar)
            assertEquals(CarDefinitions(winOlsCsv = csv.absolutePath).normalized(), updated.definitions.normalized())
            assertEquals("Assign maps in Setup", nextStep(updated))
            val entry = assertNotNull(updated.definitionLibrary.singleOrNull(), "Attaching a CSV must add a library entry")
            assertEquals(csv.name, entry.name)

            val draftCar = DraftCar(started.id, fixture.store.carDir(started.id))
            assertEquals(entry.id, assertNotNull(fixture.drafts.draftOf(draftCar)).definitionId)

            fixture.drafts.finish(draftCar, "Rev 1 with CSV")
            val reloaded = ProjectStore(fixture.root).cars.value.single { it.id == started.id }
            assertEquals(entry.id, reloaded.revisions.first { it.number == 1 }.definitionId)
        }
    }
}
