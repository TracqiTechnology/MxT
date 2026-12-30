package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import domain.port.CarLogLibraryRepository
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.markUnderTag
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
import support.runReplayUiTest

/**
 * Log detail on real ME7Logger logs of 8D0907551M cars (`example/me7/logs/me7`): what the log is linked to as
 * MxT knows it, which tools read it, and its raw header, from the revision's log list and after the app starts
 * again. Every log of this set states `PartNumber = 8D0907551M`, `SWVersion = 0002` and a `Log started at` line;
 * none states which BIN was flashed, so the Revision row says that. The Car row checks the log's ECU part number
 * against the car's (lime, coral, or amber "not checked" for a car without one); a MED9 log in the 551M car is
 * coral and not read by default; a DS1 log is checked against the car's VIN and the revisions' file names.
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

    private fun run(
        chooser: FakeFileChooser,
        nav: NavigationState,
        paint: Boolean = false,
        test: SkikoComposeUiTest.() -> Unit,
    ) = runReplayUiTest(size = Size(1700f, 1300f), testTimeout = 5.minutes, paint = paint) {
        showCarApp(chooser, nav)
        test()
    }

    private fun SkikoComposeUiTest.assertDetailOfFirstLog(car: LogsCar) {
        val log = car.fixture.logLibrary.list(car.id, 0).first { it.name == logs[0].name }
        assertEquals(logs[0].name, textUnderTag("log-detail-title"))
        assertEquals("ME7Logger · 2019-07-14 08:54 · 0:02", textUnderTag("log-detail-sub"))
        assertEquals("Test car · You", textUnderTag("log-linked-car-value"))
        assertEquals("Imported into this car by you. ECU 8D0907551M · SW 0002 in this log", textUnderTag("log-linked-car-how"))
        assertEquals("Rev. 0", textUnderTag("log-linked-revision-value"))
        assertEquals("Filed into Rev. 0 by you. ME7Logger logs don't say which file was flashed", textUnderTag("log-linked-revision-how"))
        assertEquals("The set Rev. 0 was built with", textUnderTag("log-linked-definitions-value"))
        assertEquals(xdf.name, textUnderTag("log-linked-definitions-how"))
        // The test car has no part number on record: the ECU check says so, in amber. MxT made no other fact here.
        assertEquals("Not checked: this car has no part number on record", textUnderTag("log-linked-car-verdict"))
        assertEquals("amber", markUnderTag("log-linked-car-verdict"))
        assertEquals("amber", markUnderTag("log-linked-car-dot"))
        for (row in listOf("revision", "definitions")) assertTrue(!tagExists("log-linked-$row-dot"), "no dot on $row")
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
            assertEquals("Import logs into Rev. 0", chooser.openTitles.single())
            val id = car.fixture.logLibrary.list(car.id, 0).first { it.name == logs[0].name }.id
            awaitTag("revision-log-detail-$id")
            onNodeWithTag("revision-log-detail-$id").performClick()
            awaitTag("log-detail-title")
            assertDetailOfFirstLog(car)

            // Used by: the tools that read all of R0's logs state what the log contributed and how many others they read with it.
            waitUntil(timeoutMillis = 30_000) { textUnderTag("log-used-by-ldrpid") == "Boost Control0 WOT rows · with 2 other logs →" }
            assertEquals("Boost Control0 WOT rows · with 2 other logs →", textUnderTag("log-used-by-ldrpid"))
            // Its 60 rows are all the MAF page claims.
            assertEquals("MAF60 rows read · with 2 other logs →", textUnderTag("log-used-by-closed-loop"))
            // VE Model reads it through the Alpha-N reader, which needs no requested pressure.
            assertEquals("VE Model60 rows read · with 2 other logs →", textUnderTag("log-used-by-ve-model"))

            // Raw header and signals: the file's own text.
            onNodeWithTag("log-detail-raw-toggle").performScrollTo().performClick()
            awaitTag("log-detail-raw")
            val raw = textUnderTag("log-detail-raw")!!
            assertTrue("Logfile created by ME7-Logger v1.20" in raw && "PartNumber  = 8D0907551M" in raw, raw.take(400))
            assertTrue("Signals (" in raw && "nmot" in raw, "the signal names are listed")

            // Used-by links open the right calibration step (and view for KFZW).
            onUi { nav.openCarSection(CarSection.LogDetail(id)) }
            awaitTag("log-used-by-ve-model")
            onNodeWithTag("log-used-by-ve-model").performClick()
            awaitStep("VE_MODEL", "3 logs from Rev. 0")

            onUi { nav.openCarSection(CarSection.LogDetail(id)) }
            awaitTag("log-used-by-ldrpid")
            onNodeWithTag("log-used-by-ldrpid").performClick()
            waitUntil(timeoutMillis = 30_000) {
                onAllNodesWithTag("step-BOOST_CONTROL").fetchSemanticsNodes().any {
                    it.config.getOrNull(SemanticsProperties.Selected) == true
                } && toolLogsLabel()?.startsWith("3 logs from Rev. 0") == true
            }

            onUi { nav.openCarSection(CarSection.LogDetail(id)) }
            awaitTag("log-used-by-kfzw")
            onNodeWithTag("log-used-by-kfzw").performClick()
            waitUntil(timeoutMillis = 30_000) {
                onAllNodesWithTag("step-TORQUE_TIMING").fetchSemanticsNodes().any {
                    it.config.getOrNull(SemanticsProperties.Selected) == true
                } && onAllNodesWithTag("torque-timing-pill-knock").fetchSemanticsNodes().any {
                    it.config.getOrNull(SemanticsProperties.Selected) == true
                } && toolLogsLabel()?.startsWith("3 logs from Rev. 0") == true
            }
            assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
        }

        car.reopen()
        val nav2 = NavigationState()
        run(FakeFileChooser(), nav2) {
            val id = car.fixture.logLibrary.list(car.id, 0).first { it.name == logs[0].name }.id
            onUi { nav2.openCarSection(CarSection.LogDetail(id)) }
            awaitTag("log-detail-title")
            assertDetailOfFirstLog(car)
        }
    }

    private fun SkikoComposeUiTest.awaitStep(step: String, logs: String) = waitUntil(timeoutMillis = 30_000) {
        onAllNodesWithTag("step-$step").fetchSemanticsNodes().any { it.config.getOrNull(SemanticsProperties.Selected) == true } &&
            toolLogsLabel()?.startsWith(logs) == true
    }

    @Test
    fun `a log tick kept for a step the app no longer has is ignored`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val chooser = FakeFileChooser()
            val nav = NavigationState()
            run(chooser, nav) {
                importIntoR0(chooser, nav, listOf(logs[0]))
                val log = car.fixture.logLibrary.list(car.id, 0).single()
                car.fixture.logLibrary.setChoice(car.id, "optimizer", CarLogLibraryRepository.ToolLogChoice(0, setOf(log.id)))
                onUi { nav.openCarSection(CarSection.LogDetail(log.id)) }
                waitUntil(timeoutMillis = 30_000) { textUnderTag("log-used-by-ldrpid")?.endsWith("WOT rows →") == true }
                assertTrue(!tagExists("log-used-by-optimizer"), "no step reads the tick: ${textUnderTag("log-used-by-optimizer")}")
                assertTrue("Signal Chain" !in screenText(), screenText())
            }
        }
    }

    @Test
    fun `a MED9 car's log links to VE Model only when its definition holds a VE map`() {
        val screenshots = System.getenv("MXT_LOG_DETAIL_SCREENSHOTS") == "1"
        LogsCar.install(EcuPlatform.MED9, ReplayFixtures.MED9_BIN, ReplayFixtures.MED9_XDF).use { car ->
            val chooser = FakeFileChooser()
            val nav = NavigationState()
            run(chooser, nav, paint = screenshots) {
                fun capture(state: String) {
                    if (!screenshots) return
                    onNodeWithText("Used by").performScrollTo()
                    val folder = File("build/reports/log-detail").apply { mkdirs() }
                    javax.imageio.ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(folder, "med9-$state.png"))
                }
                importIntoR0(chooser, nav, listOf(med9Log))
                val log = car.fixture.logLibrary.list(car.id, 0).single()
                onUi { nav.openCarSection(CarSection.LogDetail(log.id)) }
                awaitTag("log-detail-title")
                onNodeWithTag("log-used-by-ve-model").assertDoesNotExist()
                onUi { assertTrue(!nav.openStep(CalibrationStepId.VE_MODEL), "The loaded definition has no VE map") }
                capture("without-ve")
                val withVe = java.nio.file.Files.createTempFile("mxt-med9-with-ve", ".xdf").toFile()
                try {
                    val extra = """
                        <XDFCONSTANT>
                          <title>KFURL</title>
                          <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16"/>
                          <MATH equation="X"><VAR id="X"/></MATH>
                        </XDFCONSTANT>
                    """.trimIndent()
                    withVe.writeText(ReplayFixtures.MED9_XDF.readText().replace("</XDFFORMAT>", "$extra\n</XDFFORMAT>"))
                    onUi {
                        val entry = car.fixture.controller.addDefinition(car.id, data.project.CarDefinitions(xdf = withVe.path))
                        car.fixture.controller.useDefinition(entry.id)
                    }
                    awaitTag("log-used-by-ve-model")
                    capture("with-ve")
                    onNodeWithTag("log-used-by-ve-model").performClick()
                    awaitStep("VE_MODEL", "1 log from Rev. 0")
                } finally {
                    withVe.delete()
                }
            }
        }
    }

    @Test
    fun `VE Model and Boost Control each keep their own choice of logs`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val chooser = FakeFileChooser()
            val nav = NavigationState()
            run(chooser, nav) {
                importIntoR0(chooser, nav, listOf(logs[0], logs[1]))
                val first = car.fixture.logLibrary.list(car.id, 0).first { it.name == logs[0].name }.id
                val second = car.fixture.logLibrary.list(car.id, 0).first { it.name == logs[1].name }.id
                fun open(step: CalibrationStepId, label: String) {
                    onUi { nav.openStep(step) }
                    awaitStep(step.name, label)
                }
                /** The Change logs dialog of the open tool ticks [ticked] and not [other]. */
                fun assertPick(ticked: String, other: String) {
                    onNodeWithTag("tool-logs-change").performClick()
                    awaitTag("change-logs-check-$other")
                    onNodeWithTag("change-logs-check-$ticked").assertIsOn()
                    onNodeWithTag("change-logs-check-$other").assertIsOff()
                    onNodeWithTag("change-logs-cancel").performClick()
                    waitForIdle()
                }

                open(CalibrationStepId.VE_MODEL, "2 logs from Rev. 0")
                keepOnly(logs[0].name)
                open(CalibrationStepId.VE_MODEL, "1 log from Rev. 0")
                open(CalibrationStepId.BOOST_CONTROL, "2 logs from Rev. 0")

                keepOnly(logs[1].name)
                open(CalibrationStepId.BOOST_CONTROL, "1 log from Rev. 0")
                assertPick(ticked = second, other = first)
                open(CalibrationStepId.VE_MODEL, "1 log from Rev. 0")
                assertPick(ticked = first, other = second)
            }
        }
    }

    private fun SkikoComposeUiTest.importIntoR0(chooser: FakeFileChooser, nav: NavigationState, files: List<File>) {
        onUi { nav.openCarSection(CarSection.RevisionLogs(0)) }
        awaitTag("revision-logs-import")
        chooser.queueOpenMultiple(files)
        onNodeWithTag("revision-logs-import").performClick()
        waitForIdle()
    }

    private val med9Log = File("example/med9/logs/ldrpid_log.csv")

    /** Imports [files] into R0 of a 551M car with [partNumber] on record and returns the Car row's verdict, mark and dot of [open]. */
    private fun carRowOf(partNumber: String?, files: List<File>, open: File): Triple<String?, String?, String?> {
        return LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = partNumber).use { car ->
            val chooser = FakeFileChooser()
            val nav = NavigationState()
            var row: Triple<String?, String?, String?>? = null
            run(chooser, nav) {
                importIntoR0(chooser, nav, files)
                val log = car.fixture.logLibrary.list(car.id, 0).first { it.name == open.name }
                onUi { nav.openCarSection(CarSection.LogDetail(log.id)) }
                awaitTag("log-detail-title")
                row = Triple(textUnderTag("log-linked-car-verdict"), markUnderTag("log-linked-car-verdict"), markUnderTag("log-linked-car-dot"))
            }
            row!!
        }
    }

    @Test
    fun `the Car row checks the log's ECU part number against the car's - lime, coral, or amber without a part number on record`() {
        // logs[0] states PartNumber = 8D0907551M.
        assertEquals(Triple("ECU in the log is this car's", "lime", "lime"), carRowOf("8D0907551M", listOf(logs[0]), logs[0]))
        assertEquals(Triple("ECU in the log is not this car's", "coral", "coral"), carRowOf("06A906012AE", listOf(logs[0]), logs[0]))
        assertEquals(
            Triple("Not checked: this car has no part number on record", "amber", "amber"), carRowOf(null, listOf(logs[0]), logs[0]),
        )
    }

    /** MED9 `ldrpid_log.csv` states `PartNumber = 1K0907115S`, `SWVersion = 0001` (public, generated); the car's BIN is 8D0907551M. */
    @Test
    fun `a MED9 log in the 551M car is imported, coral, left out of the default set and listed unchecked in Change logs`() {
        val car = LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M")
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            importIntoR0(chooser, nav, listOf(med9Log, logs[0]))
            val store = car.fixture.logLibrary
            val med9 = store.list(car.id, 0).first { it.name == med9Log.name }
            val me7 = store.list(car.id, 0).first { it.name == logs[0].name }
            assertEquals(2, store.count(car.id, 0), "the MED9 log is the same kind as an ME7 log: it is imported")

            onUi { nav.openCarSection(CarSection.LogDetail(med9.id)) }
            awaitTag("log-detail-title")
            assertEquals("Imported into this car by you. ECU 1K0907115S · SW 0001 in this log", textUnderTag("log-linked-car-how"))
            assertEquals("ECU in the log is not this car's", textUnderTag("log-linked-car-verdict"))
            assertEquals("coral", markUnderTag("log-linked-car-verdict"))
            assertEquals("coral", markUnderTag("log-linked-car-dot"))
            assertEquals("Filed into Rev. 0 by you. ME7Logger logs don't say which file was flashed", textUnderTag("log-linked-revision-how"))
            assertTrue(!tagExists("log-detail-banner"), "a log with no flash field has no banner")
            // Used by: the tools read only the 551M log.
            assertTrue(textUnderTag("log-used-by-none") != null, "no tool reads the MED9 log by default")

            onUi { nav.openCarSection(CarSection.LogDetail(me7.id)) }
            waitUntil(timeoutMillis = 30_000) { textUnderTag("log-detail-title") == logs[0].name }
            assertEquals("ECU in the log is this car's", textUnderTag("log-linked-car-verdict"))
            assertEquals("lime", markUnderTag("log-linked-car-dot"))
            waitUntil(timeoutMillis = 30_000) { textUnderTag("log-used-by-ldrpid") == "Boost Control0 WOT rows →" }
            assertEquals("Boost Control0 WOT rows →", textUnderTag("log-used-by-ldrpid"))

            // The default "N logs from R0" leaves the MED9 log out; Change logs lists it, not ticked, with the reason.
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("1 log from Rev. 0") == true }
            onNodeWithTag("tool-logs-change").performClick()
            awaitTag("change-logs-row-${med9.id}")
            onNodeWithTag("change-logs-check-${med9.id}").assertIsOff()
            onNodeWithTag("change-logs-check-${me7.id}").assertIsOn()
            assertEquals("ECU in the log is not this car's", textUnderTag("change-logs-other-ecu-${med9.id}"))
            assertEquals("coral", markUnderTag("change-logs-other-ecu-${med9.id}"))
            assertTrue(!tagExists("change-logs-other-ecu-${me7.id}"), "the 551M log carries no reason")
            // Ticked by hand, it is read.
            onNodeWithTag("change-logs-check-${med9.id}").performClick()
            onNodeWithTag("change-logs-apply").performClick()
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true }
        }
    }

    @Test
    fun `a revision with only a MED9 log in the 551M car says which log it did not read and why`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = "8D0907551M")
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            importIntoR0(chooser, nav, listOf(med9Log))
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("No logs in Rev. 0 for this car's ECU") == true }
            assertEquals(
                "No logs in Rev. 0 for this car's ECU. Not read: ${med9Log.name} (ECU in the log is not this car's)", toolLogsLabel(),
            )
        }
    }

    @Test
    fun `a MED9 log in a car without a part number on record is not checked, and is read like any ME7Logger log`() {
        val car = LogsCar.install(EcuPlatform.ME7, bin, xdf)
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            importIntoR0(chooser, nav, listOf(med9Log, logs[0]))
            val med9 = car.fixture.logLibrary.list(car.id, 0).first { it.name == med9Log.name }
            onUi { nav.openCarSection(CarSection.LogDetail(med9.id)) }
            awaitTag("log-detail-title")
            assertEquals("Not checked: this car has no part number on record", textUnderTag("log-linked-car-verdict"))
            assertEquals("amber", markUnderTag("log-linked-car-verdict"))
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true }
        }
    }

    /**
     * A fresh 551M car (part number on record unless [partNumber] is null) whose Boost Control reads one hand-picked log
     * (`logs[0]`) of R0's two (`logs[0]`, `logs[1]`); [test] then imports `med9Log` and `logs[2]` into it.
     */
    private fun withHandPick(partNumber: String?, test: SkikoComposeUiTest.(car: LogsCar, chooser: FakeFileChooser, nav: NavigationState) -> Unit) {
        val car = LogsCar.install(EcuPlatform.ME7, bin, xdf, partNumber = partNumber)
        val chooser = FakeFileChooser()
        val nav = NavigationState()
        run(chooser, nav) {
            importIntoR0(chooser, nav, listOf(logs[0], logs[1]))
            onUi { nav.openStep(CalibrationStepId.BOOST_CONTROL) }
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true }
            keepOnly(logs[0].name)
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("1 log from Rev. 0") == true }
            test(car, chooser, nav)
        }
    }

    private fun SkikoComposeUiTest.logNamed(car: LogsCar, file: File) = car.fixture.logLibrary.list(car.id, 0).first { it.name == file.name }

    /** Change logs lists MED9 unticked with the other-ECU reason, the 551M logs as the hand pick left them plus [c] ticked. */
    private fun SkikoComposeUiTest.assertPickAfterImport(car: LogsCar) {
        val med9 = logNamed(car, med9Log)
        val a = logNamed(car, logs[0])
        val b = logNamed(car, logs[1])
        val c = logNamed(car, logs[2])
        assertEquals(4, car.fixture.logLibrary.count(car.id, 0), "the MED9 log and the third 551M log are both imported")
        for (log in listOf(med9, a, b, c)) awaitTag("change-logs-row-${log.id}")
        onNodeWithTag("change-logs-check-${med9.id}").assertIsOff()
        assertEquals("ECU in the log is not this car's", textUnderTag("change-logs-other-ecu-${med9.id}"))
        assertEquals("coral", markUnderTag("change-logs-other-ecu-${med9.id}"))
        onNodeWithTag("change-logs-check-${c.id}").assertIsOn()
        onNodeWithTag("change-logs-check-${a.id}").assertIsOn()
        onNodeWithTag("change-logs-check-${b.id}").assertIsOff()
    }

    private fun SkikoComposeUiTest.assertBoostControlDoesNotReadMed9(car: LogsCar, nav: NavigationState) {
        val med9 = logNamed(car, med9Log)
        onUi { nav.openCarSection(CarSection.LogDetail(med9.id)) }
        awaitTag("log-detail-title")
        assertTrue(!tagExists("log-used-by-ldrpid"), "Boost Control does not read the MED9 log")
    }

    @Test
    fun `an import on the tool's log bar into a hand pick leaves a MED9 log unticked in the 551M car and ticks the 551M log`() {
        withHandPick("8D0907551M") { car, chooser, nav ->
            val results = importOnTool(chooser, listOf(med9Log, logs[2]))
            assertEquals(2, results.count { it.startsWith("Imported ") }, "both logs are imported: $results")
            // A + the imported 551M log; on master the MED9 log is read too ("3 logs from R0").
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true || toolLogsLabel()?.startsWith("3 logs from Rev. 0") == true }
            assertEquals("2 logs from Rev. 0", toolLogsLabel()?.substringBefore(" · "))
            onNodeWithTag("tool-logs-change").performClick()
            assertPickAfterImport(car)
            onNodeWithTag("change-logs-cancel").performClick()
            waitForIdle()
            assertBoostControlDoesNotReadMed9(car, nav)
        }
    }

    @Test
    fun `an import in the Change logs dialog into a hand pick leaves a MED9 log unticked in the 551M car and ticks the 551M log`() {
        withHandPick("8D0907551M") { car, chooser, nav ->
            onNodeWithTag("tool-logs-change").performClick()
            awaitTag("change-logs-import-0")
            chooser.queueOpenMultiple(listOf(med9Log, logs[2]))
            onNodeWithTag("change-logs-import-0").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 30_000) { car.fixture.logLibrary.count(car.id, 0) == 4 }
            assertPickAfterImport(car)
            onNodeWithTag("change-logs-apply").performClick()
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true }
            // The pick the dialog applied still leaves the MED9 log unticked.
            onNodeWithTag("tool-logs-change").performClick()
            assertPickAfterImport(car)
            onNodeWithTag("change-logs-cancel").performClick()
            waitForIdle()
            assertBoostControlDoesNotReadMed9(car, nav)
        }
    }

    @Test
    fun `an import on the tool's log bar into a hand pick in a car without a part number on record still ticks the MED9 log, which is not checked`() {
        withHandPick(null) { car, chooser, _ ->
            val results = importOnTool(chooser, listOf(med9Log))
            assertEquals(1, results.count { it.startsWith("Imported ") }, "$results")
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true }
            onNodeWithTag("tool-logs-change").performClick()
            val med9 = logNamed(car, med9Log)
            awaitTag("change-logs-row-${med9.id}")
            onNodeWithTag("change-logs-check-${med9.id}").assertIsOn()
            assertTrue(!tagExists("change-logs-other-ecu-${med9.id}"), "a log that could not be checked carries no other-ECU reason")
            onNodeWithTag("change-logs-cancel").performClick()
        }
    }

    @Test
    fun `an import in the Change logs dialog into a hand pick in a car without a part number on record still ticks the MED9 log, which is not checked`() {
        withHandPick(null) { car, chooser, _ ->
            onNodeWithTag("tool-logs-change").performClick()
            awaitTag("change-logs-import-0")
            chooser.queueOpenMultiple(listOf(med9Log))
            onNodeWithTag("change-logs-import-0").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 30_000) { car.fixture.logLibrary.count(car.id, 0) == 3 }
            val med9 = logNamed(car, med9Log)
            awaitTag("change-logs-row-${med9.id}")
            onNodeWithTag("change-logs-check-${med9.id}").assertIsOn()
            assertTrue(!tagExists("change-logs-other-ecu-${med9.id}"), "a log that could not be checked carries no other-ECU reason")
            onNodeWithTag("change-logs-apply").performClick()
            waitUntil(timeoutMillis = 30_000) { toolLogsLabel()?.startsWith("2 logs from Rev. 0") == true }
        }
    }

    /**
     * DS1 line 1 is `DS1 firmware, VIN, ECU id text, modified flag, Last flash:<path>`; the expected values are read from
     * the raw line here, never written down (private data). Two cars of the same BIN differ only in VIN and revisions.
     */
    private class Ds1Facts(val ds1: File, val vin: String, val lastFlash: String, val flashBase: String)

    private fun ds1Facts(): Pair<Ds1Facts, LdrpidW4.Pair> {
        val pair = LdrpidW4.med17Pairs().first()
        val ds1 = pair.platform.logs.map(PrivateTestData::file).first()
        val fields = ds1.readLines(Charsets.ISO_8859_1).first().split(",")
        val vin = fields[1].trim()
        val lastFlash = fields[4].trim().removePrefix("Last flash:").trim()
        assertTrue(vin.isNotEmpty() && lastFlash.isNotEmpty(), "the raw line carries both")
        return Ds1Facts(ds1, vin, lastFlash, lastFlash.replace('\\', '/').substringAfterLast('/')) to pair
    }

    /** The Car and Revision rows, banner and marks of the DS1 log in a 404E car prepared by [prepare]. */
    private class Ds1Screen(
        val carVerdict: String?, val carMark: String?, val carDot: String?,
        val revisionValue: String?, val revisionVerdict: String?, val revisionMark: String?, val revisionDot: String?,
        val banner: String?, val addRevisionButton: String?, val screen: String,
    )

    private fun ds1Screen(prepare: (LogsCar, Ds1Facts, File) -> Unit, vin: String?): Ds1Screen {
        val (facts, pair) = ds1Facts()
        val binFile = PrivateTestData.file(pair.bin)
        return LogsCar.install(EcuPlatform.MED17, binFile, PrivateTestData.file(pair.platform.xdf), vin = vin).use { car ->
            prepare(car, facts, binFile)
            val chooser = FakeFileChooser()
            val nav = NavigationState()
            var out: Ds1Screen? = null
            run(chooser, nav) {
                importIntoR0(chooser, nav, listOf(facts.ds1))
                val log = car.fixture.logLibrary.list(car.id, 0).single()
                onUi { nav.openCarSection(CarSection.LogDetail(log.id)) }
                awaitTag("log-detail-title")
                assertEquals("Imported into this car by you. VIN ${facts.vin} in this log", textUnderTag("log-linked-car-how"))
                assertEquals("Filed into Rev. 0 by you. Last flash in this log: ${facts.lastFlash}", textUnderTag("log-linked-revision-how"))
                assertTrue(textUnderTag("log-detail-sub")!!.startsWith("Dyno Spectrum"), textUnderTag("log-detail-sub"))
                assertTrue(!tagExists("log-used-by-ve-model"), "MED17 has no VE Model step")
                out = Ds1Screen(
                    textUnderTag("log-linked-car-verdict"), markUnderTag("log-linked-car-verdict"), markUnderTag("log-linked-car-dot"),
                    textUnderTag("log-linked-revision-value"), textUnderTag("log-linked-revision-verdict"),
                    markUnderTag("log-linked-revision-value") ?: markUnderTag("log-linked-revision-verdict"), markUnderTag("log-linked-revision-dot"),
                    textUnderTag("log-detail-banner-text"),
                    // The merged node's own text: the button draws its label in capitals under it.
                    onAllNodesWithTag("log-detail-add-revision").fetchSemanticsNodes().firstOrNull()
                        ?.config?.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text,
                    screenText(),
                )
            }
            out!!
        }
    }

    private fun nameRevisions(car: LogsCar, binFile: File, base: String, second: Boolean, namedNumbers: Set<Int>) {
        if (second) car.fixture.store.importRevision(car.id, binFile, "Second", null, false)
        car.edit { c -> c.copy(revisions = c.revisions.map { if (it.number in namedNumbers) it.copy(sourceFileName = base) else it }) }
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 log in the 404E car is checked against the car's VIN - lime when it is the car's, coral when not, amber without a VIN on record`() {
        val match = ds1Screen({ _, _, _ -> }, vin = ds1Facts().first.vin)
        assertEquals("VIN in the log is this car's", match.carVerdict)
        assertEquals(listOf("lime", "lime"), listOf(match.carMark, match.carDot))

        val other = ds1Screen({ _, _, _ -> }, vin = "ZZZ00000000000001")
        assertEquals("VIN in the log is not this car's", other.carVerdict)
        assertEquals(listOf("coral", "coral"), listOf(other.carMark, other.carDot))

        val none = ds1Screen({ _, _, _ -> }, vin = null)
        assertEquals("VIN not checked: this car has no VIN on record", none.carVerdict)
        assertEquals(listOf("amber", "amber"), listOf(none.carMark, none.carDot))
    }

    @Test
    @RequiresPrivateTestData
    fun `a DS1 log's last-flashed file name is matched against the revisions - one match is lime, mismatch is coral, none is Unknown with a banner, several say which`() {
        val matched = ds1Screen({ car, f, bin -> nameRevisions(car, bin, f.flashBase, second = true, namedNumbers = setOf(0)) }, vin = null)
        assertEquals("Rev. 0", matched.revisionValue)
        assertEquals("Last-flashed file has the name of Rev. 0's file", matched.revisionVerdict)
        assertEquals(listOf("lime", "lime"), listOf(matched.revisionMark, matched.revisionDot))
        assertEquals(null, matched.banner)

        val mismatched = ds1Screen({ car, f, bin -> nameRevisions(car, bin, f.flashBase, second = true, namedNumbers = setOf(1)) }, vin = null)
        assertEquals("Rev. 0", mismatched.revisionValue)
        assertEquals("Filed under Rev. 0, but last-flashed file has the name of Rev. 1's file", mismatched.revisionVerdict)
        assertEquals(listOf("coral", "coral"), listOf(mismatched.revisionMark, mismatched.revisionDot))
        assertEquals(null, mismatched.banner)

        val none = ds1Screen({ _, _, _ -> }, vin = null)
        assertEquals("Unknown", none.revisionValue)
        assertEquals("coral", none.revisionMark)
        assertEquals("coral", none.revisionDot)
        assertEquals("Last-flashed file's name isn't one of this car's revisions", none.banner)
        assertEquals("Add file as Rev. 1", none.addRevisionButton)

        val several = ds1Screen({ car, f, bin -> nameRevisions(car, bin, f.flashBase, second = true, namedNumbers = setOf(0, 1)) }, vin = null)
        assertEquals("Unknown: the name matches Rev. 0 and Rev. 1", several.revisionValue)
        assertEquals("coral", several.revisionMark)
        assertEquals(null, several.banner)
    }
}
