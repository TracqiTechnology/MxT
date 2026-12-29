package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import di.rememberFuelTrimViewModel
import domain.model.fueltrim.FuelTrimSettings
import domain.model.fueltrim.RkwTableWithData
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import ui.components.MapCellRingedKey
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import java.nio.file.Files

/**
 * Inputs, the hand oracle and the screen steps of the Fuel Trim (MED17) real-app
 * workflow, kept in their own file so the shared replay helpers stay untouched.
 *
 * ── The tables (hand derivation from 404E_normal.xdf) ───────────────────────
 * BASEOFFSET 0x980000, subtract: file offset = XDF address - 0x980000.
 * "Rel fuel mass fac inj type corr HO1 Gasoline 0": z 0x9E7980 -> 0x67980,
 * 16 x 16, 16-bit LSB first, X * 0.000030517578125 (2^-15). Its linked axes:
 * y nmot_w 0x9C7406 -> 0x47406 (X * 0.25), x rl_w 0x9C7426 -> 0x47426
 * (X * 0.0234375). xxd of those give
 *   rpm 750 1000 1250 1500 1750 2000 2400 2800 3200 3500 4000 ... 6500
 *   rl  13.01 16.01 18.00 19.99 25.01 30.00 40.01 49.99 60 75 90 105 120 139.99 160.01 189
 * Cell (r,c) is the two bytes at z + (r*16 + c)*2. "HO1 Ethanol 0" is z 0x9E7B80
 * -> 0x67B80 and "HO3 Gasoline 9" z 0x9EED80 -> 0x6ED80; xxd shows both hold the
 * same bytes as HO1 Gasoline 0 at the asserted cells, in the stock and every
 * OTS 404E BIN.
 *
 * ── The oracle (raw DS1 CSV rows; no MxT code, not med17_oracle.py) ─────────
 * A row counts only under the Funktionsrahmen's learning conditions, applied to
 * the channels the log has (line numbers of Funktionsrahmen_MED17.1.62 .txt):
 *  - warm engine: tmot > TMRAA, start value 65 °C (l.1123927, l.1124575-1124579);
 *    a row before the log's first tmot sample is not known warm;
 *  - lambda setpoint in range: LAMGAMN 0.98 < λsoll < LAMGAMX 1.02
 *    (l.1124045, start values l.1124436-1124452), read from lamsbg_w;
 *  - re-enable delay after the setpoint leaves that range (l.1124058-1124069):
 *    KLTONLRALAF / KLTONLRALAM, start values 1, 3, 5 s for 1, 5, 15 s outside
 *    (tables 5415/5416, l.1125045-1125095);
 *  - closed loop, fuel cut, purge: B_lr, B_sa, B_te are not in these logs;
 *  - no RPM transient above 1000 rpm/s (the screen's default; no FR number).
 * tmot, lamsbg_w and fra_w are slow channels, held until their next sample.
 * Row trim = frm_w * fra_w - 1 (rka_w is 0 in every row). Cells are the nearest
 * rpm (nmot_w) and load (rl_w) breakpoint. The cells below are ones where the
 * plain mean, the median and a bilinear split of the rows agree within the
 * stated tolerance, so no estimator choice decides them.
 */
object FuelTrimW3 {

    const val XDF = "example/med17/404E/404E_normal.xdf"
    private const val DIR = "example/med17/404E/"

    /** Quick scope (pull requests): stock and Stage 1. Full scope adds every 404E tune. */
    val bins: List<String>
        get() {
            val quick = listOf("MED17_1_62_STOCK.bin", "ots/ots-stage-1.bin")
            if (System.getProperty("mxt.sweep.scope") != "full") return quick.map { DIR + it }
            return (quick + listOf(
                "ots/ots-stage-2.bin", "ots/ots-stage-2-850cc.bin", "ots/ots-stage-2-980cc.bin",
                "ots/ots-stage-2x-850cc.bin", "ots/ots-stage-2x-980cc.bin",
                "ots/ots-stage-3-alpha.bin", "ots/ots-stage-4-alpha.bin"
            )).map { DIR + it }
        }

    const val COLD_LOG = "example/med17/logs/2023-05-19_21.08.33_log.csv"
    const val WARM_LOG = "example/med17/logs/2024-05-19_00.38.06_log.csv"
    const val REGRESSION_LOG = "example/med17/logs/2024-10-25_17.50.39_log.csv"

    /** 3 HO variants x (1 native + 10 gasoline + 10 ethanol map-switch tables). */
    const val RKW_TABLES = 63

    const val INPUT_TABLE = "Rel fuel mass fac inj type corr HO1 Gasoline 0"
    const val INPUT_Z = 0x67980

    /** z file offsets of the tables whose literal bytes are asserted. */
    val ASSERTED_Z = listOf(INPUT_Z, 0x67B80, 0x6ED80)

    /**
     * One screen cell: what the grid's Draft view must show for the loaded log, as a window on the value
     * (the grid shows three decimals, so the shown text is accepted within half a unit of the last digit).
     */
    data class Shown(val row: Int, val col: Int, val low: Double, val high: Double, val why: String)

    /** stock word * (1 + pct / 100) for the percent window [lowPct]..[highPct] of the oracle. */
    private fun window(row: Int, col: Int, stock: Int, lowPct: Double, highPct: Double, why: String) =
        Shown(row, col, stock * LSB * (1 + lowPct / 100), stock * LSB * (1 + highPct / 100), why)

    /*
     * Cold log (tmot 51.8..65.3). Stock raws: (0,3) 0x7E2F = 32303 -> 0.98581,
     * (0,1) 0x84EA = 34026 -> 1.03839.
     */
    val COLD_CELLS = listOf(
        // (750 rpm, 19.99 %): every sample nearest this cell is below 65 °C, so
        // nothing may change: 32303 * 2^-15 = 0.98581. Unfiltered cold rows ask +21 %.
        // Of the 647 rows sharing weight into the cell none has tmot > 65; nine of
        // them (data rows 0..8, +22.9 %) come before the first tmot sample.
        window(0, 3, 32303, 0.0, 0.0, "cold samples must not correct the cell"),
        // (750 rpm, 16.01 %): the 695 rows with tmot > 65: mean +10.21, median
        // +10.20, bilinear +10.22/+10.23 (sd 0.30): +10.2 ± 0.1 %. 34026 * 2^-15 = 1.03839;
        // 1.03839 * (1.101..1.103) = 1.1432..1.1453.
        window(0, 1, 34026, 10.1, 10.3, "the warm tail of the cold log still corrects")
    )

    /* 2024-05-19, tmot 87.0..87.8. Stock raws: (8,12) 32755, (9,13) 33213. */
    val WARM_CELLS = listOf(
        // (3200, 120): n=18, mean -5.83, median -5.82, bilinear -6.01/-5.86:
        // -5.9 ± 0.2. 32755 * 2^-15 = 0.99960; * (1 - 0.061 .. 1 - 0.057) = 0.9387..0.9425.
        window(8, 12, 32755, -6.1, -5.7, "5-6 % cell"),
        // (3500, 139.99): n=12, mean -7.22, median -7.08, bilinear -7.08/-6.95:
        // -7.1 ± 0.2. 33213 * 2^-15 = 1.01358; * (1 - 0.073 .. 1 - 0.069) = 0.9416..0.9457.
        window(9, 13, 33213, -7.3, -6.9, "7 % cell")
    )

    /* 2024-10-25, tmot 82.5..91.5, fra_w down to 0.79144. */
    val REGRESSION_CELLS = listOf(
        // (2000, 30): n=11, mean -15.54, median -15.51, bilinear -15.89/-15.51:
        // -15.7 ± 0.4. 31945 * 2^-15 = 0.97488; * (0.839 .. 0.847) = 0.8179..0.8257.
        window(5, 5, 31945, -16.1, -15.3, "a cell that needs 10-20 % gets it"),
        // (2400, 19.99): n=10, mean -20.92, median -20.90, bilinear -20.96/-20.92
        // (sd 0.16): -20.93 ± 0.35. 31458 * 2^-15 = 0.96002; * (0.7872 .. 0.7942) = 0.7557..0.7625.
        window(6, 3, 31458, -21.28, -20.58, "a cell that needs about 20 % gets it"),
        // (3500, 49.99) and (4000, 49.99): all 77 / 81 rows are overrun with the
        // setpoint at 1.0469 > LAMGAMX, so no row qualifies and the stock value
        // stays: raw 32919 -> 1.00461, raw 31957 -> 0.97525.
        window(9, 7, 32919, 0.0, 0.0, "overrun rows outside the lambda range must not correct"),
        window(10, 7, 31957, 0.0, 0.0, "overrun rows outside the lambda range must not correct")
    )

    /**
     * Raw z words at (row, col) in every table of [ASSERTED_Z]. [stock] is the xxd value.
     *
     * Captain/Admiral ruling (fuel trim write base): a correction is computed on the revision the logs
     * were taken on (R0 = the stock words), never on the draft's current cells. So the windows are
     * stock * f, where f is the oracle's factor, after the first apply AND after the second apply
     * (applying the same logs again no longer compounds: f², f³ are gone), and the second apply must
     * leave every byte of the first one's result as it is. [afterWrite] is the single write of step 4:
     * the tuner keeps (5,5) at R0 in the grid and writes, so (5,5) returns to its stock word and no other
     * cell moves.
     */
    data class RawCell(
        val row: Int, val col: Int, val stock: Int,
        val afterApply: IntRange, val afterWrite: IntRange
    ) {
        val offsetInTable: Int get() = (row * 16 + col) * 2
    }

    val RAW_CELLS = listOf(
        // -15.7 ± 0.4 %: factor 0.839..0.847. Times 31945 = 26802..27057. Kept: back to 31945.
        RawCell(5, 5, 31945, 26802..27057, 31945..31945),
        // -20.93 ± 0.35 %: factor 0.7872..0.7942. Times 31458 = 24764..24984. Not kept: stays.
        RawCell(6, 3, 31458, 24764..24984, 24764..24984),
        // No qualified row: untouched by every write.
        RawCell(9, 7, 32919, 32919..32919, 32919..32919),
        RawCell(10, 7, 31957, 31957..31957, 31957..31957)
    )

    const val BULK_DONE = "✓ Applied corrections to $RKW_TABLES table(s)"

    const val LSB = 0.000030517578125

    /** The text a grid cell shows for a raw z word: raw * 2^-15 (the XDF equation), three decimals. */
    fun shownText(raw: Int): String = String.format(java.util.Locale.ROOT, "%.3f", raw * LSB)

    fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    fun file(path: String): File = PrivateTestData.file(path)

    /**
     * The fixed-cell trim oracle predates blend and switch channels. Preserve the recorded trim and operating
     * conditions in a temporary copy with those optional channels blank, to exercise unknown row provenance.
     */
    fun fixedGridLog(path: String): File = fixedGridLog(file(path))

    fun fixedGridLog(source: File, keepSwitch: Boolean = false): File {
        val lines = source.readLines(Charsets.ISO_8859_1)
        val channels = if (keepSwitch) listOf("ethanolpercent", "blendfuel") else listOf("mapswitch", "ethanolpercent", "blendfuel")
        val omitted = lines[1].split(',').mapIndexedNotNull { column, value ->
            val header = value.trim()
            column.takeIf { channels.any { header.equals(it, ignoreCase = true) || header.contains("($it)", ignoreCase = true) } }
        }.toSet()
        val destination = Files.createTempDirectory("mxt-fixed-trim-log").toFile().apply { deleteOnExit() }
            .resolve(source.name).apply { deleteOnExit() }
        destination.writeText((lines.take(2) + lines.drop(2).map { row ->
            row.split(',').mapIndexed { index, value -> if (index in omitted) "" else value }.joinToString(",")
        }).joinToString("\n", postfix = "\n"), Charsets.ISO_8859_1)
        return destination
    }

    /** The bundled MED17 profile (rk_w selection) with the screen's default analysis settings. */
    fun applyProfile() {
        val fixture = ReplayHarness.currentFixture()
        fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
        fixture.settings.saveFuelTrimSettings(FuelTrimSettings())
    }
}

/** Legacy fixed-grid oracles explicitly keep the axes on the file's own breakpoints. */
@Composable
fun FuelTrimOnFileAxesScreen() {
    val vm = rememberFuelTrimViewModel()
    val state by vm.uiState.collectAsState()
    LaunchedEffect(state.axisRows, state.bulkApplyRunning) {
        if (!state.bulkApplyRunning) state.axisRows
            .filter { it.values != it.key.original }
            .forEach { row -> vm.setAxisBreakpoints(row.key, row.key.original) }
    }
    FuelTrimScreen(viewModel = vm)
}

/** The full-app workflows use fixed-grid raw-word oracles. Keep the loaded file's axes in the editor. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.keepFuelTrimFileAxes(tables: List<RkwTableWithData>) {
    val loadRows = tables.map { it.map.xAxis.toList() }.distinct()
    val rpmRows = tables.map { it.map.yAxis.toList() }.distinct()
    for ((axis, rows) in listOf("load" to loadRows, "rpm" to rpmRows)) {
        rows.forEachIndexed { index, values ->
            val rowTag = if (index == 0) "fuel-trim-axis-$axis" else {
                val rowIndex = if (axis == "load") index else loadRows.size + index
                "fuel-trim-axis-$axis-$rowIndex"
            }
            waitUntil(timeoutMillis = 120_000) { onAllNodesWithTag("$rowTag-root").fetchSemanticsNodes().isNotEmpty() }
            values.forEachIndexed { column, value ->
                val cellTag = "$rowTag-cell-0-$column"
                val cell = onNodeWithTag(cellTag)
                if (cell.fetchSemanticsNode().config.getOrNull(MapCellRingedKey) == true) editCell(cellTag, value.toString())
            }
        }
    }
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.textOfTag(tag: String): String? =
    onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

/** Waits until the node [tag] shows a text satisfying [done]; on timeout fails with what it shows. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.awaitTag(tag: String, timeoutMs: Long, done: (String) -> Boolean) {
    try {
        waitUntil(timeoutMillis = timeoutMs) { textOfTag(tag)?.let(done) == true }
    } catch (e: Throwable) {
        val shown = textOfTag(tag)
        val description = when (tag) {
            "fuel-trim-base-refused", "fuel-trim-bulk-status", "fuel-trim-write-note" ->
                if (shown == null) "the control is absent" else "the control has unexpected text"
            else -> "the control shows $shown"
        }
        throw AssertionError("Timed out waiting on '$tag', $description", e)
    }
}

/**
 * Fuel Trim reads the logs of the open car's R0 ("3 logs from R0"): [keepOnly] ticks just [log] in "Change logs",
 * the screen reads that one alone, and this waits for its analysis.
 */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.loadLog(log: File) {
    with(RevisionLogsInteractions) {
        keepOnly(log.name)
        kotlin.test.assertEquals("1 log from Rev. 0", toolLogsLabel(), "the log kept: ${log.name}")
    }
    waitForIdle()
    awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") }
    val status = textOfTag("fuel-trim-status").orEmpty()
    kotlin.test.assertTrue(status.startsWith("✓ Loaded 1 file(s)"), "loading ${log.name}: $status")
}

/** Presses one of the grid's three views: "parent" (the logs' revision), "draft" or "change". */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.showView(view: String) {
    onNodeWithTag("fuel-trim-view-$view").performScrollTo().performClick()
    waitForIdle()
}

/** Selects the grid cell ([row], [col]); the inspector then describes it. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.selectGridCell(row: Int, col: Int) {
    val cell = onNodeWithTag("fuel-trim-grid-cell-$row-$col")
    // When the grid scrolls sideways, performScrollTo moves only that closest scroll container: a row below the
    // window's fold stays below it and the click lands outside the window. Bring the cell into the page's view.
    cell.performScrollTo()
    val windowHeight = onRoot().fetchSemanticsNode().size.height
    val bounds = cell.fetchSemanticsNode().boundsInRoot
    val dy = when {
        bounds.bottom > windowHeight -> bounds.bottom - windowHeight + 24f
        bounds.top < 0f -> bounds.top - 24f
        else -> 0f
    }
    if (dy != 0f) {
        onNodeWithTag("fuel-trim-page").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, dy) }
        waitForIdle()
    }
    // One click, no retry: the inspector's title must then name the cell that was clicked. A click that lands on
    // another cell (the grid moved under it) or is wiped (a log read clears the selection) fails here, with both cells.
    val clickedRpm = textOfTag("fuel-trim-grid-rpm-$row")
    val clickedLoad = textOfTag("fuel-trim-grid-load-$col")
    cell.performClick()
    waitForIdle()
    val title = textOfTag("fuel-trim-inspector-title")
    val named = Regex("^([\\d,.]+) rpm · ([\\d,.]+) % load$").matchEntire(title.orEmpty())?.groupValues
    fun near(header: String?, inspector: String?): Boolean {
        val a = header?.replace(",", "")?.toDoubleOrNull() ?: return false
        val b = inspector?.replace(",", "")?.toDoubleOrNull() ?: return false
        return kotlin.math.abs(a - b) <= 0.06
    }
    kotlin.test.assertTrue(
        named != null && near(clickedRpm, named[1]) && near(clickedLoad, named[2]),
        "clicked grid cell ($row,$col) = $clickedRpm rpm · $clickedLoad % load, but the inspector names: ${title ?: "no cell (selection empty)"}"
    )
}

/** The text of the grid cell ([row], [col]) in the view that is showing. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.gridCellText(row: Int, col: Int): String? = textOfTag("fuel-trim-grid-cell-$row-$col")

/** Number of cells the write band says the shown table changes ("3 cells change"), or null. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeButtonCount(): Int? =
    Regex("(\\d+) cells? changes?").matchEntire(textOfTag("fuel-trim-changed-cells").orEmpty())?.groupValues?.get(1)?.toInt()

/** The write band's button; [text] null for whatever it says. */
fun fuelTrimWriteButton(text: String? = null): SemanticsMatcher =
    hasClickAction() and hasAnyAncestor(hasTestTag("fuel-trim-write-band")) and
        (text?.let { hasText(it) } ?: hasText("Write ", substring = true))

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.isFuelTrimWriteEnabled(): Boolean =
    onAllNodes(fuelTrimWriteButton()).fetchSemanticsNodes().singleOrNull()
        ?.config?.contains(SemanticsProperties.Disabled) == false

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.awaitFuelTrimWrite() = waitUntil(timeoutMillis = 120_000) { isFuelTrimWriteEnabled() }

/** Presses the write button and waits for the write it starts to report [tables] tables written. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeFuelTrim(tables: Int, revision: String = "Rev. 1") {
    awaitFuelTrimWrite()
    val text = "Write $tables tables to $revision"
    val shown = onAllNodes(fuelTrimWriteButton()).fetchSemanticsNodes()
        .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
    kotlin.test.assertEquals(listOf(text), shown)
    onNode(fuelTrimWriteButton(text)).performClick()
    waitForIdle()
    awaitTag("fuel-trim-bulk-status", 300_000) { it.startsWith("✓") || it.startsWith("⚠") }
    kotlin.test.assertTrue(
        textOfTag("fuel-trim-bulk-status") == "✓ Applied corrections to $tables table(s)",
        "Fuel Trim must report a complete write of $tables tables",
    )
}

/** Select these switches in the same multi-select control Fuel Trim and PFI Share use. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.pickMapSwitch(switch: Int) = pickFuelTrimSwitches(setOf(switch))

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.pickFuelTrimSwitches(switches: Set<Int>) {
    waitUntil(timeoutMillis = 120_000) { onAllNodesWithTag("map-switch-picker").fetchSemanticsNodes().isNotEmpty() }
    val all = onNodeWithTag("map-switch-all")
    if (all.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On) {
        all.performScrollTo().performClick()
    }
    onNodeWithTag("map-switch-picker").performScrollTo().performClick()
    waitForIdle()
    fun picked(switch: Int) = onAllNodesWithTag("map-switch-option-$switch", useUnmergedTree = true)
        .fetchSemanticsNodes().singleOrNull()?.config?.getOrNull(SemanticsProperties.Selected)
    switches.forEach { switch ->
        val alreadyPicked = requireNotNull(picked(switch)) { "Switch $switch is missing from the picker" }
        if (!alreadyPicked) {
            onNodeWithTag("map-switch-option-$switch").performScrollTo().performClick()
            waitForIdle()
        }
    }
    ((0..9).toSet() - switches).filter { picked(it) == true }
        .forEach {
            onNodeWithTag("map-switch-option-$it").performScrollTo().performClick()
            waitForIdle()
        }
    kotlin.test.assertEquals(switches, (0..9).filter { picked(it) == true }.toSet())
    onNodeWithTag("map-switch-option-${switches.first()}").performKeyInput { pressKey(Key.Escape) }
    waitForIdle()
    val label = if (switches.size == 1) "Map switch ${switches.single()}" else
        "Map switches ${switches.sorted().joinToString(", ")}"
    onNodeWithTag("map-switch-picker").assertTextEquals(label)
}

/** Enables all switches where the definition has them. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.tickAllFuelTrimTables() {
    // The band shows a reason instead of its controls while the BIN is re-read.
    waitUntil(timeoutMillis = 120_000) { onAllNodesWithTag("write-target-reason").fetchSemanticsNodes().isEmpty() }
    val all = onAllNodesWithTag("map-switch-all").fetchSemanticsNodes().singleOrNull() ?: return
    if (all.config.getOrNull(SemanticsProperties.ToggleableState) != ToggleableState.On) {
        onNodeWithTag("map-switch-all").performClick()
        waitForIdle()
    }
}

/** The filter settings are a dialog of the Samples view. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.openFuelTrimFilters() {
    showView("samples")
    onNodeWithTag("fuel-trim-filter-open").performScrollTo().performClick()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.closeFuelTrimFilters() {
    onNodeWithTag("fuel-trim-filter-dialog-done").performClick()
    waitForIdle()
    showView("draft")
}

/** Writes all switches and returns the successful batch count text, which contains no map titles. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.writeAllFuelTrimTables(): String {
    tickAllFuelTrimTables()
    awaitFuelTrimWrite()
    onNode(fuelTrimWriteButton()).performClick()
    waitForIdle()
    awaitTag("fuel-trim-bulk-status", 300_000) { it.startsWith("✓") || it.startsWith("⚠") }
    val status = textOfTag("fuel-trim-bulk-status").orEmpty()
    check(Regex("""✓ Applied corrections to \d+ table\(s\)""").matches(status)) {
        "Fuel Trim did not report a complete batch"
    }
    return status
}

/** HO1..HO3, gasoline and ethanol, of map switch 0: what a write covers when the log names no switch. */
val SWITCH0_Z = listOf(FuelTrimW3.INPUT_Z, 0x67b80, 0x6a180, 0x6a380, 0x6c980, 0x6cb80)

/**
 * One write of map switch 0 from [before] to [after]: each of its six tables takes the configured table's new
 * word wherever that one moved (from the same base word) and no other byte of the BIN changes.
 */
fun assertSwitch0Write(before: ByteArray, after: ByteArray) {
    val input = FuelTrimW3.INPUT_Z
    val moved = (0 until 256).filter { FuelTrimW3.u16(before, input + 2 * it) != FuelTrimW3.u16(after, input + 2 * it) }
    val expected = before.copyOf()
    for (z in SWITCH0_Z) for (i in moved) {
        kotlin.test.assertEquals(
            FuelTrimW3.u16(before, input + 2 * i), FuelTrimW3.u16(before, z + 2 * i),
            "cell $i of the table at 0x${z.toString(16)} starts from another word than the configured table's"
        )
        expected[z + 2 * i] = after[input + 2 * i]
        expected[z + 2 * i + 1] = after[input + 2 * i + 1]
    }
    kotlin.test.assertContentEquals(expected, after, "the six tables of map switch 0 and no other byte change")
}

/** The Draft view's cells against the oracle's windows. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertOutputCells(log: String, cells: List<FuelTrimW3.Shown>) {
    showView("draft")
    for (cell in cells) {
        val text = gridCellText(cell.row, cell.col)
        val shown = text?.toDoubleOrNull()
        kotlin.test.assertTrue(
            shown != null && shown >= cell.low - 0.0005 && shown <= cell.high + 0.0005,
            "$log draft cell (${cell.row},${cell.col}): shows '$text', oracle window " +
                "${"%.4f".format(cell.low)}..${"%.4f".format(cell.high)} (${cell.why})"
        )
    }
}

/**
 * Waits for what the draft BIN holds, as the app re-parsed it, to show [raws] in the inspector's
 * "In R1 now" line of each cell (a word's value is raw * 2^-15, shown to three decimals).
 */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertInputShows(raws: Map<Pair<Int, Int>, Int>) {
    for ((cell, raw) in raws) {
        selectGridCell(cell.first, cell.second)
        val expected = "In Rev. 1 now: " + FuelTrimW3.shownText(raw)
        awaitTag("fuel-trim-inspector-in-draft", 120_000) { it == expected }
        onNodeWithTag("fuel-trim-inspector-in-draft").assertTextEquals(expected)
    }
}
