package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.toolLogsLabel
import ui.navigation.CalibrationTab
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #247: on a single-log tool (Open loop) with one log picked by hand, "Import logs into R0…" on the tool's log
 * bar leaves the pick at that one log, as the Change logs dialog's import does. The imported log is filed into
 * the revision and shows unticked in Change logs.
 */
@OptIn(ExperimentalTestApi::class)
class SingleLogToolImportReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val logs = listOf(
        "log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv",
    ).map { File("example/me7/logs/me7/$it") }

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 30_000) { tagExists(tag) }

    @Test
    fun `an import on Open loop's log bar into a hand pick of one log leaves that one log read`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M").use { car ->
            val chooser = FakeFileChooser()
            val nav = NavigationState()
            val (a, b, c) = logs
            runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                showCarApp(chooser, nav, fixture = car.fixture)
                onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
                awaitTag("revision-logs-import")
                chooser.queueOpenMultiple(listOf(a, b))
                onNodeWithTag("revision-logs-import").performClick()
                waitForIdle()

                onUi { nav.navigateToCalibration(CalibrationTab.OPEN_LOOP) }
                // A single-log tool with two logs and no pick reads none: the designed starting point.
                waitUntil(timeoutMillis = 30_000) { toolLogsLabel() == "Pick one of R0's 2 logs" }
                keepOnly(a.name)
                waitUntil(timeoutMillis = 30_000) { toolLogsLabel() == "1 log from R0" }
                waitUntil(timeoutMillis = 30_000) { a.name in screenText() }

                val results = importOnTool(chooser, listOf(c))
                assertEquals(1, results.count { it.startsWith("Imported ") }, "the third log is imported: $results")
                assertEquals(3, car.fixture.logLibrary.count(car.id, 0), "the third log is filed into R0")

                // Master reads "2 logs from R0" here; wait for either so a failure is an assertion, not a timeout.
                waitUntil(timeoutMillis = 30_000) { toolLogsLabel() == "1 log from R0" || toolLogsLabel() == "2 logs from R0" }
                assertEquals("1 log from R0", toolLogsLabel())
                assertTrue(a.name in screenText(), "Open loop still reads ${a.name}")
                // Only the Zeitronix row (no AFR log imported) says "Not loaded"; the ME7 row names the picked log.
                assertEquals(1, Regex("Not loaded").findAll(screenText()).count(), "only the Zeitronix row is empty")

                val store = car.fixture.logLibrary.list(car.id, 0)
                val idA = store.first { it.name == a.name }.id
                val idB = store.first { it.name == b.name }.id
                val idC = store.first { it.name == c.name }.id
                onNodeWithTag("tool-logs-change").performClick()
                awaitTag("change-logs-row-$idC")
                onNodeWithTag("change-logs-check-$idA").assertIsOn()
                onNodeWithTag("change-logs-check-$idB").assertIsOff()
                onNodeWithTag("change-logs-check-$idC").assertIsOff()
                onNodeWithTag("change-logs-cancel").performClick()
                waitForIdle()
            }
        }
    }
}
