package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.logger.LoggerStatus
import data.logger.MockLoggerProcess
import data.logs.LogOrigin
import data.model.EcuPlatform
import domain.port.RecordingCoordinator
import replay.LoggerInteractions.backToLoggerPage
import replay.LoggerInteractions.openLoggerConnection
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Leaving the open car while the Logger records goes through [RecordingCoordinator]: quitting the app (the window's
 * close request) and opening another customer from Add customer on Choose customer.
 */
@OptIn(ExperimentalTestApi::class)
class RecordingGuardReplayTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val ecu = File("example/me7/ME7_06A906012AE.ecu")
    private val log = File("example/me7/logs/me7/log_typical_20201016_211141.csv")

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitState(text: String) {
        waitUntil(timeoutMillis = 30_000) { textUnderTag("logger-state")?.startsWith(text) == true }
    }

    private fun SkikoComposeUiTest.startRecording() {
        openLoggerConnection()
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", log.absolutePath)
        click("Connect")
        awaitState("Connected")
        click("Start logging")
        awaitState("Recording")
        backToLoggerPage()
    }

    @Test
    fun `quitting during a recording asks first, stops and saves it, and closes the logger`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
            val nav = NavigationState()
            var quit = false
            runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav, logger = mock, fixture = car.fixture)
                onUi { nav.openCarSection(CarSection.Logger) }
                startRecording()
                onUi { car.fixture.recorder.request(RecordingCoordinator.Reason.QUIT) { quit = true } }
                assertTrue(tagExists("recording-guard"), "the dialog asks")
                assertTrue(!quit, "nothing quits before the answer")
                assertEquals("Stop it and save it to Rev. 0 before quitting?", textUnderTag("recording-guard-text"))
                // Keeping the recording closes the dialog and leaves it running.
                onNodeWithTag("recording-guard-keep").performClick()
                waitForIdle()
                assertTrue(!tagExists("recording-guard") && !quit)
                assertEquals("Recording", textUnderTag("logger-state"))

                onUi { car.fixture.recorder.request(RecordingCoordinator.Reason.QUIT) { quit = true } }
                onNodeWithTag("recording-guard-stop").performClick()
                waitUntil(timeoutMillis = 30_000) { quit }
                val saved = car.fixture.logLibrary.list(car.id, 0).single()
                assertEquals(LogOrigin.RECORDED, saved.origin)
                assertTrue((saved.facts.rows ?: 0) in 1..39, "the samples recorded until Stop are in the log: ${saved.facts.rows}")
                assertEquals(LoggerStatus.DISCONNECTED, mock.status.value, "the logger connection is closed")
            }
        }
    }

    private fun SkikoComposeUiTest.addCustomerFromChooseCustomer(name: String, email: String) {
        onNodeWithTag("add-customer").performClick()
        onNodeWithTag("add-customer-name").performTextReplacement(name)
        onNodeWithTag("add-customer-email").performTextReplacement(email)
        onNodeWithTag("add-customer-confirm").performClick()
        waitForIdle()
    }

    private fun customersNamed(car: LogsCar, name: String) =
        car.fixture.store.customers.value.filter { it.name == name }

    @Test
    fun `adding a customer during a recording asks first, keeps the name, and saves the recording on stop`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
            val nav = NavigationState()
            runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav, logger = mock, fixture = car.fixture)
                onUi { nav.openCarSection(CarSection.Logger) }
                startRecording()
                onNodeWithTag("rail-customer").performClick()
                waitUntil(timeoutMillis = 10_000) { tagExists("add-customer") }

                addCustomerFromChooseCustomer("Customer B", "b@example.com")
                assertTrue(tagExists("recording-guard"), "the dialog asks before the car closes")
                assertEquals("Stop it and save it to Rev. 0 before opening another car?", textUnderTag("recording-guard-text"))
                assertEquals(car.id, car.fixture.openCar?.id, "the car is still open")
                assertEquals("You", car.fixture.openCustomer?.name)
                val b = customersNamed(car, "Customer B").single()
                assertEquals("b@example.com", b.email, "the customer is saved as soon as the dialog is confirmed")

                // Keep recording: car and recording stay, the new customer is listed.
                onNodeWithTag("recording-guard-keep").performClick()
                waitForIdle()
                assertTrue(!tagExists("recording-guard"))
                assertEquals(car.id, car.fixture.openCar?.id)
                assertEquals(LoggerStatus.LOGGING, mock.status.value)
                assertTrue(tagExists("add-customer"), "Choose customer is still showing")
                assertEquals("Customer B", textUnderTag("customer-name-${b.id}"))
                assertTrue(car.fixture.logLibrary.list(car.id, 0).isEmpty(), "nothing is saved while it keeps recording")

                // Stop and save: the log lands in the revision frozen at Start, then the new customer opens.
                addCustomerFromChooseCustomer("Customer C", "c@example.com")
                assertTrue(tagExists("recording-guard"))
                onNodeWithTag("recording-guard-stop").performClick()
                waitUntil(timeoutMillis = 30_000) { car.fixture.openCustomer?.name == "Customer C" }
                waitForIdle()
                assertEquals(null, car.fixture.openCar, "the car closed after the save")
                assertTrue(tagExists("customer-home-title"), "Customer home of the new customer")
                val saved = car.fixture.logLibrary.list(car.id, 0).single()
                assertEquals(LogOrigin.RECORDED, saved.origin)
                assertTrue((saved.facts.rows ?: 0) in 1..39, "the samples recorded until Stop are in the log: ${saved.facts.rows}")
                assertEquals(LoggerStatus.DISCONNECTED, mock.status.value, "the logger connection is closed")
                assertEquals(1, customersNamed(car, "Customer B").size)
                assertEquals(1, customersNamed(car, "Customer C").size)
            }
        }
    }

    @Test
    fun `during a recording, the open customer's row on Choose customer goes back to Customer home without asking (#248)`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
            val nav = NavigationState()
            runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav, logger = mock, fixture = car.fixture)
                onUi { nav.openCarSection(CarSection.Logger) }
                startRecording()
                val open = car.fixture.openCustomer!!
                onNodeWithTag("rail-customer").performClick()
                waitUntil(timeoutMillis = 10_000) { tagExists("add-customer") }

                // Unchanged: another customer's row still asks, and Keep recording leaves car and recording running.
                addCustomerFromChooseCustomer("Customer B", "b@example.com")
                assertTrue(tagExists("recording-guard"))
                onNodeWithTag("recording-guard-keep").performClick()
                waitForIdle()
                assertTrue(!tagExists("recording-guard"))
                val b = customersNamed(car, "Customer B").single()
                onNodeWithTag("customer-row-${b.id}").performClick()
                waitForIdle()
                assertTrue(tagExists("recording-guard"), "another customer's row asks before leaving the recording car")
                onNodeWithTag("recording-guard-keep").performClick()
                waitForIdle()
                assertTrue(!tagExists("recording-guard") && tagExists("add-customer"), "still on Choose customer")
                assertEquals(car.id, car.fixture.openCar?.id)
                assertEquals(LoggerStatus.LOGGING, mock.status.value)

                // The way back: the customer already open goes to Customer home with no dialog, and the recording runs on.
                onNodeWithTag("customer-row-${open.id}").performClick()
                waitForIdle()
                assertTrue(!tagExists("recording-guard"), "the open customer's row does not ask to stop the recording")
                assertTrue(tagExists("customer-home-title"), "Customer home of the open customer")
                assertEquals("You", textUnderTag("customer-home-title"))
                assertTrue(tagExists("project-rail"), "the rail is back")
                assertEquals(car.id, car.fixture.openCar?.id, "the recording car stays open")
                assertEquals(LoggerStatus.LOGGING, mock.status.value, "the recording was not stopped")
                assertTrue(car.fixture.logLibrary.list(car.id, 0).isEmpty(), "nothing was saved, so nothing was stopped")

                // From Customer home the rail reaches the recording car without asking.
                onNodeWithTag("rail-sub-Logger").performClick()
                waitForIdle()
                assertTrue(!tagExists("recording-guard"))
                assertTrue(textUnderTag("logger-state")?.startsWith("Recording") == true, "the Logger still shows the recording")
            }
        }
    }
}
