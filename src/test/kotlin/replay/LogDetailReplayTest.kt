package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.logs.ProjectAccess
import data.model.EcuPlatform
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.screenText
import support.PrivateTestData
import support.RequiresPrivateTestData
import replay.RevisionLogsInteractions.tagExists
import replay.RevisionLogsInteractions.textUnderTag
import replay.RevisionLogsInteractions.toolLogsLabel
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Log detail on real ME7Logger logs of 8D0907551M cars (`example/me7/logs/me7`): what the log is linked to as
 * MxT knows it, which tools read it, and its raw header, from the revision's log list and after the app starts
 * again. Every log of this set states `PartNumber = 8D0907551M`, `SWVersion = 0002` and a `Log started at` line;
 * none states which BIN was flashed, so the screen says that and gives no verdict.
 */
@OptIn(ExperimentalTestApi::class)
class LogDetailReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val logs = listOf(
        "log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv",
    ).map { File("example/me7/logs/me7/$it") }

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 30_000) { tagExists(tag) }

    private fun run(chooser: FakeFileChooser, nav: NavigationState, test: SkikoComposeUiTest.() -> Unit) =
        runSkikoComposeUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
            showCarApp(chooser, nav)
            test()
        }

    private fun SkikoComposeUiTest.assertDetailOfFirstLog(car: LogsCar) {
        val log = ProjectAccess.logs().list(car.id, 0).first { it.name == logs[0].name }
        assertEquals(logs[0].name, textUnderTag("log-detail-title"))
        assertEquals("ME7Logger · 2019-07-14 08:54 · 0:02", textUnderTag("log-detail-sub"))
        assertEquals("Test car · You", textUnderTag("log-linked-car-value"))
        assertEquals("Imported into this car by you. ECU 8D0907551M · SW 0002 in this log", textUnderTag("log-linked-car-how"))
        assertEquals("R0", textUnderTag("log-linked-revision-value"))
        assertEquals("Filed into R0 by you. ME7Logger logs don't say which file was flashed", textUnderTag("log-linked-revision-how"))
        assertEquals(xdf.name, textUnderTag("log-linked-definitions-value"))
        assertEquals("The car's current set. MxT doesn't record which set R0 was built with", textUnderTag("log-linked-definitions-how"))
        // MxT made none of these facts: no dot says it did.
        for (row in listOf("car", "revision", "definitions")) assertTrue(!tagExists("log-linked-$row-dot"), "no dot on $row")
        assertTrue(log.sha256.isNotBlank())
    }

    @Test
    fun `an imported log shows what it is linked to, which tools read it and its raw header, and the same after a restart`() {
        val car = LogsCar.install(EcuPlatform.ME7, bin, xdf)
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
            awaitTag("revision-logs-import")
            chooser.queueOpenMultiple(logs)
            onNodeWithTag("revision-logs-import").performClick()
            waitForIdle()
            assertEquals("Import logs into R0", chooser.openTitles.single())
            val id = ProjectAccess.logs().list(car.id, 0).first { it.name == logs[0].name }.id
            awaitTag("revision-log-detail-$id")
            onNodeWithTag("revision-log-detail-$id").performClick()
            awaitTag("log-detail-title")
            assertDetailOfFirstLog(car)

            // Used by: the tools that read all of R0's logs say how many others they read with it.
            assertEquals("LDRPID — with 2 other logs →", textUnderTag("log-used-by-ldrpid"))
            assertEquals("Optimizer — with 2 other logs →", textUnderTag("log-used-by-optimizer"))
            assertTrue(!tagExists("log-used-by-open-loop"), "Open Loop reads one log and has three to pick from: it reads none")

            // Raw header and signals: the file's own text.
            onNodeWithTag("log-detail-raw-toggle").performClick()
            awaitTag("log-detail-raw")
            val raw = textUnderTag("log-detail-raw")!!
            assertTrue("Logfile created by ME7-Logger v1.20" in raw && "PartNumber  = 8D0907551M" in raw, raw.take(400))
            assertTrue("Signals (" in raw && "nmot" in raw, "the signal names are listed")

            // A used-by link opens that tool on the same logs.
            onNodeWithTag("log-used-by-optimizer").performClick()
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("3 logs from R0") == true }
            assertEquals(listOf("Import logs into R0"), chooser.openTitles)
        }

        car.reopen()
        val nav2 = NavigationState()
        run(FakeFileChooser(), nav2) {
            val id = ProjectAccess.logs().list(car.id, 0).first { it.name == logs[0].name }.id
            onUi { nav2.openCarSection(CarSection.LogDetail(id)) }
            awaitTag("log-detail-title")
            assertDetailOfFirstLog(car)
        }
    }

    private fun SkikoComposeUiTest.importIntoR0(chooser: FakeFileChooser, nav: NavigationState, files: List<File>) {
        onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
        awaitTag("revision-logs-import")
        chooser.queueOpenMultiple(files)
        onNodeWithTag("revision-logs-import").performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.assertNoVerdict(text: String) {
        for (row in listOf("car", "revision", "definitions")) assertTrue(!tagExists("log-linked-$row-dot"), "no dot on $row")
        assertTrue(!text.contains("unknown revision", ignoreCase = true) && !text.contains("Add file as"), "no unknown-revision banner")
        assertTrue(!text.contains("matches", ignoreCase = true), "no match claim")
    }

    /** MED9 `ldrpid_log.csv` states `PartNumber = 1K0907115S`, `SWVersion = 0001` (public, generated); the car's BIN is 8D0907551M. */
    @Test
    fun `a MED9 log in the 551M car shows its own ECU id and the screen claims no match for it`() {
        val car = LogsCar.install(EcuPlatform.ME7, bin, xdf)
        val med9Log = File("example/med9/logs/ldrpid_log.csv")
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            importIntoR0(chooser, nav, listOf(med9Log, logs[0]))
            val med9 = ProjectAccess.logs().list(car.id, 0).first { it.name == med9Log.name }
            val me7 = ProjectAccess.logs().list(car.id, 0).first { it.name == logs[0].name }

            onUi { nav.openCarSection(CarSection.LogDetail(med9.id)) }
            awaitTag("log-detail-title")
            assertEquals("Imported into this car by you. ECU 1K0907115S · SW 0001 in this log", textUnderTag("log-linked-car-how"))
            assertEquals("Filed into R0 by you. ME7Logger logs don't say which file was flashed", textUnderTag("log-linked-revision-how"))
            assertNoVerdict(screenText())

            // The 551M log in the same car shows its own id, with the same absence of a verdict.
            onUi { nav.openCarSection(CarSection.LogDetail(me7.id)) }
            waitUntil(timeoutMillis = 30_000) { textUnderTag("log-detail-title") == logs[0].name }
            assertEquals("Imported into this car by you. ECU 8D0907551M · SW 0002 in this log", textUnderTag("log-linked-car-how"))
            assertNoVerdict(screenText())
        }
    }

    /**
     * DS1 line 1 is `DS1 firmware, VIN, ECU id text, modified flag, Last flash:<path>`; the expected texts are read from
     * the raw line here, never written down (private data).
     */
    @Test
    @RequiresPrivateTestData
    fun `a DS1 log in the 404E car shows the VIN and the last flash as the file states them, with no verdict and no banner`() {
        val pair = LdrpidW4.med17Pairs().first()
        val ds1 = pair.platform.logs.map(PrivateTestData::file).first()
        val fields = ds1.readLines(Charsets.ISO_8859_1).first().split(",")
        val vin = fields[1].trim()
        val lastFlash = fields[4].trim().removePrefix("Last flash:").trim()
        assertTrue(vin.isNotEmpty() && lastFlash.isNotEmpty(), "the raw line carries both")

        val car = LogsCar.install(EcuPlatform.MED17, PrivateTestData.file(pair.bin), PrivateTestData.file(pair.platform.xdf))
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            importIntoR0(chooser, nav, listOf(ds1))
            val log = ProjectAccess.logs().list(car.id, 0).single()
            onUi { nav.openCarSection(CarSection.LogDetail(log.id)) }
            awaitTag("log-detail-title")
            assertEquals("Imported into this car by you. VIN $vin in this log", textUnderTag("log-linked-car-how"))
            assertEquals("Filed into R0 by you. Last flash in this log: $lastFlash", textUnderTag("log-linked-revision-how"))
            assertTrue(textUnderTag("log-detail-sub")!!.startsWith("Dyno Spectrum"), textUnderTag("log-detail-sub"))
            assertNoVerdict(screenText())
        }
    }
}
