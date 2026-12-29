package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.logs.ImportResult
import data.logs.StoredLog
import domain.port.CarLogLibraryRepository.ToolLogChoice
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.MAF
import support.runReplayUiTest
import ui.navigation.NavigationState
import ui.screens.logs.LogTool
import ui.screens.logs.resolveToolLogs
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A car saved before Closed Loop and Open Loop became the MAF page holds a selection of logs under each of the two
 * names, either of which may be missing. Importing and applying on the page must keep what each name had.
 */
@OptIn(ExperimentalTestApi::class)
class MafLogImportReplayTest : ReplayTestBase() {

    @Test
    fun `a log imported on the page joins open loop's pick and leaves closed loop's default logs`() = withTwoLogs { car, logs ->
        val library = car.fixture.logLibrary
        library.setChoice(car.id, "open-loop", ToolLogChoice(0, setOf(logs[1].id)))
        val imported = MafPublicCar.log(File(car.root, "fresh_drive.csv"), listOf(MafPublicCar.Run(200, 8, 3000, 50.25, 1.0)))
        val chooser = FakeFileChooser()
        val nav = NavigationState()

        runReplayUiTest(size = Size(1440f, 900f)) {
            showCarApp(chooser, nav, fixture = car.fixture)
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            awaitTag("tool-logs-import")
            chooser.queueOpenMultiple(listOf(imported))
            onNodeWithTag("tool-logs-import").performClick()
            waitUntil("the log is in the car", timeoutMillis = 30_000) { library.list(car.id, 0).size == 3 }
            waitForIdle()
        }

        assertEquals((logs.map { it.name } + "fresh_drive.csv").sorted(), read(car).logs.map { it.name }.sorted())
        assertEquals(null, library.getChoice(car.id, "closed-loop"), "closed loop never had a pick of its own")
    }

    @Test
    fun `a log the import added for one loop stays automatic when the other loop's pick has none`() = withTwoLogs { car, logs ->
        val library = car.fixture.logLibrary
        library.setChoice(car.id, "closed-loop", ToolLogChoice(0, setOf(logs[0].id)))
        library.setChoice(
            car.id, "open-loop",
            ToolLogChoice(0, setOf(logs[0].id, logs[1].id), autoImportedIds = setOf(logs[1].id)),
        )
        val nav = NavigationState()

        runReplayUiTest(size = Size(1440f, 900f)) {
            showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
            runOnUiThread { check(nav.openStep(MAF, "MLHFM")) }
            awaitTag("tool-logs-change")
            onNodeWithTag("tool-logs-change").performClick()
            // One revision, so the dialog opens with its logs listed.
            awaitTag("change-logs-check-${logs[0].id}")
            onNodeWithTag("change-logs-check-${logs[0].id}").performScrollTo().performClick()
            onNodeWithTag("change-logs-apply").performClick()
            waitForIdle()
        }

        for (key in listOf("closed-loop", "open-loop")) {
            val saved = checkNotNull(library.getChoice(car.id, key))
            assertEquals(setOf(logs[1].id), saved.ids, key)
            assertEquals(setOf(logs[1].id), saved.autoImportedIds, key)
        }
    }

    private fun SkikoComposeUiTest.awaitTag(tag: String) = waitUntil(tag, timeoutMillis = 30_000) {
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun read(car: LogsCar) = car.fixture.logLibrary.let { library ->
        val deadline = System.currentTimeMillis() + 60_000
        while (!library.analysisSnapshot(car.car).ready) {
            check(System.currentTimeMillis() < deadline) { "The revisions and logs were not analysed" }
            Thread.sleep(50)
        }
        resolveToolLogs(car.car, LogTool.MAF, library)
    }

    /** The public ME7 car with two closed-loop logs on R0, in name order. */
    private fun withTwoLogs(check: (LogsCar, List<StoredLog>) -> Unit) {
        MafPublicCar.install().use { car ->
            val logs = listOf(ClosedOpenLoopW8.ME7_LOG, ClosedOpenLoopW8.ME7_LOG_2).map { path ->
                assertIs<ImportResult.Imported>(car.fixture.logLibrary.import(car.car, 0, listOf(File(path))).single()).log
            }.sortedBy { it.name }
            check(car, logs)
        }
    }
}
