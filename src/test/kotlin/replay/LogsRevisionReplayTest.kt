package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.toolLogsLabel
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.NavigationState
import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Logs belong to revisions, end to end on real files: a car's tools read "N logs from R0" with no file dialog,
 * the dialog only imports, wrong-family logs are refused on screen with the reason, and the logs are still there
 * after the app starts again.
 *
 * Files: the public ME7 logs of 8D0907551M cars (`example/me7/logs/me7`, 52 KB / 39 KB / 47 KB), their Zeitronix
 * companion, the public MED9 and Motronic BINs, and (private) the MED17 404E BIN with its DS1 logs.
 */
@OptIn(ExperimentalTestApi::class)
class LogsRevisionReplayTest : ReplayTestBase() {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Logs = listOf(
        "log_typical_20190714_085416.csv", "log_typical_20200829_210803.csv", "log_typical_20200906_111205.csv",
    ).map { File("example/me7/logs/me7/$it") }
    private val zeitronix = File("example/me7/logs/ziet/zeitronix.csv")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val med9Bin = ReplayFixtures.MED9_BIN
    private val med9Xdf = ReplayFixtures.MED9_XDF
    private val motronicBin = File("example/motronic/06A906018CG.bin")
    private val motronicXdf = File("example/motronic/06A906018CG.xdf")

    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private fun SkikoComposeUiTest.onUi(block: () -> Unit) { runOnUiThread(block); waitForIdle() }

    private fun SkikoComposeUiTest.awaitLabel(label: String, prefix: String = "tool-logs") {
        waitUntil(timeoutMillis = 30_000) { toolLogsLabel(prefix)?.startsWith(label) == true }
        assertEquals(label, toolLogsLabel(prefix)?.take(label.length), "the logs bar $prefix")
    }

    private fun run(chooser: FakeFileChooser, nav: NavigationState, test: SkikoComposeUiTest.() -> Unit) =
        runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes) {
            showCarApp(chooser, nav)
            test()
        }

    @Test
    fun `ME7 car - three imported logs are what LDRPID, PLSOL, Closed Loop and the Optimizer read, with no file dialog`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val nav = NavigationState()
        val chooser = FakeFileChooser()
        run(chooser, nav) {
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            awaitLabel("No logs in Rev. 0 yet")

            val results = importOnTool(chooser, me7Logs)
            assertEquals(me7Logs.map { "Imported ${it.name} into Rev. 0" }.sorted(), results.sorted(), "what the import said")
            awaitLabel("3 logs from Rev. 0")

            // The copies are byte for byte the files the tuner picked.
            val stored = car.fixture.logLibrary.list(car.id, 0).associateBy { it.name }
            for (log in me7Logs) assertEquals(sha(log), sha(stored.getValue(log.name).file), "${log.name} as stored")

            for (step in listOf(CalibrationStepId.BOOST_REQUEST, CalibrationStepId.CLOSED_LOOP)) {
                onUi { nav.openStep(step) }
                awaitLabel("3 logs from Rev. 0")
            }
            onUi { nav.openStep(CalibrationStepId.SIGNAL_CHAIN) }
            awaitLabel("3 logs from Rev. 0")
            assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles, "the only file dialog of the session is the import")

            // Change logs: tick two of the three. The pick is the Optimizer's; the other tools keep reading all three.
            keepOnly(me7Logs[0].name, me7Logs[1].name)
            awaitLabel("2 logs from Rev. 0")
            onUi { nav.openStep(CalibrationStepId.BOOST_REQUEST) }
            awaitLabel("3 logs from Rev. 0")
            assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
        }
    }

    @Test
    fun `ME7 car - the logs are still in R0 after the app starts again`() {
        val car = LogsCar.install(EcuPlatform.ME7, me7Bin, me7Xdf)
        val first = FakeFileChooser()
        val nav = NavigationState()
        run(first, nav) {
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            importOnTool(first, me7Logs)
            awaitLabel("3 logs from Rev. 0")
        }
        car.reopen()
        val again = FakeFileChooser()
        val nav2 = NavigationState()
        run(again, nav2) {
            onUi { nav2.openStep(CalibrationStepId.BOOST_CONTROL) }
            awaitLabel("3 logs from Rev. 0")
            assertEquals(emptyList(), again.openTitles, "reading the logs asks for no file")
        }
    }

    @Test
    fun `MED9 car refuses a Dyno Spectrum log on screen with what it is and what the car reads`() {
        val car = LogsCar.install(EcuPlatform.MED9, med9Bin, med9Xdf)
        val nav = NavigationState()
        val chooser = FakeFileChooser()
        val ds1 = File.createTempFile("2025-01-21_16.24.32_log", ".csv").also {
            it.deleteOnExit()
            // The header of a Dyno Spectrum export with placeholder values: only the shape matters here.
            it.writeText("DS1 firmware:1.0,TESTVIN0000000001,VAG MED17_1_62,Modified,Last flash:/sd/a.bin\nTime(s),x(-)\n1,2\n")
        }
        run(chooser, nav) {
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            val reason = importOnTool(chooser, listOf(ds1)).single()
            assertTrue(reason.startsWith("Refused ${ds1.name}: a Dyno Spectrum DS1 log (MED17)."), reason)
            assertTrue("This car is MED9; it reads ME7Logger CSV" in reason, reason)
            awaitLabel("No logs in Rev. 0 yet")
            assertEquals(0, car.fixture.logLibrary.count(car.id, 0), "a refused log is not stored")
        }
    }

    @Test
    fun `MED9 car - Open Loop reads the ME7 log and the Zeitronix log of the revision`() = openLoopPair(EcuPlatform.MED9, med9Bin, med9Xdf)

    @Test
    fun `Motronic car - Open Loop reads the ME7 log and the Zeitronix log of the revision`() = openLoopPair(EcuPlatform.MOTRONIC, motronicBin, motronicXdf)

    private fun openLoopPair(family: EcuPlatform, bin: File, xdf: File) {
        LogsCar.install(family, bin, xdf)
        val nav = NavigationState()
        val chooser = FakeFileChooser()
        run(chooser, nav) {
            onUi { nav.openStep(CalibrationStepId.OPEN_LOOP) }
            awaitLabel("No logs in Rev. 0 yet")
            awaitLabel("No Zeitronix logs yet", "tool-logs-afr")
            val results = importOnTool(chooser, listOf(me7Logs[0], zeitronix))
            assertEquals(2, results.count { it.startsWith("Imported ") }, "import results $results")
            awaitLabel("1 log from Rev. 0")
            awaitLabel("1 log from Rev. 0", "tool-logs-afr")
            assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 404E car - DS1 logs are what Fuel Trim, PLSOL, LDRPID and the Optimizer read, and an ME7 log is refused`() {
        val pair = LdrpidW4.med17Pairs().first()
        val ds1 = pair.platform.logs.map(PrivateTestData::file)
        LogsCar.install(EcuPlatform.MED17, PrivateTestData.file(pair.bin), PrivateTestData.file(pair.platform.xdf))
        val nav = NavigationState()
        val chooser = FakeFileChooser()
        run(chooser, nav) {
            onUi { nav.openStep(CalibrationStepId.FUEL_TRIM) }
            awaitLabel("No logs in Rev. 0 yet")
            val refused = importOnTool(chooser, listOf(me7Logs[0])).single()
            assertEquals(
                "Refused ${me7Logs[0].name}: a ME7Logger CSV file. This car is MED17; it reads Dyno Spectrum DS1, MxT Logger CSV.",
                refused
            )
            awaitLabel("No logs in Rev. 0 yet")

            val results = importOnTool(chooser, ds1)
            assertEquals(ds1.size, results.count { it.startsWith("Imported ") }, "import results $results")
            awaitLabel("${ds1.size} logs from Rev. 0")
            for (step in listOf(CalibrationStepId.BOOST_REQUEST, CalibrationStepId.BOOST_CONTROL)) {
                onUi { nav.openStep(step) }
                awaitLabel("${ds1.size} logs from Rev. 0")
            }
            onUi { nav.openStep(CalibrationStepId.SIGNAL_CHAIN) }
            awaitLabel("${ds1.size} logs from Rev. 0")
            assertEquals(List(2) { "Import logs into Rev. 0" }, chooser.openTitles, "one refused and one accepted import, no other dialog")
        }
    }
}
