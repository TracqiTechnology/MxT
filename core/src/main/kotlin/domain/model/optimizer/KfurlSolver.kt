package domain.model.optimizer

import domain.model.plsol.Plsol
import domain.math.map.Map3d
import data.parser.xdf.TableDefinition
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Phase 22: Auto-read KFURL from BIN/XDF and solve for best-fit value.
 *
 * KFURL is the slope of the rl(ps) characteristic — the single most important
 * VE constant for simulation accuracy.
 *
 * **Finding 2 (me7-raw.txt line 53923, 54368):** KFURL is a Kennlinie (1D curve
 * indexed by RPM), not a scalar. Values typically 0.105–0.142 %/hPa, decreasing
 * with RPM. This solver now supports both scalar and per-RPM solving.
 *
 * @see documentation/me7-boost-control.md §3
 * @see documentation/optimizer-algorithms.md Finding 2
 */
object KfurlSolver {

    /**
     * Auto-read KFURL from the BIN/XDF map list.
     * KFURL may be stored as a 1×1 map (scalar), a 1×N Kennlinie, or named table.
     *
     * @return The KFURL value as a scalar (first value), or null if not found.
     */
    fun findKfurlFromBin(mapList: List<Pair<TableDefinition, Map3d>>): Double? {
        val kfurlMap = findKfurlMapFromBin(mapList)
        if (kfurlMap != null) {
            val z = kfurlMap.zAxis
            if (z.isNotEmpty() && z[0].isNotEmpty()) {
                return z[0][0]
            }
        }
        return null
    }

    /**
     * Auto-read KFURL as a full Map3d (Kennlinie) from BIN/XDF.
     * Returns the full map which may be 1×1 (scalar), 1×N, or N×1 (RPM curve).
     *
     * @return The KFURL Map3d, or null if not found.
     */
    /** Every KFURL definition of the file (the name test [findKfurlMapFromBin] has always used), counting identical same-address views once. */
    fun kfurlCandidates(mapList: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        KfurlSelection.distinctIdenticalViews(
            mapList.filter { it.first.tableName.contains("KFURL", ignoreCase = true) }
        )

    /** The KFURL the Optimizer reads: the assigned one, the only one, or none (see [KfurlSelection]). */
    fun selectKfurl(
        mapList: List<Pair<TableDefinition, Map3d>>, assigned: Pair<TableDefinition, Map3d>?
    ): KfurlSelection<Pair<TableDefinition, Map3d>> = KfurlSelection.of(kfurlCandidates(mapList), assigned)

    fun findKfurlMapFromBin(mapList: List<Pair<TableDefinition, Map3d>>): Map3d? {
        val kfurlPair = mapList.find {
            it.first.tableName.equals("KFURL", ignoreCase = true) ||
                it.first.tableName.contains("KFURL", ignoreCase = true)
        }
        return kfurlPair?.second
    }

    /**
     * Internal scalar-only solve (no per-RPM, no recursion).
     * Used by both [solve] and [solvePerRpm] to avoid infinite recursion.
     */
    private data class ScalarSolveResult(
        val optimalKfurl: Double,
        val rmse: Double,
        val errorReductionPercent: Double,
        val sensitivityCurve: List<Pair<Double, Double>>
    )

    private fun solveScalar(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        searchRange: ClosedFloatingPointRange<Double>,
        steps: Int
    ): ScalarSolveResult {
        var bestKfurl = 0.106
        var bestRmse = Double.MAX_VALUE
        val sensitivityData = mutableListOf<Pair<Double, Double>>()

        for (i in 0..steps) {
            val kfurl = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
            var totalSquaredError = 0.0

            for (entry in wotEntries) {
                // requestedMap is the logged pssol_w (BRLPSSOL, me7-raw.txt l.130334-130337), so it is compared with
                // the model's pssol, not plsol = pssol / vpsspls_w (#218). pssol does not depend on ps without
                // external EGR (FR: rfagr = psagr / ps, psagr = 0); requestedMap is passed only to keep the signature.
                val simPssol = Plsol.pssol(
                    entry.barometricPressure,
                    entry.requestedMap,
                    entry.intakeAirTemp, 96.0,
                    kfurl,
                    entry.requestedLoad
                )
                val error = simPssol - entry.requestedMap
                totalSquaredError += error * error
            }

            val rmse = kotlin.math.sqrt(totalSquaredError / wotEntries.size)
            sensitivityData.add(kfurl to rmse)

            if (rmse < bestRmse) {
                bestRmse = rmse
                bestKfurl = kfurl
            }
        }

        val defaultRmse = sensitivityData.minByOrNull {
            kotlin.math.abs(it.first - 0.106)
        }?.second ?: bestRmse

        val errorReduction = if (defaultRmse > 0) {
            ((defaultRmse - bestRmse) / defaultRmse) * 100.0
        } else 0.0

        return ScalarSolveResult(bestKfurl, bestRmse, errorReduction, sensitivityData)
    }

    /**
     * Solve for a single best-fit KFURL scalar across all WOT samples,
     * plus per-RPM results if sufficient data exists.
     *
     * @param wotEntries WOT log entries with requestedLoad and requestedMap
     * @param searchRange Range to search for KFURL
     * @param steps Number of grid points to evaluate
     * @return SolverResult with optimal kfurl, error metrics, and sensitivity data
     */
    fun solve(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        searchRange: ClosedFloatingPointRange<Double> = 0.050..0.200,
        steps: Int = 150
    ): SolverResult {
        if (wotEntries.isEmpty()) {
            return SolverResult(0.106, Double.MAX_VALUE, 0.0, emptyList(), null)
        }

        // In raw 5120-hack ME7 logs (baro halved to ~380-550 hPa), ECU-space KFURL is ~0.21 %/hPa —
        // expand the default upper bound so 5120 calibrations don't clip at 0.200.
        val effectiveRange = if (searchRange == 0.050..0.200 &&
            wotEntries.map { it.barometricPressure }.filter { it.isFinite() && it > 0.0 }.let { bs ->
                bs.isNotEmpty() && bs.average() in 380.0..560.0
            }
        ) {
            0.050..0.350
        } else searchRange

        val scalar = solveScalar(wotEntries, effectiveRange, steps)

        // Also solve per-RPM if we have enough data
        val perRpmResult = solvePerRpm(wotEntries, effectiveRange, steps)

        return SolverResult(
            optimalKfurl = scalar.optimalKfurl,
            rmse = scalar.rmse,
            errorReductionPercent = scalar.errorReductionPercent,
            sensitivityCurve = scalar.sensitivityCurve,
            perRpmKfurl = perRpmResult
        )
    }

    /**
     * Solve for optimal KFURL at each RPM breakpoint independently.
     *
     * ME7 Reference (line 54368): KFURL varies with RPM — typically 0.105–0.142 %/hPa,
     * decreasing with increasing RPM. This method finds the per-RPM optimal values.
     *
     * @return PerRpmKfurlResult with per-breakpoint values and overall RMSE improvement,
     *         or null if insufficient data.
     */
    fun solvePerRpm(
        wotEntries: List<OptimizerCalculator.WotLogEntry>,
        searchRange: ClosedFloatingPointRange<Double> = 0.050..0.200,
        steps: Int = 150,
        rpmBinWidth: Double = 500.0
    ): PerRpmKfurlResult? {
        if (wotEntries.size < 20) return null

        // Determine RPM breakpoints from data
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

        val perRpmValues = mutableListOf<Pair<Double, Double>>() // rpm → optimal kfurl
        var totalPerRpmSqError = 0.0
        var totalScalarSqError = 0.0
        var totalSamples = 0

        // Solve scalar for comparison (no recursion — uses solveScalar directly)
        val scalarResult = solveScalar(wotEntries, searchRange, steps)

        for (rpmCenter in rpmBreakpoints) {
            val binEntries = wotEntries.filter {
                kotlin.math.abs(it.rpm - rpmCenter) < rpmBinWidth / 2
            }
            if (binEntries.size < 3) {
                perRpmValues.add(rpmCenter to scalarResult.optimalKfurl)
                continue
            }

            var bestKfurl = scalarResult.optimalKfurl
            var bestSqError = Double.MAX_VALUE

            for (i in 0..steps) {
                val kfurl = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
                var sqError = 0.0
                for (entry in binEntries) {
                    val simPssol = Plsol.pssol(
                        entry.barometricPressure, entry.requestedMap,
                        entry.intakeAirTemp, 96.0, kfurl, entry.requestedLoad
                    )
                    val err = simPssol - entry.requestedMap
                    sqError += err * err
                }
                if (sqError < bestSqError) {
                    bestSqError = sqError
                    bestKfurl = kfurl
                }
            }

            perRpmValues.add(rpmCenter to bestKfurl)
            totalPerRpmSqError += bestSqError
            totalSamples += binEntries.size

            // Scalar error for this bin
            for (entry in binEntries) {
                val simPssol = Plsol.pssol(
                    entry.barometricPressure, entry.requestedMap,
                    entry.intakeAirTemp, 96.0, scalarResult.optimalKfurl, entry.requestedLoad
                )
                val err = simPssol - entry.requestedMap
                totalScalarSqError += err * err
            }
        }

        if (totalSamples == 0) return null

        val perRpmRmse = kotlin.math.sqrt(totalPerRpmSqError / totalSamples)
        val scalarRmse = kotlin.math.sqrt(totalScalarSqError / totalSamples)
        val improvement = if (scalarRmse > 0) {
            ((scalarRmse - perRpmRmse) / scalarRmse) * 100.0
        } else 0.0

        return PerRpmKfurlResult(
            rpmValues = perRpmValues,
            perRpmRmse = perRpmRmse,
            scalarRmse = scalarRmse,
            improvementPercent = improvement
        )
    }

    /**
     * Lightweight solver that only needs actual load + actual pressure + baro.
     * At WOT, actual ≈ requested, so using rl_w as the target load and pvdks_w
     * as the comparison pressure is a valid approximation for scalar KFURL fitting.
     *
     * Used for ME7 PLSOL log auto-fill where requestedLoad/requestedMap aren't logged.
     *
     * pvdks_w is the pre-throttle pressure, whose setpoint is plsol = pssol / vpsspls_w (me7-raw.txt l.130343). In WOT
     * rows the throttle is open and vpsspls_w is 1 (#299), so the model value is pssol, as on the PLSOL page's curve.
     */
    fun solveFromActuals(
        loadValues: List<Double>,
        pressureValues: List<Double>,
        baroValues: List<Double>,
        searchRange: ClosedFloatingPointRange<Double> = 0.050..0.200,
        steps: Int = 150
    ): Double {
        if (loadValues.isEmpty() || pressureValues.isEmpty() || baroValues.isEmpty()) {
            return 0.106
        }

        val n = minOf(loadValues.size, pressureValues.size, baroValues.size)
        var bestKfurl = 0.106
        var bestRmse = Double.MAX_VALUE

        for (i in 0..steps) {
            val kfurl = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
            var totalSquaredError = 0.0

            for (j in 0 until n) {
                val simPssol = Plsol.pssol(
                    baroValues[j],
                    pressureValues[j],
                    20.0, 96.0,
                    kfurl,
                    loadValues[j]
                )
                val error = simPssol - pressureValues[j]
                totalSquaredError += error * error
            }

            val rmse = kotlin.math.sqrt(totalSquaredError / n)
            if (rmse < bestRmse) {
                bestRmse = rmse
                bestKfurl = kfurl
            }
        }

        return bestKfurl
    }

    /**
     * A measured operating sample used by the unified VE-model `KFURL` solver (FR `BGSRM` l.54322, `#219`):
     * fits actual load (`rl_w`) against measured manifold pressure (`pvdks_w` at WOT, without `vpsspls_w`).
     */
    data class MeasuredPressureSample(
        val rpm: Double,
        val actualLoadPct: Double,
        val manifoldPressureHpa: Double,
        val baroHpa: Double,
        val throttleDeg: Double = 90.0,
        val iatC: Double = 20.0,
        /** pssol_w, when the log has it: what tells whether boost tracked the setpoint in this row. */
        val requestedPressureHpa: Double? = null
    )

    /**
     * Unified measured-pressure `KFURL` solver used by both `VE Model` and `AlphaNDiagnostic`.
     *
     * Minimizes RMSE of [KfprgSolver.rlFromManifoldPressure] against [MeasuredPressureSample.actualLoadPct]
     * on WOT samples (`throttleDeg >= 80°`, falling back to `actualLoadPct > 80%`, then all samples when
     * fewer than 20 WOT rows exist). Returns `null` when fewer than 20 samples are provided.
     */
    fun solveFromMeasuredPressure(
        samples: List<MeasuredPressureSample>,
        currentKfurl: Double = 0.106,
        kfprgHpa: Double = KfprgSolver.DEFAULT_KFPRG,
        kfpbrkMap: Map3d? = null,
        rpmBinWidth: Double = 500.0
    ): SolverResult? {
        if (samples.size < 20) return null

        val wotSamples = samples.filter { it.throttleDeg >= 80.0 }
        val solveSamples = when {
            wotSamples.size >= 20 -> wotSamples
            else -> {
                val highLoad = samples.filter { it.actualLoadPct > 80.0 }
                if (highLoad.size >= 20) highLoad else samples
            }
        }

        val searchRange = if (currentKfurl > 0.17) 0.050..0.350 else 0.050..0.200
        val steps = if (currentKfurl > 0.17) 300 else 150

        fun rmseAt(subset: List<MeasuredPressureSample>, kfurl: Double): Double {
            var totalSq = 0.0
            for (s in subset) {
                val fpbrkds = kfpbrkMap?.lookup(s.actualLoadPct, s.rpm) ?: 1.016
                val pred = KfprgSolver.rlFromManifoldPressure(
                    pu = s.baroHpa,
                    ps = s.manifoldPressureHpa,
                    tans = s.iatC,
                    tmot = 96.0,
                    kfurl = kfurl,
                    kfprg = kfprgHpa,
                    fpbrkds = fpbrkds
                )
                val err = pred - s.actualLoadPct
                totalSq += err * err
            }
            return sqrt(totalSq / subset.size)
        }

        var bestKfurl = currentKfurl
        var bestRmse = Double.MAX_VALUE
        val sensitivity = mutableListOf<Pair<Double, Double>>()
        for (i in 0..steps) {
            val kfurl = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
            val rmse = rmseAt(solveSamples, kfurl)
            sensitivity.add(kfurl to rmse)
            if (rmse < bestRmse) {
                bestRmse = rmse
                bestKfurl = kfurl
            }
        }

        val baselineRmse = rmseAt(solveSamples, currentKfurl)
        val errorReduction = if (baselineRmse > 0.0) ((baselineRmse - bestRmse) / baselineRmse) * 100.0 else 0.0

        val minRpm = solveSamples.minOf { it.rpm }
        val maxRpm = solveSamples.maxOf { it.rpm }
        val perRpmResult = if (rpmBinWidth.isFinite() && rpmBinWidth > 0.0 && maxRpm - minRpm >= rpmBinWidth) {
            val perRpmValues = mutableListOf<Pair<Double, Double>>()
            var totalPerRpmSq = 0.0
            var totalScalarSq = 0.0
            var totalSamples = 0

            var rc = (minRpm / rpmBinWidth).toInt() * rpmBinWidth + rpmBinWidth / 2.0
            while (rc <= maxRpm + rpmBinWidth / 2.0) {
                val binSamples = solveSamples.filter { abs(it.rpm - rc) < rpmBinWidth / 2.0 }
                // A bin of one or two rows is no fit, and the pooled value in its place would drag the curve's
                // end away from the engine: without it the map interpolates or holds the neighbouring bin.
                if (binSamples.size < 3) {
                    rc += rpmBinWidth
                    continue
                }
                var binBest = bestKfurl
                var binBestSq = Double.MAX_VALUE
                for (i in 0..steps) {
                    val kfurl = searchRange.start + (searchRange.endInclusive - searchRange.start) * i / steps
                    var sq = 0.0
                    for (s in binSamples) {
                        val fpbrkds = kfpbrkMap?.lookup(s.actualLoadPct, s.rpm) ?: 1.016
                        val pred = KfprgSolver.rlFromManifoldPressure(
                            pu = s.baroHpa,
                            ps = s.manifoldPressureHpa,
                            tans = s.iatC,
                            tmot = 96.0,
                            kfurl = kfurl,
                            kfprg = kfprgHpa,
                            fpbrkds = fpbrkds
                        )
                        val err = pred - s.actualLoadPct
                        sq += err * err
                    }
                    if (sq < binBestSq) {
                        binBestSq = sq
                        binBest = kfurl
                    }
                }
                perRpmValues.add(rc to binBest)
                totalPerRpmSq += binBestSq
                totalSamples += binSamples.size
                val scalarBinRmse = rmseAt(binSamples, bestKfurl)
                totalScalarSq += scalarBinRmse * scalarBinRmse * binSamples.size
                rc += rpmBinWidth
            }

            if (perRpmValues.size >= 2 && totalSamples > 0) {
                val perRpmRmse = sqrt(totalPerRpmSq / totalSamples)
                val scalarRmse = sqrt(totalScalarSq / totalSamples)
                val improvement = if (scalarRmse > 0.0) ((scalarRmse - perRpmRmse) / scalarRmse) * 100.0 else 0.0
                PerRpmKfurlResult(
                    rpmValues = perRpmValues,
                    perRpmRmse = perRpmRmse,
                    scalarRmse = scalarRmse,
                    improvementPercent = improvement
                )
            } else null
        } else null

        return SolverResult(
            optimalKfurl = bestKfurl,
            rmse = bestRmse,
            errorReductionPercent = errorReduction,
            sensitivityCurve = sensitivity,
            perRpmKfurl = perRpmResult,
            baselineRmse = baselineRmse
        )
    }

    /**
     * Build a suggested `KFURL` [Map3d] on [currentMap]'s exact axes from physical-hPa solver outputs,
     * converting into [currentMap]'s Z-scale (`value / kfurlZScale`) and preserving `0.0` disabled cells.
     *
     * Supports `1×1` scalars, `1×N` / `N×1` Kennlinien, and `2D` (`cam × RPM` or `RPM × cam`) maps.
     */
    fun buildSuggestedMap(
        currentMap: Map3d,
        optimalKfurl: Double,
        perRpmValues: List<Pair<Double, Double>>? = null,
        kfurlZScale: Double = 1.0
    ): Map3d {
        val z = currentMap.zAxis
        if (z.isEmpty() || z[0].isEmpty()) return Map3d(currentMap)

        val scale = if (kfurlZScale.isFinite() && kfurlZScale > 0.0) kfurlZScale else 1.0
        val scalarValue = optimalKfurl / scale
        val scaledPerRpm = perRpmValues?.map { (rpm, v) -> rpm to (v / scale) }?.sortedBy { it.first }

        val isScalar = z.size == 1 && z[0].size == 1
        val isRowMap = z.size == 1 && z[0].size > 1
        val isColMap = z.size > 1 && z[0].size == 1
        val xMax = currentMap.xAxis.maxOrNull() ?: 0.0
        val newZ = Array(z.size) { z[it].copyOf() }

        when {
            isScalar -> {
                if (z[0][0] != 0.0) newZ[0][0] = scalarValue
            }
            isRowMap -> {
                val rpmAxis = currentMap.xAxis
                for (col in rpmAxis.indices) {
                    if (z[0][col] == 0.0) continue
                    newZ[0][col] = interpolateAtRpm(rpmAxis[col], scaledPerRpm, scalarValue)
                }
            }
            isColMap -> {
                val rpmAxis = currentMap.yAxis
                for (row in rpmAxis.indices) {
                    if (z[row][0] == 0.0) continue
                    newZ[row][0] = interpolateAtRpm(rpmAxis[row], scaledPerRpm, scalarValue)
                }
            }
            xMax > 200.0 -> {
                val rpmAxis = currentMap.xAxis
                for (row in z.indices) {
                    for (col in rpmAxis.indices) {
                        if (z[row][col] == 0.0) continue
                        newZ[row][col] = interpolateAtRpm(rpmAxis[col], scaledPerRpm, scalarValue)
                    }
                }
            }
            else -> {
                val rpmAxis = currentMap.yAxis
                for (row in rpmAxis.indices) {
                    val value = interpolateAtRpm(rpmAxis[row], scaledPerRpm, scalarValue)
                    for (col in newZ[row].indices) {
                        if (z[row][col] == 0.0) continue
                        newZ[row][col] = value
                    }
                }
            }
        }

        return Map3d(currentMap.xAxis.copyOf(), currentMap.yAxis.copyOf(), newZ)
    }

    /** How far [result]'s KFURL at [rpm] stands from its one value for the whole rev range: 1.0 is the same. */
    fun shapeAtRpm(result: SolverResult, rpm: Double): Double {
        val perRpm = result.perRpmKfurl?.rpmValues?.sortedBy { it.first }
        val at = interpolateAtRpm(rpm, perRpm, result.optimalKfurl)
        return if (at > 0.0 && result.optimalKfurl > 0.0) at / result.optimalKfurl else 1.0
    }

    private fun interpolateAtRpm(
        rpm: Double,
        perRpm: List<Pair<Double, Double>>?,
        scalarFallback: Double
    ): Double {
        if (perRpm == null || perRpm.size < 2) return scalarFallback
        if (rpm <= perRpm.first().first) return perRpm.first().second
        if (rpm >= perRpm.last().first) return perRpm.last().second
        for (i in 0 until perRpm.size - 1) {
            val (r0, v0) = perRpm[i]
            val (r1, v1) = perRpm[i + 1]
            if (rpm in r0..r1) {
                val t = if (r1 > r0) (rpm - r0) / (r1 - r0) else 0.0
                return v0 + t * (v1 - v0)
            }
        }
        return scalarFallback
    }

    data class SolverResult(
        val optimalKfurl: Double,
        val rmse: Double,
        val errorReductionPercent: Double,
        /** kfurl value → RMSE — for charting KFURL sensitivity. */
        val sensitivityCurve: List<Pair<Double, Double>>,
        /** Per-RPM optimal KFURL values, or null if insufficient data. */
        val perRpmKfurl: PerRpmKfurlResult?,
        /** RMSE at the baseline/current KFURL before optimization. */
        val baselineRmse: Double = rmse
    )

    /**
     * Result of per-RPM KFURL solving.
     * Demonstrates that KFURL varies with RPM (Finding 2).
     */
    data class PerRpmKfurlResult(
        /** RPM → optimal KFURL at that RPM */
        val rpmValues: List<Pair<Double, Double>>,
        /** RMSE when using per-RPM KFURL values */
        val perRpmRmse: Double,
        /** RMSE when using a single scalar KFURL */
        val scalarRmse: Double,
        /** Improvement of per-RPM over scalar (%) */
        val improvementPercent: Double
    )
}

