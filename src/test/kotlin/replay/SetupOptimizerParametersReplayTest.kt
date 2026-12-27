package replay

import androidx.compose.runtime.remember
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.NavigationState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import support.runReplayUiTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A parameter set in Setup is what the open Optimizer analyses with, and an edit of the Optimizer's own LDRXN or
 * KFURL fields leaves it alone.
 *
 * Row counts are from the CSVs: `wdkba >= 80` holds for 778 + 710 = 1488 rows of the two logs that carry `pssol_w`,
 * `wdkba >= 99` for 666 + 668 = 1334, `wdkba >= 95` for 689 + 678 = 1367.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SetupOptimizerParametersReplayTest {

    @Test
    fun `a Setup value reaches Signal Chain and survives the stored LDRXN and KFURL and the inversion`() {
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
                    openStep(CalibrationStepId.SIGNAL_CHAIN)
                    awaitAnalysis(1488)

                    setInSetup(
                        "setup-min-throttle" to "99",
                        "setup-kfldimx-overhead" to "15",
                        "setup-map-tolerance" to "25",
                    )
                    awaitAnalysis(1334)
                    assertTrue("200 %" !in textOfTag("sc-headline").orEmpty(), "the target is the file's: ${textOfTag("sc-headline")}")

                    openStep(CalibrationStepId.BOOST_CONTROL)
                    onNodeWithTag("ldrpid-options-toggle").performClick()
                    waitForIdle()
                    with(OptimizerW9Interactions) { onNodeWithTag("ldrpid-invert-kfldrl", useUnmergedTree = true).scrolledToIfScrollable() }.performClick()
                    waitForIdle()

                    val saved = settings.optimizerSettings.value
                    assertEquals(99.0, saved.minThrottleAngle)
                    assertEquals(15.0, saved.kfldimxOverheadPercent)
                    assertEquals(25.0, saved.mapToleranceMbar)
                    assertEquals(200.0, saved.ldrxnTarget)
                    assertEquals(0.12, saved.kfurl)

                    setInSetup("setup-min-throttle" to "95")
                    awaitAnalysis(1367)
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
