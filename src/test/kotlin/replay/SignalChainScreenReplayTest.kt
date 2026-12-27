package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import support.runReplayUiTest
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ui.navigation.CarSection
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import ui.screens.signalchain.SignalChainScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * Signal Chain over the public 551M files. The expected figures are [OptimizerChain]'s hand counts, with the torque
 * link judged against the file's LDRXN, row by row, instead of a typed 191 %: see SignalChainFileTargetTest, which
 * reads the same curve from the BIN's bytes (137.2 % on average; 6 of 456 rows at 3500 rpm and up are capped).
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SignalChainScreenReplayTest {

    private val pair = OptimizerW9.me7Pairs.single { it.label == "551M stock" }

    @Test
    fun `the chain reads the load target from the file and leads to the step that owns a link`() =
        session(pair.logs.map { ReplayFixtures.file(it) }) { open ->
            val navigation = NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true)
            runReplayUiTest(testTimeout = 10.minutes) {
                setContent {
                    open.fixture.ProvideKoin {
                        CompositionLocalProvider(LocalNavigationState provides navigation) { SignalChainScreen() }
                    }
                }
                waitUntil(timeoutMillis = 60_000) { textOfTag("sc-headline") != null }
                assertEquals("Average load reached 121.8 % of the 137.2 % target", textOfTag("sc-headline"))
                assertEquals(
                    listOf("LDRXN", "rlsol", "pssol", "pvdks_w", "rl_w"), (0..4).map { textOfTag("sc-node-$it") }
                )
                assertEquals("99 % of 456 rows OK", textIn("sc-ok-TORQUE"))
                assertEquals("7 % of 1,488 rows OK", textIn("sc-ok-BOOST"))

                onNodeWithTag("sc-rows-TORQUE").performScrollTo().performClick()
                waitForIdle()
                assertEquals("6 of 456 WOT rows at or above 3500 rpm have rlsol below 95 % of LDRXN.", textOfTag("sc-finding"))

                onNodeWithTag("sc-link-BOOST").performScrollTo().performClick()
                waitForIdle()
                assertEquals(CarSection.Calibration(CalibrationGroupId.BOOST), navigation.carSection)
            }
        }

    @Test
    fun `without logs the chain keeps its shape and says there are none`() = session(emptyList()) { open ->
        runReplayUiTest(testTimeout = 10.minutes) {
            setContent { open.fixture.ProvideKoin { SignalChainScreen() } }
            waitUntil(timeoutMillis = 60_000) { textOfTag("sc-empty") != null }
            assertEquals("No logs yet", textOfTag("sc-empty"))
            assertEquals("LDRXN", textOfTag("sc-node-0"))
            assertEquals(0, onAllNodes(hasTestTag("sc-headline")).fetchSemanticsNodes().size)
            assertEquals(0, onAllNodes(hasTestTag("sc-ok-BOOST")).fetchSemanticsNodes().size)
        }
    }

    /** The text of a node inside a clickable card, which merges its texts into one node. */
    private fun ComposeUiTest.textIn(tag: String): String? =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

    private fun session(logFiles: List<File>, test: (ReplaySession) -> Unit) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                logs = OptimizerW9Interactions.logDirectory(logFiles)
                if (logFiles.isNotEmpty()) OptimizerW9Interactions.openCarWithLogs(logs!!) else CarLogs.open(emptyList())
                test(open)
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }
}
