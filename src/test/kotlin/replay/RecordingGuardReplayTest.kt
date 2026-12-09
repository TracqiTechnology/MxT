package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.logger.LoggerStatus
import data.logger.MockLoggerProcess
import data.logs.LogOrigin
import data.logs.ProjectAccess
import data.model.EcuPlatform
import data.project.CurrentProject
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Leaving the open car while the Logger records goes through [RecordingGuard]: quitting the app (the window's close
 * request) and opening another customer from Add customer on Choose customer.
 */
@OptIn(ExperimentalTestApi::class)
class RecordingGuardReplayTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val ecu = File("example/me7/ME7_06A906012AE.ecu")
    private val log = File("example/me7/logs/me7/log_typical_20201016_211141.csv")

    /**
     * The window's close request, as Main.kt makes it: `RecordingGuard.request(QUIT, onQuit)`. Called by name so that
     * this class compiles against a build that has no guard (the test then fails instead of the whole test source set).
     */
    private fun requestQuit(onQuit: () -> Unit) {
        val guard = Class.forName("ui.screens.logger.RecordingGuard")
        val quit = Class.forName("ui.screens.logger.RecordingGuard\$Reason").enumConstants.first { it.toString() == "QUIT" }
        guard.methods.first { it.name == "request" }.invoke(guard.getField("INSTANCE").get(null), quit, onQuit)
    }

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitState(text: String) {
        waitUntil(timeoutMillis = 30_000) { textUnderTag("logger-state")?.startsWith(text) == true }
    }

    private fun SkikoComposeUiTest.startRecording() {
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", log.absolutePath)
        click("Connect")
        awaitState("Connected")
        click("Start Logging")
        awaitState("Recording")
    }

    @Test
    fun `quitting during a recording asks first, stops and saves it, and closes the logger`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        val nav = NavigationState()
        var quit = false
        runSkikoComposeUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
            showCarApp(FakeFileChooser(), nav, logger = mock)
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording()
            onUi { requestQuit { quit = true } }
            assertTrue(tagExists("recording-guard"), "the dialog asks")
            assertTrue(!quit, "nothing quits before the answer")
            assertEquals("Stop it and save it to R0 before quitting?", textUnderTag("recording-guard-text"))
            // Keeping the recording closes the dialog and leaves it running.
            onNodeWithTag("recording-guard-keep").performClick()
            waitForIdle()
            assertTrue(!tagExists("recording-guard") && !quit)
            assertEquals("Recording", textUnderTag("logger-state"))

            onUi { requestQuit { quit = true } }
            onNodeWithTag("recording-guard-stop").performClick()
            waitUntil(timeoutMillis = 30_000) { quit }
            val saved = ProjectAccess.logs().list(car.id, 0).single()
            assertEquals(LogOrigin.RECORDED, saved.origin)
            assertTrue((saved.facts.rows ?: 0) in 1..39, "the samples recorded until Stop are in the log: ${saved.facts.rows}")
            assertEquals(LoggerStatus.DISCONNECTED, mock.status.value, "the logger connection is closed")
        }
    }

    private fun SkikoComposeUiTest.addCustomerFromChooseCustomer(name: String, email: String) {
        onNodeWithTag("add-customer").performClick()
        onNodeWithTag("add-customer-name").performTextReplacement(name)
        onNodeWithTag("add-customer-email").performTextReplacement(email)
        onNodeWithTag("add-customer-confirm").performClick()
        waitForIdle()
    }

    private fun customersNamed(name: String) = CurrentProject.store.value.customers.value.filter { it.name == name }

    @Test
    fun `adding a customer during a recording asks first, keeps the name, and saves the recording on stop`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        val nav = NavigationState()
        runSkikoComposeUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
            showCarApp(FakeFileChooser(), nav, logger = mock)
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording()
            onNodeWithTag("rail-customer").performClick()
            waitUntil(timeoutMillis = 10_000) { tagExists("add-customer") }

            addCustomerFromChooseCustomer("Customer B", "b@example.com")
            assertTrue(tagExists("recording-guard"), "the dialog asks before the car closes")
            assertEquals("Stop it and save it to R0 before opening another car?", textUnderTag("recording-guard-text"))
            assertEquals(car.id, CurrentProject.car.value?.id, "the car is still open")
            assertEquals("You", CurrentProject.customer.value?.name)
            val b = customersNamed("Customer B").single()
            assertEquals("b@example.com", b.email, "the customer is saved as soon as the dialog is confirmed")

            // Keep recording: car and recording stay, the new customer is listed.
            onNodeWithTag("recording-guard-keep").performClick()
            waitForIdle()
            assertTrue(!tagExists("recording-guard"))
            assertEquals(car.id, CurrentProject.car.value?.id)
            assertEquals(LoggerStatus.LOGGING, mock.status.value)
            assertTrue(tagExists("add-customer"), "Choose customer is still showing")
            assertEquals("Customer B", textUnderTag("customer-name-${b.id}"))
            assertTrue(ProjectAccess.logs().list(car.id, 0).isEmpty(), "nothing is saved while it keeps recording")

            // Stop and save: the log lands in the revision frozen at Start, then the new customer opens.
            addCustomerFromChooseCustomer("Customer C", "c@example.com")
            assertTrue(tagExists("recording-guard"))
            onNodeWithTag("recording-guard-stop").performClick()
            waitUntil(timeoutMillis = 30_000) { CurrentProject.customer.value?.name == "Customer C" }
            waitForIdle()
            assertEquals(null, CurrentProject.car.value, "the car closed after the save")
            assertTrue(tagExists("customer-home-title"), "Customer home of the new customer")
            val saved = ProjectAccess.logs().list(car.id, 0).single()
            assertEquals(LogOrigin.RECORDED, saved.origin)
            assertTrue((saved.facts.rows ?: 0) in 1..39, "the samples recorded until Stop are in the log: ${saved.facts.rows}")
            assertEquals(LoggerStatus.DISCONNECTED, mock.status.value, "the logger connection is closed")
            assertEquals(1, customersNamed("Customer B").size)
            assertEquals(1, customersNamed("Customer C").size)
        }
    }

    @Test
    fun `during a recording, the open customer's row on Choose customer goes back to Customer home without asking (#248)`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        val nav = NavigationState()
        runSkikoComposeUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
            showCarApp(FakeFileChooser(), nav, logger = mock)
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording()
            val open = CurrentProject.customer.value!!
            onNodeWithTag("rail-customer").performClick()
            waitUntil(timeoutMillis = 10_000) { tagExists("add-customer") }

            // Unchanged: another customer's row still asks, and Keep recording leaves car and recording running.
            addCustomerFromChooseCustomer("Customer B", "b@example.com")
            assertTrue(tagExists("recording-guard"))
            onNodeWithTag("recording-guard-keep").performClick()
            waitForIdle()
            assertTrue(!tagExists("recording-guard"))
            val b = customersNamed("Customer B").single()
            onNodeWithTag("customer-row-${b.id}").performClick()
            waitForIdle()
            assertTrue(tagExists("recording-guard"), "another customer's row asks before leaving the recording car")
            onNodeWithTag("recording-guard-keep").performClick()
            waitForIdle()
            assertTrue(!tagExists("recording-guard") && tagExists("add-customer"), "still on Choose customer")
            assertEquals(car.id, CurrentProject.car.value?.id)
            assertEquals(LoggerStatus.LOGGING, mock.status.value)

            // The way back: the customer already open goes to Customer home with no dialog, and the recording runs on.
            onNodeWithTag("customer-row-${open.id}").performClick()
            waitForIdle()
            assertTrue(!tagExists("recording-guard"), "the open customer's row does not ask to stop the recording")
            assertTrue(tagExists("customer-home-title"), "Customer home of the open customer")
            assertEquals("You", textUnderTag("customer-home-title"))
            assertTrue(tagExists("project-rail"), "the rail is back")
            assertEquals(car.id, CurrentProject.car.value?.id, "the recording car stays open")
            assertEquals(LoggerStatus.LOGGING, mock.status.value, "the recording was not stopped")
            assertTrue(ProjectAccess.logs().list(car.id, 0).isEmpty(), "nothing was saved, so nothing was stopped")

            // From Customer home the rail reaches the recording car without asking.
            onNodeWithTag("rail-sub-Logger").performClick()
            waitForIdle()
            assertTrue(!tagExists("recording-guard"))
            assertTrue(textUnderTag("logger-state")?.startsWith("Recording") == true, "the Logger still shows the recording")
        }
    }

}
