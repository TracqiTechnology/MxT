package replay

import androidx.compose.runtime.remember
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.NavigationState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitSteadyDutyAnalysis
import replay.OptimizerW9Interactions.openView
import support.runReplayUiTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A parameter set in Setup is what the open Boost Control analyses with, and leaves a stored LDRXN and KFURL alone.
 *
 * Min Throttle Angle shows in the KFLDIMX that Boost Control takes from steady duty: with 80 and 99 it reads different rows
 * (from the CSVs, 1910 and 1747 rows of the three logs), so the suggestion changes and comes back with 80. The logs bar
 * counts 1910 throughout: its rows are Boost Control's measured ones, from 80 up.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SetupOptimizerParametersReplayTest {

    @Test
    fun `a Setup value reaches Boost Control and survives the stored LDRXN and KFURL and the inversion`() {
        val pair = OptimizerW9.me7Pairs.first { it.label == "551M stock" }
        var logs: File? = null
        var open: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val session = DraftSessions.open(
                    ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), null, family = pair.platform
                ).also { open = it }
                applyProfile(pair)
                val directory = OptimizerW9Interactions.logDirectory(pair.logs.map { ReplayFixtures.file(it) })
                    .also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                val settings = session.fixture.settings
                // LDRXN and KFURL as a project saved before the target came from the file holds them.
                settings.saveOptimizerSettings(settings.optimizerSettings.value.copy(ldrxnTarget = 200.0, kfurl = 0.12))
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent {
                        val navigation = remember { NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true) }
                        MxTAppWithCar(navigation, fixture = session.fixture)
                    }
                    awaitSteadyDutyAnalysis(1910)
                    setInSetup("setup-kfldimx-overhead" to "15", "setup-map-tolerance" to "25")
                    openView("KFLDIMX")
                    fun suggested() = pair.cells.map {
                        with(OptimizerW9Interactions) { number("ldrpid-kfldimx-calculated-cell-${it.row}-${it.col}") }
                    }
                    waitUntil(timeoutMillis = 180_000) { suggested().none { it == null } }
                    waitForIdle()
                    val fromEighty = suggested()

                    setInSetup("setup-min-throttle" to "99")
                    openView("KFLDIMX")
                    waitUntil("Min Throttle Angle 99 changes the suggestion", timeoutMillis = 180_000) {
                        suggested().let { now -> now.none { it == null } && now != fromEighty }
                    }

                    assertEquals(99.0, settings.optimizerSettings.value.minThrottleAngle)

                    setInSetup("setup-min-throttle" to "80")
                    openView("KFLDIMX")
                    waitUntil("Min Throttle Angle 80 brings the suggestion back", timeoutMillis = 180_000) {
                        suggested() == fromEighty
                    }

                    openStep(CalibrationStepId.BOOST_CONTROL)
                    if (onAllNodes(hasTestTag("ldrpid-invert-kfldrl"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) {
                        onNodeWithTag("ldrpid-options-toggle").performClick()
                        waitForIdle()
                    }
                    with(OptimizerW9Interactions) { onNodeWithTag("ldrpid-invert-kfldrl", useUnmergedTree = true).scrolledToIfScrollable() }.performClick()
                    waitForIdle()

                    val saved = settings.optimizerSettings.value
                    assertEquals(80.0, saved.minThrottleAngle)
                    assertEquals(15.0, saved.kfldimxOverheadPercent)
                    assertEquals(25.0, saved.mapToleranceMbar)
                    assertEquals(200.0, settings.optimizerSettings.value.ldrxnTarget, "Setup leaves LDRXN alone")
                    assertEquals(0.12, settings.optimizerSettings.value.kfurl, "Setup leaves KFURL alone")
                }
            }
        } finally {
            try {
                open?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }
}
