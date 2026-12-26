package domain.model.optimizer

import data.parser.me7log.Me7LogParser
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * KFPRG solver against the ME7 Funktionsrahmen (FR = me7-internal me7/me7-raw.txt), for a MEASURED manifold
 * pressure ps (#219) and for the search range (#221).
 *
 * FR l.53540-53580 (BGSRM block diagram): pbr_w = ps_w * fpbrkds_w. FR l.54322: rl_w is linear in ps_w with the
 * offset KFPRG and the slope KFURL. For a measured ps that is
 *
 *     rl = (ps * fpbrkds - KFPRG * pu / 1013) * KFURL * ftbr
 *
 * There is no vpsspls here: FR l.130343 / l.142841-142843 put vpsspls_w only in plsol = pssol / vpsspls_w, the
 * set-point chain.
 *
 * Both solvers hard-code tans 20 / tmot 96, so ftbr = 273 / (20 + 76 * 0.02 + 273) * (20 + 673.425) / 731.334.
 *
 * KFPRG defaults: FR l.54365-54369 (Vorbelegung): KFPRG 50 hPa at the smallest wnwue, 300 mbar at the largest;
 * KFURL 0.105. The stock 8D0907551M 0002 BIN holds 35..320 hPa (see [STOCK_KFPRG_MAX]).
 *
 * Expected values come from these relations written out here, or from the closed-form least-squares optimum
 * in [closedFormKfprg]. They never come from Rlsol, Plsol or a solver.
 */
class KfprgSolverTest {

    private val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

    private fun frLoad(ps: Double, pu: Double, kfprg: Double, kfurl: Double, fpbrkds: Double = 1.016): Double =
        (ps * fpbrkds - kfprg * pu / 1013.0) * kfurl * ftbr

    private fun entry(rpm: Double, ps: Double, pu: Double, rl: Double) = WotLogEntry(
        rpm = rpm, requestedLoad = rl, actualLoad = rl, requestedMap = ps, actualMap = ps,
        barometricPressure = pu, wgdc = 50.0, throttleAngle = 90.0
    )

    /** 48 WOT rows, rpm 2000..5900, ps 1000..2175, half at pu 1013 and half at 900, load from the FR relation. */
    private fun frEntries(kfprgAt: (Double) -> Double = { 50.0 }, kfurl: Double = 0.105): List<WotLogEntry> =
        (0 until 48).map { i ->
            val rpm = 2000.0 + 83.0 * i
            val ps = 1000.0 + 25.0 * i
            val pu = if (i % 2 == 0) 1013.0 else 900.0
            entry(rpm, ps, pu, frLoad(ps, pu, kfprgAt(rpm), kfurl))
        }

    @Test
    fun `#219 measured ps recovers the FR default KFPRG without vpsspls`() {
        val result = KfprgSolver.solve(frEntries(), kfurl = 0.105)
        assertEquals(50.0, result?.optimalKfprg ?: Double.NaN, 0.5, "scalar KFPRG")
        val perRpm = result?.perRpmKfprg?.rpmValues
        assertNotNull(perRpm, "per-RPM values")
        for ((rpm, value) in perRpm) assertEquals(50.0, value, 0.5, "KFPRG at $rpm rpm")
    }

    @Test
    fun `#221 a KFPRG of 300 hPa, the FR value at the largest wnwue, is inside the search range`() {
        val result = KfprgSolver.solve(frEntries({ 300.0 }), kfurl = 0.105)
        assertEquals(300.0, result?.optimalKfprg ?: Double.NaN, 0.5)
    }

    @Test
    fun `#221 an optimum outside the search range is not reported as a fit`() {
        assertNull(KfprgSolver.solve(frEntries({ 600.0 }), kfurl = 0.105))
    }

    @Test
    fun `#221 a per-RPM bin whose optimum is at a limit is left out`() {
        // Bins 2000..3750 rpm at 60 hPa, the top bin (5650..5850 rpm) at 600 hPa. 12 rows a bin, 500 rpm wide.
        val entries = (0 until 96).map { i ->
            val center = 2250.0 + 500.0 * (i / 12)
            val rpm = center - 110.0 + 20.0 * (i % 12)
            val ps = 1000.0 + 12.0 * i
            val pu = if (i % 2 == 0) 1013.0 else 900.0
            val kfprg = if (center > 5500.0) 600.0 else 60.0
            entry(rpm, ps, pu, frLoad(ps, pu, kfprg, 0.105))
        }
        val perRpm = KfprgSolver.solve(entries, kfurl = 0.105)?.perRpmKfprg?.rpmValues
        assertNotNull(perRpm, "per-RPM values")
        assertTrue(perRpm.none { it.first > 5500.0 }, "no entry for the 5750 rpm bin, got $perRpm")
        assertTrue(perRpm.isNotEmpty())
        for ((rpm, value) in perRpm) {
            assertEquals(60.0, value, 0.5, "KFPRG at $rpm rpm")
            assertTrue(value != 0.0 && value != 400.0, "a limit value at $rpm rpm")
        }
    }

    // ── Real logs and the stock KFPBRK ──────────────────────────────────

    /**
     * Stock KFPBRK of 8D0907551M-0002.bin (identical in 8D0907551M-002_5120-stock_map-nyet.bin), decoded by hand:
     * x = rl % at 0x1BB3A (u16 little-endian, x 0.023438), y = rpm at 0x1BB26 (x 0.25), z at 0x1BB4E (x 0.000031),
     * one row per rpm. Every cell is 1.0158 except the rows below.
     */
    private fun stockKfpbrk(): Map3d {
        val loads = arrayOf(40.0, 60.0, 80.0, 90.0, 100.0, 110.0, 120.0, 130.0, 140.0, 170.0)
        val rpms = arrayOf(680.0, 1000.0, 1280.0, 1520.0, 2000.0, 2520.0, 3000.0, 3800.0, 5000.0, 6000.0)
        val z = Array(10) { Array(10) { 1.0158 } }
        z[5][8] = 1.0356; z[5][9] = 1.0356
        z[6][4] = 1.0317; for (c in 5..9) z[6][c] = 1.0356
        z[7][3] = 1.0277; for (c in 4..9) z[7][c] = 1.0396
        return Map3d(loads, rpms, z)
    }

    /** Bilinear lookup, clamped to the axes, written out here. */
    private fun bilinear(map: Map3d, x: Double, y: Double): Double {
        fun cell(axis: Array<Double>, v: Double): Pair<Int, Double> {
            val c = v.coerceIn(axis.first(), axis.last())
            val i = (0 until axis.size - 1).first { c <= axis[it + 1] }
            return i to (c - axis[i]) / (axis[i + 1] - axis[i])
        }
        val (xi, xf) = cell(map.xAxis, x)
        val (yi, yf) = cell(map.yAxis, y)
        val z = map.zAxis
        val lo = z[yi][xi] + (z[yi][xi + 1] - z[yi][xi]) * xf
        val hi = z[yi + 1][xi] + (z[yi + 1][xi + 1] - z[yi + 1][xi]) * xf
        return lo + (hi - lo) * yf
    }

    /** The KFPRG minimizing sum((rl_pred - rl)^2) for a fixed KFURL: rl_pred is linear in KFPRG, using each entry's logged tans. */
    private fun closedFormKfprg(entries: List<WotLogEntry>, kfurl: Double, kfpbrk: Map3d?): Double {
        var num = 0.0
        var den = 0.0
        for (e in entries) {
            val tans = e.intakeAirTemp
            val entryFtbr = 273.0 / (tans + (96.0 - tans) * 0.02 + 273.0) * (tans + 673.425) / 731.334
            val c = kfurl * entryFtbr
            val fho = e.barometricPressure / 1013.0
            val fp = if (kfpbrk == null) 1.016 else bilinear(kfpbrk, e.actualLoad, e.rpm)
            val a = c * fho
            num += a * (e.actualMap * fp * c - e.actualLoad)
            den += a * a
        }
        return num / den
    }

    private fun wotEntries(log: String): List<WotLogEntry> {
        val file = File("example/me7/logs/me7/$log")
        assertTrue(file.exists(), "the committed fixture ${file.path} must exist")
        val values = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPTIMIZER, file)
        return OptimizerCalculator.filterWotEntries(values, 80.0)
    }

    @Test
    fun `#221 log_typical_20200922_105012 with the stock KFPBRK fits past the old limit of 200`() {
        val entries = wotEntries("log_typical_20200922_105012.csv")
        assertTrue(entries.size > 500, "WOT rows: ${entries.size}")
        val kfpbrk = stockKfpbrk()
        val expected = closedFormKfprg(entries, 0.095, kfpbrk)
        assertTrue(expected > 200.0 && expected < 400.0, "the oracle is past the old limit and inside the new range: $expected")
        val result = KfprgSolver.solve(entries, kfurl = 0.095, kfpbrkMap = kfpbrk)
        assertEquals(expected.roundToInt().toDouble(), result?.optimalKfprg ?: Double.NaN, 0.5)
    }

    @Test
    fun `#219 log_typical_20180722_131032 with the stock KFPBRK fits the closed-form optimum`() {
        val entries = wotEntries("log_typical_20180722_131032.csv")
        assertTrue(entries.size > 500, "WOT rows: ${entries.size}")
        val kfpbrk = stockKfpbrk()
        val expected = closedFormKfprg(entries, 0.089, kfpbrk)
        val result = KfprgSolver.solve(entries, kfurl = 0.089, kfpbrkMap = kfpbrk)
        assertTrue(abs(expected - expected.roundToInt()) < 0.45, "the oracle is not at a grid tie: $expected")
        assertEquals(expected.roundToInt().toDouble(), result?.optimalKfprg ?: Double.NaN, 0.5)
    }

    @Test
    fun `#221 both 551M logs with the stock KFPBRK and KFURL 0_098 fit past the old limit of 200`() {
        // The two logs the Optimizer chain session analyses together (1488 WOT rows).
        val entries = wotEntries("log_typical_20180722_131032.csv") + wotEntries("log_typical_20200922_105012.csv")
        val kfpbrk = stockKfpbrk()
        val expected = closedFormKfprg(entries, 0.098, kfpbrk)
        assertTrue(expected > 200.0 && expected < 400.0, "the oracle is past the old limit and inside the new range: $expected")
        val result = KfprgSolver.solve(entries, kfurl = 0.098, kfpbrkMap = kfpbrk)
        assertEquals(expected.roundToInt().toDouble(), result?.optimalKfprg ?: Double.NaN, 0.5)
    }

    @Test
    fun `fit returns AtSearchLimit at both 0 and 400 hPa boundaries (#300 #315)`() {
        val above = KfprgSolver.fit(frEntries({ 520.0 }), kfurl = 0.105)
        assertTrue(above is KfprgSolver.FitOutcome.AtSearchLimit, "expected AtSearchLimit above 400 hPa, got $above")
        assertEquals(400.0, (above as KfprgSolver.FitOutcome.AtSearchLimit).boundaryHpa, 1e-6)

        val below = KfprgSolver.fit(frEntries({ -40.0 }), kfurl = 0.105)
        assertTrue(below is KfprgSolver.FitOutcome.AtSearchLimit, "expected AtSearchLimit below 0 hPa, got $below")
        assertEquals(0.0, (below as KfprgSolver.FitOutcome.AtSearchLimit).boundaryHpa, 1e-6)

        val tooFew = KfprgSolver.fit(frEntries({ 70.0 }).take(10), kfurl = 0.105)
        assertTrue(tooFew is KfprgSolver.FitOutcome.InsufficientData, "expected InsufficientData for 10 rows")
    }

    @Test
    fun `buildSuggestedMap interpolates per-RPM KFPRG, preserves cam offsets and zero cells, and applies 5120 Z-scale`() {
        // Linear ramp from 65 hPa at 2250 rpm to 145 hPa at 5750 rpm
        fun trueKfprg(rpm: Double): Double {
            val t = ((rpm - 2250.0) / (5750.0 - 2250.0)).coerceIn(0.0, 1.0)
            return 65.0 + t * (145.0 - 65.0)
        }
        val entries = (0 until 80).map { i ->
            val bin = i / 10
            val center = 2250.0 + 500.0 * bin
            val rpm = center - 90.0 + 20.0 * (i % 10)
            val ps = 1000.0 + 15.0 * i
            val pu = if (i % 2 == 0) 1013.0 else 900.0
            entry(rpm, ps, pu, frLoad(ps, pu, trueKfprg(rpm), 0.105))
        }

        val outcome = KfprgSolver.fit(entries, kfurl = 0.105)
        assertTrue(outcome is KfprgSolver.FitOutcome.Fitted, "expected Fitted, got $outcome")
        val fitted = (outcome as KfprgSolver.FitOutcome.Fitted).result

        // 6x10 KFPRG map: row 0 = 50 hPa, row 1 = 75 hPa (+25 cam offset), rows 2..5 = 0.0 (disabled)
        val rpms = arrayOf(680.0, 1000.0, 1520.0, 2250.0, 3000.0, 3750.0, 4500.0, 5250.0, 5750.0, 6520.0)
        val cams = arrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0)
        val z = Array(6) { r ->
            Array(10) {
                when (r) {
                    0 -> 50.0
                    1 -> 75.0
                    else -> 0.0
                }
            }
        }
        val currentMap = Map3d(rpms, cams, z)

        val nativeMap = built(KfprgSolver.buildSuggestedMap(currentMap, fitted, kfprgZScale = 1.0))
        assertEquals(65.0, nativeMap.zAxis[0][3], 1.5, "row 0 at 2250 rpm")
        assertEquals(145.0, nativeMap.zAxis[0][8], 1.5, "row 0 at 5750 rpm")
        assertEquals(90.0, nativeMap.zAxis[1][3], 1.5, "row 1 (+25 hPa cam offset) at 2250 rpm")
        assertEquals(170.0, nativeMap.zAxis[1][8], 1.5, "row 1 (+25 hPa cam offset) at 5750 rpm")
        for (r in 2..5) {
            for (c in 0 until 10) assertEquals(0.0, nativeMap.zAxis[r][c], 0.0, "disabled cell ($r,$c)")
        }

        // 5120 native XDF (kfprgZScale = 0.5): currentMap holds halved ECU hPa (25.0, 37.5 -> +25 physical offset)
        val z5120 = Array(6) { r ->
            Array(10) {
                when (r) {
                    0 -> 25.0
                    1 -> 37.5
                    else -> 0.0
                }
            }
        }
        val map5120 = built(KfprgSolver.buildSuggestedMap(Map3d(rpms, cams, z5120), fitted, kfprgZScale = 0.5))
        assertEquals(32.5, map5120.zAxis[0][3], 1.0, "5120 halved row 0 at 2250 rpm")
        assertEquals(72.5, map5120.zAxis[0][8], 1.0, "5120 halved row 0 at 5750 rpm")
        assertEquals(45.0, map5120.zAxis[1][3], 1.0, "5120 halved row 1 (+12.5 ECU hPa) at 2250 rpm")
        assertEquals(85.0, map5120.zAxis[1][8], 1.0, "5120 halved row 1 (+12.5 ECU hPa) at 5750 rpm")
        assertEquals(0.0, map5120.zAxis[3][3], 0.0, "disabled cell stays 0.0")
    }

    private fun built(suggestion: KfprgSolver.Suggestion): Map3d {
        assertTrue(suggestion is KfprgSolver.Suggestion.Built, "expected a map, got $suggestion")
        return (suggestion as KfprgSolver.Suggestion.Built).map
    }

    private fun flatFit(kfprg: Double) = KfprgSolver.SolverResult(
        optimalKfprg = kfprg, rmse = 0.0, errorReductionPercent = 0.0,
        sensitivityCurve = emptyList(), perRpmKfprg = null, baselineRmse = 0.0
    )

    private fun camMap(vararg rows: Double) = Map3d(
        arrayOf(1000.0, 3000.0, 5000.0),
        Array(rows.size) { it * 10.0 },
        Array(rows.size) { r -> Array(3) { rows[r] } }
    )

    @Test
    fun `a cam row the offset takes above 400 hPa is kept as computed`() {
        // Fitted 300 at cam 0; the rows stand +150 and -60 hPa from the file's cam 0 row of 100.
        val map = built(KfprgSolver.buildSuggestedMap(camMap(100.0, 250.0, 40.0), flatFit(300.0)))
        assertEquals(300.0, map.zAxis[0][1], 1e-9)
        assertEquals(450.0, map.zAxis[1][1], 1e-9)
        assertEquals(240.0, map.zAxis[2][1], 1e-9)
    }

    @Test
    fun `a cam row the offset takes below 0 hPa is refused, not written as 0`() {
        // Fitted 50 at cam 0; the second row stands -100 hPa from it: 50 - 100 = -50 at the first speed.
        val suggestion = KfprgSolver.buildSuggestedMap(camMap(200.0, 100.0), flatFit(50.0))
        assertEquals(KfprgSolver.Suggestion.BelowZero(rpm = 1000.0, hpa = -50.0), suggestion)
    }

    /** [kfprgAt] in the bins that have rows: 12 rows from 2050 rpm and 12 from 5050, each in one 500 rpm bin. */
    private fun twoBins(low: Double, high: Double): List<WotLogEntry> = (0 until 24).map { i ->
        val rpm = if (i < 12) 2050.0 + 20.0 * i else 5050.0 + 20.0 * (i - 12)
        val ps = 1000.0 + 100.0 * (i % 12)
        entry(rpm, ps, 1013.0, frLoad(ps, 1013.0, if (i < 12) low else high, 0.105))
    }

    /** Pooled, the two errors meet inside the range: the bins are what show there is no fit. */
    @Test
    fun `rpm bins that end at opposite limits are refused, not fitted with one value`() {
        for ((low, high, boundary) in listOf(Triple(-200.0, 600.0, 0.0), Triple(60.0, 600.0, 400.0))) {
            val outcome = KfprgSolver.fit(twoBins(low, high), kfurl = 0.105)
            assertEquals(KfprgSolver.FitOutcome.AtSearchLimit(boundary, 0.0..400.0), outcome, "bins at $low and $high hPa")
        }
    }

    @Test
    fun `adjacent populated rpm bins at opposite limits are refused even with a narrow rpm span`() {
        val adjacent = twoBins(-200.0, 600.0).mapIndexed { index, entry ->
            entry.copy(rpm = if (index < 12) 2450.0 else 2550.0)
        }

        val outcome = KfprgSolver.fit(adjacent, kfurl = 0.105)

        assertEquals(KfprgSolver.FitOutcome.AtSearchLimit(0.0, 0.0..400.0), outcome)
    }

    @Test
    fun `a log of one rpm bin inside the range keeps its single value`() {
        val oneBin = (0 until 24).map { i ->
            val ps = 1000.0 + 50.0 * i
            entry(3050.0 + 10.0 * i, ps, 1013.0, frLoad(ps, 1013.0, 60.0, 0.105))
        }
        val outcome = KfprgSolver.fit(oneBin, kfurl = 0.105)
        assertTrue(outcome is KfprgSolver.FitOutcome.Fitted, "$outcome")
        assertEquals(60.0, (outcome as KfprgSolver.FitOutcome.Fitted).result.optimalKfprg, 0.5)
        assertNull(outcome.result.perRpmKfprg)
    }
}
