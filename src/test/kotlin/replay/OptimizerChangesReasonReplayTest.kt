package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import ui.navigation.LocalNavigationState
import ui.navigation.NavigationState
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import ui.screens.ldrpid.LdrpidScreen
import data.parser.xdf.TableDefinition
import domain.model.optimizer.SignalChain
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
    ) { open, _ ->
        runReplayUiTest(testTimeout = 10.minutes) {
            setContent { open.fixture.ProvideKoin { SignalChainScreen() } }
            waitForIdle()
            waitUntil(timeoutMillis = 120_000) { textOfTag("sc-empty") != null }
            assertEquals("No row reached WOT", textOfTag("sc-empty"))
            assertEquals(0, onAllNodes(hasTestTag("sc-write-band")).fetchSemanticsNodes().size, "nothing to write")
        }
    }

    /**
     * Logs are there, but KFLDIMX is not assigned in Setup. The chain still judges them, names the map, and offers
     * neither boost map: the Boost Control page needs both for either one.
     */
    @Test
    fun `logs with KFLDIMX not assigned are judged, name KFLDIMX and Setup and offer no boost map`() = session(
        pair.logs.map { ReplayFixtures.file(it) }, unassignKfldimx = true
    ) { open, kfldimx ->
        runReplayUiTest(testTimeout = 10.minutes) {
            val boostControl = mutableStateOf(false)
            setContent {
                CompositionLocalProvider(LocalNavigationState provides remember { NavigationState() }) {
                    open.fixture.ProvideKoin { if (boostControl.value) LdrpidScreen() else SignalChainScreen() }
                }
            }
            waitForIdle()
            waitUntil(timeoutMillis = 120_000) { judged() }
            assertEquals("KFLDIMX is not in this definition", textOfTag("sc-missing-KFLDIMX"))
            assertEquals(1, onAllNodes(hasTestTag("sc-missing-KFLDIMX-link")).fetchSemanticsNodes().size, "Open Setup")
            assertEquals(0, onAllNodes(hasTestTag("sc-tick-BOOST")).fetchSemanticsNodes().size, "no Boost Control step")
            for (step in listOf("TORQUE", "VE")) {
                val maps = textOfTag("sc-maps-$step").orEmpty()
                assertTrue("KFLDRL" !in maps && "KFLDIMX" !in maps, "a boost map is offered under $step: $maps")
            }
            val before = open.binFile.readBytes()
            val without = numbers()

            boostControl.value = true
            waitUntil(timeoutMillis = 120_000) {
                onAllNodes(hasText("KFLDIMX is not in this definition")).fetchSemanticsNodes().isNotEmpty()
            }
            boostControl.value = false
            open.fixture.selectMap(CalibrationMapSlot.KFLDIMX, kfldimx)
            waitUntil(timeoutMillis = 120_000) {
                judged() && textOfTag("sc-missing-KFLDIMX") == null && textOfTag("sc-maps-BOOST") == "KFLDRL · KFLDIMX"
            }
            assertEquals(numbers(), without, "the numbers without KFLDIMX are those with it")
            assertTrue(open.binFile.readBytes().contentEquals(before), "nothing was written")
        }
    }

    /** The chain has judged the logs and nothing is being read. */
    private fun ComposeUiTest.judged() =
        textOfTag("sc-headline") != null && onAllNodes(hasTestTag("sc-analysing")).fetchSemanticsNodes().isEmpty()

    /** The headline, each link's share of rows OK and every limit, as the page shows them. */
    private fun ComposeUiTest.numbers(): List<String?> =
        listOf(textOfTag("sc-headline")) +
            SignalChain.LinkId.entries.map { textOfTag("sc-ok-${it.name}") } +
            (0..9).map { textOfTag("sc-limit-$it") }

    private fun session(logFiles: List<File>, unassignKfldimx: Boolean, test: (ReplaySession, TableDefinition) -> Unit) {
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(ReplayFixtures.file(pair.xdf), ReplayFixtures.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                val kfldimx = checkNotNull(open.fixture.findMap(CalibrationMapSlot.KFLDIMX)).first
                if (unassignKfldimx) open.fixture.clearMap(CalibrationMapSlot.KFLDIMX)
                logs = OptimizerW9Interactions.logDirectory(logFiles)
                OptimizerW9Interactions.openCarWithLogs(logs!!)
                test(open, kfldimx)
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
