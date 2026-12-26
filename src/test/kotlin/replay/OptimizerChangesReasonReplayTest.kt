package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import ui.screens.signalchain.SignalChainScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #254: the empty Changes plate gives the actual reason, and it names Setup (the rail's name), not "Configuration tab".
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class OptimizerChangesReasonReplayTest {

    private val pair = OptimizerW9.me7Pairs.single { it.label == "551M nyet 5120" }

    /** Three public 551M logs read at part throttle: no WOT row, so there is nothing to write and the chain says so. */
    @Test
    fun `logs with no WOT rows say so and offer no write`() = session(
        listOf("log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv")
            .map { File("example/me7/logs/me7/$it") },
        unassignKfldimx = false
    ) { open ->
        runReplayUiTest(testTimeout = 10.minutes) {
            setContent { open.fixture.ProvideKoin { SignalChainScreen() } }
            waitForIdle()
            waitUntil(timeoutMillis = 120_000) { textOfTag("sc-empty") != null }
            assertEquals("No row reached WOT", textOfTag("sc-empty"))
            assertEquals(0, onAllNodes(hasTestTag("sc-write-band")).fetchSemanticsNodes().size, "nothing to write")
        }
    }

    /** Logs are there, but KFLDIMX is not assigned in Setup: the screen names it and offers no write of it. */
    @Test
    fun `logs with KFLDIMX not assigned name KFLDIMX and Setup instead of saying there are no logs`() = session(
        pair.logs.map { ReplayFixtures.file(it) }, unassignKfldimx = true
    ) { open ->
        runReplayUiTest(testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(LocalNavigationState provides remember { NavigationState() }) {
                    open.fixture.ProvideKoin { SignalChainScreen() }
                }
            }
            waitForIdle()
            waitUntil(timeoutMillis = 120_000) { textOfTag("sc-headline") != null }
            assertEquals("KFLDIMX is not in this definition", textOfTag("sc-missing-KFLDIMX"))
            assertEquals(1, onAllNodes(hasTestTag("sc-missing-KFLDIMX-link")).fetchSemanticsNodes().size, "Open Setup")
            assertTrue(textOfTag("sc-empty")?.startsWith("No logs yet") != true, "the car has its logs")
            assertTrue(
                textOfTag("sc-maps-BOOST")?.contains("KFLDIMX") != true,
                "an unassigned KFLDIMX is offered for writing: ${textOfTag("sc-maps-BOOST")}"
            )
        }
    }

    private fun session(logFiles: List<File>, unassignKfldimx: Boolean, test: (ReplaySession) -> Unit) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                if (unassignKfldimx) open.fixture.clearMap(CalibrationMapSlot.KFLDIMX)
                logs = OptimizerW9Interactions.logDirectory(logFiles)
                OptimizerW9Interactions.openCarWithLogs(logs!!)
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
