package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.logger.MockLoggerProcess
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.ProjectAccess
import data.model.EcuPlatform
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.RevisionLogsInteractions.toolLogsLabel
import ui.navigation.CalibrationTab
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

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

    private fun SkikoComposeUiTest.record(log: File, samples: Int) {
        typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
        typeInto(".ecu File", ecu.absolutePath)
        typeInto(".cfg File", log.absolutePath)
        click("Connect")
        awaitTag("logger-state", "Connected")
        click("Start Logging")
        awaitText("Replay complete. $samples samples.")
    }

    private fun run(nav: NavigationState, test: SkikoComposeUiTest.() -> Unit) =
        runSkikoComposeUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
            showCarApp(FakeFileChooser(), nav, logger = MockLoggerProcess(replayDelayMs = 5))
            test()
        }

    @Test
    fun `the Logger saves a recording into R0, shows the log's channels and keeps it after the app starts again`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            val revision = car.car.revisions.single()
            assertEquals("Logs go to R0 · ${revision.name} · 0 logs", textUnderTag("logger-logs-go-to"))
            assertEquals("Not connected", textUnderTag("logger-state"))
            assertTrue(!tagExists("logger-tile-rpm"), "no tiles before a log has any channel")

            typeInto(".ecu File", ecu.absolutePath)
            awaitTag("logger-ecu-facts", ".ecu file: part 06A906012AE · software 0001")

            record(withBothBoostChannels, 40)
            awaitTag("logger-state", "Saved to R0 as mxt_log_")

            // Tiles carry the last row of the log; the boost chart is there because both boost channels are.
            assertEquals("760 rpm", textUnderTag("logger-tile-rpm-value"))
            assertEquals("31.9 %", textUnderTag("logger-tile-load-value"))
            assertEquals("831.6 mbar", textUnderTag("logger-tile-boost-value"))
            assertEquals("75.8 °C", textUnderTag("logger-tile-coolant-value"))
            assertEquals("0 of 6 cylinders", textUnderTag("logger-tile-knock-value"))
            assertTrue(tagExists("logger-boost-chart"), "both boost channels are in the log")

            // The recording is a log of R0, made by the Logger, with the 40 samples of the replay.
            val saved = ProjectAccess.logs().list(car.id, 0).single()
            assertEquals(LogOrigin.RECORDED, saved.origin)
            assertEquals(LogKind.MXT_LOGGER_CSV, saved.facts.kind)
            assertEquals(40, saved.facts.rows)
            assertEquals("Logs go to R0 · ${revision.name} · 1 log", textUnderTag("logger-logs-go-to"))

            // Log detail says MxT recorded it, and marks that fact with a dot.
            onUi { nav.openCarSection(CarSection.LogDetail(saved.id)) }
            waitUntil(timeoutMillis = 30_000) { tagExists("log-linked-car-how") }
            assertEquals("Recorded by MxT's Logger on this car", textUnderTag("log-linked-car-how"))
            assertEquals("Recorded into R0 by the Logger", textUnderTag("log-linked-revision-how"))
            assertTrue(tagExists("log-linked-car-dot") && tagExists("log-linked-revision-dot"), "MxT's own facts carry a dot")

            // The tools of the car read it now, with no dialog.
            onUi { nav.navigateToCalibration(CalibrationTab.LDRPID) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("1 log from R0") == true }
        }

        car.reopen()
        run(NavigationState().also { nav2 -> nav2.openCarSection(CarSection.Logger) }) {
            assertEquals("Logs go to R0 · ${car.car.revisions.single().name} · 1 log", textUnderTag("logger-logs-go-to"))
            assertEquals(saved(car).name, ProjectAccess.logs().list(car.id, 0).single().name)
        }
    }

    private fun saved(car: LogsCar) = ProjectAccess.logs().list(car.id, 0).single()

    @Test
    fun `a log without the requested boost channel gets no boost chart, and says which tiles it does not carry`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            record(withoutRequestedBoost, 40)
            awaitTag("logger-state", "Saved to R0 as mxt_log_")
            assertEquals("840 rpm", textUnderTag("logger-tile-rpm-value"))
            assertEquals("857.8 mbar", textUnderTag("logger-tile-boost-value"))
            assertTrue(!tagExists("logger-boost-chart"), "no requested boost channel, no chart")
            assertEquals(1, ProjectAccess.logs().count(car.id, 0))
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
            typeInto("ME7Logger.exe", "C:\\ME7Logger\\ME7Logger.exe")
            typeInto(".ecu File", File("example/med9/MED9_0261S02469.ecu").absolutePath)
            typeInto(".cfg File", log.absolutePath)
            click("Connect")
            awaitTag("logger-state", "Connected")
            click("Start Logging")
            awaitText("Replay complete. 150 samples.")
            awaitTag("logger-state", "Saved to R0 as mxt_log_")
            assertEquals("6016.1 1/min", textUnderTag("logger-tile-rpm-value"))
            assertEquals("180.2 %", textUnderTag("logger-tile-load-value"))
            assertEquals("2022 hPa", textUnderTag("logger-tile-boost-value"))
            assertEquals("88.5 Grad C", textUnderTag("logger-tile-coolant-value"))
            assertEquals("not in this log", textUnderTag("logger-tile-knock-value"))
            assertTrue(tagExists("logger-boost-chart"), "pvdks_w and plsol_w are both in the log")
            assertEquals(150, ProjectAccess.logs().list(car.id, 0).single().facts.rows)
        }
    }

    @Test
    fun `a save that fails says why in R0's words and Retry saves the recording once the folder is writable`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val folder = data.project.CurrentProject.store.value.revisionLogDir(car.id, 0)
        folder.mkdirs()
        val nav = NavigationState()
        run(nav) {
            onUi { nav.openCarSection(CarSection.Logger) }
            assertTrue(folder.setWritable(false), "the log folder of R0 can be made read-only")
            try {
                record(withBothBoostChannels, 40)
                awaitTag("logger-state", "Couldn't save to R0: ")
                assertEquals(0, ProjectAccess.logs().list(car.id, 0).size, "nothing was stored")
                assertTrue(tagExists("logger-retry-save"), "a failed save offers Retry")
            } finally {
                folder.setWritable(true)
            }
            onNodeWithTag("logger-retry-save").performClick()
            awaitTag("logger-state", "Saved to R0 as mxt_log_")
            assertNotNull(ProjectAccess.logs().list(car.id, 0).singleOrNull(), "Retry stored the recording once")
            assertTrue(!tagExists("logger-retry-save"), "Retry is gone once saved")
        }
    }
}
