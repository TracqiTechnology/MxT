package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.keepOnly
import replay.RevisionLogsInteractions.reloadTool
import replay.RevisionLogsInteractions.screenText
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.ClosedOpenLoopW8.exists
import replay.ClosedOpenLoopW8.expectedRows
import replay.ClosedOpenLoopW8.kgh
import replay.ClosedOpenLoopW8.openMlhfmTab
import replay.ClosedOpenLoopW8.shownRows
import replay.ClosedOpenLoopW8.textExists
import replay.ClosedOpenLoopW8.waitFor
import replay.ClosedOpenLoopW8.word
import replay.FuelingBandTestHelpers.bandHasText
import replay.FuelingBandTestHelpers.clickFuelingBandWrite
import replay.FuelingBandTestHelpers.isBandWriteEnabled
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * W8 sessions through the app shell ([MxTApp]) and its real wiring; the only seam is the file picker's answer.
 * ME7 closed and open loop are covered by `ClosedLoopReplayE2ETest`, `OpenLoopReplayE2ETest` and
 * `ReplayOpenLoopWriteReasonTest`. Neither Motronic nor MED9 has a tuned BIN. Expected values and their
 * derivations are in [ClosedOpenLoopW8].
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class ClosedOpenLoopW8ReplayTest {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        /** Open Loop's second bar (the Zeitronix log) has its own tags. */
        const val AFR_BAR = "tool-logs-afr"
        const val WHERE_COLUMNS_ARE_SET = "Column names are set in Setup → Log Headers."
        const val WRITE_QUESTION = "Are you sure you want to write MLHFM to the binary?"
        const val CONFIGURE_LOGS = "Configure the MLHFM map definition in Setup to load logs."
        const val CONFIGURE_MAP = "Load a BIN and select its MLHFM map in Setup → Map Definitions."
        val rows = ClosedOpenLoopW8.ROWS_CHECKED
        val region = ClosedOpenLoopW8.MLHFM until ClosedOpenLoopW8.MLHFM + 2 * ClosedOpenLoopW8.ROWS
    }

    // ── Motronic ──────────────────────────────────────────────────────────

    @Test
    fun `Motronic session - closed loop writes MLHFM, open loop corrects that curve, write and reopen`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            val xdf = File(ClosedOpenLoopW8.MOTRONIC_XDF)
            val closedLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG)
            val openLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.OPEN_LOG)
            val afrLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.AFR_LOG)

            motronic(xdf, File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                assertEquals(
                    rows.map { it.stockWord }, rows.map { word(stock, it.bin) },
                    "the BIN is not the one the expected values are derived from"
                )
                assertFiltersOfTheProfile(s)
                val chooser = FakeFileChooser()
                var afterOpenLoop = stock

                app(chooser) {
                    // ── 1. Closed loop ──
                    openStep(CalibrationStepId.CLOSED_LOOP)
                    assertTrue(!exists("cl-platform-unavailable"), "Motronic has an MLHFM: no platform refusal")
                    importOnTool(chooser, listOf(closedLog))
                    assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
                    awaitLabel("1 log from Rev. 0")
                    openMlhfmTab("cl-tab-0")
                    assertEquals(expectedRows { it.closedShown }, shownRows(), "closed-loop corrected MLHFM on screen")

                    // The map those numbers were computed from, as the app reads the stock BIN.
                    val mlhfm = s.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("the profile selected no MLHFM map")
                    assertEquals(ClosedOpenLoopW8.MLHFM, mlhfm.zAxis.address, "MLHFM address")
                    assertCurve("stock", s, rows.map { it.stockWord })

                    // ── 2. Write it ──
                    clickFuelingBandWrite("cl-write-band")
                    onNodeWithText(WRITE_QUESTION).assertExists()
                    onNodeWithTag("cl-write-confirm-yes").performClick()
                    waitForIdle()
                    val afterClosedLoop = s.bytes()
                    assertWrite("closed-loop write", stock, afterClosedLoop, ClosedOpenLoopW8.CLOSED_WRITE)

                    // ── 3. The app's own re-parse ──
                    s.awaitShownMatchesDisk(listOf(mlhfm))
                    assertCurve("after the closed-loop write", s, rows.map { it.closedWord })
                    awaitRows("closed-loop screen after the re-parse") { it.afterClosed }
                    assertWritten("closed-loop write, once the screen has re-read it", "cl-write-band")

                    // ── 4. Point the injector header at the one the logs have ──
                    chooseLogInjectorHeader()

                    // ── 5. Open loop, on the curve closed loop just wrote ──
                    openStep(CalibrationStepId.OPEN_LOOP)
                    assertTrue(!exists("ol-platform-unavailable"), "Motronic has an MLHFM: no platform refusal")
                    // The ME7 log closed loop read is there without a dialog. The Zeitronix export goes with the other one.
                    awaitLabel("1 log from Rev. 0")
                    importOnTool(chooser, listOf(openLog, afrLog), prefix = AFR_BAR)
                    awaitLabel("2 logs from Rev. 0")
                    assertEquals(listOf("Import logs into Rev. 0", "Import logs into Rev. 0"), chooser.openTitles)
                    awaitLabel("1 log from Rev. 0", AFR_BAR)
                    openMlhfmTab("ol-tab-0")
                    awaitRows("open-loop corrected MLHFM on screen") { it.openShown }

                    clickFuelingBandWrite("ol-write-band")
                    afterOpenLoop = s.bytes()
                    assertWrite("open-loop write", afterClosedLoop, afterOpenLoop, ClosedOpenLoopW8.OPEN_WRITE)

                    s.awaitShownMatchesDisk(listOf(mlhfm))
                    assertCurve("after the open-loop write", s, rows.map { it.openWord })
                    awaitRows("open-loop screen after the re-parse") { it.afterOpen }
                    assertWritten("open-loop write, once the screen has re-read it", "ol-write-band")
                }

                // ── 6. Reopen the written BIN ──
                motronic(xdf, s.binFile) { fresh ->
                    assertContentEquals(afterOpenLoop, fresh.bytes(), "the reopened BIN is the written one")
                    assertCurve("after reopening", fresh, rows.map { it.openWord })
                    val again = FakeFileChooser()
                    app(again) {
                        openStep(CalibrationStepId.CLOSED_LOOP)
                        assertTrue(!textExists("MLHFM is not in this definition"), "the MLHFM map is configured")
                        onNodeWithTag("tool-logs-import").assertIsEnabled()
                        importOnTool(again, listOf(closedLog))
                        openMlhfmTab("cl-tab-0")
                        awaitRows("closed-loop screen on the reopened BIN") { it.reopened }
                    }
                    assertContentEquals(afterOpenLoop, fresh.bytes(), "looking changes nothing")
                }
            }
        }
    }

    @Test
    fun `Motronic Correction tab writes the same curves and keeps its status through the re-read`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            val xdf = File(ClosedOpenLoopW8.MOTRONIC_XDF)
            val closedLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG)
            val openLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.OPEN_LOG)
            val afrLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.AFR_LOG)
            motronic(xdf, File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                var afterClosedLoop = stock
                val closedChooser = FakeFileChooser()
                app(closedChooser) {
                    openStep(CalibrationStepId.CLOSED_LOOP)
                    importOnTool(closedChooser, listOf(closedLog))
                    openMlhfmTab("cl-tab-0")
                    val mlhfm = s.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("the profile selected no MLHFM map")
                    onNodeWithTag("cl-tab-1").performClick()
                    waitForIdle()
                    clickFuelingBandWrite("cl-write-band")
                    onNodeWithTag("cl-write-confirm-yes").performClick()
                    waitForIdle()
                    afterClosedLoop = s.bytes()
                    assertWrite("closed-loop Correction tab", stock, afterClosedLoop, ClosedOpenLoopW8.CLOSED_WRITE)
                    s.awaitShownMatchesDisk(listOf(mlhfm))
                    assertCurve("after the closed-loop Correction tab write", s, rows.map { it.closedWord })
                    assertTrue(waitFor(30_000) { isBandWriteEnabled("cl-write-band") }, "the correction never came back")
                    assertWritten("closed-loop Correction tab, once the screen has re-read it", "cl-write-band")
                    openMlhfmTab("cl-tab-0")
                    awaitRows("closed-loop screen after the Correction tab write") { it.afterClosed }
                }

                // Open loop starts from the closed-loop-written BIN, opened afresh.
                motronic(xdf, s.binFile) { second ->
                    assertContentEquals(afterClosedLoop, second.bytes(), "the reopened BIN is the closed-loop-written one")
                    assertCurve("reopened after the closed-loop write", second, rows.map { it.closedWord })
                    var afterOpenLoop = afterClosedLoop
                    val openChooser = FakeFileChooser()
                    app(openChooser) {
                        chooseLogInjectorHeader()
                        openStep(CalibrationStepId.OPEN_LOOP)
                        importOnTool(openChooser, listOf(openLog))
                        importOnTool(openChooser, listOf(afrLog), prefix = AFR_BAR)
                        openMlhfmTab("ol-tab-0")
                        awaitRows("open-loop corrected MLHFM on screen") { it.openShown }
                        val mlhfm = second.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("the profile selected no MLHFM map")
                        onNodeWithTag("ol-tab-1").performClick()
                        waitForIdle()
                        clickFuelingBandWrite("ol-write-band")
                        afterOpenLoop = second.bytes()
                        assertWrite("open-loop Correction tab", afterClosedLoop, afterOpenLoop, ClosedOpenLoopW8.OPEN_WRITE)
                        second.awaitShownMatchesDisk(listOf(mlhfm))
                        assertCurve("after the open-loop Correction tab write", second, rows.map { it.openWord })
                        assertTrue(waitFor(30_000) { isBandWriteEnabled("ol-write-band") }, "the correction never came back")
                        assertWritten("open-loop Correction tab, once the screen has re-read it", "ol-write-band")
                        openMlhfmTab("ol-tab-0")
                        awaitRows("open-loop screen after the Correction tab write") { it.afterOpen }
                    }
                    motronic(xdf, second.binFile) { third ->
                        assertContentEquals(afterOpenLoop, third.bytes(), "the reopened BIN is the open-loop-written one")
                        assertCurve("reopened after the open-loop write", third, rows.map { it.openWord })
                    }
                }
            }
        }
    }

    /** The tuner's logs name the injector time ti_b1; the profile expects ti_w (Configuration → Log Headers). */
    private fun SkikoComposeUiTest.chooseLogInjectorHeader() {
        openRail("Setup")
        onNode(hasText("customized", substring = true) and hasClickAction()).performScrollTo().performClick()
        waitForIdle()
        onNode(hasSetTextAction() and hasText("ti_w")).performScrollTo().performTextReplacement("ti_b1")
        waitForIdle()
        assertEquals(
            "ti_b1",
            ReplayHarness.currentFixture().workspace.state.value.logHeaders[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]
        )
    }

    /** The success status of a Write button is still there after the screen has recalculated from the new BIN. */
    private fun SkikoComposeUiTest.assertWritten(what: String, bandTag: String) {
        assertTrue(bandHasText(bandTag, "Written successfully"), "$what: expected Written successfully in $bandTag")
    }

    @Test
    fun `a new MAF housing opens on the starting curve with logs picked, and the band writes the curve chosen`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            val log = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG)
            motronic(File(ClosedOpenLoopW8.MOTRONIC_XDF), File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()

                app(chooser) {
                    openStep(CalibrationStepId.CLOSED_LOOP)
                    importOnTool(chooser, listOf(log))
                    awaitLabel("1 log from Rev. 0")
                    openMlhfmTab("cl-tab-0")
                    fun pick(picker: String, option: String) {
                        onNodeWithTag(picker).performScrollTo().performClick()
                        waitForIdle()
                        onNodeWithTag("$picker-option-$option").performClick()
                        waitForIdle()
                    }
                    pick("maf-housing-on-car", "70 mm")
                    pick("maf-housing-in-file", "Stock 62 mm")
                    assertTrue(waitFor(30_000) { exists("cl-curve-choice-log") }, "the logs offer a second curve")

                    // 305 kg/h at 62 mm is 388.8 kg/h at 70 mm; the logs' trims are no part of it.
                    fun shownAtTheTop() = tagText("mlhfm-calculated-cell-178-0").toDouble()
                    assertEquals(305.0 * (70.0 * 70.0) / (62.0 * 62.0), shownAtTheTop(), 0.1)
                    val starting = shownRows()
                    onNodeWithTag("cl-curve-choice-log").performScrollTo().performClick()
                    assertTrue(waitFor(30_000) { shownRows() != starting }, "the log correction of the starting curve")
                    onNodeWithTag("cl-curve-choice-starting").performScrollTo().performClick()
                    waitForIdle()
                    assertEquals(starting, shownRows())

                    clickFuelingBandWrite("cl-write-band")
                    onNodeWithTag("cl-write-confirm-yes").performClick()
                    waitForIdle()
                    val written = s.bytes()
                    rows.forEach { row ->
                        val flow = word(stock, row.bin) * 0.125 - 200.0
                        val scaled = if (flow <= 0.0) flow else flow * (70.0 * 70.0) / (62.0 * 62.0)
                        val expected = (scaled + 200.0) / 0.125
                        assertEquals(expected, word(written, row.bin).toDouble(), 1.0, "row ${row.bin}")
                    }
                    // Read again, the file's curve is the car's housing's: one curve, corrected by the logs as ever.
                    assertTrue(waitFor(120_000) { !exists("cl-curve-choice-log") && exists("mlhfm-calculated-cell-178-0") })
                    assertTrue(tagText("maf-housing-in-file").startsWith("70 mm"), tagText("maf-housing-in-file"))
                }
            }
        }
    }

    private fun motronic(xdf: File, bin: File, session: (ReplaySession) -> Unit) =
        ClosedOpenLoopW8.open(xdf, bin, ClosedOpenLoopW8.MOTRONIC_PROFILE).use(session)

    private fun assertFiltersOfTheProfile(s: ReplaySession) {
        val closed = s.fixture.settings.loadClosedLoopSettings()
        assertEquals(listOf(0.0, 0.0, 50.0), listOf(closed.minThrottleAngle, closed.minRpm, closed.maxDerivative))
        val open = s.fixture.settings.loadOpenLoopSettings()
        assertEquals(listOf(80.0, 2000.0, 16.0), listOf(open.minThrottleAngle, open.minRpm, open.maxAfr))
        assertEquals(listOf(75, 150), listOf(open.minMe7Points, open.minAfrPoints))
    }

    /** The MLHFM the app's parser shows holds [words] at the checked rows, on the M38x voltage steps. */
    private fun assertCurve(what: String, s: ReplaySession, words: List<Int>) {
        val def = s.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("$what: no MLHFM map selected")
        val map = s.shown(def)
        assertEquals(ClosedOpenLoopW8.ROWS, map.zAxis.size, "$what: MLHFM rows")
        rows.forEachIndexed { i, row ->
            assertEquals(row.bin * ClosedOpenLoopW8.VOLTS_PER_ROW, map.yAxis[row.bin], 1e-9, "$what: volts of row ${row.bin}")
            assertEquals(kgh(words[i]), map.zAxis[row.bin][0], 1e-9, "$what: kg/h of row ${row.bin}")
        }
        for (r in ClosedOpenLoopW8.ZERO_ROWS) assertEquals(0.0, map.zAxis[r][0], 1e-9, "$what: row $r")
    }

    /** The whole curve's literal words in the file, and the bytes either side of it as they were. */
    private fun assertWrite(what: String, before: ByteArray, after: ByteArray, write: ClosedOpenLoopW8.Write) {
        assertContentEquals(
            ByteArray(ClosedOpenLoopW8.MLHFM - ClosedOpenLoopW8.BEFORE_MLHFM),
            after.copyOfRange(ClosedOpenLoopW8.BEFORE_MLHFM, ClosedOpenLoopW8.MLHFM),
            "$what: the ten words before the curve stay zero"
        )
        val following = after.copyOfRange(ClosedOpenLoopW8.AFTER_MLHFM, ClosedOpenLoopW8.AFTER_MLHFM + 4)
        assertEquals(ClosedOpenLoopW8.BYTES_AFTER, following.map { it.toInt() and 0xff }, "$what: bytes at 0x7754")
        val expected = List(ClosedOpenLoopW8.ROWS) { row ->
            write.words.getOrNull(row - write.firstRow) ?: word(before, row)
        }
        assertEquals(expected, List(ClosedOpenLoopW8.ROWS) { word(after, it) }, "$what: the 256 words at 0x7554")
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { it !in region }
        assertTrue(outside.isEmpty(), "$what changed ${outside.size} bytes outside MLHFM, first at 0x${outside.firstOrNull()?.toString(16)}")
    }

    /** The text of a logs bar is exactly [label]: Open and Closed Loop add no facts to it. */
    private fun SkikoComposeUiTest.awaitLabel(label: String, prefix: String = "tool-logs") {
        waitFor(30_000) { toolLogsLabel(prefix) == label }
        assertEquals(label, toolLogsLabel(prefix), "the logs bar $prefix")
    }

    private fun SkikoComposeUiTest.awaitRows(what: String, text: (ClosedOpenLoopW8.Row) -> String) {
        waitFor(30_000) { exists("mlhfm-calculated-cell-0-0") && shownRows() == expectedRows(text) }
        assertEquals(expectedRows(text), shownRows(), what)
    }

    @Test
    fun `Motronic Open Loop says which column a log lacks and offers nothing to write`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            // The log names the injector time ti_b1 (`grep ti_ <log>`), the profile asks for ti_w; every other
            // open-loop column is there. The Zeitronix export has none of the ME7 columns.
            val me7Log = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.OPEN_LOG)
            val afrLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.AFR_LOG)
            motronic(File(ClosedOpenLoopW8.MOTRONIC_XDF), File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.OPEN_LOOP)
                    importOnTool(chooser, listOf(me7Log))
                    importOnTool(chooser, listOf(afrLog), prefix = AFR_BAR)
                    assertLogRefused(
                        "Open Loop, log without ti_w", "ol",
                        "No usable log data in ${me7Log.name}: it lacks ti_w. $WHERE_COLUMNS_ARE_SET"
                    )

                    chooseLogInjectorHeader()
                    openStep(CalibrationStepId.OPEN_LOOP)
                    reloadTool()
                    reloadTool(AFR_BAR)
                    openMlhfmTab("ol-tab-0")
                    assertTrue(!exists("ol-log-problem"), "a usable log carries no refusal")

                    // An ME7 log of another day next to it: its pulls have no wideband reading, and the good one's
                    // correction stays.
                    val other = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG_2)
                    importOnTool(chooser, listOf(other))
                    awaitLabel("2 logs from Rev. 0")
                    onNodeWithTag("ol-tab-2").performClick()
                    waitForIdle()
                    assertTrue(
                        waitFor(30_000) { "${other.name}: 4 open-loop pulls, no matching Zeitronix log. ${afrLog.name}: " in screenText() },
                        "the other log's refusal"
                    )
                    openMlhfmTab("ol-tab-0")

                    // On its own the other log corrects nothing, and the good one's correction is gone.
                    keepOnly(other.name)
                    awaitLabel("1 log from Rev. 0")
                    waitFor(3_000) { false } // time for a correction to appear, if the screen were still to make one
                    onNodeWithTag("ol-tab-1").assertIsNotEnabled()
                    assertTrue(!isBandWriteEnabled("ol-write-band"))
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    @Test
    fun `Open Loop keeps an ME7 log out of the Zeitronix slot and reads the export once it is imported`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            // The ME7 log has none of the `Zt-2` columns (line 4 of zeitronix.csv): the revision files it as an
            // ME7Logger log, so the Zeitronix slot has nothing to read and says so instead of ticking it.
            val me7Log = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG)
            val afrLog = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.AFR_LOG)
            motronic(File(ClosedOpenLoopW8.MOTRONIC_XDF), File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.OPEN_LOOP)
                    importOnTool(chooser, listOf(me7Log), prefix = AFR_BAR)
                    awaitLabel("No Zeitronix logs yet", AFR_BAR)
                    awaitLabel("1 log from Rev. 0") // the ME7 slot reads what the revision filed as an ME7Logger log
                    assertTrue(!exists("ol-afr-log-problem"), "an ME7 log is not read as a Zeitronix export")
                    assertTrue(!textExists(me7Log.name + " "), "the Zeitronix slot does not name the ME7 log")
                    onNodeWithTag("ol-tab-1").assertIsNotEnabled()

                    importOnTool(chooser, listOf(afrLog), prefix = AFR_BAR)
                    awaitLabel("1 log from Rev. 0", AFR_BAR)
                    assertTrue(waitFor(20_000) { textExists(afrLog.name) && !exists("ol-afr-log-problem") }, "a usable export carries no refusal")
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    @Test
    fun `Motronic Closed Loop says which columns a log lacks and offers nothing to write`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            // An ME7Logger log whose fr_w column is named otherwise; the Zeitronix export never reaches Closed Loop.
            val good = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG)
            val wrong = ClosedOpenLoopW8.logWithoutColumn(ClosedOpenLoopW8.ME7_LOG_2, "fr_w")
            val zeitronix = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.AFR_LOG)
            val reason = "No usable log data in 1 log from Rev. 0. ${wrong.name} lacks fr_w. $WHERE_COLUMNS_ARE_SET"
            motronic(File(ClosedOpenLoopW8.MOTRONIC_XDF), File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.CLOSED_LOOP)
                    // A Zeitronix export is a log of the car that Closed Loop does not read: nothing to read.
                    importOnTool(chooser, listOf(zeitronix))
                    awaitLabel(
                        "No logs in Rev. 0 that Closed loop reads. Not read: ${zeitronix.name} (Zeitronix). " +
                            "Closed loop reads ME7Logger CSV, MxT Logger CSV."
                    )
                    onNodeWithTag("cl-tab-1").assertIsNotEnabled()
                    assertTrue(!isBandWriteEnabled("cl-write-band"))

                    importOnTool(chooser, listOf(wrong))
                    keepOnly(wrong.name)
                    assertLogRefused("Closed Loop, a log without fr_w", "cl", reason)

                    importOnTool(chooser, listOf(good))
                    keepOnly(good.name)
                    awaitLabel("1 log from Rev. 0")
                    waitFor(2_000) { false } // the load of the logs read before the pick settles
                    openMlhfmTab("cl-tab-0")
                    assertTrue(!exists("cl-log-problem"), "usable logs carry no refusal")

                    // The wrong log after a good one takes its correction away with it.
                    keepOnly(wrong.name)
                    assertLogRefused("Closed Loop, the wrong log after a good one", "cl", reason)
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    /** The reason is on screen and correction/write are not on offer. */
    private fun SkikoComposeUiTest.assertLogRefused(what: String, prefix: String, reason: String) {
        val tag = "$prefix-log-problem"
        waitFor(20_000) { exists(tag) && tagText(tag) == reason }
        assertEquals(reason, if (exists(tag)) tagText(tag) else "(no reason on screen)", what)
        waitFor(3_000) { false } // time for a correction to appear, if the screen were still to make one
        onNodeWithTag("$prefix-tab-1").assertIsNotEnabled()
        assertTrue(!isBandWriteEnabled("$prefix-write-band"))
    }

    // ── MED9 ──────────────────────────────────────────────────────────────

    @Test
    fun `MED9 closed and open loop say MSHFMTPH cannot be corrected and write nothing`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED9) {
            val log = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.MED9_OPEN_LOOP_LOG)
            med9(ReplayFixtures.MED9_BIN) { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()
                app(chooser) {
                    openStep(CalibrationStepId.CLOSED_LOOP)
                    assertRefused("Closed Loop", "cl")
                    // A MED9 car has no MLHFM to correct: Closed Loop offers no logs, so it asks for nothing.
                    assertTrue(!exists("tool-logs-import") && !exists("cl-load-logs"), "Closed Loop on MED9 offers no log import")
                    assertEquals(emptyList(), chooser.openTitles, "no log dialog on a screen that reads no logs")

                    openStep(CalibrationStepId.OPEN_LOOP)
                    assertRefused("Open Loop", "ol")
                    // A tuner can still point the screen at a MED9 log; it must not turn into a correction.
                    importOnTool(chooser, listOf(log))
                    assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
                    assertTrue(waitFor { textExists(log.name) }, "the screen never named the loaded log")
                    waitFor(5_000) { false } // time for a correction to appear, if the screen were still to make one
                    assertRefused("Open Loop with a log loaded", "ol")
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")

                // A shared profile can still point the MLHFM slot at the MED9 curve; that must not open the correction.
                s.fixture.selectMap(CalibrationMapSlot.MLHFM, s.shown(ClosedOpenLoopW8.MSHFMTPH).first)
                app(FakeFileChooser()) {
                    openStep(CalibrationStepId.CLOSED_LOOP)
                    assertRefused("Closed Loop with MSHFMTPH selected as MLHFM", "cl")
                    assertTrue(!exists("tool-logs-import") && !exists("cl-load-logs"), "Closed Loop on MED9 offers no log import")
                }

                med9(s.binFile) { fresh ->
                    assertContentEquals(stock, fresh.bytes(), "the reopened BIN is the stock one")
                    val curve = fresh.shown(ClosedOpenLoopW8.MSHFMTPH).second.zAxis
                    for (point in ClosedOpenLoopW8.MSHFMTPH_CHECKED) {
                        assertEquals(
                            listOf(point.high, point.low),
                            listOf(fresh.bytes()[point.at].toInt() and 0xff, fresh.bytes()[point.at + 1].toInt() and 0xff),
                            "MSHFMTPH[${point.index}] bytes"
                        )
                        assertEquals(point.kgh, curve[0][point.index], 1e-9, "MSHFMTPH[${point.index}] as the app reads it")
                    }
                }
            }
        }
    }

    private fun med9(bin: File, session: (ReplaySession) -> Unit) =
        ClosedOpenLoopW8.open(ReplayFixtures.MED9_XDF, bin, ClosedOpenLoopW8.MED9_PROFILE).use(session)

    /** The screen gives the MED9 reason, no MLHFM set-up instructions, and offers no correction or write. */
    private fun SkikoComposeUiTest.assertRefused(what: String, prefix: String) {
        val instructions = listOf(CONFIGURE_MAP, CONFIGURE_LOGS).filter { textExists(it) }
        assertTrue(
            textExists(ClosedOpenLoopW8.MED9_REASON),
            "$what on MED9 must say \"${ClosedOpenLoopW8.MED9_REASON}\" Instead it says: $instructions"
        )
        assertEquals(ClosedOpenLoopW8.MED9_REASON, tagText("$prefix-platform-unavailable"))
        assertEquals(emptyList(), instructions, "$what: MED9 has no MLHFM to configure")
        onNodeWithText("MLHFM map:").assertDoesNotExist()
        onNodeWithTag("$prefix-tab-1").assertIsNotEnabled()
        onNodeWithTag("$prefix-tab-2").assertIsNotEnabled()
        onNodeWithText("Write MLHFM to Rev. 1").assertDoesNotExist()
    }

    // ── the app ───────────────────────────────────────────────────────────

    private fun app(chooser: FakeFileChooser, test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState() // after the platform preference, which it reads once
        runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            test()
        }
    }
}
