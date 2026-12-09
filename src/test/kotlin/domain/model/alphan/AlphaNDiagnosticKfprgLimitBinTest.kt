package domain.model.alphan

import data.contract.Me7LogFileContract.Header
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * #221 in the Alpha-N diagnostic's per-RPM KFPRG fit: a bin whose optimum is at an end of the 0..400 hPa search
 * range is not a fit and gets no value. Data from the FR relation (me7-raw.txt l.53540-53580, l.54322), no vpsspls:
 *
 *     rl = (ps * fpbrkds - KFPRG * pu / 1013) * KFURL * ftbr
 *
 * Eight 500 rpm bins of 12 WOT rows. Bins 2250..4750 rpm use KFPRG 60 hPa. The 5750 rpm bin uses 600 hPa (past the
 * upper end). The 5250 rpm bin uses a KFPRG below 0 (past the lower end), chosen so the two outlier bins cancel in
 * the KFURL least-squares fit: sum(x * residual) = 0 with x = (ps * fpbrkds - 60 * fho) * ftbr, so the diagnostic's
 * KFURL stays 0.105 and the other bins fit 60 exactly.
 */
class AlphaNDiagnosticKfprgLimitBinTest {

    private val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

    @Test
    fun `#221 per-RPM KFPRG bins whose optimum is at either search limit have no value`() {
        val n = 96
        val bin = (0 until n).map { it / 12 }
        val rpm = (0 until n).map { 2250.0 + 500.0 * bin[it] - 110.0 + 20.0 * (it % 12) }
        val ps = (0 until n).map { 1000.0 + 12.0 * it }
        val pu = (0 until n).map { if (it % 2 == 0) 1013.0 else 900.0 }
        val fho = pu.map { it / 1013.0 }
        val x = (0 until n).map { (ps[it] * 1.016 - 60.0 * fho[it]) * ftbr }
        val high = 600.0
        val weightHigh = (0 until n).filter { bin[it] == 7 }.sumOf { x[it] * fho[it] }
        val weightLow = (0 until n).filter { bin[it] == 6 }.sumOf { x[it] * fho[it] }
        val low = 60.0 - (high - 60.0) * weightHigh / weightLow
        assertTrue(low < 0.0, "the 5250 rpm bin is below the search range: $low")
        val rl = (0 until n).map {
            val kfprg = when (bin[it]) { 7 -> high; 6 -> low; else -> 60.0 }
            (ps[it] * 1.016 - kfprg * fho[it]) * 0.105 * ftbr
        }
        val mshfm = (0 until n).map { 100.0 + 2.0 * it }
        val data = mapOf(
            Header.RPM_COLUMN_HEADER to rpm,
            Header.MAF_GRAMS_PER_SECOND_HEADER to mshfm,
            // 20 % below the MAF: the diagnostic is not GOOD, so the VE solvers run
            Header.THROTTLE_MODEL_AIRFLOW_HEADER to mshfm.map { it * 0.8 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 90.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to ps,
            Header.BAROMETRIC_PRESSURE_HEADER to pu,
            Header.ENGINE_LOAD_HEADER to rl
        )
        val result = AlphaNDiagnostic.analyze(data, currentKfurl = 0.105, currentKfprg = 60.0)
        assertNotNull(result)
        assertEquals(0.105, result.kfurlSuggestion?.optimalKfurl ?: Double.NaN, 1e-6, "KFURL")
        val suggestion = assertNotNull(result.kfprgSuggestion, "the scalar optimum is inside the range")
        val perRpm = assertNotNull(suggestion.perRpmValues, "per-RPM values")
        assertEquals(listOf(2250.0, 2750.0, 3250.0, 3750.0, 4250.0, 4750.0), perRpm.map { it.first }, "fitted bins, got $perRpm")
        for ((r, value) in perRpm) assertEquals(60.0, value, 0.5, "KFPRG at $r rpm")
    }
}
