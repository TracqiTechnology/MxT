package zoo

import data.contract.Med17LogFileContract
import data.parser.med17log.Med17LogParser
import domain.model.fueltrim.FuelTrimAnalyzer
import replay.ReplayFixtures
import kotlin.math.abs
import org.junit.jupiter.api.Tag
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug 4 (fixed in 00c56cf, Jul 27): with trims swinging +-20 % in his logs, the
 * Fuel Trim screen reported "0 data" or one cell at 2 %. Session: his
 * 2024-10-25 log through the parser and analyzer. Oracle: per-cell trim
 * averages computed straight from the CSV columns (frm_w, fra_w), no app code,
 * over the rows whose lambda setpoint (lamsbg_w) is inside the ECU's adaptation
 * range 0.98..1.02 (Funktionsrahmen LAMGAMN / LAMGAMX): overrun and enrichment
 * rows are not trims the base map needs.
 */
@Tag("replay")
class Bug04FuelTrimDilutedTest {
    private val log = "2024-10-25_17.50.39_log.csv"

    @Test
    fun `strong trims in the log show up at their real size`() {
        val file = ReplayFixtures.med17Log(log)
        ReplayFixtures.require(file)
        val rpmBins = FuelTrimAnalyzer.DEFAULT_RPM_BINS
        val loadBins = FuelTrimAnalyzer.DEFAULT_LOAD_BINS

        // Independent oracle from the raw CSV
        val (header, rows) = ZooCsv.read(file)
        val iRpm = ZooCsv.column(header, "nmot_w")!!
        val iLoad = ZooCsv.column(header, "rl_w")!!
        val iStft = ZooCsv.column(header, "frm_w")!!
        val iLtft = ZooCsv.column(header, "fra_w")
        val iLambda = ZooCsv.column(header, "lamsbg_w")!!
        val sums = HashMap<Pair<Int, Int>, Double>()
        val counts = HashMap<Pair<Int, Int>, Int>()
        fun nearest(v: Double, bins: DoubleArray) = bins.indices.minByOrNull { abs(bins[it] - v) }!!
        for (row in rows) {
            val rpm = row.getOrNull(iRpm)?.toDoubleOrNull() ?: continue
            val load = row.getOrNull(iLoad)?.toDoubleOrNull() ?: continue
            val stft = row.getOrNull(iStft)?.toDoubleOrNull() ?: continue
            val ltft = iLtft?.let { row.getOrNull(it)?.toDoubleOrNull() } ?: 1.0
            val setpoint = row.getOrNull(iLambda)?.toDoubleOrNull() ?: continue
            if (setpoint <= 0.98 || setpoint >= 1.02) continue
            val key = nearest(rpm, rpmBins) to nearest(load, loadBins)
            // bug #6: trims combine as a product (FR 1385811-1385871), not a sum
            sums[key] = (sums[key] ?: 0.0) + (stft * ltft - 1.0) * 100
            counts[key] = (counts[key] ?: 0) + 1
        }
        val strong = sums.keys.filter { counts[it]!! >= 5 && abs(sums[it]!! / counts[it]!!) >= 5.0 }
        assertTrue(strong.size >= 5, "Fixture sanity: expected strong trims in $log")
        val strongest = strong.maxOf { abs(sums[it]!! / counts[it]!!) }

        // The app's path
        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file)
        assertTrue(parsed[Med17LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty().isNotEmpty(), "Parser found no fuel trim data")
        val result = FuelTrimAnalyzer.analyzeMed17Trims(parsed, rpmBins, loadBins)
        val shownMax = result.avgTrims.maxOf { row -> row.maxOf { abs(it) } }
        val shownCells = result.corrections.sumOf { row -> row.count { it != 0.0 } }

        assertTrue(shownMax >= strongest * 0.5,
            "Largest trim shown is %.1f %% but the log holds a %.1f %% cell".format(shownMax, strongest))
        assertTrue(shownCells >= strong.size / 3,
            "Only $shownCells correction cell(s) shown for ${strong.size} cells with >= 5 % trim in the log")
    }
}
