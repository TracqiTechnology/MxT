package replay

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import data.model.EcuPlatform
import domain.model.optimizer.OptimizerCalculator
import domain.port.CalibrationMapSlot
import domain.port.OptimizerSettings
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.min
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Screen steps of the Optimizer real-app workflow (W9), kept out of the shared replay helpers. */
object OptimizerW9Interactions {

    private const val TIMEOUT_MS = 180_000L

    /** Applies the profile on the Setup screen, resets Optimizer settings to defaults, and assigns KFURL if requested. */
    fun applyProfile(pair: OptimizerW9.Pair, assignKfurl: Boolean = true) {
        val fixture = ReplayHarness.currentFixture()
        fixture.applyBundledProfile(pair.profile)
        fixture.settings.saveOptimizerSettings(OptimizerSettings())
        if (assignKfurl) assignKfurl(pair) else fixture.clearMap(CalibrationMapSlot.KFURL)
    }

    /**
     * The Setup choice of the KFURL table: the 551M XDF holds KFURL twice at one address (at Bosch's scale, and
     * "2x value" at half of it), and the Optimizer reads neither unless the car's setup names one. A BIN with
     * a 5120 hPa MAP sensor stores the words doubled, so it gets the "2x value" table, the stock BIN the other.
     * MED17 has no KFURL.
     */
    fun assignKfurl(pair: OptimizerW9.Pair) {
        if (pair.platform != EcuPlatform.ME7) return
        val fixture = ReplayHarness.currentFixture()
        val doubled = "5120" in pair.bin
        val table = fixture.tables.map { it.first }
            .single { it.tableName == "KFURL" && ("2x value" in it.tableDescription) == doubled }
        fixture.selectMap(CalibrationMapSlot.KFURL, table)
    }

    /** Runs [block] with the active car's Optimizer parameters at their defaults, restoring them afterwards if active. */
    fun <T> withDefaultParameters(block: () -> T): T {
        val active = ReplayHarness.activeFixture
        val before = active?.settings?.optimizerSettings?.value
        active?.settings?.saveOptimizerSettings(OptimizerSettings())
        return try {
            block()
        } finally {
            if (active != null && before != null) {
                active.settings.saveOptimizerSettings(before)
            }
        }
    }

    /** A temporary directory holding copies of [logs]: what the user picks in "Load Log Directory". */
    fun logDirectory(logs: List<File>): File {
        val dir = Files.createTempDirectory("mxt-w9-logs").toFile()
        for (log in logs) log.copyTo(File(dir, log.name))
        return dir
    }

    /** The open car's R0 holds [dir]'s logs and the Optimizer reads them as they are. */
    fun openCarWithLogs(dir: File) {
        CarLogs.open(dir.listFiles()!!.filter { it.isFile }.sortedBy { it.name })
    }

    /** "Reload" on the logs bar: the same logs are read again with the current parameters and BIN. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.reloadLogs() {
        with(RevisionLogsInteractions) { reloadTool() }
        waitForIdle()
    }

    /** The logs bar of a car's Optimizer: "<n> logs from R0 · <rows> WOT rows · <lo>–<hi> rpm", n counted by the test. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertLogsBar(files: Int, wotRows: Int) {
        val noun = if (files == 1) "log" else "logs"
        val shown = with(RevisionLogsInteractions) { toolLogsLabel() }.orEmpty()
        kotlin.test.assertTrue(
            Regex("$files $noun from Rev\\. 0 \\u00B7 ${"%,d".format(java.util.Locale.ROOT, wotRows)} WOT rows \\u00B7 [0-9,]+\\u2013[0-9,]+ rpm").matches(shown),
            "the logs bar: $shown"
        )
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.awaitAnalysis(wotRows: Int) {
        val expected = "Analysis: $wotRows WOT data points"
        awaitTag("opt-analysis-summary", TIMEOUT_MS) { it == expected }
    }

    /**
     * [awaitAnalysis] for a session that reads the Optimizer's KFLDIMX as the duty the logs held, with KFLDRL as the
     * file has it: ticks "KFLDIMX from steady duty" in the settings panel where it is not ticked yet.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.awaitSteadyDutyAnalysis(wotRows: Int) {
        awaitAnalysis(wotRows)
        fun shown() = onAllNodes(hasTestTag("opt-steady-duty")).fetchSemanticsNodes().firstOrNull()
        val closed = shown() == null
        if (closed) openSettings()
        if (shown()!!.config.getOrNull(SemanticsProperties.ToggleableState) != ToggleableState.On) {
            onNodeWithTag("opt-steady-duty").performScrollTo().performClick()
            waitForIdle()
        }
        if (closed) openSettings()
        // The summary of the analysis before stays on screen until the new one is in.
        waitUntil("the analysis has run again", timeoutMillis = TIMEOUT_MS) {
            onAllNodes(hasTestTag("opt-analysis-running"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
        awaitAnalysis(wotRows)
    }

    /** The text drawn under [tag] (table headers do not merge their text into the tagged node). */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.textUnder(tag: String): String? {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
        val node = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull() ?: return null
        return texts(node).joinToString("")
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.number(tag: String): Double? = textUnder(tag)?.toDoubleOrNull()

    /** The values of [table] under the Calibration tab's "[column]" table, row by row. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.calibrationValues(table: OptimizerW9.Table, column: String): List<List<Double>> =
        List(table.rows) { row ->
            List(table.cols) { col ->
                val tag = "opt-cal-${table.map}-$column-cell-$row-$col"
                checkNotNull(number(tag)) { "no value shown at $tag" }
            }
        }

    /** Whether the Calibration tab draws a "delta" table for [table] (none when the logs offer no suggestion). */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.kfmiopSuggestionShown(table: OptimizerW9.Table): Boolean =
        number("opt-cal-${table.map}-delta-cell-0-0") != null

    /** The maps the Signal chain tab's "Changes for draft" offers a checkbox for. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.offeredExports(): List<String> =
        listOf("kfmiop", "kfmirl", "kfpbrk", "kfldrl", "kfldimx").filter {
            onAllNodes(hasTestTag("opt-export-$it"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.uncheckExport(map: String) {
        onNodeWithTag("opt-export-$map").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("opt-export-$map").assertIsOff()
    }

    /** "Write n maps to R<draftNumber> draft" for [maps] checked maps, confirmed in the dialog; returns the status shown. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.exportSelected(maps: Int, draftNumber: Int = 1): String {
        val before = textUnder("opt-export-status")
        val label = "Write $maps ${if (maps == 1) "map" else "maps"} to Rev. $draftNumber draft"
        onNodeWithTag("opt-export-write").performScrollTo()
            .assert(hasAnyDescendant(hasText(label)) or hasText(label))
            .performClick()
        waitForIdle()
        onNodeWithText("About to write $maps map(s) to Rev. $draftNumber draft.").assertExists()
        onNodeWithTag("opt-export-confirm").performClick()
        waitForIdle()
        waitUntil(timeoutMillis = 30_000) {
            val now = textUnder("opt-export-status")
            now != null && now != before
        }
        return checkNotNull(textUnder("opt-export-status"))
    }

    /** Every cell text of the KFLDIMX table under [prefix]. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.kfldimxTexts(prefix: String): List<String?> =
        List(OptimizerW9.ROWS * OptimizerW9.COLS) { textOfTag("$prefix-cell-${it / OptimizerW9.COLS}-${it % OptimizerW9.COLS}") }

    /** The KFLDIMX axis headers against the breakpoints derived from the BIN's words. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertKfldimxAxes(prefix: String, pair: OptimizerW9.Pair) {
        pair.xWords.forEachIndexed { c, word ->
            val expected = word * pair.xFactor
            val shown = number("$prefix-x-$c")
            assertTrue(shown != null && abs(shown - expected) <= 0.011, "$prefix x[$c]: shows $shown, BIN holds $expected hPa")
        }
        pair.rpm.forEachIndexed { r, expected ->
            val shown = number("$prefix-y-$r")
            assertTrue(shown == expected.toDouble(), "$prefix y[$r]: shows $shown, BIN holds $expected rpm")
        }
    }

    /** The asserted cells of the table under [prefix] show [expected] (% duty), to the two shown decimals. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertKfldimxCells(
        what: String,
        prefix: String,
        pair: OptimizerW9.Pair,
        expected: (OptimizerW9.Cell) -> Double
    ) {
        val wrong = pair.cells.mapNotNull { cell ->
            val shown = number("$prefix-cell-${cell.row}-${cell.col}")
            val want = expected(cell)
            if (shown != null && abs(shown - want) <= 0.006) null
            else "(${cell.row},${cell.col}) ${pair.rpm[cell.row]} rpm / x[${cell.col}] shows $shown, expected $want"
        }
        assertTrue(wrong.isEmpty(), "$what:\n${wrong.joinToString("\n")}")
    }

    fun suggestedDuty(cell: OptimizerW9.Cell, overheadPercent: Double): Double =
        if (cell.logged) min(cell.duty * (1.0 + overheadPercent / 100.0), 100.0) else cell.duty

    /** The screen names the measured pressure the tracking rows were judged by. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertBoostChannel(expected: String?) {
        assertEquals(expected, textOfTag("opt-boost-channel"), "the boost channel the screen names")
    }

    /**
     * A copy of the DS1 [log] without its pvdg1_w column, in a directory of its own:
     * what a tuner who did not log pvdg1_w loads.
     */
    fun logDirectoryWithoutPvdg1(log: File): File {
        val records = log.reader().use { CSVFormat.RFC4180.parse(it).map { record -> record.toList() } }
        val column = records[1].indexOfFirst { "(pvdg1_w)" in it }
        assertTrue(column >= 0, "${log.name} must log pvdg1_w")
        val dir = Files.createTempDirectory("mxt-w9-psrg").toFile()
        File(dir, log.name).writer().use { out ->
            val printer = CSVFormat.RFC4180.print(out)
            records.forEachIndexed { line, record ->
                printer.printRecord(if (line == 0) record else record.filterIndexed { i, _ -> i != column })
            }
        }
        return dir
    }

    /**
     * On Boost Control: no KFLDRL is offered, and the screen says why. KFLDRL linearises the
     * controller's duty (ME7 Funktionsrahmen, me7-raw.txt:144358-144359): "Dies wird mit dem
     * Kennfeld KFLDRL erreicht, welches ein vom Regler eingehendes Tastverhältnis über eine
     * entgegengesetzt applizierte Nichtlinearität so transformiert, daß aus Reglersicht die
     * Regelstrecke linear erscheint." APP LDRPID 25.10 (:144430-144442): at the dyno, with the
     * duty steered by CWMDAPP at fully open throttle beyond maximum boost, a line is drawn through
     * the 0 % and 95 % points of pvdkds = f(ldtvm), and the ldtvm read at each grid duty is entered
     * into KFLDRL.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertNoKfldrlSuggestion() {
        val offered = onAllNodes(hasTestTag("opt-kfldrl-write"), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(
            offered.isEmpty(),
            "the Optimizer offers a KFLDRL write although KFLDRL's x axis is the controller duty; " +
                "Suggested KFLDRL (7,3) shows ${textOfTag("opt-kfldrl-suggested-cell-7-3")}"
        )
        onNodeWithText(OptimizerW9.NO_KFLDRL_SUGGESTION).assertExists()
    }

    /** The Calibration tab compares KFLDIMX and has no KFLDRL card. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertCalibrationWithoutKfldrl() {
        openView("Calibration")
        fun count(tag: String) = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
        assertTrue(count("opt-cal-kfldimx-suggested-cell-0-0") == 1, "Calibration must compare KFLDIMX")
        assertTrue(count("opt-cal-kfldrl-suggested-cell-0-0") == 0, "Calibration offers a KFLDRL correction")
    }

    /**
     * The Boost link's table has no WGDC correction: it would be KFLDRL read at a pressure.
     * (It was the Per-Link tab's boost table; the Signal chain tab's Boost plate carries it now.)
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertBoostLinkWithoutKfldrlCorrection() {
        openView("Signal chain")
        selectLink("BOOST")
        onNodeWithText("Per-RPM Breakpoint Analysis").assertExists()
        assertTrue(
            onAllNodes(hasText("WGDC Correction"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
            "the Boost link shows a WGDC Correction read from KFLDRL at a boost pressure"
        )
    }

    /** The user opens the Settings control, where the Optimizer's parameters are. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.openSettings() {
        onNodeWithTag("opt-settings").performScrollTo().performClick()
        waitForIdle()
    }

    /** Clicks a link card of the chain ([id] is the LinkId name: TORQUE, PLSOL, BOOST, VE). */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.selectLink(id: String) {
        onNodeWithTag("opt-chain-link-$id").performScrollTo().performClick()
        waitForIdle()
    }

    /** The Signal chain tab's changes offer KFLDIMX and no KFLDRL row. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertExportWithoutKfldrl() {
        openView("Signal chain")
        fun count(tag: String) = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
        assertTrue(count("opt-export-kfldimx") == 1, "Changes for draft must offer KFLDIMX")
        assertTrue(count("opt-export-kfldrl") == 0, "Changes for draft offers a KFLDRL write")
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.openView(title: String) {
        val inStepContent = onAllNodes(hasTestTag("step-content")).fetchSemanticsNodes().isNotEmpty()
        val tab = (if (inStepContent) hasAnyAncestor(hasTestTag("step-content")) and hasText(title) else hasText(title)) and hasClickAction()
        // Page scrolled past the tab row (the Signal chain tab is long): the user scrolls up.
        var swipes = 0
        while (onNode(tab).fetchSemanticsNode().boundsInRoot.height <= 0f && swipes++ < 20) {
            onRoot().performTouchInput { swipeDown() }
            waitForIdle()
        }
        onNode(tab).performScrollTo().performClick()
        waitForIdle()
    }

    /** Switches the Boost Control Strategy segmented control on the Boost Control tab and awaits recompute. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.selectBoostControlMode(
        mode: OptimizerCalculator.BoostControlMode,
        expectedEffective: OptimizerCalculator.BoostControlMode = mode,
        refused: Boolean = false,
    ) {
        openView("Boost Control")
        val tag = "opt-boost-mode-${mode.name.lowercase(java.util.Locale.ROOT)}"
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
        if (mode != OptimizerCalculator.BoostControlMode.AUTO) onNodeWithTag(tag).assertIsSelected()
        else when (expectedEffective) {
            OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL -> awaitTag(tag, TIMEOUT_MS) { it == "Auto (Feed-Forward)" }
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID -> awaitTag(tag, TIMEOUT_MS) { it == "Auto (Bosch PID)" }
            OptimizerCalculator.BoostControlMode.AUTO -> {}
        }
        // The analysis runs again for the new mode: only Feed-Forward offers KFLDRL, unless it refuses the logs.
        val feedForward = expectedEffective == OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL && !refused
        waitUntil("the analysis is in $expectedEffective", timeoutMillis = TIMEOUT_MS) {
            onAllNodes(hasTestTag("opt-kfldrl-write"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() == feedForward
        }
        waitForIdle()
    }

    /**
     * Feed-Forward on logs that would need more than 100 % duty between two KFLDRL columns: nothing of KFLDRL is
     * offered, and the warnings name the speeds and cells.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertFeedForwardRefused() {
        openView("Details")
        waitUntil("the warnings show", timeoutMillis = TIMEOUT_MS) { textUnder("opt-warning-0") != null }
        val warnings = (0..15).mapNotNull { textUnder("opt-warning-$it") }
        assertTrue(
            warnings.any { "No feed-forward KFLDRL: the logs need more than 100 % duty at " in it && " rpm (" in it },
            "expected the refusal among the warnings: $warnings"
        )
        openView("Boost Control")
        assertTrue(
            onAllNodes(hasTestTag("opt-kfldrl-write"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
            "a refused KFLDRL must not be offered"
        )
    }

    /** What Boost Control offers under Feed-Forward: KFLDRL, and KFLDIMX kept with the reason. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertFeedForwardOffers() {
        openView("Boost Control")
        assertTrue(
            onAllNodes(hasTestTag("opt-kfldrl-write"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
            "Feed-Forward mode must offer Write KFLDRL"
        )
        assertTrue(
            onAllNodes(hasTestTag("opt-kfldimx-write"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty(),
            "Feed-Forward mode must keep KFLDIMX unchanged (no Write KFLDIMX button)"
        )
        assertEquals(
            OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE,
            textUnder("opt-kfldimx-note"),
            "Feed-Forward mode must explain why KFLDIMX is kept unchanged"
        )
    }

    /** Verifies Boost Control, Calibration, and Signal Chain all reflect Feed-Forward Pre-Control (KFLDRL) mode. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertFeedForwardBoostMode(expectAutoDetected: Boolean) {
        openView("Boost Control")
        if (!expectAutoDetected) onNodeWithTag("opt-boost-mode-feed_forward_precontrol").assertIsSelected() else {
            awaitTag("opt-boost-mode-auto", TIMEOUT_MS) { "Feed-Forward" in it }
            val autoLabel = textUnder("opt-boost-mode-auto")
            assertTrue(autoLabel != null && "Feed-Forward" in autoLabel, "Expected Auto (Feed-Forward), got $autoLabel")
        }
        assertFeedForwardOffers()
        openView("Calibration")
        fun count(tag: String) = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
        assertTrue(count("opt-cal-kfldrl-suggested-cell-0-0") == 1, "Calibration must compare KFLDRL in Feed-Forward mode")
        assertTrue(count("opt-cal-kfldimx-suggested-cell-0-0") == 0, "Calibration must not offer KFLDIMX in Feed-Forward mode")

        openView("Signal chain")
        assertTrue(count("opt-export-kfldrl") == 1, "Changes for draft must offer KFLDRL in Feed-Forward mode")
        assertTrue(count("opt-export-kfldimx") == 0, "Changes for draft must not offer KFLDIMX in Feed-Forward mode")
        openView("Boost Control")
    }

    /** Clicks "Write KFLDRL" and fails with the screen's own reason when the write is refused. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.writeKfldrl() {
        onNodeWithTag("opt-kfldrl-write").performScrollTo().performClick()
        waitForIdle()
        val inStatus = hasAnyAncestor(hasTestTag("opt-kfldrl-write-status"))
        waitUntil(timeoutMillis = 30_000) { onAllNodes(inStatus, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val refusals = onAllNodes(inStatus and hasText("Write failed", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertTrue(refusals.isEmpty(), "Write KFLDRL was refused: ${screenText().lines().filter { "Write failed" in it }}")
        onNode(inStatus and hasText("Written successfully"), useUnmergedTree = true).assertExists()
    }

    /** Clicks "Write KFLDIMX" and fails with the screen's own reason when the write is refused. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.writeKfldimx() {
        onNodeWithTag("opt-kfldimx-write").performScrollTo().performClick()
        waitForIdle()
        val inStatus = hasAnyAncestor(hasTestTag("opt-kfldimx-write-status"))
        waitUntil(timeoutMillis = 30_000) { onAllNodes(inStatus, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val refusals = onAllNodes(inStatus and hasText("Write failed", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertTrue(refusals.isEmpty(), "Write KFLDIMX was refused: ${screenText().lines().filter { "Write failed" in it }}")
        onNode(inStatus and hasText("Written successfully"), useUnmergedTree = true).assertExists()
    }
}
