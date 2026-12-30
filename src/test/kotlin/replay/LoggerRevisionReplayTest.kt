package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.logger.MockLoggerProcess
import data.logs.LogKind
import data.logs.LogOrigin
import data.model.EcuPlatform
import domain.port.OptimizerSettings
import replay.LoggerInteractions.awaitLoggerSaved
import replay.LoggerInteractions.backToLoggerPage
import replay.LoggerInteractions.openLoggerConnection
import replay.LoggerInteractions.textsUnderTag
import replay.RevisionLogsInteractions.markUnderTag
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.RevisionLogsInteractions.toolLogsLabel
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * The Logger of an open car, on the public ME7 logs of 8D0907551M cars replayed through [MockLoggerProcess]
 * (the screen creates the real logger only without a mock): where the recording goes, Connected / Recording /
 * Saved, tiles for the channels the log carries, the boost chart only with both boost channels, and the
 * recording being a log of R0 after Stop, after the app starts again, and when the first save fails.
 *
 * Last data rows (copied with `sed`): log_typical_20201016_211141 40 samples, nmot 760, rl_w 31.8984, tmot 75.75,
 * pvdks_w 831.641, plsol_w 816.563, dwkrz_1..6 all 0; log_typical_20200829_210803 40 samples, nmot 840, rl_w 39.8438,
 * tmot 40.5, pvdks_w 857.813, no plsol_w.
 */
@OptIn(ExperimentalTestApi::class)
class LoggerRevisionReplayTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val ecu = File("example/me7/ME7_06A906012AE.ecu")
    private val withBothBoostChannels = File("example/me7/logs/me7/log_typical_20201016_211141.csv")
    private val withoutRequestedBoost = File("example/me7/logs/me7/log_typical_20200829_210803.csv")

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitTag(tag: String, text: String) {
        waitUntil(timeoutMillis = 30_000) { textUnderTag(tag)?.startsWith(text) == true }
        assertEquals(text, textUnderTag(tag)?.take(text.length), tag)
    }

    /** Replays [log] through the Connection tab and comes back to the Logger page. */
    private fun SkikoComposeUiTest.record(log: File, samples: Int) {
        openLoggerConnection()
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", log.absolutePath)
        click("Connect")
        awaitTag("logger-state", "Connected")
        click("Start logging")
        awaitText("Replay complete. $samples samples.")
        backToLoggerPage()
    }

    /** Picks the `.ecu` on the Connection tab and comes back to the page. */
    private fun SkikoComposeUiTest.chooseEcu() {
        openLoggerConnection()
        typeInto(".ecu File", ecu.absolutePath)
        backToLoggerPage()
    }

    private fun run(
        nav: NavigationState, replayDelayMs: Long = 5, mock: MockLoggerProcess = MockLoggerProcess(replayDelayMs = replayDelayMs),
        test: SkikoComposeUiTest.() -> Unit,
    ) = runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
        showCarApp(FakeFileChooser(), nav, logger = mock)
        test()
    }

    /** Connects the replay of [log] and presses Start; returns once the Logger says Recording. */
    private fun SkikoComposeUiTest.startRecording(log: File) {
        openLoggerConnection()
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", log.absolutePath)
        click("Connect")
        awaitTag("logger-state", "Connected")
        click("Start logging")
        awaitTag("logger-state", "Recording")
        backToLoggerPage()
    }

    private fun SkikoComposeUiTest.awaitSavedRows(car: LogsCar, revision: Int = 0) =
        waitUntil(timeoutMillis = 30_000) { car.fixture.logLibrary.count(car.id, revision) == 1 }


    /** The raw data row [fromEnd] rows before the end and the log's column names, split with a plain split. */
    private fun rawRow(log: File, fromEnd: Int = 1): Map<String, String> {
        val lines = log.readLines(Charsets.ISO_8859_1)
        val names = lines.first { it.startsWith("TimeStamp") }.split(",").map { it.trim() }
        val rows = lines.dropWhile { !it.startsWith("TimeStamp") }.drop(3).filter { it.isNotBlank() }
        return names.zip(rows[rows.size - fromEnd].split(",").map { it.trim() }).toMap()
    }

    /** [log] with the last data row's columns [changes] replaced; the other rows stay as they are. */
    private fun withLastRow(log: File, changes: Map<String, String>): File {
        val lines = log.readLines(Charsets.ISO_8859_1).toMutableList()
        val namesAt = lines.indexOfFirst { it.startsWith("TimeStamp") }
        val names = lines[namesAt].split(",").map { it.trim() }
        val lastAt = lines.indexOfLast { it.isNotBlank() }
        val cells = lines[lastAt].split(",").toMutableList()
        for ((name, value) in changes) cells[names.indexOf(name)] = value.padEnd(10)
        lines[lastAt] = cells.joinToString(",")
        return File.createTempFile("tiles", ".csv").also { it.deleteOnExit(); it.writeText(lines.joinToString("\n") + "\n", Charsets.ISO_8859_1) }
    }

    /** [log]'s header with [rows] data rows: time steps of 0.05 s, `pvdks_w` = 1000 + i, `plsol_w` = 500 + i. */
    private fun longLog(log: File, rows: Int): File {
        val lines = log.readLines(Charsets.ISO_8859_1)
        val namesAt = lines.indexOfFirst { it.startsWith("TimeStamp") }
        val names = lines[namesAt].split(",").map { it.trim() }
        val template = lines.last { it.isNotBlank() }.split(",")
        val out = lines.take(namesAt + 3).toMutableList()
        for (i in 0 until rows) {
            val cells = template.toMutableList()
            cells[0] = "%.3f".format(java.util.Locale.ROOT, i * 0.05)
            cells[names.indexOf("pvdks_w")] = (1000 + i).toString()
            cells[names.indexOf("plsol_w")] = (500 + i).toString()
            out += cells.joinToString(",")
        }
        return File.createTempFile("long", ".csv").also { it.deleteOnExit(); it.writeText(out.joinToString("\n") + "\n", Charsets.ISO_8859_1) }
    }

    @Test
    fun `the Logger saves a recording into R0, shows the log's channels and keeps it after the app starts again`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            val revision = car.car.revisions.single()
            assertEquals("Rev. 0 · ${revision.name}", textUnderTag("logger-logs-go-to"))
            assertEquals("0 logs", textUnderTag("logger-logs-count"))
            assertEquals("Not connected", textUnderTag("logger-state"))
            assertTrue(!tagExists("logger-tile-rpm"), "no tiles before a log has any channel")

            chooseEcu()
            // The .ecu is for 06A906012AE; the test car has no part number on record, so the line says it did not check.
            awaitTag("logger-ecu-line", "Not checked: this car has no part number on record")
            assertEquals("amber", markUnderTag("logger-ecu-line"))
            assertEquals("software version: not checked", textUnderTag("logger-ecu-sw"))

            record(withBothBoostChannels, 40)
            awaitLoggerSaved()

            // Tiles carry the last row of the log; the boost chart is there because both boost channels are.
            assertEquals("760 rpm", textUnderTag("logger-tile-rpm-value"))
            assertEquals("31.9 %", textUnderTag("logger-tile-load-value"))
            assertEquals("831.6 mbar", textUnderTag("logger-tile-boost-value"))
            assertEquals("75.8 °C", textUnderTag("logger-tile-coolant-value"))
            assertEquals("0 of 6 cylinders", textUnderTag("logger-tile-knock-sub"))
            // No row of this log has the throttle at 80 % (wdkba peaks at 3.92 %): no pull.
            assertEquals("0 good pulls", textUnderTag("logger-pulls-count"))
            assertEquals("0 pulls with the throttle at 80 % or more", textUnderTag("logger-pulls-detail"))
            // Timing and wastegate, from the raw last row: zwout 2.25 °KW, ldtvm 0 (the log gives it no unit).
            val raw = rawRow(withBothBoostChannels)
            assertEquals("2.25", raw["zwout"]); assertEquals("0", raw["ldtvm"])
            assertEquals("2.3 °KW", textUnderTag("logger-tile-timing-value"))
            assertEquals("0 %", textUnderTag("logger-tile-wastegate-value"))
            assertTrue(tagExists("logger-boost-chart"), "both boost channels are in the log")

            // The recording is a log of R0, made by the Logger, with the 40 samples of the replay.
            val saved = car.fixture.logLibrary.list(car.id, 0).single()
            assertEquals(LogOrigin.RECORDED, saved.origin)
            assertEquals(LogKind.MXT_LOGGER_CSV, saved.facts.kind)
            assertEquals(40, saved.facts.rows)
            assertEquals("Rev. 0 · ${revision.name}", textUnderTag("logger-logs-go-to"))
            assertEquals("1 log", textUnderTag("logger-logs-count"))

            // Log detail says MxT recorded it, and marks that fact with a dot.
            onUi { nav.openCarSection(CarSection.LogDetail(saved.id)) }
            waitUntil(timeoutMillis = 30_000) { tagExists("log-linked-car-how") }
            assertEquals("Recorded by MxT's Logger on this car", textUnderTag("log-linked-car-how"))
            assertEquals("Recorded into Rev. 0 by the Logger", textUnderTag("log-linked-revision-how"))
            assertTrue(tagExists("log-linked-car-dot") && tagExists("log-linked-revision-dot"), "MxT's own facts carry a dot")

            // The tools of the car read it now, with no dialog.
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("1 log from Rev. 0") == true }
        }

        car.reopen()
        run(NavigationState().also { nav2 -> nav2.openCarSection(CarSection.Logger) }) {
            assertEquals("Rev. 0 · ${car.car.revisions.single().name}", textUnderTag("logger-logs-go-to"))
            assertEquals("1 log", textUnderTag("logger-logs-count"))
            assertEquals(saved(car).name, car.fixture.logLibrary.list(car.id, 0).single().name)
        }
    }

    private fun saved(car: LogsCar) = car.fixture.logLibrary.list(car.id, 0).single()

    @Test
    fun `a log without the requested boost channel gets no boost chart, and says which tiles it does not carry`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            record(withoutRequestedBoost, 40)
            awaitLoggerSaved()
            assertEquals("840 rpm", textUnderTag("logger-tile-rpm-value"))
            assertEquals("857.8 mbar", textUnderTag("logger-tile-boost-value"))
            assertTrue(!tagExists("logger-boost-chart"), "no requested boost channel, no chart")
            assertEquals(1, car.fixture.logLibrary.count(car.id, 0))
        }
    }

    /**
     * A MED9 log (public, generated by scripts/generate_med9_logs.py): 150 samples, names `nmot_w`, `rl_w`, `pvdks_w`,
     * `plsol_w`, `tmot`, units `1/min`, `%`, `hPa`, `Grad C`; last row nmot_w 6016.1, rl_w 180.157, pvdks_w 2022.0,
     * tmot 88.5. It has no `dwkrz_*` column.
     */
    @Test
    fun `a MED9 log shows its own channel names and units, and no knock tile because it carries no dwkrz`() {
        val car = LogsCar.install(EcuPlatform.MED9, ReplayFixtures.MED9_BIN, ReplayFixtures.MED9_XDF)
        val nav = NavigationState()
        val log = File("example/med9/logs/ldrpid_log.csv")
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            openLoggerConnection()
            typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
            typeInto(".ecu File", File("example/med9/MED9_0261S02469.ecu").absolutePath)
            typeInto(".cfg File", log.absolutePath)
            click("Connect")
            awaitTag("logger-state", "Connected")
            click("Start logging")
            awaitText("Replay complete. 150 samples.")
            backToLoggerPage()
            awaitLoggerSaved()
            assertEquals("6,016.1 1/min", textUnderTag("logger-tile-rpm-value"))
            assertEquals("180.2 %", textUnderTag("logger-tile-load-value"))
            assertEquals("2,022 hPa", textUnderTag("logger-tile-boost-value"))
            assertEquals("88.5 Grad C", textUnderTag("logger-tile-coolant-value"))
            assertEquals("not logged", textUnderTag("logger-tile-knock-value"))
            assertTrue(!tagExists("logger-tile-knock-sub"), "no cylinder count without dwkrz channels")
            assertEquals("not in this log", textUnderTag("logger-tile-timing-value"))
            assertEquals("70.7 %TV", textUnderTag("logger-tile-wastegate-value"))   // ldtvm 70.69 %TV in the last row
            assertTrue(tagExists("logger-boost-chart"), "pvdks_w and plsol_w are both in the log")
            assertEquals(150, car.fixture.logLibrary.list(car.id, 0).single().facts.rows)
            // wdkba reaches 82 % in 54 of the 150 rows; their rpm runs 5721 to 6016 (span 324, below the 800 of a Short pull),
            // with no gear change and 6 reversals of 54 (below 20 %): one pull, Short, so no good pull. Applied by hand.
            assertEquals("0 good pulls", textUnderTag("logger-pulls-count"))
            assertEquals("1 pull with the throttle at 80 % or more", textUnderTag("logger-pulls-detail"))
            assertEquals(listOf("1", "3rd gear", "5,721 – 6,016 rpm", "54 samples", "Short"), textsUnderTag("logger-pull-1"))
        }
    }

    @Test
    fun `a save that fails says why in R0's words and Retry saves the recording once the folder is writable`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val folder = car.fixture.store.revisionLogDir(car.id, 0)
        folder.mkdirs()
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            val isWindows = System.getProperty("os.name").lowercase(java.util.Locale.ROOT).contains("win")
            if (isWindows) {
                // On Windows NTFS, File.setWritable(false) on a directory is a kernel no-op; replace
                // the empty log folder with a regular file so saveRecording fails cleanly, then restore
                // the directory before pressing Retry.
                assertTrue(folder.delete(), "the empty log folder of R0 can be removed to simulate an unwritable path")
                folder.writeText("blocked")
            } else {
                assertTrue(folder.setWritable(false), "the log folder of R0 can be made read-only")
            }
            try {
                record(withBothBoostChannels, 40)
                awaitTag("logger-state", "Couldn't save to Rev. 0: ")
                assertEquals(0, car.fixture.logLibrary.list(car.id, 0).size, "nothing was stored")
                assertTrue(tagExists("logger-retry-save"), "a failed save offers Retry")
            } finally {
                if (isWindows) {
                    folder.delete()
                    folder.mkdirs()
                } else {
                    folder.setWritable(true)
                }
            }
            onNodeWithTag("logger-retry-save").performClick()
            awaitLoggerSaved()
            assertNotNull(car.fixture.logLibrary.list(car.id, 0).singleOrNull(), "Retry stored the recording once")
            assertTrue(!tagExists("logger-retry-save"), "Retry is gone once saved")
        }
    }

    @Test
    fun `a recording that ends while another screen is open is saved, and the Logger says so when it is opened again`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        val mock = MockLoggerProcess(replayDelayMs = 40, holdAfterSamples = 5)
        run(nav, mock = mock) {
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording(withBothBoostChannels)
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            mock.release()
            awaitSavedRows(car)
            assertEquals(40, car.fixture.logLibrary.list(car.id, 0).single().facts.rows)
            onUi { nav.openCarSection(CarSection.Logger) }
            awaitLoggerSaved()
        }
    }

    @Test
    fun `a recording goes to the revision that was on the car when it started, even when another is marked meanwhile`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val store = car.fixture.store
        store.importRevision(car.id, me7Bin, "Second tune", java.time.LocalDate.of(2026, 1, 2), onTheCar = false)
        store.setOnTheCar(car.id, 0) // Rev. 0 is what is flashed, with Rev. 1 finished
        val nav = NavigationState()
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        run(nav, mock = mock) {
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording(withBothBoostChannels)
            store.setOnTheCar(car.id, 1)
            waitForIdle()
            assertTrue(textUnderTag("logger-state") == "Recording", "still recording after the change")
            assertEquals("Rev. 0", textUnderTag("logger-logs-go-to")?.take("Rev. 0".length), "the destination stays R0 while recording")
            // Away and back: the plate still names R0.
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            onUi { nav.openCarSection(CarSection.Logger) }
            assertEquals("Rev. 0", textUnderTag("logger-logs-go-to")?.take("Rev. 0".length))
            mock.release()
            awaitSavedRows(car, 0)
            awaitLoggerSaved()
            assertEquals(0, car.fixture.logLibrary.count(car.id, 1), "nothing went into the revision marked later")
            // The next recording goes to R1, now on the car.
            assertEquals("Rev. 1", textUnderTag("logger-logs-go-to")?.take("Rev. 1".length))
        }
    }

    private fun LogsCar.stored(number: Int) = fixture.store.cars.value.single { it.id == id }.revisions.single { it.number == number }

    /** Finishes a draft of the car, as the Finish button does. */
    private fun SkikoComposeUiTest.finishDraft(car: LogsCar, name: String) {
        val drafts = car.fixture.drafts
        val draftCar = data.project.draft.DraftCar(car.id, car.fixture.store.carDir(car.id))
        onUi { drafts.create(draftCar); drafts.finish(draftCar, name) }
        waitUntil(timeoutMillis = 30_000) { car.fixture.openCar?.revisions?.any { it.name == name } == true }
        waitForIdle()
    }

    @Test
    fun `after a draft is finished the recording is a log of Rev 1, which is then the one on the car`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        val days = mutableSetOf(java.time.LocalDate.now().toString())
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            finishDraft(car, "Stage 1")
            awaitTag("logger-logs-go-to", "Rev. 1 · Stage 1")
            assertEquals("0 logs", textUnderTag("logger-logs-count"))
            assertTrue(car.stored(0).onTheCar, "finishing marks nothing")

            record(withBothBoostChannels, 40)
            awaitSavedRows(car, 1)
            awaitLoggerSaved(1)
            days += java.time.LocalDate.now().toString()
            assertEquals(0, car.fixture.logLibrary.count(car.id, 0))
            waitUntil(timeoutMillis = 30_000) { car.stored(1).onTheCar }
            assertTrue(!car.stored(0).onTheCar)
            assertTrue(car.stored(1).flashedOn in days, "dated by the recording: ${car.stored(1).flashedOn}")

            // The correction pages read it as a log of the file on the car.
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("1 log from Rev. 1") == true }
        }
        car.reopen()
        assertTrue(car.stored(1).onTheCar, "still on the car after a restart")
        assertTrue(car.stored(1).flashedOn in days)
    }

    @Test
    fun `a recording that runs while a draft is finished is saved to and marks the revision it started on`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val store = car.fixture.store
        store.importRevision(car.id, me7Bin, "Second tune", null, onTheCar = false)
        val nav = NavigationState()
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        run(nav, mock = mock) {
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording(withBothBoostChannels)
            store.importRevision(car.id, me7Bin, "Third tune", null, onTheCar = false)
            waitForIdle()
            assertEquals("Rev. 1 · Second tune", textUnderTag("logger-logs-go-to"), "the destination does not move")
            mock.release()
            awaitSavedRows(car, 1)
            awaitLoggerSaved(1)
            assertEquals(0, car.fixture.logLibrary.count(car.id, 2))
            waitUntil(timeoutMillis = 30_000) { car.stored(1).onTheCar }
            // The next recording goes to Rev. 2, which has none.
            awaitTag("logger-logs-go-to", "Rev. 2 · Third tune")
        }
    }

    @Test
    fun `a revision marked by hand on Revisions takes the logs until a newer one is finished, also after a restart`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        car.fixture.store.importRevision(car.id, me7Bin, "Second tune", null, onTheCar = false)
        val nav = NavigationState()
        run(nav) {
            // Rev. 0 is flashed back: it is marked already, but Rev. 1 is what the logs would go to.
            onUi { nav.openCarSection(CarSection.Logger) }
            awaitTag("logger-logs-go-to", "Rev. 1 · Second tune")
            onNodeWithTag("logger-change-revision").performClick()
            waitForIdle()
            onNodeWithTag("logger-revision-row-0").performClick()
            waitForIdle()
            awaitTag("logger-logs-go-to", "Rev. 0 · ")
        }
        car.reopen()
        val nav2 = NavigationState()
        run(nav2) {
            onUi { nav2.openCarSection(CarSection.Logger) }
            awaitTag("logger-logs-go-to", "Rev. 0 · ")
            record(withBothBoostChannels, 40)
            awaitSavedRows(car, 0)
            awaitLoggerSaved()
            assertEquals(0, car.fixture.logLibrary.count(car.id, 1))
            assertTrue(car.stored(0).onTheCar)

            // Mark on the car on Revisions does the same.
            onUi { nav2.openCarSection(CarSection.Revisions) }
            onNodeWithTag("revision-mark-1").performClick()
            waitUntil(timeoutMillis = 30_000) { car.stored(1).onTheCar }
            onNodeWithTag("revision-mark-0").performClick()
            waitUntil(timeoutMillis = 30_000) { car.stored(0).onTheCar }
            onUi { nav2.openCarSection(CarSection.Logger) }
            awaitTag("logger-logs-go-to", "Rev. 0 · ")

            finishDraft(car, "Stage 2")
            awaitTag("logger-logs-go-to", "Rev. 2 · Stage 2")
        }
    }

    @Test
    fun `a saved recording that cannot mark the car says so, and Retry marks it without a second file`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        car.fixture.store.importRevision(car.id, me7Bin, "Second tune", null, onTheCar = false)
        val nav = NavigationState()
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        run(nav, mock = mock) {
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording(withBothBoostChannels)
            // A folder where car.json goes: nothing can be moved onto it, on any system.
            val carJson = File(car.fixture.store.carDir(car.id), "car.json")
            val kept = carJson.readBytes()
            assertTrue(carJson.delete())
            assertTrue(File(carJson, "in the way").mkdirs())
            mock.release()
            waitUntil(timeoutMillis = 30_000) {
                textUnderTag("logger-state") == "Saved to Rev. 1, not marked on the car"
            }
            assertEquals(1, car.fixture.logLibrary.count(car.id, 1))

            carJson.walkBottomUp().forEach { it.delete() }
            carJson.writeBytes(kept)
            onNodeWithTag("logger-retry-save").performClick()
            awaitLoggerSaved(1)
            assertTrue(car.stored(1).onTheCar)
            assertEquals(1, car.fixture.logLibrary.count(car.id, 1), "no second file")
        }
    }

    @Test
    fun `an unmarked car logs to its newest revision`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        car.fixture.store.setOnTheCar(car.id, null)
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            awaitTag("logger-logs-go-to", "Rev. 0 · ")
            record(withBothBoostChannels, 40)
            awaitSavedRows(car, 0)
            awaitLoggerSaved()
            waitUntil(timeoutMillis = 30_000) { car.stored(0).onTheCar }
        }
    }

    @Test
    fun `the boost chart keeps following the log after its buffer is full`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val log = longLog(withBothBoostChannels, 700)   // pvdks_w 1000..1699, plsol_w 500..1199; the screen keeps 500 samples
        val nav = NavigationState()
        run(nav, replayDelayMs = 3) {
            onUi { nav.openCarSection(CarSection.Logger) }
            record(log, 700)
            awaitLoggerSaved()
            onNodeWithTag("logger-boost-chart").assertContentDescriptionEquals("Boost, last 20 s: 1,699 mbar actual, 1,199 mbar requested")
            assertEquals(700, car.fixture.logLibrary.list(car.id, 0).single().facts.rows)
        }
    }

    /**
     * 80 rows of [log]'s last row with `nmot`, `wdkba` and `gangi` set: A 20 rows rpm 2000 +150 each at 90 %; 5 rows at 0 %;
     * B 20 rows 2500 +150 at 85 %; C 12 rows 3000 +50 at 100 %; D 15 rows 2000 +60 at 80 %; E 8 rows 2000 +60 at 95 %. Gear 3.
     */
    private fun pullsLog(log: File, dropColumn: String? = null): File {
        val lines = log.readLines(Charsets.ISO_8859_1)
        val namesAt = lines.indexOfFirst { it.startsWith("TimeStamp") }
        val names = lines[namesAt].split(",").map { it.trim() }
        val template = lines.last { it.isNotBlank() }.split(",")
        data class Run(val rows: Int, val start: Int, val step: Int, val throttle: Int)
        val runs = listOf(Run(20, 2000, 150, 90), Run(5, 4000, 0, 0), Run(20, 2500, 150, 85), Run(12, 3000, 50, 100), Run(15, 2000, 60, 80), Run(8, 2000, 60, 95))
        val out = lines.take(namesAt + 3).toMutableList()
        var i = 0
        for (r in runs) for (k in 0 until r.rows) {
            val cells = template.toMutableList()
            cells[0] = "%.3f".format(java.util.Locale.ROOT, i++ * 0.05)
            cells[names.indexOf("nmot")] = (r.start + k * r.step).toString()
            cells[names.indexOf("wdkba")] = r.throttle.toString()
            cells[names.indexOf("gangi")] = "3"
            out += cells.joinToString(",")
        }
        val dropAt = dropColumn?.let { names.indexOf(it) }
        val kept = if (dropAt == null) out else out.mapIndexed { n, line ->
            if (n < namesAt || line.isBlank()) line else line.split(",").filterIndexed { c, _ -> c != dropAt }.joinToString(",")
        }
        return File.createTempFile("pulls", ".csv").also { it.deleteOnExit(); it.writeText(kept.joinToString("\n") + "\n", Charsets.ISO_8859_1) }
    }

    @Test
    fun `the pulls list counts the good pulls by the Optimizer's WOT filter and pull rule`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        car.fixture.settings.saveOptimizerSettings(OptimizerSettings(minThrottleAngle = 80.0))
        val nav = NavigationState()
        run(nav, replayDelayMs = 3) {
            onUi { nav.openCarSection(CarSection.Logger) }
            record(pullsLog(withBothBoostChannels), 80)
            awaitLoggerSaved()
            // Throttle at 80 % or more (inclusive): A 20, B 20, C 12, D 15 and E 8 rows. By hand with the constants of
            // the rule (a drop over 400 rpm splits, under 10 rows is no pull, span 1500 Good / 800 Incomplete, below Short):
            // A 2000-4850 span 2850 Good; B 2500-5350 span 2850 Good; C 3000-3550 span 550 Short; D 2000-2840 span 840
            // Incomplete; E has 8 rows, no pull. Two good pulls of four.
            assertEquals("2 good pulls", textUnderTag("logger-pulls-count"))
            assertEquals("4 pulls with the throttle at 80 % or more", textUnderTag("logger-pulls-detail"))
            assertEquals(listOf("1", "3rd gear", "2,000 – 4,850 rpm", "20 samples", "Good"), textsUnderTag("logger-pull-1"))
            assertEquals(listOf("2", "3rd gear", "2,500 – 5,350 rpm", "20 samples", "Good"), textsUnderTag("logger-pull-2"))
            assertEquals(listOf("3", "3rd gear", "3,000 – 3,550 rpm", "12 samples", "Short"), textsUnderTag("logger-pull-3"))
            assertEquals(listOf("4", "3rd gear", "2,000 – 2,840 rpm", "15 samples", "Incomplete"), textsUnderTag("logger-pull-4"))
            assertTrue(!tagExists("logger-pull-5"), "eight rows are no pull")
        }
    }

    @Test
    fun `a log without the throttle angle says the pulls need nmot and wdkba`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        run(nav, replayDelayMs = 3) {
            onUi { nav.openCarSection(CarSection.Logger) }
            record(pullsLog(withBothBoostChannels, dropColumn = "wdkba"), 80)
            awaitLoggerSaved()
            assertEquals("Pulls need nmot and wdkba", textUnderTag("logger-pulls-count"))
            assertTrue(!tagExists("logger-pulls-detail"), "no pull count without the channels")
        }
    }

    private fun ecuLineOf(partNumber: String?): Triple<String?, String?, String?> {
        return LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf, partNumber = partNumber).use {
            val nav = NavigationState()
            var line: Triple<String?, String?, String?>? = null
            run(nav) {
                onUi { nav.openCarSection(CarSection.Logger) }
                chooseEcu()
                waitUntil(timeoutMillis = 30_000) { tagExists("logger-ecu-line") }
                line = Triple(textUnderTag("logger-ecu-line"), markUnderTag("logger-ecu-line"), markUnderTag("logger-ecu-line-dot"))
            }
            line!!
        }
    }

    @Test
    fun `the Logger's ECU line compares the logger definition's part number with the car's - lime, coral, or amber`() {
        // The .ecu file states PartNumber 06A906012AE.
        assertEquals(
            Triple("Logger definition is for ECU 06A906012AE, same as this car", "lime", "lime"), ecuLineOf("06A906012AE"),
        )
        assertEquals(
            Triple("Logger definition is for ECU 06A906012AE, not this car's (8D0907551M)", "coral", "coral"), ecuLineOf("8D0907551M"),
        )
        assertEquals(Triple("Not checked: this car has no part number on record", "amber", "amber"), ecuLineOf(null))
    }

    @Test
    @RequiresPrivateTestData
    fun `a MED17 car's Logger says MxT cannot read the ECU id over UDS yet`() {
        val pair = LdrpidW4.med17Pairs().first()
        LogsCar.install(EcuPlatform.MED17, PrivateTestData.file(pair.bin), PrivateTestData.file(pair.platform.xdf))
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            waitUntil(timeoutMillis = 30_000) { tagExists("logger-ecu-line") }
            assertEquals("MxT can't read the ECU id over UDS yet", textUnderTag("logger-ecu-line"))
            assertEquals("amber", markUnderTag("logger-ecu-line"))
            assertTrue(!tagExists("logger-ecu-sw"), "no software check line over UDS")
        }
    }

    @Test
    fun `the knock tile gives the largest retard and how many cylinders retard, from the logged channels`() {
        LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        // The public log's last row with dwkrz_3 = 4.5 and dwkrz_6 = 1.5 °KW (the other four stay 0).
        val log = withLastRow(withBothBoostChannels, mapOf("dwkrz_3" to "4.5", "dwkrz_6" to "1.5"))
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            record(log, 40)
            awaitLoggerSaved()
            assertEquals("2 of 6 cylinders", textUnderTag("logger-tile-knock-sub"))
            assertEquals("4.5 °KW", textUnderTag("logger-tile-knock-value"))
        }
    }

    @Test
    fun `opening another car during a recording asks first and saves into the first car`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val store = car.fixture.store
        val other = store.createCar(car.car.customerId, "Other car", EcuPlatform.ME7, me7Bin, data.project.CarDefinitions(xdf = me7Xdf.absolutePath), null, null)
        val nav = NavigationState()
        val mock = MockLoggerProcess(replayDelayMs = 60, holdAfterSamples = 5)
        run(nav, mock = mock) {
            onUi { nav.openCarSection(CarSection.Logger) }
            startRecording(withBothBoostChannels)
            onNodeWithTag("rail-car-${other.id}").performClick()
            waitForIdle()
            assertTrue(tagExists("recording-guard"), "the dialog asks")
            assertEquals(car.id, car.fixture.openCar?.id, "the first car is still open")
            assertEquals("Stop it and save it to Rev. 0 before opening another car?", textUnderTag("recording-guard-text"))
            onNodeWithTag("recording-guard-stop").performClick()
            waitUntil(timeoutMillis = 30_000) { car.fixture.openCar?.id == other.id }
            assertEquals(1, car.fixture.logLibrary.count(car.id, 0), "the recording is a log of the first car's R0")
            assertEquals(0, car.fixture.logLibrary.count(other.id, 0))
        }
    }
}
