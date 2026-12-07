package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.logger.LoggerStatus
import data.logger.MockLoggerProcess
import data.logs.LogOrigin
import data.logs.ProjectAccess
import data.model.EcuPlatform
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Quitting the app while the Logger records: the window's close request goes through [RecordingGuard]. */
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

}
