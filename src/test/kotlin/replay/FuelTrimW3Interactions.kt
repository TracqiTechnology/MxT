package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.preferences.fueltrim.FuelTrimPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.model.fueltrim.FuelTrimSettings
import kotlinx.serialization.json.Json
import support.PrivateTestData
import ui.components.FileChooser
import java.io.File
import java.text.DecimalFormat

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

    /** One screen cell: what the output table must show for the loaded log. */
    data class Shown(val row: Int, val col: Int, val text: String, val why: String)

    /*
     * Cold log (tmot 51.8..65.3). Stock raws: (0,3) 0x7E2F = 32303 -> 0.98581,
     * (0,1) 0x84EA = 34026 -> 1.03839.
     */
    val COLD_CELLS = listOf(
        // (750 rpm, 19.99 %): every sample nearest this cell is below 65 °C, so
        // nothing may change: 0.98581 -> "0.99". Unfiltered cold rows ask +21 %.
        // Of the 647 rows sharing weight into the cell none has tmot > 65; nine of
        // them (data rows 0..8, +22.9 %) come before the first tmot sample.
        Shown(0, 3, "0.99", "cold samples must not correct the cell"),
        // (750 rpm, 16.01 %): the 695 rows with tmot > 65: mean +10.21, median
        // +10.20, bilinear +10.22/+10.23 (sd 0.30). 1.03839 * 1.1022 = 1.1445.
        Shown(0, 1, "1.14", "the warm tail of the cold log still corrects")
    )

    /* 2024-05-19, tmot 87.0..87.8. Stock raws: (8,12) 32755, (9,13) 33213. */
    val WARM_CELLS = listOf(
        // (3200, 120): n=18, mean -5.83, median -5.82, bilinear -6.01/-5.86:
        // -5.9 ± 0.2. 32755/32768 * (1 - 0.059) = 0.9406 (stock shows "1").
        Shown(8, 12, "0.94", "5-6 % cell"),
        // (3500, 139.99): n=12, mean -7.22, median -7.08, bilinear -7.08/-6.95:
        // -7.1 ± 0.2. 33213/32768 * (1 - 0.071) = 0.9416 (stock shows "1.01").
        Shown(9, 13, "0.94", "7 % cell")
    )

    /* 2024-10-25, tmot 82.5..91.5, fra_w down to 0.79144. */
    val REGRESSION_CELLS = listOf(
        // (2000, 30): n=11, mean -15.54, median -15.51, bilinear -15.89/-15.51:
        // -15.7 ± 0.4. 31945/32768 * (1 - 0.157) = 0.8219.
        Shown(5, 5, "0.82", "a cell that needs 10-20 % gets it"),
        // (2400, 19.99): n=10, mean -20.92, median -20.90, bilinear -20.96/-20.92
        // (sd 0.16): -20.93 ± 0.35. 31458/32768 * (1 - 0.2093) = 0.7591.
        Shown(6, 3, "0.76", "a cell that needs about 20 % gets it"),
        // (3500, 49.99) and (4000, 49.99): all 77 / 81 rows are overrun with the
        // setpoint at 1.0469 > LAMGAMX, so no row qualifies and the stock value
        // stays: raw 32919 -> 1.0046 "1", raw 31957 -> 0.97525 "0.98".
        Shown(9, 7, "1", "overrun rows outside the lambda range must not correct"),
        Shown(10, 7, "0.98", "overrun rows outside the lambda range must not correct")
    )

    /**
     * Raw z words at (row, col) in every table of [ASSERTED_Z]. [stock] is the xxd
     * value; the windows are stock * (1 + oracle correction)^n for n = 1 (first
     * apply), 2 (second apply on top of it) and 3 (the single write on top of both).
     */
    data class RawCell(
        val row: Int, val col: Int, val stock: Int,
        val afterApply: IntRange, val afterSecondApply: IntRange, val afterWrite: IntRange
    ) {
        val offsetInTable: Int get() = (row * 16 + col) * 2
    }

    val RAW_CELLS = listOf(
        // -15.7 ± 0.4 %: factor 0.839..0.847; squared 0.703921..0.717409;
        // cubed 0.590590..0.607645. Times 31945.
        RawCell(5, 5, 31945, 26802..27057, 22487..22918, 18866..19412),
        // -20.93 ± 0.35 %: factor 0.7872..0.7942; squared 0.619684..0.630754;
        // cubed 0.487815..0.500945. Times 31458.
        RawCell(6, 3, 31458, 24764..24984, 19494..19843, 15345..15759),
        // No qualified row: untouched by all three writes.
        RawCell(9, 7, 32919, 32919..32919, 32919..32919, 32919..32919),
        RawCell(10, 7, 31957, 31957..31957, 31957..31957, 31957..31957)
    )

    const val BULK_DONE = "✓ Applied corrections to $RKW_TABLES table(s)"
    const val WRITE_QUESTION = "Are you sure you want to write rk_w corrections to the binary?"

    private val cellFormat = DecimalFormat("#.##")

    /** The text a MapTable cell shows for a raw z word, by the XDF equation. */
    fun shownText(raw: Int): String = cellFormat.format(raw * 0.000030517578125)

    fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    fun file(path: String): File = PrivateTestData.file(path)

    /** The bundled MED17 profile (rk_w selection) with the screen's default analysis settings. */
    fun applyProfile() {
        val stream = ProfileManager::class.java.getResourceAsStream(
            "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
        ) ?: error("MED17 profile not found on classpath")
        EcuPlatformPreference.platform = EcuPlatform.MED17
        ProfileManager.applyProfile(
            Json { ignoreUnknownKeys = true }.decodeFromString(
                ConfigurationProfile.serializer(), stream.bufferedReader().readText()
            )
        )
        FuelTrimPreferences.save(FuelTrimSettings())
    }
}

/** Stands in for the native multi-select log dialog: one queued pick per dialog opened. */
class FuelTrimLogChooser : FileChooser {
    private val picks = ArrayDeque<List<File>>()
    fun queue(vararg files: File) = picks.addLast(files.toList())

    override fun openMultiple(title: String, filter: ((String) -> Boolean)?): List<File> =
        picks.removeFirstOrNull() ?: error("Unexpected log dialog \"$title\": no answer queued")

    override fun open(title: String, filter: ((String) -> Boolean)?): File? =
        error("Fuel Trim logs are picked with the multi-select dialog, not \"$title\"")

    override fun save(title: String, suggestedName: String?): File? =
        error("Unexpected save dialog \"$title\"")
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
        throw AssertionError("Timed out waiting on '$tag', which shows: ${textOfTag(tag)}", e)
    }
}

/** Clicks "Load Fuel Trim Logs" (the dialog answers with [log]) and waits for the analysis. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.loadLog(chooser: FuelTrimLogChooser, log: File) {
    chooser.queue(log)
    onNodeWithText("Load Fuel Trim Logs").performScrollTo().performClick()
    waitForIdle()
    awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") || it.startsWith("Error") }
    val status = textOfTag("fuel-trim-status").orEmpty()
    kotlin.test.assertTrue(status.startsWith("✓ Loaded 1 file(s)"), "loading ${log.name}: $status")
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertOutputCells(log: String, cells: List<FuelTrimW3.Shown>) {
    onNodeWithText("Output: Corrected rk_w").performScrollTo()
    for (cell in cells) {
        val actual = textOfTag("fuel-trim-output-cell-${cell.row}-${cell.col}")
        kotlin.test.assertEquals(
            cell.text, actual,
            "$log output cell (${cell.row},${cell.col}): ${cell.why}"
        )
    }
}

/** Waits for the Input table (what the BIN holds, as re-parsed by the app) to show [raws]. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.assertInputShows(raws: Map<Pair<Int, Int>, Int>) {
    onNodeWithText("Input: Current rk_w", substring = true).performScrollTo()
    for ((cell, raw) in raws) {
        val tag = "fuel-trim-input-cell-${cell.first}-${cell.second}"
        awaitTag(tag, 120_000) { it == FuelTrimW3.shownText(raw) }
        onNodeWithTag(tag).assertTextEquals(FuelTrimW3.shownText(raw))
    }
}
