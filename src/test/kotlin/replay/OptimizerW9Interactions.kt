package replay

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import data.parser.bin.BinParser
import data.preferences.kfurl.KfurlPreferences
import data.preferences.optimizer.OptimizerPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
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

    /** The platform preference and the profile the user applies on the Configuration screen, and the KFURL table the setup names. */
    fun applyProfile(pair: OptimizerW9.Pair, assignKfurl: Boolean = true) {
        val stream = ProfileManager::class.java.getResourceAsStream(pair.profile) ?: error("no profile ${pair.profile}")
        EcuPlatformPreference.platform = pair.platform
        ProfileManager.applyProfile(
            Json { ignoreUnknownKeys = true }
                .decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
        )
        if (assignKfurl) assignKfurl(pair)
    }

    /**
     * The Setup choice of the KFURL table: the 551M XDF holds KFURL twice at one address (scaled 0.000005, and
     * "2x value" scaled 0.000003), and the Optimizer reads neither unless the car's setup names one. A BIN with
     * a 5120 hPa MAP sensor stores the words doubled, so it gets the "2x value" table, the stock BIN the other.
     * MED17 has no KFURL.
     */
    fun assignKfurl(pair: OptimizerW9.Pair) {
        if (pair.platform != EcuPlatform.ME7) return
        val doubled = "5120" in pair.bin
        val table = BinParser.mapList.value.map { it.first }
            .single { it.tableName == "KFURL" && ("2x value" in it.tableDescription) == doubled }
        KfurlPreferences.setSelectedMap(table)
    }

    /** Runs [block] with the Optimizer's own parameters at their defaults, then puts the user's back. */
    fun <T> withDefaultParameters(block: () -> T): T {
        val tolerance = OptimizerPreferences.mapToleranceMbar
        val ldrxn = OptimizerPreferences.ldrxnTarget
        val overhead = OptimizerPreferences.kfldimxOverheadPercent
        val throttle = OptimizerPreferences.minThrottleAngle
        val kfurl = OptimizerPreferences.kfurl
        val directory = OptimizerPreferences.lastDirectory
        try {
            OptimizerPreferences.mapToleranceMbar = 30.0
            OptimizerPreferences.ldrxnTarget = 191.0
            OptimizerPreferences.kfldimxOverheadPercent = 8.0
            OptimizerPreferences.minThrottleAngle = 80.0
            OptimizerPreferences.kfurl = 0.106
            OptimizerPreferences.lastDirectory = ""
            return block()
        } finally {
            OptimizerPreferences.mapToleranceMbar = tolerance
            OptimizerPreferences.ldrxnTarget = ldrxn
            OptimizerPreferences.kfldimxOverheadPercent = overhead
            OptimizerPreferences.minThrottleAngle = throttle
            OptimizerPreferences.kfurl = kfurl
            OptimizerPreferences.lastDirectory = directory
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
            Regex("$files $noun from R0 \\u00B7 ${"%,d".format(wotRows)} WOT rows \\u00B7 [0-9,]+\\u2013[0-9,]+ rpm").matches(shown),
            "the logs bar: $shown"
        )
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.awaitAnalysis(wotRows: Int) {
        val expected = "Analysis: $wotRows WOT data points"
        awaitTag("opt-analysis-summary", TIMEOUT_MS) { it == expected }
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

    /** "Write n maps to R1 draft" for [maps] checked maps, confirmed in the dialog; returns the status shown. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.exportSelected(maps: Int): String {
        val before = textUnder("opt-export-status")
        val label = "Write $maps ${if (maps == 1) "map" else "maps"} to R1 draft"
        onNodeWithTag("opt-export-write").performScrollTo()
            .assert(hasAnyDescendant(hasText(label)) or hasText(label))
            .performClick()
        waitForIdle()
        onNodeWithText("About to write $maps map(s) to R1 draft.").assertExists()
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
        openTab("Calibration")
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
        openTab("Signal chain")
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
        openTab("Signal chain")
        fun count(tag: String) = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
        assertTrue(count("opt-export-kfldimx") == 1, "Changes for draft must offer KFLDIMX")
        assertTrue(count("opt-export-kfldrl") == 0, "Changes for draft offers a KFLDRL write")
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.openTab(title: String) {
        val tab = hasText(title) and hasClickAction()
        // Page scrolled past the tab row (the Signal chain tab is long): the user scrolls up.
        var swipes = 0
        while (onNode(tab).fetchSemanticsNode().boundsInRoot.height <= 0f && swipes++ < 20) {
            onRoot().performTouchInput { swipeDown() }
            waitForIdle()
        }
        onNode(tab).performScrollTo().performClick()
        waitForIdle()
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
