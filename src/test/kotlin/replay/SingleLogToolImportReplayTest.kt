package replay

import domain.port.CalibrationMapSlot
import replay.ClosedOpenLoopW8.waitFor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logs.ImportResult
import data.model.EcuPlatform
import domain.port.CarLogLibraryRepository
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.toolLogsLabel
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.importInto
import ui.screens.logs.resolveToolLogs
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * #247: an import on a tool's log bar into a hand pick. A tool that reads one log (Dual Injection) keeps its pick: a
 * second log would leave it reading none. A tool that reads several (Open Loop) adds the new log to the pick.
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

    private fun ds1(dir: File, name: String, rpm: Int): File = File(dir, name).apply {
        writeText(
            "DS1 firmware 1.0\nTime (TIME) (s),Engine speed (nmot_w) (1/min),Throttle (wdkba) (%),Relative load (rl_w) (%)\n" +
                "0.0,$rpm,99.0,150.0\n0.1,${rpm + 50},99.0,180.0\n"
        )
        deleteOnExit()
    }

    @Test
    fun `an import into Dual Injection's hand pick of one log leaves that one log read`() {
        // The rule needs a MED17 car and its logs, not a MED17 BIN (none is public).
        LogsCar.install(EcuPlatform.MED17, bin, xdf).use { car ->
            val dir = Files.createTempDirectory("mxt-single-log").toFile().also { it.deleteOnExit() }
            val library = car.fixture.logLibrary
            fun read() = resolveToolLogs(car.car, LogTool.DUAL_INJECTION, library)

            val (a, b) = importInto(read(), 0, listOf(ds1(dir, "a.csv", 3000), ds1(dir, "b.csv", 4000)), library)
                .map { (it as ImportResult.Imported).log }
            assertEquals("Pick one of Rev. 0's 2 logs", read().label, "with two logs and no pick a single-log tool reads none")
            assertEquals(emptyList(), read().logs)

            library.setChoice(car.id, LogTool.DUAL_INJECTION.key, CarLogLibraryRepository.ToolLogChoice(read().defaultRevision!!, setOf(a.id)))
            assertEquals(listOf(a.id), read().logs.map { it.id })

            val c = importInto(read(), 0, listOf(ds1(dir, "c.csv", 5000)), library).single()
            assertTrue(c is ImportResult.Imported, "the third log is imported: $c")
            assertEquals(3, library.count(car.id, 0), "the third log is filed into R0")
            assertEquals(listOf(a.id), read().logs.map { it.id }, "the pick stays the log ${a.name}, without ${b.name} or c.csv")
            assertEquals("1 log from Rev. 0", read().label)
        }
    }

    @Test
    fun `an import on Open loop's log bar adds the log to a hand pick`() {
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

                onUi { nav.openStep(CalibrationStepId.MAF) }
                // The XDF holds two tables titled MLHFM and this car has no profile: say which, so the Logs view opens.
                car.fixture.awaitDefs()
                car.fixture.selectMap(CalibrationMapSlot.MLHFM, car.fixture.defs.first { it.tableName == "MLHFM" })
                waitUntil(timeoutMillis = 30_000) { toolLogsLabel() == "2 logs from Rev. 0" }
                // Several logs are named one per line in the Logs view; MLHFM is the view the step opens on.
                onNodeWithTag("maf-tab-2").performClick()
                waitForIdle()
                keepOnly(a.name)
                waitUntil(timeoutMillis = 30_000) { toolLogsLabel() == "1 log from Rev. 0" }
                waitUntil(timeoutMillis = 30_000) { a.name in screenText() }

                val results = importOnTool(chooser, listOf(c))
                assertEquals(1, results.count { it.startsWith("Imported ") }, "the third log is imported: $results")
                assertEquals(3, car.fixture.logLibrary.count(car.id, 0), "the third log is filed into R0")

                waitUntil(timeoutMillis = 30_000) { toolLogsLabel() == "2 logs from Rev. 0" }
                onNodeWithTag("maf-tab-2").performClick()
                // The logs are parsed on background threads, which get their turn between the polls of this wait.
                assertTrue(waitFor(30_000) { a.name in screenText() && c.name in screenText() }, "both picked logs are named: ${screenText()}")
                assertTrue(b.name !in screenText(), "the log left out of the pick stays out")

                val store = car.fixture.logLibrary.list(car.id, 0)
                val idA = store.first { it.name == a.name }.id
                val idB = store.first { it.name == b.name }.id
                val idC = store.first { it.name == c.name }.id
                onNodeWithTag("tool-logs-change").performClick()
                awaitTag("change-logs-row-$idC")
                onNodeWithTag("change-logs-check-$idA").assertIsOn()
                onNodeWithTag("change-logs-check-$idB").assertIsOff()
                onNodeWithTag("change-logs-check-$idC").assertIsOn()
                onNodeWithTag("change-logs-cancel").performClick()
                waitForIdle()
            }
        }
    }
}
