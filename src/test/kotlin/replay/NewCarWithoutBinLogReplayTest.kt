package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logger.MockLoggerProcess
import data.logs.RevisionLogStore
import data.model.EcuPlatform
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.textUnderTag
import ui.navigation.NavigationState
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Verifies the log-first / BIN-optional workflow:
 * 1. Create a car in NewCarScreen without picking any stock BIN (just ECU family + name).
 * 2. Creating without a BIN lands directly on Logger with Start Logging enabled.
 * 3. Recording saves cleanly into the car's unassigned logs folder (`cars/<id>/logs/`).
 * 4. Clicking "Plot in Dyno →" opens the saved log in Log Plotter with "Car logs" label (never "R-1").
 * 5. Importing a BIN later preserves those pre-BIN car logs in Revisions & Plotter.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class NewCarWithoutBinLogReplayTest : ProjectReplayTest() {

    private val me7Bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val sampleLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20201016_211141.csv")

    @Test
    fun `create car without a BIN jumps straight to Logger, records and plots logs, and survives later BIN import`() {
        val root = tempDir("mxt-no-bin-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()
        val mock = MockLoggerProcess(replayDelayMs = 5)
        val nav = NavigationState()

        runReplayUiTest(size = Size(1480f, 1080f), testTimeout = 5.minutes) {
            showCarApp(chooser, nav, logger = mock)

            addCustomer("Kaleb")
            click("customer-home-new-car")
            waitForTag("new-car-without-bin")

            // Create disabled until family AND name are filled
            assertEnabled("new-car-create", false)
            click("new-car-family-MED17")
            assertEnabled("new-car-create", false)
            typeInto("new-car-name", "2016 Audi S6")
            assertEnabled("new-car-create", true)

            // Creating without a BIN opens Logger directly
            click("new-car-create")
            waitForTag("logger-logs-go-to")

            val car = assertNotNull(projectFixture!!.openCar)
            assertEquals("2016 Audi S6", car.name)
            assertEquals(EcuPlatform.MED17, car.family)
            assertNull(car.workingBin)
            assertTrue(car.revisions.isEmpty())

            assertEquals(
                "Logs go to 2016 Audi S6 · 0 logs (no BIN yet)",
                textUnderTag("logger-logs-go-to"),
            )

            // Connect mock and record a log with ZERO revisions on the car
            runBlocking { mock.connectWithFile(sampleLog) }
            waitUntil(timeoutMillis = WAIT_MS) { textUnderTag("logger-state") == "Connected" }
            onNodeWithTag("logger-start").assertIsEnabled()
            onNodeWithTag("logger-start").performClick()

            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.logLibrary.count(car.id, RevisionLogStore.UNASSIGNED_REVISION) == 1
            }
            waitUntil(timeoutMillis = WAIT_MS) {
                textUnderTag("logger-state")?.startsWith("Saved as mxt_log_") == true
            }
            assertEquals(
                "Logs go to 2016 Audi S6 · 1 log (no BIN yet)",
                textUnderTag("logger-logs-go-to"),
            )

            val saved = projectFixture!!.logLibrary.list(car.id, RevisionLogStore.UNASSIGNED_REVISION).single()
            assertTrue(saved.id.startsWith("logs/"), "expected logs/ id, got ${saved.id}")
            assertTrue(saved.file.isFile)
            assertEquals(saved, projectFixture!!.logLibrary.find(car.id, saved.id))

            // 1-click Plot in Dyno opens the newly recorded log in Log Plotter
            waitForTag("logger-plot-saved")
            click("logger-plot-saved")
            waitForTag("plotter-rev-group-${RevisionLogStore.UNASSIGNED_REVISION}")
            assertEquals("Car logs", textUnderTag("plotter-rev-group-${RevisionLogStore.UNASSIGNED_REVISION}")?.take("Car logs".length))

            // Navigating to Revisions shows the empty BIN state + Open Logger + 1 car log button
            openSection("Revisions")
            waitForTag("revisions-open-logger")
            waitForTag("revisions-unassigned-logs")

            // Later importing a stock BIN preserves the pre-BIN car log in listCar & Revisions
            store.importRevision(car.id, me7Bin, "Stock", LocalDate.of(2026, 12, 13), onTheCar = true)
            waitForTag("revision-row-0")
            waitForTag("revisions-unassigned-row")
            assertEquals(
                1,
                projectFixture!!.logLibrary.listCar(store.cars.value.single())[RevisionLogStore.UNASSIGNED_REVISION]?.size,
            )
        }
    }
}
