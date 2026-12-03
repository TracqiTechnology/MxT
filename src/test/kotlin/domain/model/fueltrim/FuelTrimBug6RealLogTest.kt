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
 * Expected values come from the independent Python oracle
 * (tools/golden/med17_oracle.py:v3) run on the raw CSVs — never from running
 * MxT's own Kotlin.
 *
 * The 2023 log warms up from 51.8 °C, so only its rows above 65 °C are learned.
 * DERIVED copies without the tmot column keep the whole warm-up in play where a
 * test needs its spread or its off-idle cells.
 *
 * DERIVED: the modified-copy tests (rka_w column removed / set to 1.5) use
 * hand-picked synthetic rka values, not raw Balazs data; the real logs carry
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

        // 750 rpm / 20% load idle cell, rows above 65 °C only:
        // oracle v3: 723 samples, mean/correction +10.286933%.
        val cell = result.diagnostics[0][1]
        assertEquals(750.0, cell.rpmBin)
        assertEquals(20.0, cell.loadBin)
        assertFalse(cell.rejected)
        assertEquals(723, cell.sampleCount)
        assertEquals(10.286933, cell.correctionApplied, 1e-4)

        // The same cell over the whole warm-up has the spread the old σ rule
        // rejected (σ ≈ 7.5); oracle v3 without tmot: +8.386191%, not rejected.
        val wholeWarmUp = analyze(withoutColumns(logFile("2023-05-19_21.08.33_log.csv"), "tmot")).diagnostics[0][1]
        assertFalse(wholeWarmUp.rejected)
        assertEquals(8.386191, wholeWarmUp.correctionApplied, 1e-4)

        // rka_w is logged (all-zero) ⇒ no "additive adaptation not logged" mark anywhere
        for (row in result.diagnostics) {
            for (c in row) assertFalse(c.additiveAdaptationSuspect, "unexpected mark at ${c.rpmBin}/${c.loadBin}")
        }
        assertFalse(result.missingChannels.contains("rka_w"))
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
        // Oracle v3 on the same modified copy: correction = ((rk+1.5)/rk)·frm·fra − 1
        // aggregated over the cell's samples = +19.268241% at 750 rpm / 20% load
        // (vs +10.286933% with rka = 0 — the distinguishing pair).
        val cell = result.diagnostics[0][1]
        assertEquals(19.268241, cell.correctionApplied, 1e-3)
        assertFalse(cell.additiveAdaptationSuspect, "rka logged ⇒ no mark")
    }

    // ── DERIVED: sparse nonzero rka_w is sample-and-held (Admiral ruling 4) ──

    @Test
    fun `DERIVED sparse nonzero rka_w is held between samples at the real 11 percent density`() {
        // The real 2023 log samples rka_w on 1347 of 12000 rows (~11%, roughly
        // every 9th row; first sample at data row 9). Replacing exactly those
        // sampled values with 1.5 (DERIVED, hand-picked) keeps the real density:
        // rows between samples must HOLD 1.5 and pre-first-sample rows stay
        // UNKNOWN. Oracle v3 (hold rule) on this copy: +19.248481% at
        // 750 rpm / 20% load. A skip/zero implementation leaves most rows at
        // the plain product and gives ≈ +10.9% instead; the dense-1.5 copy gives
        // +19.268241.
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
        assertEquals(19.248481, cell.correctionApplied, 1e-3, "held rows use the last rka sample")
        assertFalse(cell.additiveAdaptationSuspect, "cell has known-rka contributions ⇒ no mark")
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
