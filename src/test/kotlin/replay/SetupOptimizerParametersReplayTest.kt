package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import replay.OptimizerW9Interactions.openSettings
import replay.OptimizerW9Interactions.openView
import support.runReplayUiTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun `a Setup value reaches the open Optimizer and survives its LDRXN, KFURL and inverse edits`() {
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
                val screen = OptimizerWithSetup()
                runReplayUiTest(testTimeout = 10.minutes) {
                    setContent { session.fixture.ProvideKoin { screen.Content() } }
                    waitForIdle()
                    openSettings()
                    awaitAnalysis(1488)

                    with(screen) {
                        typeInSetup("setup-min-throttle", "99")
                        typeInSetup("setup-kfldimx-overhead", "15")
                        typeInSetup("setup-map-tolerance", "25")
                    }
                    awaitAnalysis(1334)

                    typeInto("LDRXN Target (%)", "200")
                    typeInto("KFURL (Auto)", "0.12")
                    openView("Boost Control")
                    onNodeWithTag("opt-invert-kfldrl", useUnmergedTree = true).performScrollTo().performClick()
                    waitForIdle()

                    val saved = settings.optimizerSettings.value
                    assertEquals(99.0, saved.minThrottleAngle)
                    assertEquals(15.0, saved.kfldimxOverheadPercent)
                    assertEquals(25.0, saved.mapToleranceMbar)
                    assertEquals(200.0, saved.ldrxnTarget)
                    assertEquals(0.12, saved.kfurl)
                    awaitAnalysis(1334)

                    with(screen) { typeInSetup("setup-min-throttle", "95") }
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
