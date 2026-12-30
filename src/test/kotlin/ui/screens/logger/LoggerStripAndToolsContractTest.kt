package ui.screens.logger

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logger.LoggerStatus
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import domain.port.RecordingCoordinator
import replay.FakeFileChooser
import replay.LoggerInteractions.backToLoggerPage
import replay.LoggerInteractions.openLoggerConnection
import replay.LogsCar
import replay.ReplayTestBase
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.click
import replay.showCarApp
import replay.typeInto
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.ToolsTab
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Regression coverage for active recording visibility and Stop action across the Logger frame's tabs and
 * sub-pages, absence of short R<n> revision labels on screen, and per-family ToolsTab gating after moving
 * the A2L maker and RAM sniffer into Logger -> Variables.
 */
@OptIn(ExperimentalTestApi::class)
class LoggerStripAndToolsContractTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val ecu = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.ecu")
    private val log = File("example/me7/logs/me7/log_typical_20201016_211141.csv")
    private val shortRevLabel = Regex("\\bR\\d+\\b")

    private fun SkikoComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.assertRecordingStripIntact(mock: MockLoggerProcess, watch: RecordingCoordinator.Watch, where: String) {
        assertEquals(LoggerStatus.LOGGING, mock.status.value, "logger stays LOGGING on $where")
        assertEquals(RecordingCoordinator.Phase.RECORDING, watch.phase.value, "watch stays RECORDING on $where")
        assertEquals("Recording", textUnderTag("logger-state"), "strip state on $where")
        assertEquals("20 rows", textUnderTag("logger-rows"), "strip row count on $where")
        assertTrue(!textUnderTag("logger-clock").isNullOrBlank(), "strip clock on $where")
        onNodeWithTag("logger-strip-stop").assertIsEnabled()
        val text = screenText()
        assertFalse(shortRevLabel.containsMatchIn(text), "unexpected short R<n> label on $where: $text")
    }

    @Test
    fun `navigating every Logger tab and sub-page keeps the recording untouched, and Stop in the strip on Sniffer saves to frozen Rev 0 without R-labels`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            car.fixture.store.importRevision(car.id, me7Bin, "Stage 1", LocalDate.of(2026, 1, 2), onTheCar = false)
            car.fixture.store.setOnTheCar(car.id, 0) // flashed: Rev. 0, so that is what records
            val mock = MockLoggerProcess(replayDelayMs = 3, holdAfterSamples = 20)
            val nav = NavigationState()

            runReplayUiTest(size = Size(1500f, 1300f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav, logger = mock, fixture = car.fixture)
                runOnUiThread { nav.openCarSection(CarSection.Logger) }
                waitForIdle()

                openLoggerConnection()
                typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
                typeInto(".ecu File", ecu.absolutePath)
                typeInto(".cfg File", log.absolutePath)
                click("Connect")
                waitUntil(timeoutMillis = 30_000) { textUnderTag("logger-state") == "Connected" }
                click("Start logging")
                waitUntil(timeoutMillis = 30_000) { textUnderTag("logger-rows") == "20 rows" }

                val watch = car.fixture.recorder.watch(mock, car.fixture.openCar!!)
                // Mark Rev. 1 on the car mid-recording to verify frozen target Rev. 0 holds through strip Stop.
                car.fixture.store.setOnTheCar(car.id, 1)
                waitForIdle()

                assertRecordingStripIntact(mock, watch, "Connection tab")

                press("logger-tab-variables")
                waitUntil(timeoutMillis = 30_000) { tagExists("logger-ecu-picker") }
                assertRecordingStripIntact(mock, watch, "Variables tab")

                press("logger-ecu-picker")
                press("logger-ecu-from-a2l")
                assertTrue(tagExists("a2l-ecu-page"))
                assertRecordingStripIntact(mock, watch, "Make from an A2L sub-page")

                press("variables-back")
                press("logger-ecu-picker")
                press("logger-ecu-from-bin")
                assertTrue(tagExists("sniffer-page"))
                assertRecordingStripIntact(mock, watch, "Find addresses in a BIN sub-page")

                press("logger-tab-live-data")
                assertRecordingStripIntact(mock, watch, "Live Data tab")

                press("logger-tab-chart")
                assertRecordingStripIntact(mock, watch, "Chart tab")

                // Return to Variables (reopening Sniffer sub-page) and stop from the strip there.
                press("logger-tab-variables")
                assertTrue(tagExists("sniffer-page"))
                assertRecordingStripIntact(mock, watch, "Sniffer sub-page before Stop")

                press("logger-strip-stop")
                waitUntil(timeoutMillis = 30_000) { textUnderTag("logger-state") == "Saved to Rev. 0" }
                assertEquals(LoggerStatus.CONNECTED, mock.status.value)
                assertFalse(tagExists("logger-strip-stop"), "strip Stop disappears once stopped")
                assertEquals(1, car.fixture.logLibrary.count(car.id, 0), "saved into frozen Rev. 0")
                assertEquals(0, car.fixture.logLibrary.count(car.id, 1), "nothing saved into Rev. 1")
                assertEquals(20, car.fixture.logLibrary.list(car.id, 0).single().facts.rows)

                backToLoggerPage()
                assertEquals("Saved to Rev. 0", textUnderTag("logger-state"))
                val pageText = screenText()
                assertFalse(shortRevLabel.containsMatchIn(pageText), "unexpected short R<n> label on Logger page: $pageText")
            }
        }
    }

    @Test
    fun `Tools keeps Axis Rescaler on every family and A2L to XDF on MED17 and MED9`() {
        fun toolsFor(platform: EcuPlatform): List<ToolsTab> =
            ToolsTab.entries.filter { platform in it.platforms }

        assertEquals(listOf(ToolsTab.AXIS_RESCALER, ToolsTab.LIMIT_MAPS), toolsFor(EcuPlatform.ME7))
        assertEquals(listOf(ToolsTab.AXIS_RESCALER, ToolsTab.XDF_GENERATOR), toolsFor(EcuPlatform.MED17))
        assertEquals(listOf(ToolsTab.AXIS_RESCALER), toolsFor(EcuPlatform.MOTRONIC))
        assertEquals(listOf(ToolsTab.AXIS_RESCALER, ToolsTab.XDF_GENERATOR), toolsFor(EcuPlatform.MED9))
    }
}
