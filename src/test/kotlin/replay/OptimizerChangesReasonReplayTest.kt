package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.runComposeUiTest
import data.preferences.kfldimx.KfldimxPreferences
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import replay.OptimizerW9Interactions.awaitAnalysis
import support.GlobalTestStateSnapshot
import ui.screens.optimizer.OptimizerScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * #254: the empty Changes plate gives the actual reason, and it names Setup (the rail's name), not "Configuration tab".
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerChangesReasonReplayTest {

    private val pair = OptimizerW9.me7Pairs.single { "5120" in it.bin }

    /** Three public 551M logs read at part throttle: no WOT row, so there is nothing to write and the plate says so. */
    @Test
    fun `logs with no WOT rows say so in the empty Changes plate`() = session(
        listOf("log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv")
            .map { File("example/me7/logs/me7/$it") },
        unassignKfldimx = false
    ) {
        runComposeUiTest(testTimeout = 10.minutes) {
            setContent { OptimizerScreen() }
            waitForIdle()
            awaitAnalysis(0)
            val reason = textOfTag("opt-changes-empty")
            assertTrue(reason != null && "no WOT rows" in reason, "the plate says the logs have no WOT rows, got: $reason")
            assertTrue("Configuration" !in reason, "the plate sends the user to a tab that is called Setup now: $reason")
        }
    }

    /** Logs are there, but KFLDIMX is not assigned in Setup: the analysis cannot run, and the screen names why. */
    @Test
    fun `logs with KFLDIMX not assigned name KFLDIMX and Setup instead of saying there are no logs`() = session(
        pair.logs.map { ReplayFixtures.file(it) }, unassignKfldimx = true
    ) {
        runComposeUiTest(testTimeout = 10.minutes) {
            setContent { OptimizerScreen() }
            waitForIdle()
            try {
                waitUntil(timeoutMillis = 60_000) { textOfTag("opt-changes-empty") != null }
            } catch (_: Throwable) {
                // reported by the assertions below, with what the screen shows
            }
            val plate = textOfTag("opt-changes-empty")
            assertTrue(plate != null && "KFLDIMX" in plate && "Setup" in plate, "the Changes plate names the unassigned map and Setup, got: $plate")
            val chain = textOfTag("opt-chain-empty")
            assertTrue(chain != null && "KFLDIMX" in chain && "Setup" in chain, "the chain says why it has no numbers, got: $chain")
            assertTrue(!chain.startsWith("No logs yet"), "the chain says there are no logs although the car has them: $chain")
            assertEquals(0, onAllNodes(hasTestTag("opt-analysis-summary")).fetchSemanticsNodes().size, "no analysis runs without KFLDIMX")
        }
    }

    private fun session(logFiles: List<File>, unassignKfldimx: Boolean, test: () -> Unit) {
        val globalState = GlobalTestStateSnapshot.capture()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                session = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                applyProfile(pair)
                if (unassignKfldimx) KfldimxPreferences.setSelectedMap(null)
                logs = OptimizerW9Interactions.logDirectory(logFiles)
                OptimizerW9Interactions.openCarWithLogs(logs!!)
                test()
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
                globalState.restore()
            }
        }
    }
}
