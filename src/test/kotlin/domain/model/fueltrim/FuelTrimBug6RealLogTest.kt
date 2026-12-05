package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header as H
import data.parser.med17log.Med17LogParser
import java.io.File
import kotlin.test.*
import support.PrivateTestData
import support.RequiresPrivateTestData

/**
 * Bug #6 real-log integration tests (parser → analyzer, no UI) for the
 * additive idle adaptation (rka_w) rule and the ORA-range marking.
 *
 * The 2023-05-19_21.08.33 expectations are derived by hand from the log's raw
 * columns (nmot_w, rl_w, frm_w, fra_w, rk_w, tmot, lamsbg_w, rka_w), not from
 * MxT and not from tools/golden/med17_oracle.py:
 *  - tmot, lamsbg_w, fra_w and rka_w are held until their next sample;
 *  - warm engine: only rows whose held tmot is above 65 °C (TMRAA start value,
 *    FR l.1123927); data rows 0..8 precede the first tmot sample and drop out;
 *  - lambda setpoint within 0.98..1.02 and its FR re-enable delay;
 *  - no row whose rpm moved faster than 1000 rpm/s since the row before;
 *  - a row trims ((rk_w + rka_w)/rk_w · frm_w · fra_w − 1) and is shared between
 *    the neighbouring breakpoints by linear weights (rpm weight × load weight);
 *  - a cell's value is the weighted mean, with rows further than 5 % from the
 *    weighted median down-weighted by 5 / distance.
 * The 2026 log expectation comes from the Python oracle.
 *
 * The 2023 log warms up from 51.8 °C, so only its rows above 65 °C are learned.
 * DERIVED copies without the tmot column keep the whole warm-up in play where a
 * test needs its spread or its off-idle cells.
 *
 * DERIVED: the modified-copy tests (rka_w column removed / set to 1.5) use
 * hand-picked synthetic rka values, not raw data from the tuner; the real logs carry
 * rka_w = 0 on every row.
 */
@RequiresPrivateTestData
class FuelTrimBug6RealLogTest {

    private val parser = Med17LogParser()

    private fun logFile(name: String): File = PrivateTestData.resource("logs/$name")

    private fun analyze(file: File): FuelTrimDiagnosticResult {
        val parsed = parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file)
        return FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(parsed)
    }

    /** Index of the rka_w column in the DS1 header line, or -1. */
    private fun rkaColumnIndex(headerLine: String): Int =
        headerLine.split(',').indexOfFirst { it.contains("(rka_w)") }

    /** [source] without the columns of the given DS1 variables. */
    private fun withoutColumns(source: File, vararg variables: String): File {
        val header = source.useLines { lines -> lines.drop(1).first() }.split(',')
        val dropped = variables.map { name -> header.indexOfFirst { it.contains("($name)") } }
        assertTrue(dropped.all { it >= 0 }, "missing one of ${variables.toList()} in ${source.name}")
        return surgically(source, "mxt-bug6-dropped-") { index, line ->
            if (index == 0) line
            else line.split(',').filterIndexed { i, _ -> i !in dropped }.joinToString(",")
        }
    }

    /** Copy [source] to a temp CSV, transforming each line (header + data). */
    private fun surgically(
        source: File,
        prefix: String,
        transform: (lineIndex: Int, line: String) -> String
    ): File {
        val out = File.createTempFile(prefix, ".csv")
        out.deleteOnExit()
        out.bufferedWriter().use { writer ->
            source.readLines().forEachIndexed { index, line ->
                writer.write(transform(index, line))
                writer.newLine()
            }
        }
        return out
    }

    // ── 14. real idle cell with rka_w logged (= 0 on every row) ──────

    @Test
    fun `real 2023 idle cell - rka logged zero - no mark and product-rule correction`() {
        val result = analyze(logFile("2023-05-19_21.08.33_log.csv"))

        // 750 rpm / 20% load idle cell (default axes), by hand from the raw columns.
        // Rows with weight in the cell (rpm < 1000, 10 < rl < 30), after each filter:
        //   all rows                           11863   (whole log 12000)
        //   held tmot > 65                       717   (whole log   717)
        //   lambda setpoint 0.98..1.02           717
        //   lambda re-enable delay               717
        //   rpm rate <= 1000 rpm/s               714   (whole log   714)
        // Weight 387.0820, weighted mean 10.209929, median 10.212040, sd 0.30; no
        // row is 5 % from the median, so the correction is the mean: +10.209929 %.
        // (Learning rows 0..8 too gives 723 rows and +10.286933 %.)
        assertEquals(12000 - 717, result.filterStats.single { it.label.startsWith("Warm engine") }.samplesRemoved)
        val cell = result.diagnostics[0][1]
        assertEquals(750.0, cell.rpmBin)
        assertEquals(20.0, cell.loadBin)
        assertFalse(cell.rejected)
        assertEquals(714, cell.sampleCount)
        assertEquals(10.209929, cell.correctionApplied, 1e-4)

        // The same cell over the whole warm-up has the spread the old σ rule
        // rejected. By hand without the tmot filter: 11863 cell rows, all inside
        // the lambda range, 11784 after the rpm rate; weight 6424.4485, mean
        // 7.401267, median 9.629378, sd 7.51; 4928 rows are more than 5 % from the
        // median and are down-weighted: +8.386191 %, not rejected.
        val wholeWarmUp = analyze(withoutColumns(logFile("2023-05-19_21.08.33_log.csv"), "tmot")).diagnostics[0][1]
        assertFalse(wholeWarmUp.rejected)
        assertEquals(8.386191, wholeWarmUp.correctionApplied, 1e-4)

        // rka_w is logged (all-zero) ⇒ no "additive adaptation not logged" mark anywhere
        for (row in result.diagnostics) {
            for (c in row) assertFalse(c.additiveAdaptationSuspect, "unexpected mark at ${c.rpmBin}/${c.loadBin}")
        }
        assertFalse(result.missingChannels.contains("rka_w"))
    }

    // ── rows before the first tmot sample leave no mark on the 404E axes ──

    @Test
    fun `real 2023 log on the 404E rk_w axes - rows before the first tmot sample mark no cell`() {
        // The 404E rk_w axes: xxd of MED17_1_62_STOCK.bin at 0x47406 (X * 0.25)
        // and 0x47426 (X * 0.0234375).
        val rpmAxis = doubleArrayOf(
            750.0, 1000.0, 1250.0, 1500.0, 1750.0, 2000.0, 2400.0, 2800.0,
            3200.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0
        )
        val loadAxis = intArrayOf(
            555, 683, 768, 853, 1067, 1280, 1707, 2133, 2560, 3200, 3840, 4480, 5120, 5973, 6827, 8064
        ).map { it * 0.0234375 }.toDoubleArray()
        val parsed = parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, logFile("2023-05-19_21.08.33_log.csv"))

        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(parsed, rpmAxis, loadAxis)

        // Only rows 0..8 (rl 18.30..18.45, rka_w not yet sampled) reach 19.99 % load
        // while warm or unknown: no warm row lies above 18.00 %. By hand, with them
        // learned the two cells hold 9 rows each; without them none.
        for (r in 0..1) {
            assertEquals(0, result.diagnostics[r][3].sampleCount, "${rpmAxis[r]} rpm / 19.99 %")
        }
        for (row in result.diagnostics) {
            for (c in row) assertFalse(c.additiveAdaptationSuspect, "rka_w is logged: mark at ${c.rpmBin}/${c.loadBin}")
        }
        // 750 rpm / 18.00 %: 11408 cell rows, 717 warm, 714 after the rpm rate;
        // weight 201.4107, mean 10.181753, median 10.181058, sd 0.29.
        assertEquals(714, result.diagnostics[0][2].sampleCount)
        assertEquals(10.181753, result.diagnostics[0][2].correctionApplied, 1e-4)
    }

    // ── 15. DERIVED: rka_w column removed ⇒ idle cells marked ────────

    @Test
    fun `DERIVED removing the rka_w column marks idle cells but not high-load cells`() {
        val noRka = withoutColumns(logFile("2023-05-19_21.08.33_log.csv"), "rka_w", "tmot")

        val result = analyze(noRka)
        // Idle/low-load cells inside the ORA approximation are marked…
        assertTrue(result.diagnostics[0][1].additiveAdaptationSuspect, "750/20 must be marked")
        assertTrue(result.diagnostics[1][1].additiveAdaptationSuspect, "1000/20 must be marked")
        // …a populated cell outside the ORA window is not (1500 rpm / 10% load,
        // n=136 in this log — above ORA_MAX_RPM).
        assertTrue(result.diagnostics[2][0].sampleCount > 0, "1500/10 must have samples")
        assertFalse(result.diagnostics[2][0].additiveAdaptationSuspect)
        // Marked cells still show their computed correction (rka was 0 anyway):
        assertEquals(8.386191, result.diagnostics[0][1].correctionApplied, 1e-4)
        assertTrue(result.missingChannels.contains("rka_w"))
    }

    // ── 16. DERIVED: nonzero rka_w ⇒ ((rk+rka)/rk)·stft·ltft − 1 ─────

    @Test
    fun `DERIVED nonzero rka_w of 1_5 percent shifts the idle correction per the FR fuel chain`() {
        val source = logFile("2023-05-19_21.08.33_log.csv")
        val headerLine = source.useLines { lines -> lines.drop(1).first() }
        val rkaIndex = rkaColumnIndex(headerLine)
        assertTrue(rkaIndex >= 0)

        val rka15 = surgically(source, "mxt-bug6-rka15-") { index, line ->
            if (index <= 1) line
            else {
                val cells = line.split(',').toMutableList()
                if (rkaIndex < cells.size) cells[rkaIndex] = "1.5"
                cells.joinToString(",")
            }
        }

        val result = analyze(rka15)
        // By hand on the same modified copy, each row ((rk_w+1.5)/rk_w)·frm·fra − 1,
        // rk_w from the same row: the same 714 rows, weight 387.0820, mean 19.191553,
        // median 19.143797, sd 0.35, no row 5 % from the median: +19.191553 %
        // at 750 rpm / 20% load (vs +10.209929 % with rka = 0 — the distinguishing pair).
        val cell = result.diagnostics[0][1]
        assertEquals(19.191553, cell.correctionApplied, 1e-3)
        assertFalse(cell.additiveAdaptationSuspect, "rka logged ⇒ no mark")
    }

    // ── DERIVED: sparse nonzero rka_w is sample-and-held (Admiral ruling 4) ──

    @Test
    fun `DERIVED sparse nonzero rka_w is held between samples at the real 11 percent density`() {
        // The real 2023 log samples rka_w on 1347 of 12000 rows (~11%, roughly
        // every 9th row; first sample at data row 9). Replacing exactly those
        // sampled values with 1.5 (DERIVED, hand-picked) keeps the real density:
        // rows between samples must HOLD 1.5. Every learned row follows the first
        // sample, so by hand the copy gives the dense-1.5 value, +19.191553 % at
        // 750 rpm / 20% load. Giving the term to sampled rows only leaves 634 of
        // the 714 rows at the plain product: +10.801048 %.
        val source = logFile("2023-05-19_21.08.33_log.csv")
        val headerLine = source.useLines { lines -> lines.drop(1).first() }
        val rkaIndex = rkaColumnIndex(headerLine)
        assertTrue(rkaIndex >= 0)

        val sparse15 = surgically(source, "mxt-bug6-sparse-rka15-") { index, line ->
            if (index <= 1) line
            else {
                val cells = line.split(',').toMutableList()
                if (rkaIndex < cells.size && cells[rkaIndex].isNotBlank()) cells[rkaIndex] = "1.5"
                cells.joinToString(",")
            }
        }

        val result = analyze(sparse15)
        val cell = result.diagnostics[0][1]
        assertEquals(19.191553, cell.correctionApplied, 1e-3, "held rows use the last rka sample")
        assertFalse(cell.additiveAdaptationSuspect, "cell has known-rka contributions ⇒ no mark")

        // Without the tmot column the nine rows before the first rka sample are
        // learned, and their rka stays UNKNOWN (plain product). By hand: 11784 rows,
        // weight 6424.4485, median 18.457867, robust +17.250133 %. Giving those nine
        // rows 1.5 as well would give +17.249890 %.
        val noTmot = analyze(withoutColumns(sparse15, "tmot")).diagnostics[0][1]
        assertEquals(11784, noTmot.sampleCount)
        assertEquals(17.250133, noTmot.correctionApplied, 5e-5, "rows before the first rka sample stay unknown")
    }

    // ── 17. real longft1_w-only log: no rka, no double count, no mark ─

    @Test
    fun `real 2026 longft1-only log applies frm times longft1 with no rka and no mark`() {
        val source = logFile("2026-03-22_18.13.11_log.csv")
        val parsed = parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, source)
        // Preconditions from the Captain's data: longft1_w only, no fra_w, no rka_w
        assertTrue(parsed[H.LTFT_COLUMN_HEADER].isNullOrEmpty(), "no fra_w in this log")
        assertFalse(parsed[H.LONG_TERM_FT_HEADER].isNullOrEmpty(), "longft1_w present")
        assertTrue(parsed[H.ADDITIVE_ADAPTATION_HEADER].isNullOrEmpty(), "no rka_w in this log")

        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(parsed)
        // Oracle v3: correction = frm·longft1 − 1 ⇒ −4.148337% at 3000 rpm / 120% load
        assertEquals(-4.148337, result.diagnostics[5][10].correctionApplied, 1e-4)
        // longft1_w already contains rka ⇒ NO ORA mark even though rka_w is absent
        for (row in result.diagnostics) {
            for (c in row) assertFalse(c.additiveAdaptationSuspect)
        }
        assertTrue(result.missingChannels.contains("rka_w"))

        // DERIVED no-double-count proof: adding an rka_w column of 1.5 must not
        // change a single correction, because LTFT comes from longft1_w.
        val withRka = surgically(source, "mxt-bug6-longft-rka-") { index, line ->
            when (index) {
                0 -> line
                1 -> "$line,FT add RK(rka_w)(%)"
                else -> "$line,1.5"
            }
        }
        val resultWithRka = analyze(withRka)
        for (r in result.corrections.indices) {
            assertContentEquals(
                result.corrections[r],
                resultWithRka.corrections[r],
                "row $r: rka on top of longft1_w would double count"
            )
        }
    }
}
