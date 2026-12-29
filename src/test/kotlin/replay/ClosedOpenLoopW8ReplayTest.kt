package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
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
import replay.ClosedOpenLoopW8.hasMafCorrection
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
 * The ME7 MAF page is covered by `ClosedLoopReplayE2ETest`, `OpenLoopReplayE2ETest` and
 * `ReplayOpenLoopWriteReasonTest`. Motronic has no tuned BIN. Expected values and their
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
        val rows = ClosedOpenLoopW8.ROWS_CHECKED
        val region = ClosedOpenLoopW8.MLHFM until ClosedOpenLoopW8.MLHFM + 2 * ClosedOpenLoopW8.ROWS
    }

    // ── Motronic ──────────────────────────────────────────────────────────

    @Test
    fun `Motronic session - closed loop writes MLHFM once, and reopens`() {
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
                var afterClosedLoop = stock

                app(chooser) {
                    // ── 1. Closed loop ──
                    openStep(CalibrationStepId.MAF)
                    assertTrue(!exists("maf-map-error"), "Motronic has an MLHFM: the page reads it")
                    importOnTool(chooser, listOf(closedLog))
                    assertEquals(listOf("Import logs into Rev. 0"), chooser.openTitles)
                    awaitLabel("1 log from Rev. 0")
                    openMlhfmTab("closed")
                    assertEquals(expectedRows { it.closedShown }, shownRows(), "closed-loop corrected MLHFM on screen")

                    // The map those numbers were computed from, as the app reads the stock BIN.
                    val mlhfm = s.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("the profile selected no MLHFM map")
                    assertEquals(ClosedOpenLoopW8.MLHFM, mlhfm.zAxis.address, "MLHFM address")
                    assertCurve("stock", s, rows.map { it.stockWord })

                    // ── 2. Write it ──
                    clickFuelingBandWrite("maf-write-band")
                    waitForIdle()
                    afterClosedLoop = s.bytes()
                    assertWrite("closed-loop write", stock, afterClosedLoop, ClosedOpenLoopW8.CLOSED_WRITE)

                    // ── 3. The app's own re-parse ──
                    s.awaitShownMatchesDisk(listOf(mlhfm))
                    assertCurve("after the closed-loop write", s, rows.map { it.closedWord })
                    // The correction is of the draft parent's curve: the page still states what it wrote, and has no second
                    // write to make of the same logs.
                    awaitRows("closed-loop screen after the re-parse") { it.closedShown }
                    assertWritten("closed-loop write, once the screen has re-read it", "maf-write-band")
                    assertTrue(!isBandWriteEnabled("maf-write-band"), "a second write would add the correction again")

                }

                // ── 4. Reopen the written BIN ──
                motronic(xdf, s.binFile) { fresh ->
                    assertContentEquals(afterClosedLoop, fresh.bytes(), "the reopened BIN is the written one")
                    assertCurve("after reopening", fresh, rows.map { it.closedWord })
                    val again = FakeFileChooser()
                    app(again) {
                        openStep(CalibrationStepId.MAF)
                        assertTrue(!textExists("MLHFM is not in this definition"), "the MLHFM map is configured")
                        onNodeWithTag("tool-logs-import").assertIsEnabled()
                        importOnTool(again, listOf(closedLog))
                        openMlhfmTab("closed")
                        awaitRows("closed-loop screen on the reopened BIN") { it.afterClosed }
                    }
                    assertContentEquals(afterClosedLoop, fresh.bytes(), "looking changes nothing")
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
                    openStep(CalibrationStepId.MAF)
                    importOnTool(closedChooser, listOf(closedLog))
                    openMlhfmTab("closed")
                    val mlhfm = s.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("the profile selected no MLHFM map")
                    onNodeWithTag("maf-tab-1").performClick()
                    waitForIdle()
                    clickFuelingBandWrite("maf-write-band")
                    waitForIdle()
                    afterClosedLoop = s.bytes()
                    assertWrite("closed-loop Correction tab", stock, afterClosedLoop, ClosedOpenLoopW8.CLOSED_WRITE)
                    s.awaitShownMatchesDisk(listOf(mlhfm))
                    assertCurve("after the closed-loop Correction tab write", s, rows.map { it.closedWord })
                    assertWritten("closed-loop Correction tab, once the screen has re-read it", "maf-write-band")
                    openMlhfmTab("closed")
                    awaitRows("closed-loop screen after the Correction tab write") { it.closedShown }
                    assertTrue(!isBandWriteEnabled("maf-write-band"), "a second write would add the correction again")
                }

                // Open loop starts from the closed-loop-written BIN, opened afresh.
                motronic(xdf, s.binFile) { second ->
                    assertContentEquals(afterClosedLoop, second.bytes(), "the reopened BIN is the closed-loop-written one")
                    assertCurve("reopened after the closed-loop write", second, rows.map { it.closedWord })
                    var afterOpenLoop = afterClosedLoop
                    val openChooser = FakeFileChooser()
                    // This drive's rows also pass the closed-loop filter; no engine turns that fast, so open loop alone corrects.
                    second.fixture.settings.saveClosedLoopSettings(
                        second.fixture.settings.loadClosedLoopSettings().copy(minRpm = 100_000.0)
                    )
                    app(openChooser) {
                        chooseLogInjectorHeader()
                        openStep(CalibrationStepId.MAF)
                        importOnTool(openChooser, listOf(openLog))
                        importOnTool(openChooser, listOf(afrLog), prefix = AFR_BAR)
                        openMlhfmTab("open")
                        awaitRows("open-loop corrected MLHFM on screen") { it.openShown }
                        val mlhfm = second.fixture.findMap(CalibrationMapSlot.MLHFM)?.first ?: fail("the profile selected no MLHFM map")
                        onNodeWithTag("maf-tab-1").performClick()
                        waitForIdle()
                        clickFuelingBandWrite("maf-write-band")
                        afterOpenLoop = second.bytes()
                        assertWrite("open-loop Correction tab", afterClosedLoop, afterOpenLoop, ClosedOpenLoopW8.OPEN_WRITE)
                        second.awaitShownMatchesDisk(listOf(mlhfm))
                        assertCurve("after the open-loop Correction tab write", second, rows.map { it.openWord })
                        assertWritten("open-loop Correction tab, once the screen has re-read it", "maf-write-band")
                        openMlhfmTab("open")
                        awaitRows("open-loop screen after the Correction tab write") { it.openShown }
                        assertTrue(!isBandWriteEnabled("maf-write-band"), "a second write would add the correction again")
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
    fun `a new MAF housing shows the starting curve with logs picked, and the band writes it`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MOTRONIC) {
            val log = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG)
            motronic(File(ClosedOpenLoopW8.MOTRONIC_XDF), File(ClosedOpenLoopW8.MOTRONIC_BIN)) { s ->
                val stock = s.bytes()
                val chooser = FakeFileChooser()

                app(chooser) {
                    openStep(CalibrationStepId.MAF)
                    importOnTool(chooser, listOf(log))
                    awaitLabel("1 log from Rev. 0")
                    openMlhfmTab("closed")
                    fun pick(picker: String, option: String) {
                        onNodeWithTag(picker).performScrollTo().performClick()
                        waitForIdle()
                        onNodeWithTag("$picker-option-$option").performClick()
                        waitForIdle()
                    }
                    pick("maf-housing-on-car", "70 mm")
                    pick("maf-housing-in-file", "Stock 62 mm")
                    // 305 kg/h at 62 mm is 388.8 kg/h at 70 mm; the logs' trims are no part of it.
                    fun shownAtTheTop() = tagText("mlhfm-calculated-cell-178-0").toDouble()
                    val moved = 305.0 * (70.0 * 70.0) / (62.0 * 62.0)
                    assertTrue(waitFor(30_000) { kotlin.math.abs(shownAtTheTop() - moved) <= 0.1 }, "the starting curve: ${shownAtTheTop()}")
                    assertTrue(!hasMafCorrection(), "the logs correct nothing while the car's housing is not the file's")

                    clickFuelingBandWrite("maf-write-band")
                    waitForIdle()
                    val written = s.bytes()
                    rows.forEach { row ->
                        val flow = word(stock, row.bin) * 0.125 - 200.0
                        val scaled = if (flow <= 0.0) flow else flow * (70.0 * 70.0) / (62.0 * 62.0)
                        val expected = (scaled + 200.0) / 0.125
                        assertEquals(expected, word(written, row.bin).toDouble(), 1.0, "row ${row.bin}")
                    }
                    // Read again, the file's curve is the car's housing's.
                    assertTrue(waitFor(120_000) { tagText("maf-housing-in-file").startsWith("70 mm") })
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
                    openStep(CalibrationStepId.MAF)
                    importOnTool(chooser, listOf(me7Log))
                    importOnTool(chooser, listOf(afrLog), prefix = AFR_BAR)
                    assertLogRefused(
                        "Open Loop, log without ti_w", "open",
                        "No usable log data in ${me7Log.name}: it lacks ti_w. $WHERE_COLUMNS_ARE_SET"
                    )

                    chooseLogInjectorHeader()
                    openStep(CalibrationStepId.MAF)
                    reloadTool()
                    reloadTool(AFR_BAR)
                    openMlhfmTab("open")
                    assertTrue(!exists("ol-log-problem"), "a usable log carries no refusal")

                    // An ME7 log of another day next to it: its pulls have no wideband reading, and the good one's
                    // correction stays.
                    val other = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.ME7_LOG_2)
                    importOnTool(chooser, listOf(other))
                    awaitLabel("2 logs from Rev. 0")
                    onNodeWithTag("maf-tab-2").performClick()
                    waitForIdle()
                    assertTrue(
                        waitFor(30_000) { "${other.name}: 4 open-loop pulls, no matching Zeitronix log. ${afrLog.name}: " in screenText() },
                        "the other log's refusal"
                    )
                    openMlhfmTab("open")

                    // On its own the other log corrects nothing, and the good one's correction is gone.
                    keepOnly(other.name)
                    awaitLabel("1 log from Rev. 0")
                    waitFor(3_000) { false } // time for a correction to appear, if the screen were still to make one
                    assertNoCorrection("the other log on its own", "open")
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
                    openStep(CalibrationStepId.MAF)
                    importOnTool(chooser, listOf(me7Log), prefix = AFR_BAR)
                    awaitLabel("No Zeitronix logs yet", AFR_BAR)
                    awaitLabel("1 log from Rev. 0") // the ME7 slot reads what the revision filed as an ME7Logger log
                    assertTrue(!exists("ol-afr-log-problem"), "an ME7 log is not read as a Zeitronix export")
                    assertTrue(!textExists(me7Log.name + " "), "the Zeitronix slot does not name the ME7 log")
                    onNodeWithTag("maf-tab-0").performClick()
                    waitForIdle()
                    assertEquals("—", tagText("maf-open-percent"), "no open-loop correction without an export")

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
                    openStep(CalibrationStepId.MAF)
                    // A Zeitronix export is a log of the car that Closed Loop does not read: nothing to read.
                    importOnTool(chooser, listOf(zeitronix))
                    // The page's Zeitronix bar takes the export, so the ME7 bar does not list it as left unread.
                    awaitLabel("No logs yet")
                    awaitLabel("1 log from Rev. 0", AFR_BAR)
                    assertNoCorrection("only a Zeitronix export", "closed")
                    assertTrue(!isBandWriteEnabled("maf-write-band"))

                    importOnTool(chooser, listOf(wrong))
                    keepOnly(wrong.name)
                    assertLogRefused("Closed Loop, a log without fr_w", "closed", reason)

                    importOnTool(chooser, listOf(good))
                    keepOnly(good.name)
                    awaitLabel("1 log from Rev. 0")
                    waitFor(2_000) { false } // the load of the logs read before the pick settles
                    openMlhfmTab("closed")
                    assertTrue(!exists("cl-log-problem"), "usable logs carry no refusal")

                    // The wrong log after a good one takes its correction away with it.
                    keepOnly(wrong.name)
                    assertLogRefused("Closed Loop, the wrong log after a good one", "closed", reason)
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }

    /** The reason is on screen and the [source] loop ("closed" or "open") corrects nothing. */
    private fun SkikoComposeUiTest.assertLogRefused(what: String, source: String, reason: String) {
        val tag = if (source == "closed") "cl-log-problem" else "ol-log-problem"
        waitFor(20_000) { exists(tag) && tagText(tag) == reason }
        assertEquals(reason, if (exists(tag)) tagText(tag) else "(no reason on screen)", what)
        assertNoCorrection(what, source)
        // Both loops read the ME7 log, so only a refusal of closed loop leaves the band with nothing to write.
        if (source == "closed") assertTrue(!isBandWriteEnabled("maf-write-band"), "$what: nothing to write")
    }

    /** The [source] loop's card states no percentage, after time for one to appear if the page were still to make it. */
    private fun SkikoComposeUiTest.assertNoCorrection(what: String, source: String) {
        onNodeWithTag("maf-tab-0").performClick()
        waitFor(3_000) { false }
        assertEquals("—", tagText("maf-$source-percent"), "$what: no $source-loop correction")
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
