package ui.screens.logger

import data.profile.ConfigurationProfile
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logger.LoggerStatus
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import replay.FakeFileChooser
import replay.LoggerInteractions.backToLoggerPage
import replay.LoggerInteractions.openLoggerConnection
import replay.LoggerInteractions.textsUnderTag
import replay.LogsCar
import replay.ReplayTestBase
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.click
import replay.showCarApp
import replay.typeInto
import support.runReplayUiTest
import ui.navigation.AppScreen
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The Logger page of an open ME7 car: which revision logs go to, the next step after a recording, the running pull. */
@OptIn(ExperimentalTestApi::class)
class LoggerPageTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val ecu = File("example/me7/ME7_06A906012AE.ecu")
    private val log = File("example/me7/logs/me7/log_typical_20201016_211141.csv")

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitText(tag: String, text: String) {
        waitUntil(timeoutMillis = 30_000) { textUnderTag(tag) == text }
        assertEquals(text, textUnderTag(tag), tag)
    }

    private fun SkikoComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun run(
        car: LogsCar, mock: MockLoggerProcess = MockLoggerProcess(replayDelayMs = 3), nav: NavigationState = NavigationState(),
        test: SkikoComposeUiTest.() -> Unit,
    ) = runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
        showCarApp(FakeFileChooser(), nav, logger = mock, fixture = car.fixture)
        onUi { nav.openCarSection(CarSection.Logger) }
        test()
    }

    private fun LogsCar.secondRevision() =
        fixture.store.importRevision(id, me7Bin, "Second tune", LocalDate.of(2026, 1, 2), onTheCar = false)

    private fun LogsCar.revision(number: Int) = fixture.store.cars.value.single { it.id == id }.revisions.single { it.number == number }

    @Test
    fun `a 5120 ecu warns beside a stock destination and allows recording`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            val mock = MockLoggerProcess(replayDelayMs = 3)
            run(car, mock) {
                openLoggerConnection()
                typeInto(".ecu File", File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.ecu").absolutePath)
                typeInto(".cfg File", log.absolutePath)
                backToLoggerPage()
                awaitText("logger-ecu-platform", "5120 .ecu · Pressures double")
                kotlinx.coroutines.runBlocking { mock.connectWithFile(log) }
                awaitText("logger-state", "Connected")
                onNodeWithTag("logger-start").assertIsEnabled()
                assertEquals(0, car.fixture.logLibrary.count(car.id, 0))
            }
        }
    }

    @Test
    fun `Change lists every revision newest first, and choosing one marks it flashed and sends logs there`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            car.secondRevision()
            run(car) {
                awaitText("logger-logs-go-to", "Rev. 0 · ${car.revision(0).name}")
                assertTrue(!tagExists("logger-revision-row-0"), "the menu is closed until Change")
                press("logger-change-revision")

                assertEquals(listOf("Rev. 1", "Second tune", "flashed 2026-01-02"), textsUnderTag("logger-revision-row-1"))
                assertEquals(listOf("Rev. 0", car.revision(0).name, "on the car"), textsUnderTag("logger-revision-row-0"))
                val newer = onNodeWithTag("logger-revision-row-1").fetchSemanticsNode().boundsInRoot.top
                val older = onNodeWithTag("logger-revision-row-0").fetchSemanticsNode().boundsInRoot.top
                assertTrue(newer < older, "newest first")

                press("logger-revision-row-1")
                awaitText("logger-logs-go-to", "Rev. 1 · Second tune")
                assertTrue(car.revision(1).onTheCar)
                assertEquals(LocalDate.now().toString(), car.revision(1).flashedOn)
                assertTrue(!tagExists("logger-revision-row-1"), "the menu closes once a revision is chosen")
            }
        }
    }

    @Test
    fun `Mark flashed is offered for the newest revision that is not on the car, and not otherwise`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            run(car) {
                press("logger-change-revision")
                assertTrue(!tagExists("logger-mark-flashed"), "the only revision is already on the car")
                press("logger-change-revision")

                car.secondRevision()
                waitUntil(timeoutMillis = 30_000) { car.fixture.openCar?.revisions?.size == 2 }
                waitForIdle()
                press("logger-change-revision")
                assertEquals("Mark Rev. 1 flashed", textsUnderTag("logger-mark-flashed").first())
                press("logger-mark-flashed")
                awaitText("logger-logs-go-to", "Rev. 1 · Second tune")
                assertTrue(car.revision(1).onTheCar)
            }
        }
    }

    @Test
    fun `an open draft is finished before it can be marked flashed, and cancelling changes nothing`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            run(car) {
                waitUntil(timeoutMillis = 30_000) { car.fixture.drafts.car.value != null }
                onUi { car.fixture.drafts.create(car.fixture.drafts.car.value!!) }
                press("logger-change-revision")
                assertEquals("Draft · not flashed", textsUnderTag("logger-revision-row-1").last())
                assertEquals("Mark Rev. 1 flashed", textsUnderTag("logger-mark-flashed").first())

                press("logger-mark-flashed")
                assertTrue(tagExists("draft-finish-name"), "the draft is finished first")
                click("Cancel")
                assertTrue(!tagExists("draft-finish-name"))
                assertTrue(car.revision(0).onTheCar)
                assertEquals(1, car.fixture.openCar?.revisions?.size)

                press("logger-mark-flashed")
                typeInto("Name", "Boost up")
                press("draft-finish-confirm")
                awaitText("logger-logs-go-to", "Rev. 1 · Boost up")
                assertTrue(car.revision(1).onTheCar)
            }
        }
    }

    @Test
    fun `Start logging with nothing to log opens Variables instead of recording`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            val mock = MockLoggerProcess(replayDelayMs = 3)
            run(car, mock) {
                assertEquals("ME7Logger.exe · COM3 · 20 samples/s · ", textUnderTag("logger-data-line"))
                kotlinx.coroutines.runBlocking { mock.connectWithFile(log) }
                awaitText("logger-state", "Connected")
                press("logger-start")
                assertTrue(tagExists("logger-back") && tagExists("logger-tab-variables"), "the tabs are open")
                assertEquals(LoggerStatus.CONNECTED, mock.status.value, "nothing was started")
                backToLoggerPage()
                assertEquals(0, car.fixture.logLibrary.count(car.id, 0))
            }
        }
    }

    /**
     * 45 rows of the last data row of [log] with `nmot`, `wdkba` and `gangi` set: 20 rows from 2000 rpm in steps of
     * 150 at 90 % throttle, 5 rows closed, then 20 rows from 2500 rpm in steps of 150 at 90 %. Third gear, 0.05 s apart.
     */
    private fun twoPulls(): File {
        val lines = log.readLines(Charsets.ISO_8859_1)
        val namesAt = lines.indexOfFirst { it.startsWith("TimeStamp") }
        val names = lines[namesAt].split(",").map { it.trim() }
        val template = lines.last { it.isNotBlank() }.split(",")
        val rows = List(20) { 2000 + it * 150 to 90 } + List(5) { 4000 to 0 } + List(20) { 2500 + it * 150 to 90 }
        val out = lines.take(namesAt + 3) + rows.mapIndexed { i, (rpm, throttle) ->
            template.toMutableList().also {
                it[0] = "%.3f".format(java.util.Locale.ROOT, i * 0.05)
                it[names.indexOf("nmot")] = rpm.toString()
                it[names.indexOf("wdkba")] = throttle.toString()
                it[names.indexOf("gangi")] = "3"
            }.joinToString(",")
        }
        return File.createTempFile("two-pulls", ".csv").also { it.deleteOnExit(); it.writeText(out.joinToString("\n") + "\n", Charsets.ISO_8859_1) }
    }

    @Test
    fun `the pull being driven has its own row, then New log clears the outcome of the saved recording`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            // Held 7 rows into the second pull.
            val mock = MockLoggerProcess(replayDelayMs = 3, holdAfterSamples = 32)
            val replayed = twoPulls()
            run(car, mock) {
                openLoggerConnection()
                typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
                typeInto(".ecu File", ecu.absolutePath)
                typeInto(".cfg File", replayed.absolutePath)
                click("Connect")
                awaitText("logger-state", "Connected")
                click("Start logging")
                backToLoggerPage()

                awaitText("logger-rows", "32 rows")
                assertEquals("0:01", textUnderTag("logger-clock"))
                assertEquals(listOf("1", "3rd gear", "2,000 – 4,850 rpm", "20 samples", "Good"), textsUnderTag("logger-pull-1"))
                assertEquals(listOf("2", "3rd gear", "2,500 rpm → now", "Recording"), textsUnderTag("logger-pull-recording"))
                assertEquals("3rd gear", textUnderTag("logger-tile-rpm-sub"))
                onNodeWithTag("logger-change-revision").assertIsNotEnabled()

                mock.release()
                awaitText("logger-state", "Saved to Rev. 0")
                assertTrue(!tagExists("logger-pull-recording"), "nothing is being driven any more")
                assertEquals("45 rows", textUnderTag("logger-rows"))
                assertEquals("2 good pulls", textUnderTag("logger-pulls-count"))
                assertTrue(!tagExists("logger-start"), "a saved recording offers New log first")
                assertTrue(!tagExists("logger-continue-draft"), "no draft, nothing to continue")
                onNodeWithTag("logger-change-revision").assertIsEnabled()

                press("logger-new-log")
                awaitText("logger-state", "Connected")
                assertNull(textUnderTag("logger-saved-file"))
                onNodeWithTag("logger-start").assertIsEnabled()
            }
        }
    }

    @Test
    fun `after a recording, Continue goes back into the car's open draft`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            val nav = NavigationState()
            run(car, nav = nav) {
                waitUntil(timeoutMillis = 30_000) { car.fixture.drafts.car.value != null }
                onUi { car.fixture.drafts.create(car.fixture.drafts.car.value!!) }
                openLoggerConnection()
                typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
                typeInto(".ecu File", ecu.absolutePath)
                typeInto(".cfg File", log.absolutePath)
                click("Connect")
                awaitText("logger-state", "Connected")
                click("Start logging")
                backToLoggerPage()
                awaitText("logger-state", "Saved to Rev. 0")

                assertEquals("Continue Rev. 1", textsUnderTag("logger-continue-draft").first())
                press("logger-continue-draft")
                assertTrue(!tagExists("logger-state"), "the Logger is left")
                val screen = nav.screen
                assertTrue((screen as? AppScreen.Car)?.section is CarSection.Calibration, "into Calibration: $screen")
            }
        }
    }

    private fun SkikoComposeUiTest.recordTo(rows: String, replayed: File) {
        openLoggerConnection()
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", replayed.absolutePath)
        click("Connect")
        awaitText("logger-state", "Connected")
        click("Start logging")
        backToLoggerPage()
        awaitText("logger-rows", rows)
    }

    @Test
    fun `a running pull long enough to count still has one row, and Stop ends the recording`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            // Held 15 rows into the second pull.
            val mock = MockLoggerProcess(replayDelayMs = 3, holdAfterSamples = 40)
            val replayed = twoPulls()
            run(car, mock) {
                recordTo("40 rows", replayed)
                assertEquals(listOf("2", "3rd gear", "2,500 rpm → now", "Recording"), textsUnderTag("logger-pull-recording"))
                assertTrue(!tagExists("logger-pull-2"), "the pull being driven is not listed a second time")

                press("logger-stop")
                awaitText("logger-state", "Saved to Rev. 0")
                assertEquals(LoggerStatus.CONNECTED, mock.status.value)
            }
        }
    }

    @Test
    fun `the saved recording counts its pulls by the car's log headers, as the list under it does`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf).use { car ->
            // A throttle header naming a channel that never reaches the WOT angle: no sample is part of a pull.
            car.fixture.store.updateCar(car.id) {
                val settings = it.setup.settings ?: ConfigurationProfile()
                it.copy(
                    setup = it.setup.copy(
                        settings = settings.copy(logHeaders = settings.logHeaders + ("THROTTLE_PLATE_ANGLE_HEADER" to "zwout")),
                    ),
                )
            }
            val mock = MockLoggerProcess(replayDelayMs = 3)
            val replayed = twoPulls()
            run(car, mock) {
                recordTo("45 rows", replayed)
                awaitText("logger-state", "Saved to Rev. 0")
                assertEquals(textUnderTag("logger-pulls-count"), textUnderTag("logger-saved-pulls"))
            }
        }
    }
}
