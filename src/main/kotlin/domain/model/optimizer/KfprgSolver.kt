package domain.model.optimizer

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * KFPRG Solver: Finds optimal per-RPM residual gas partial pressure values from logs.
 *
 * KFPRG is the internal exhaust partial pressure offset (hPa) in the BGSRM VE model.
 * It represents the manifold pressure at which cylinder filling (rl) = 0.
 * The BGSRM formula (me7-raw.txt line 54297–54327): rl_w is linear in the manifold pressure ps_w, with the
 * offset pirg_w and the slope fupsrl_w, after the combustion chamber pressure correction pbr_w = ps_w × FPBRKDS
 * (block diagram, l.53540-53580):
 *
 *   rl = (ps × FPBRKDS − pirg_w) × fupsrl_w
 *   where pirg_w = KFPRG(nmot, wnw) × fho_w and fupsrl_w = KFURL × ftbr_w
 *
 * VPSSPLS belongs only to the set-point chain, plsol = pssol / VPSSPLS (l.130343, l.142841-142843); a MEASURED
 * pressure does not get it. [rlFromManifoldPressure] is this relation (#219).
 *
 * Calibration method (me7-raw.txt line 54393):
 *   "ps-Offset KFPRG (bei rl = 0) und Geradensteigung KFURL ermitteln."
 *   (At rl = 0, determine ps-offset KFPRG, then determine slope KFURL.)
 *
 * The solver minimizes the RMSE between actual load (rl_w from MAF) and
 * VE-model-predicted load (from the measured pressure, [rlFromManifoldPressure]) by searching
 * for the KFPRG value that best fits the data.
 *
 * XDF: "Internal exhaust partial pressure dependent on cam adjustment when sumode=0"
 * FR l.54365-54367: 50 hPa at the smallest wnwue, 300 mbar at the largest. The stock 8D0907551M 0002 BIN holds
 * 35..320 hPa, varying with RPM and cam angle. The search range is 0..400 hPa; an optimum at either end of the
 * range is not a fit and is not reported (#221).
 *
 * @see documentation/me7-alpha-n-calibration.md §Priority 2
 * @see documentation/me7-boost-control.md §3
 */
object KfprgSolver {

    /** Default KFPRG when no data is available (stock 1.8T typical value) */
    const val DEFAULT_KFPRG = 70.0

    /** KFPRG search range (hPa): covers the FR values (50..300) and the stock 551M map (35..320). */
    private val DEFAULT_SEARCH_RANGE = 0.0..400.0
    private const val DEFAULT_STEPS = 400

    /**
     * Relative load rl (%) predicted from a MEASURED or estimated manifold pressure [ps], from the ME7
     * Funktionsrahmen (me7-internal me7/me7-raw.txt): pbr_w = ps_w * fpbrkds_w (BGSRM block diagram,
     * l.53540-53580) and the linear rl_w-ps_w relation with offset KFPRG and slope KFURL (l.54322):
     *
     *     rl = (ps * fpbrkds - KFPRG * fho) * KFURL * ftbr,   fho = pu / 1013
     *
     * [ps] is not a set point: it gets no VPSSPLS. VPSSPLS (1.016) is only in plsol = pssol / vpsspls_w
     * (l.130343, l.142841-142843), which is why [domain.model.rlsol.Rlsol.rlsol], the inverse of that chain,
     * must not be fed a measured pressure (#219). No external EGR. Linear in [ps], not clamped.
     *
     * @param pu Barometric pressure (mbar)
     * @param ps Measured (or estimated) manifold pressure (mbar)
     * @param tans Intake air temperature (°C)
     * @param tmot Coolant temperature (°C)
     * @param kfurl VE slope constant (%/hPa)
     * @param kfprg Internal residual gas partial pressure (hPa) at 1013 hPa
     * @param fpbrkds Combustion chamber pressure correction factor (KFPBRK, default 1.016)
     */
    fun rlFromManifoldPressure(
        pu: Double, ps: Double, tans: Double, tmot: Double, kfurl: Double, kfprg: Double, fpbrkds: Double = 1.016
    ): Double {
        val kffwtbr = 0.02
        val fho = pu / 1013.0
        val pirg = fho * kfprg
        val evtmod = tans + (tmot - tans) * kffwtbr
        val fwft = (tans + 673.425) / 731.334
        val ftbr = 273.0 / (evtmod + 273.0) * fwft
        return (ps * fpbrkds - pirg) * (kfurl * ftbr)
    }

    private fun rlOf(
        entry: OptimizerCalculator.WotLogEntry, kfurl: Double, kfprg: Double, kfpbrkMap: Map3d?
    ): Double {
        val kfpbrkValue = kfpbrkMap?.lookup(entry.actualLoad, entry.rpm) ?: 1.016
        return rlFromManifoldPressure(
            pu = entry.barometricPressure, ps = entry.actualMap, tans = 20.0, tmot = 96.0,
            kfurl = kfurl, kfprg = kfprg, fpbrkds = kfpbrkValue
        )
    }

    /**
     * Auto-read KFPRG from the BIN/XDF map list.
     * KFPRG is a 2D map (RPM × cam angle → hPa) or may be stored as a 1D Kennlinie.
     *
     * @return The KFPRG value as a scalar (first value), or null if not found.
     */
    fun findKfprgFromBin(mapList: List<Pair<TableDefinition, Map3d>>): Double? {
        val kfprgMap = findKfprgMapFromBin(mapList)
        if (kfprgMap != null) {
            val z = kfprgMap.zAxis
            if (z.isNotEmpty() && z[0].isNotEmpty()) {
                // Return the average of the first row (across RPM at first cam position)
                return z[0].average()
            }
        }
        return null
    }

    /**
     * Auto-read KFPRG as a full Map3d from BIN/XDF.
     *
     * @return The KFPRG Map3d, or null if not found.
     */
    fun findKfprgMapFromBin(mapList: List<Pair<TableDefinition, Map3d>>): Map3d? {
        val kfprgPair = mapList.find {
            it.first.tableName.equals("KFPRG", ignoreCase = true)
        }
        return kfprgPair?.second
    }

    /**
     * Look up KFPRG at a given RPM from a KFPRG map.
     * KFPRG is indexed by RPM on x-axis and cam angle on y-axis.
     * For engines without variable cam timing, uses the first y-axis value.
     *
     * @param kfprgMap The KFPRG Map3d from the BIN
     * @param rpm Engine RPM
     * @param camAngle Cam angle in °KW (default 0.0 for non-variable cam)
     * @return KFPRG value in hPa
     */
    fun lookupKfprg(kfprgMap: Map3d?, rpm: Double, camAngle: Double = 0.0): Double {
        if (kfprgMap == null) return DEFAULT_KFPRG
        if (kfprgMap.xAxis.isEmpty() || kfprgMap.yAxis.isEmpty()) return DEFAULT_KFPRG

        // KFPRG XDF: x=RPM, y=cam°KW → hPa
        return kfprgMap.lookup(rpm, camAngle)
    }

    /**
     * Solve for a single best-fit KFPRG scalar across all WOT samples.
     *
     * Grid-searches KFPRG over the given range, computing the VE model load
     * prediction at each candidate value and measuring RMSE against actual load.
     *
     * @param wotEntries WOT log entries with actualMap (pvdks_w), actualLoad (rl_w)
     * @param kfurl KFURL value to use (scalar or per-RPM average)
     * @param kfpbrkMap Optional KFPBRK map for per-cell VE correction
     * @param searchRange KFPRG search range in hPa
     * @param steps Number of grid points to evaluate
     * @return SolverResult with optimal KFPRG, RMSE, and sensitivity data, or null when the optimum is at either
     *   end of [searchRange]: that is the range's limit, not a fit (#221)
     */
    fun solve(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double = 0.106,
        kfpbrkMap: Map3d? = null,
        searchRange: ClosedFloatingPointRange<Double> = DEFAULT_SEARCH_RANGE,
        steps: Int = DEFAULT_STEPS
    ): SolverResult? {
        if (wotEntries.isEmpty()) {
            return SolverResult(
                optimalKfprg = DEFAULT_KFPRG,
                rmse = Double.MAX_VALUE,
                errorReductionPercent = 0.0,
                sensitivityCurve = emptyList(),
                perRpmKfprg = null
            )
        }

        val scalar = solveScalar(wotEntries, kfurl, kfpbrkMap, searchRange, steps)
        if (scalar.atLimit) return null

        // Also solve per-RPM if enough data
        val perRpmResult = solvePerRpm(wotEntries, kfurl, kfpbrkMap, searchRange, steps)

        return SolverResult(
            optimalKfprg = scalar.optimalKfprg,
            rmse = scalar.rmse,
            errorReductionPercent = scalar.errorReductionPercent,
            sensitivityCurve = scalar.sensitivityCurve,
            perRpmKfprg = perRpmResult
        )
    }

    private data class ScalarSolveResult(
        val optimalKfprg: Double,
        val rmse: Double,
        val errorReductionPercent: Double,
        val sensitivityCurve: List<Pair<Double, Double>>,
        /** The best grid point is the first or the last: the optimum is at (or past) the search limit. */
        val atLimit: Boolean
    )

    private fun solveScalar(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double,
        kfpbrkMap: Map3d?,
        searchRange: ClosedFloatingPointRange<Double>,
        steps: Int
    ): ScalarSolveResult {
        var bestKfprg = DEFAULT_KFPRG
        var bestIndex = -1
        var bestRmse = Double.MAX_VALUE
        val sensitivityData = mutableListOf<Pair<Double, Double>>()

        for (i in 0..steps) {
            val kfprg = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
            val rmse = computeRmse(wotEntries, kfurl, kfprg, kfpbrkMap)
            sensitivityData.add(kfprg to rmse)

            if (rmse < bestRmse) {
                bestRmse = rmse
                bestKfprg = kfprg
                bestIndex = i
            }
        }

        // RMSE at default KFPRG for comparison
        val defaultRmse = computeRmse(wotEntries, kfurl, DEFAULT_KFPRG, kfpbrkMap)
        val errorReduction = if (defaultRmse > 0) {
            ((defaultRmse - bestRmse) / defaultRmse) * 100.0
        } else 0.0

        return ScalarSolveResult(bestKfprg, bestRmse, errorReduction, sensitivityData, bestIndex == 0 || bestIndex == steps)
    }

    /**
     * Solve for optimal KFPRG at each RPM breakpoint independently.
     *
     * KFPRG varies with RPM: at higher RPM, less time for exhaust gas to clear
     * means potentially more residual gas → higher KFPRG. At low RPM with more
     * valve overlap, residual gas is also high.
     *
     * A bin whose optimum is at either end of [searchRange] is not a fit: it is left out of the values and of
     * both error totals (#221).
     *
     * @return PerRpmKfprgResult with per-breakpoint values, or null if insufficient data.
     */
    fun solvePerRpm(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double = 0.106,
        kfpbrkMap: Map3d? = null,
        searchRange: ClosedFloatingPointRange<Double> = DEFAULT_SEARCH_RANGE,
        steps: Int = DEFAULT_STEPS,
        rpmBinWidth: Double = 500.0
    ): PerRpmKfprgResult? {
        if (wotEntries.size < 20) return null

        val minRpm = wotEntries.minOf { it.rpm }
        val maxRpm = wotEntries.maxOf { it.rpm }
        if (maxRpm - minRpm < rpmBinWidth) return null

        val rpmBreakpoints = mutableListOf<Double>()
        var r = (minRpm / rpmBinWidth).toInt() * rpmBinWidth + rpmBinWidth / 2
        while (r <= maxRpm + rpmBinWidth / 2) {
            rpmBreakpoints.add(r)
            r += rpmBinWidth
        }

        if (rpmBreakpoints.size < 2) return null

        // Solve scalar for comparison
        val scalarResult = solveScalar(wotEntries, kfurl, kfpbrkMap, searchRange, steps)

        val perRpmValues = mutableListOf<Pair<Double, Double>>()
        var totalPerRpmSqError = 0.0
        var totalScalarSqError = 0.0
        var totalSamples = 0

        for (rpmCenter in rpmBreakpoints) {
            val binEntries = wotEntries.filter {
                abs(it.rpm - rpmCenter) < rpmBinWidth / 2
            }
            if (binEntries.size < 3) {
                if (!scalarResult.atLimit) perRpmValues.add(rpmCenter to scalarResult.optimalKfprg)
                continue
            }

            var bestKfprg = scalarResult.optimalKfprg
            var bestIndex = -1
            var bestSqError = Double.MAX_VALUE

            for (i in 0..steps) {
                val kfprg = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
                var sqError = 0.0
                for (entry in binEntries) {
                    val err = rlOf(entry, kfurl, kfprg, kfpbrkMap) - entry.actualLoad
                    sqError += err * err
                }
                if (sqError < bestSqError) {
                    bestSqError = sqError
                    bestKfprg = kfprg
                    bestIndex = i
                }
            }

            // The optimum is the end of the search range: not a fit, so the bin has no value.
            if (bestIndex == 0 || bestIndex == steps) continue

            perRpmValues.add(rpmCenter to bestKfprg)
            totalPerRpmSqError += bestSqError
            totalSamples += binEntries.size

            // Scalar error for this bin
            for (entry in binEntries) {
                val err = rlOf(entry, kfurl, scalarResult.optimalKfprg, kfpbrkMap) - entry.actualLoad
                totalScalarSqError += err * err
            }
        }

        if (perRpmValues.size < 2) return null
        if (totalSamples == 0) return null

        val perRpmRmse = sqrt(totalPerRpmSqError / totalSamples)
        val scalarRmse = sqrt(totalScalarSqError / totalSamples)
        val improvement = if (scalarRmse > 0) {
            ((scalarRmse - perRpmRmse) / scalarRmse) * 100.0
        } else 0.0

        return PerRpmKfprgResult(
            rpmValues = perRpmValues,
            perRpmRmse = perRpmRmse,
            scalarRmse = scalarRmse,
            improvementPercent = improvement
        )
    }

    /**
     * Compute RMSE between VE-model-predicted load and actual load for a given KFPRG.
     */
    private fun computeRmse(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double,
        kfprg: Double,
        kfpbrkMap: Map3d?
    ): Double {
        if (wotEntries.isEmpty()) return Double.MAX_VALUE

        var totalSquaredError = 0.0
        for (entry in wotEntries) {
            val err = rlOf(entry, kfurl, kfprg, kfpbrkMap) - entry.actualLoad
            totalSquaredError += err * err
        }
        return sqrt(totalSquaredError / wotEntries.size)
    }

    // ── Result data classes ─────────────────────────────────────────

    data class SolverResult(
        val optimalKfprg: Double,
        val rmse: Double,
        val errorReductionPercent: Double,
        /** KFPRG value → RMSE — for charting sensitivity. */
        val sensitivityCurve: List<Pair<Double, Double>>,
        /** Per-RPM optimal KFPRG values, or null if insufficient data. */
        val perRpmKfprg: PerRpmKfprgResult?
    )

    /**
     * Result of per-RPM KFPRG solving.
     * Demonstrates that KFPRG varies with RPM (me7-raw.txt line 54365).
     */
    data class PerRpmKfprgResult(
        /** RPM → optimal KFPRG at that RPM (hPa) */
        val rpmValues: List<Pair<Double, Double>>,
        /** RMSE when using per-RPM KFPRG values (% load) */
        val perRpmRmse: Double,
        /** RMSE when using a single scalar KFPRG (% load) */
        val scalarRmse: Double,
        /** Improvement of per-RPM over scalar (%) */
        val improvementPercent: Double
    )
}

