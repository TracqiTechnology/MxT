package domain.model.optimizer

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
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
 * vpsspls_w belongs only to the set-point chain, plsol = pssol / vpsspls_w (l.130343, l.142841-142843); a MEASURED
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
     * [ps] is not a set point: it gets no vpsspls_w, which is only in plsol = pssol / vpsspls_w (l.130343,
     * l.142841-142843; #219). No external EGR. Linear in [ps], not clamped.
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
        pu: Double,
        ps: Double,
        tans: Double,
        tmot: Double,
        kfurl: Double,
        kfprg: Double,
        fpbrkds: Double = 1.016,
        kffwtbr: Double = 0.02
    ): Double {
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
            pu = entry.barometricPressure, ps = entry.actualMap, tans = entry.intakeAirTemp, tmot = 96.0,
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

    /** Every `KFPRG` map definition in [mapList] (excluding axis/codeword tables), counting identical same-address views once. */
    fun kfprgCandidates(mapList: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        KfurlSelection.distinctIdenticalViews(
            mapList.filter { (d, m) ->
                if (m.zAxis.isEmpty() || Me7ProtectionMaps.isAxisOrPointerTable(d)) return@filter false
                val tn = d.tableName.trim()
                tn.equals("KFPRG", ignoreCase = true) ||
                    tn.startsWith("KFPRG_", ignoreCase = true) ||
                    tn.startsWith("KFPRG ", ignoreCase = true) ||
                    tn.startsWith("[KFPRG]", ignoreCase = true)
            }
        )

    /** Which `KFPRG` table to read: assigned in Setup, the single definition, none, or ambiguous (`DefinedTwice`). */
    fun selectKfprg(
        mapList: List<Pair<TableDefinition, Map3d>>,
        assigned: Pair<TableDefinition, Map3d>?
    ): KfurlSelection<Pair<TableDefinition, Map3d>> = KfurlSelection.of(kfprgCandidates(mapList), assigned)

    /**
     * Physical hPa -> table display unit multiplier for writing/reading `KFPRG` (`tableValue = physicalHpa * scale`).
     *
     * - `0.5`: 5120 mode on a native-scale `KFPRG` XDF (ECU holds half-pressure hPa).
     * - `2.0`: stock sensor viewed through a 5120-scaled `KFPRG` XDF (view doubles raw counts).
     * - `1.0`: stock mode with native XDF, or 5120 mode with 5120-scaled XDF.
     */
    fun physicalToTableScale(
        kfprgDef: TableDefinition,
        kfurlPair: Pair<TableDefinition, Map3d>?,
        hack5120: Boolean
    ): Double {
        val is5120View = Hack5120Mode.is5120ScaledKfprg(kfprgDef)
        val stockBehind5120 = kfurlPair != null && Hack5120Mode.isStockSensorBehind5120View(kfurlPair, hack5120)
        return when {
            hack5120 && !is5120View -> 0.5
            stockBehind5120 && is5120View -> 2.0
            else -> 1.0
        }
    }

    /** Structured outcome of fitting `KFPRG` so callers distinguish search-limit refusals from insufficient data. */
    sealed interface FitOutcome {
        data class Fitted(val result: SolverResult) : FitOutcome
        data class AtSearchLimit(
            val boundaryHpa: Double,
            val range: ClosedFloatingPointRange<Double>
        ) : FitOutcome
        data object InsufficientData : FitOutcome
    }

    /**
     * Fit `KFPRG` over [searchRange], returning [FitOutcome.AtSearchLimit] when the scalar optimum lands at
     * either end of the range (`0` or `400 hPa`, issues `#221`, `#300`, `#315`), or when an rpm bin's does and
     * fewer than two bins remain inside it, or [FitOutcome.InsufficientData] when fewer than 20 rows are available.
     */
    fun fit(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double = 0.106,
        kfpbrkMap: Map3d? = null,
        searchRange: ClosedFloatingPointRange<Double> = DEFAULT_SEARCH_RANGE,
        steps: Int = DEFAULT_STEPS,
        rpmBinWidth: Double = 500.0,
        currentKfprg: Double = DEFAULT_KFPRG
    ): FitOutcome {
        if (wotEntries.size < 20) return FitOutcome.InsufficientData

        val scalar = solveScalar(wotEntries, kfurl, kfpbrkMap, searchRange, steps, currentKfprg)
        if (scalar.atLimit) {
            return FitOutcome.AtSearchLimit(scalar.optimalKfprg, searchRange)
        }

        val bins = solveBins(wotEntries, kfurl, kfpbrkMap, searchRange, steps, rpmBinWidth)
        // Errors that oppose each other over rpm meet inside the range when pooled: without two bins that fit,
        // there is no curve to write, and one value for all of them would be none of theirs.
        if (bins.limitHpa != null && bins.fittedBins < 2) {
            return FitOutcome.AtSearchLimit(bins.limitHpa, searchRange)
        }
        val perRpmResult = bins.perRpm
        return FitOutcome.Fitted(
            SolverResult(
                optimalKfprg = scalar.optimalKfprg,
                rmse = scalar.rmse,
                errorReductionPercent = scalar.errorReductionPercent,
                sensitivityCurve = scalar.sensitivityCurve,
                perRpmKfprg = perRpmResult,
                baselineRmse = scalar.baselineRmse
            )
        )
    }

    /** Fit `KFPRG` directly from [KfurlSolver.MeasuredPressureSample] rows (shared by `VE Model` and `AlphaNDiagnostic`). */
    fun fitFromMeasuredPressure(
        samples: List<KfurlSolver.MeasuredPressureSample>,
        kfurl: Double = 0.106,
        kfpbrkMap: Map3d? = null,
        searchRange: ClosedFloatingPointRange<Double> = DEFAULT_SEARCH_RANGE,
        steps: Int = DEFAULT_STEPS,
        rpmBinWidth: Double = 500.0,
        currentKfprg: Double = DEFAULT_KFPRG
    ): FitOutcome {
        val entries = samples.map { s ->
            OptimizerCalculator.WotLogEntry(
                rpm = s.rpm,
                requestedLoad = s.actualLoadPct,
                actualLoad = s.actualLoadPct,
                requestedMap = s.manifoldPressureHpa,
                actualMap = s.manifoldPressureHpa,
                barometricPressure = s.baroHpa,
                wgdc = 0.0,
                throttleAngle = s.throttleDeg,
                intakeAirTemp = s.iatC
            )
        }
        return fit(entries, kfurl, kfpbrkMap, searchRange, steps, rpmBinWidth, currentKfprg)
    }

    /** What [buildSuggestedMap] makes of a fit: the map, or the first cell that would be below 0 hPa. */
    sealed interface Suggestion {
        data class Built(val map: Map3d) : Suggestion
        data class BelowZero(val rpm: Double, val hpa: Double) : Suggestion
    }

    /**
     * Build a suggested `KFPRG` [Map3d] on [currentMap]'s exact axes from a valid [SolverResult].
     *
     * - Interpolates per-RPM fitted `KFPRG` across RPM breakpoints (falling back to [SolverResult.optimalKfprg]
     *   when fewer than 2 interior RPM bins fitted).
     * - Preserves `0.0` disabled cells untouched.
     * - For 2D `cam × RPM` (or `RPM × cam`) maps, preserves each cam row's additive physical offset relative to
     *   the first active cam row (`cam = 0 °KW`), before applying [kfprgZScale].
     * - Nothing is clamped. A cell above 400 hPa (the end of the fit's search, not of the table) is kept as computed,
     *   and the writer refuses what the table cannot encode. A cell below 0 hPa gives [Suggestion.BelowZero].
     * - [kfprgZScale] is the physical-to-table multiplier ([physicalToTableScale]): `0.5` for 5120 on native XDF,
     *   `2.0` for stock sensor on 5120-scaled XDF, `1.0` otherwise.
     */
    fun buildSuggestedMap(
        currentMap: Map3d,
        result: SolverResult,
        kfprgZScale: Double = 1.0
    ): Suggestion {
        val z = currentMap.zAxis
        if (z.isEmpty() || z[0].isEmpty()) return Suggestion.Built(Map3d(currentMap))

        val scale = if (kfprgZScale.isFinite() && kfprgZScale > 0.0) kfprgZScale else 1.0
        val sortedPerRpm = result.perRpmKfprg?.rpmValues?.sortedBy { it.first }
        val scalarPhysical = result.optimalKfprg

        fun interpPhysical(rpm: Double): Double {
            if (sortedPerRpm == null || sortedPerRpm.size < 2) return scalarPhysical
            if (rpm <= sortedPerRpm.first().first) return sortedPerRpm.first().second
            if (rpm >= sortedPerRpm.last().first) return sortedPerRpm.last().second
            for (i in 0 until sortedPerRpm.size - 1) {
                val (r0, v0) = sortedPerRpm[i]
                val (r1, v1) = sortedPerRpm[i + 1]
                if (rpm in r0..r1) {
                    val t = if (r1 > r0) (rpm - r0) / (r1 - r0) else 0.0
                    return v0 + t * (v1 - v0)
                }
            }
            return scalarPhysical
        }

        val isScalar = z.size == 1 && z[0].size == 1
        val isRowMap = z.size == 1 && z[0].size > 1
        val isColMap = z.size > 1 && z[0].size == 1
        val xMax = currentMap.xAxis.maxOrNull() ?: 0.0
        val newZ = Array(z.size) { z[it].copyOf() }

        when {
            isScalar -> {
                if (z[0][0] != 0.0) newZ[0][0] = scalarPhysical * scale
            }
            isRowMap -> {
                val rpmAxis = currentMap.xAxis
                for (col in rpmAxis.indices) {
                    if (z[0][col] == 0.0) continue
                    newZ[0][col] = interpPhysical(rpmAxis[col]) * scale
                }
            }
            isColMap -> {
                val rpmAxis = currentMap.yAxis
                for (row in rpmAxis.indices) {
                    if (z[row][0] == 0.0) continue
                    newZ[row][0] = interpPhysical(rpmAxis[row]) * scale
                }
            }
            xMax > 200.0 -> {
                // RPM on x-axis (columns), cam angle on y-axis (rows) — stock 551M layout.
                val rpmAxis = currentMap.xAxis
                for (col in rpmAxis.indices) {
                    val basePhysical = interpPhysical(rpmAxis[col])
                    val refRow = z.indices.firstOrNull { r -> z[r][col] != 0.0 } ?: continue
                    val refCurrentPhysical = z[refRow][col] / scale
                    for (row in z.indices) {
                        if (z[row][col] == 0.0) continue
                        val camOffsetPhysical = (z[row][col] / scale) - refCurrentPhysical
                        val nextPhysical = basePhysical + camOffsetPhysical
                        if (nextPhysical < 0.0) return Suggestion.BelowZero(rpmAxis[col], nextPhysical)
                        newZ[row][col] = nextPhysical * scale
                    }
                }
            }
            else -> {
                // RPM on y-axis (rows), cam angle on x-axis (columns).
                val rpmAxis = currentMap.yAxis
                for (row in rpmAxis.indices) {
                    val basePhysical = interpPhysical(rpmAxis[row])
                    val refCol = z[row].indices.firstOrNull { c -> z[row][c] != 0.0 } ?: continue
                    val refCurrentPhysical = z[row][refCol] / scale
                    for (col in z[row].indices) {
                        if (z[row][col] == 0.0) continue
                        val camOffsetPhysical = (z[row][col] / scale) - refCurrentPhysical
                        val nextPhysical = basePhysical + camOffsetPhysical
                        if (nextPhysical < 0.0) return Suggestion.BelowZero(rpmAxis[row], nextPhysical)
                        newZ[row][col] = nextPhysical * scale
                    }
                }
            }
        }

        return Suggestion.Built(Map3d(currentMap.xAxis.copyOf(), currentMap.yAxis.copyOf(), newZ))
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
        val atLimit: Boolean,
        val baselineRmse: Double = rmse
    )

    private fun solveScalar(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double,
        kfpbrkMap: Map3d?,
        searchRange: ClosedFloatingPointRange<Double>,
        steps: Int,
        baselineKfprg: Double = DEFAULT_KFPRG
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

        // RMSE at baseline KFPRG for comparison
        val defaultRmse = computeRmse(wotEntries, kfurl, baselineKfprg, kfpbrkMap)
        val errorReduction = if (defaultRmse > 0) {
            ((defaultRmse - bestRmse) / defaultRmse) * 100.0
        } else 0.0

        return ScalarSolveResult(
            bestKfprg,
            bestRmse,
            errorReduction,
            sensitivityData,
            bestIndex == 0 || bestIndex == steps,
            baselineRmse = defaultRmse
        )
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
    ): PerRpmKfprgResult? = solveBins(wotEntries, kfurl, kfpbrkMap, searchRange, steps, rpmBinWidth).perRpm

    /**
     * What the rpm bins came to: the curve, how many bins that hold rows have an optimum inside the range, and
     * the end of the range the first of the others stopped at.
     */
    private class Bins(val perRpm: PerRpmKfprgResult?, val fittedBins: Int = 0, val limitHpa: Double? = null)

    private fun solveBins(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        kfurl: Double,
        kfpbrkMap: Map3d?,
        searchRange: ClosedFloatingPointRange<Double>,
        steps: Int,
        rpmBinWidth: Double
    ): Bins {
        if (wotEntries.size < 20) return Bins(null)

        val minRpm = wotEntries.minOf { it.rpm }
        val maxRpm = wotEntries.maxOf { it.rpm }

        val rpmBreakpoints = mutableListOf<Double>()
        var r = (minRpm / rpmBinWidth).toInt() * rpmBinWidth + rpmBinWidth / 2
        while (r <= maxRpm + rpmBinWidth / 2) {
            rpmBreakpoints.add(r)
            r += rpmBinWidth
        }

        // Solve scalar for comparison
        val scalarResult = solveScalar(wotEntries, kfurl, kfpbrkMap, searchRange, steps)

        val perRpmValues = mutableListOf<Pair<Double, Double>>()
        var totalPerRpmSqError = 0.0
        var totalScalarSqError = 0.0
        var totalSamples = 0
        var fittedBins = 0
        var limitHpa: Double? = null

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
            if (bestIndex == 0 || bestIndex == steps) {
                if (limitHpa == null) limitHpa = bestKfprg
                continue
            }

            fittedBins++
            perRpmValues.add(rpmCenter to bestKfprg)
            totalPerRpmSqError += bestSqError
            totalSamples += binEntries.size

            // Scalar error for this bin
            for (entry in binEntries) {
                val err = rlOf(entry, kfurl, scalarResult.optimalKfprg, kfpbrkMap) - entry.actualLoad
                totalScalarSqError += err * err
            }
        }

        // A narrow span can still cross a bin boundary. Keep its limit evidence even without a per-RPM curve.
        if (maxRpm - minRpm < rpmBinWidth || perRpmValues.size < 2 || totalSamples == 0) {
            return Bins(null, fittedBins, limitHpa)
        }

        val perRpmRmse = sqrt(totalPerRpmSqError / totalSamples)
        val scalarRmse = sqrt(totalScalarSqError / totalSamples)
        val improvement = if (scalarRmse > 0) {
            ((scalarRmse - perRpmRmse) / scalarRmse) * 100.0
        } else 0.0

        return Bins(
            PerRpmKfprgResult(
                rpmValues = perRpmValues,
                perRpmRmse = perRpmRmse,
                scalarRmse = scalarRmse,
                improvementPercent = improvement
            ),
            fittedBins,
            limitHpa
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
        val perRpmKfprg: PerRpmKfprgResult?,
        /** RMSE at the baseline/current KFPRG before optimization. */
        val baselineRmse: Double = rmse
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

