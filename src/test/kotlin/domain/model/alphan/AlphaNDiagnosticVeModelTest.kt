package domain.model.alphan

import data.contract.Me7LogFileContract.Header
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Alpha-N diagnostic's KFURL/KFPRG fits on a MEASURED manifold pressure (pvdks_w at WOT), against the ME7
 * Funktionsrahmen (me7-internal me7/me7-raw.txt): pbr_w = ps_w * fpbrkds_w (l.53540-53580), rl_w linear in ps_w
 * with the offset KFPRG and the slope KFURL (l.54322):
 *
 *     rl = (ps * fpbrkds - KFPRG * pu / 1013) * KFURL * ftbr
 *
 * No vpsspls: FR l.130343 / l.142841-142843 put it only in plsol = pssol / vpsspls_w (#219). The FR defaults
 * KFPRG 50 hPa and KFURL 0.105 are FR l.54365-54369 (smallest wnwue). The data below is written from that
 * relation, not from Rlsol/Plsol. The solver hard-codes tans 20 / tmot 96 for ftbr.
 */
class AlphaNDiagnosticVeModelTest {

    private val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

    /** 48 WOT rows, rpm 2000..5900, pvdks 1000..2175 mbar, half at pu 1013 and half at 900. */
    private fun logData(kfprg: Double, kfurl: Double = 0.105): Map<Header, List<Double>> {
        val n = 48
        val rpm = (0 until n).map { 2000.0 + 83.0 * it }
        val ps = (0 until n).map { 1000.0 + 25.0 * it }
        val pu = (0 until n).map { if (it % 2 == 0) 1013.0 else 900.0 }
        val rl = (0 until n).map { (ps[it] * 1.016 - kfprg * pu[it] / 1013.0) * kfurl * ftbr }
        val mshfm = (0 until n).map { 100.0 + 3.0 * it }
        return mapOf(
            Header.RPM_COLUMN_HEADER to rpm,
            Header.MAF_GRAMS_PER_SECOND_HEADER to mshfm,
            // 20 % below the MAF: the diagnostic is not GOOD, so the VE solvers run
            Header.THROTTLE_MODEL_AIRFLOW_HEADER to mshfm.map { it * 0.8 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 90.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to ps,
            Header.BAROMETRIC_PRESSURE_HEADER to pu,
            Header.ENGINE_LOAD_HEADER to rl
        )
    }

    @Test
    fun `#219 measured pvdks recovers the FR default KFURL and KFPRG without vpsspls`() {
        val result = AlphaNDiagnostic.analyze(logData(kfprg = 50.0), currentKfurl = 0.105, currentKfprg = 50.0)
        assertNotNull(result)
        assertEquals(0.105, result.kfurlSuggestion?.optimalKfurl ?: Double.NaN, 1e-6, "KFURL")
        assertEquals(50.0, result.kfprgSuggestion?.optimalKfprg ?: Double.NaN, 0.5, "KFPRG")
    }

    @Test
    fun `#221 an optimum outside the KFPRG search range gives no suggestion and no recommendation line`() {
        val result = AlphaNDiagnostic.analyze(logData(kfprg = 600.0), currentKfurl = 0.105, currentKfprg = 600.0)
        assertNotNull(result)
        assertNull(result.kfprgSuggestion, "an optimum at the search limit is not a fit")
        assertTrue(result.recommendations.none { it.startsWith("KFPRG:") }, result.recommendations.toString())
    }
}
