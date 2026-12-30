package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import domain.math.map.Map3d
import domain.math.storedAtOrBelow
import domain.model.ldrpid.IlimitTerms
import domain.model.simulator.PidSimulator
import ecu.registry.EcuModules
import kotlin.math.abs
import kotlin.math.sign

/**
 * Closed-loop boost PID gain optimizer for Bosch ME7 and MED17 (`KFLDRQ0`, `KFLDRQ1`, `KFLDRQ2`, and 1-D `LDRQ1DY`).
 *
 * Bins measured WOT boost control dynamics (`lde = pvds_w - psrg_w` / `plsol - pvdks`, RPM,
 * controller-domain duty saturation against the effective I-limit, sign reversals, overshoot, and sluggish lag)
 * directly onto the `(nmot, |lde|)` grid of 2-D maps, and onto RPM load steps for 1-D `LDRQ1DY`.
 *
 * Safety invariants:
 * - Untouched `(RPM, |lde|)` or RPM cells stay bit-for-bit identical to the input BIN map.
 * - Per-iteration gain multipliers are bounded (`0.75..1.20` for P, `0.78..1.25` for I, `0.75..1.30` for D).
 * - Never increases I-gain (`KFLDRQ1` or `LDRQ1DY`) in cells where controller-domain duty is already pinned at the
 *   effective I-limit (`ldimx_w`, or `KFLDIMX + I-limit terms`) within one duty step.
 * - On ME7, enforces Bosch Funktionsrahmen LDRPID Finding 10 (`KFLDRQ2 = 0` below 2500 RPM and
 *   `KFLDRQ2 <= 0.6 * KFLDRQ0`).
 * - Always re-simulates the longest pull with [PidSimulator] to surface before/after PID tracking.
 */
object PidGainOptimizer {

    data class PidOptimizationResult(
        val suggestedKfldrq0: Map3d?,
        val suggestedKfldrq1: Map3d?,
        val suggestedKfldrq2: Map3d?,
        val kfldrq0Delta: MapDelta?,
        val kfldrq1Delta: MapDelta?,
        val kfldrq2Delta: MapDelta?,
        val changedCellsQ0: Int,
        val changedCellsQ1: Int,
        val changedCellsQ2: Int,
        val baselineSimulation: PidSimulator.PidSimulationResult,
        val predictedSimulation: PidSimulator.PidSimulationResult,
        val summaryLines: List<String>,
        val measuredSamples: Int,
        val atIlimitCount: Int = 0,
        val loadStepCount: Int = 0,
        val kfldrq1UpperLimits: Map3d? = null,
    ) {
        val hasAnySuggestion: Boolean
            get() = suggestedKfldrq0 != null || suggestedKfldrq1 != null || suggestedKfldrq2 != null
    }

    private class CellStats {
        var samples: Int = 0
        var overshootCount: Int = 0
        var maxOvershootMbar: Double = 0.0
        var approachOvershootCount: Int = 0
        var reversals: Int = 0
        var sluggishCount: Int = 0
        var windupCount: Int = 0
        var absLdeSum: Double = 0.0
    }

    /**
     * Optimize `KFLDRQ0` (P), `KFLDRQ1` (I), and `KFLDRQ2` (D) from time-ordered WOT pulls.
     *
     * Returns `null` only if no pulls exist or none of `kfldrq0`/`kfldrq1`/`kfldrq2` is configured.
     */
    fun optimize(
        pulls: List<List<OptimizerCalculator.WotLogEntry>>,
        kfldrq0: Map3d?,
        kfldrq1: Map3d?,
        kfldrq2: Map3d?,
        kfldrl: Map3d?,
        kfldimx: Map3d?,
        platform: EcuPlatform = EcuPlatform.MED17,
        toleranceMbar: Double = 50.0,
        minSamplesPerCell: Int = 3,
        maxEncodableQ0: Double? = null,
        maxEncodableQ1: Double? = null,
        maxEncodableQ2: Double? = null,
        dutyStepPct: Double = 0.005
    ): PidOptimizationResult? {
        val nonEmptyPulls = pulls.filter { it.size >= 5 }
        if (nonEmptyPulls.isEmpty()) return null
        if (kfldrq0 == null && kfldrq1 == null && kfldrq2 == null) return null

        val longestPull = nonEmptyPulls.maxBy { it.size }
        val simQ1 = kfldrq1?.let(::forSimulator)
        val baselineSim = PidSimulator.simulate(
            pullEntries = longestPull,
            kfldrq0 = kfldrq0,
            kfldrq1 = simQ1,
            kfldrq2 = kfldrq2,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = platform
        )

        val totalSamples = nonEmptyPulls.sumOf { it.size }
        val loadSteps = extractLoadSteps(nonEmptyPulls, toleranceMbar)
        val atIlimitCount = countAtIlimitSamples(nonEmptyPulls, kfldrl, kfldimx, toleranceMbar, dutyStepPct)

        val q0Out = kfldrq0?.let { map ->
            optimizeSingleMap(
                map = map,
                pulls = nonEmptyPulls,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                toleranceMbar = toleranceMbar,
                minSamples = minSamplesPerCell,
                role = GainRole.P,
                platform = platform,
                referencePMap = null,
                maxEncodable = maxEncodableQ0,
                dutyStepPct = dutyStepPct
            )
        }
        val q1Is1d = kfldrq1 != null && is1dOverRpm(kfldrq1)
        val q1Out = kfldrq1?.let { map ->
            if (q1Is1d) {
                optimize1dIOnLoadSteps(
                    map = map,
                    loadSteps = loadSteps,
                    kfldrl = kfldrl,
                    kfldimx = kfldimx,
                    minSamples = minSamplesPerCell,
                    platform = platform,
                    maxEncodable = maxEncodableQ1,
                    dutyStepPct = dutyStepPct
                )
            } else {
                optimizeSingleMap(
                    map = map,
                    pulls = nonEmptyPulls,
                    kfldrl = kfldrl,
                    kfldimx = kfldimx,
                    toleranceMbar = toleranceMbar,
                    minSamples = minSamplesPerCell,
                    role = GainRole.I,
                    platform = platform,
                    referencePMap = null,
                    maxEncodable = maxEncodableQ1,
                    dutyStepPct = dutyStepPct
                )
            }
        }
        val q2Out = kfldrq2?.let { map ->
            optimizeSingleMap(
                map = map,
                pulls = nonEmptyPulls,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                toleranceMbar = toleranceMbar,
                minSamples = minSamplesPerCell,
                role = GainRole.D,
                platform = platform,
                referencePMap = q0Out?.map ?: kfldrq0,
                maxEncodable = maxEncodableQ2,
                dutyStepPct = dutyStepPct
            )
        }

        val suggestedQ0 = q0Out?.takeIf { it.changedCount > 0 }?.map
        val suggestedQ1 = q1Out?.takeIf { it.changedCount > 0 }?.map
        val suggestedQ2 = q2Out?.takeIf { it.changedCount > 0 }?.map

        val predictedSim = PidSimulator.simulate(
            pullEntries = longestPull,
            kfldrq0 = suggestedQ0 ?: kfldrq0,
            kfldrq1 = (suggestedQ1 ?: kfldrq1)?.let(::forSimulator),
            kfldrq2 = suggestedQ2 ?: kfldrq2,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = platform
        )

        val q1Name = if (q1Is1d) "LDRQ1DY" else "KFLDRQ1"
        val deltaQ0 = if (kfldrq0 != null && suggestedQ0 != null) {
            buildDelta("KFLDRQ0", kfldrq0, suggestedQ0, q0Out!!.sampleCounts)
        } else null
        val deltaQ1 = if (kfldrq1 != null && suggestedQ1 != null) {
            buildDelta(q1Name, kfldrq1, suggestedQ1, q1Out!!.sampleCounts)
        } else null
        val deltaQ2 = if (kfldrq2 != null && suggestedQ2 != null) {
            buildDelta("KFLDRQ2", kfldrq2, suggestedQ2, q2Out!!.sampleCounts)
        } else null

        val summaryLines = mutableListOf<String>()
        val diag = baselineSim.diagnosis
        if (diag.overshootDetected) {
            summaryLines.add("Detected %.0f mbar boost overshoot in logged pull.".format(java.util.Locale.ROOT, diag.overshootMagnitude))
        }
        if (diag.oscillationDetected) {
            summaryLines.add("Detected boost oscillation (${diag.oscillationCount} lde sign reversals).")
        }
        if (diag.windupDetected) {
            summaryLines.add("I-term saturated at KFLDIMX for %.0f ms — held KFLDRQ1 in saturated cells (raise KFLDIMX for headroom).".format(java.util.Locale.ROOT, diag.windupDurationMs))
        }
        if (diag.slowConvergence) {
            summaryLines.add("Slow boost convergence (%.0f ms to within 20 mbar).".format(java.util.Locale.ROOT, diag.convergenceTimeMs))
        }

        fun addMapChangeLine(name: String, roleDesc: String, orig: Map3d?, sugg: Map3d?, changed: Int) {
            if (orig == null || sugg == null || changed <= 0) return
            var pctSum = 0.0
            var pctCount = 0
            for (r in orig.zAxis.indices) {
                for (c in orig.zAxis[r].indices) {
                    val o = orig.zAxis[r][c]
                    val s = sugg.zAxis[r][c]
                    if (abs(s - o) > 1e-4) {
                        if (o > 1e-4) {
                            pctSum += ((s - o) / o) * 100.0
                            pctCount++
                        }
                    }
                }
            }
            val avgPct = if (pctCount > 0) pctSum / pctCount else 0.0
            summaryLines.add(
                "$name ($roleDesc): %+.1f%% avg across $changed cell(s)".format(java.util.Locale.ROOT, avgPct)
            )
        }

        addMapChangeLine("KFLDRQ0", "P-gain", kfldrq0, suggestedQ0, q0Out?.changedCount ?: 0)
        addMapChangeLine(q1Name, "I-gain", kfldrq1, suggestedQ1, q1Out?.changedCount ?: 0)
        addMapChangeLine("KFLDRQ2", "D-gain", kfldrq2, suggestedQ2, q2Out?.changedCount ?: 0)

        if (summaryLines.isEmpty()) {
            summaryLines.add("PID gains look balanced across $totalSamples WOT samples — no KFLDRQ0/Q1/Q2 changes needed.")
        }

        return PidOptimizationResult(
            suggestedKfldrq0 = suggestedQ0,
            suggestedKfldrq1 = suggestedQ1,
            suggestedKfldrq2 = suggestedQ2,
            kfldrq0Delta = deltaQ0,
            kfldrq1Delta = deltaQ1,
            kfldrq2Delta = deltaQ2,
            changedCellsQ0 = q0Out?.changedCount ?: 0,
            changedCellsQ1 = q1Out?.changedCount ?: 0,
            changedCellsQ2 = q2Out?.changedCount ?: 0,
            baselineSimulation = baselineSim,
            predictedSimulation = predictedSim,
            summaryLines = summaryLines,
            measuredSamples = totalSamples,
            atIlimitCount = atIlimitCount,
            loadStepCount = loadSteps.size,
            kfldrq1UpperLimits = if (suggestedQ1 != null) q1Out?.upperLimits else null,
        )
    }

    /**
     * Stores each cell of [suggested] at the nearest storable count of [axis]; where that stored value
     * lies above the cell's finite upper limit in [upperLimits], takes [storedAtOrBelow] of the limit instead.
     */
    fun storeWithUpperLimits(
        axis: AxisDefinition,
        suggested: Map3d,
        upperLimits: Map3d?,
        stored: (Double) -> Double,
    ): Map3d = Map3d(
        suggested.xAxis.clone(),
        suggested.yAxis.clone(),
        Array(suggested.zAxis.size) { r ->
            val row = suggested.zAxis[r]
            val limitRow = upperLimits?.zAxis?.getOrNull(r)
            Array(row.size) { c ->
                val nearest = stored(row[c])
                val limit = limitRow?.getOrNull(c)?.takeIf { it.isFinite() }
                if (limit != null && nearest > limit) storedAtOrBelow(axis, limit, stored) else nearest
            }
        }
    )

    private class MapOptResult(
        val map: Map3d,
        val changedCount: Int,
        val sampleCounts: Array<IntArray>,
        val upperLimits: Map3d? = null,
    )

    private enum class GainRole { P, I, D }

    private data class LoadStep(
        val pull: List<OptimizerCalculator.WotLogEntry>,
        val startIdx: Int,
        val settleIdx: Int,
        val postEndIdx: Int,
    )

    private fun is1dOverRpm(map: Map3d): Boolean =
        (map.yAxis.size > 1 && map.zAxis.size == map.yAxis.size && map.zAxis.all { it.size == 1 } && map.xAxis.size <= 1) ||
            (map.xAxis.size > 1 && map.zAxis.size == 1 && map.zAxis[0].size == map.xAxis.size && map.yAxis.size <= 1)

    private fun forSimulator(map: Map3d): Map3d {
        if (map.yAxis.size > 1 && map.zAxis.size == map.yAxis.size && map.zAxis.all { it.size == 1 } && map.xAxis.isEmpty()) {
            return Map3d(arrayOf(0.0), map.yAxis, map.zAxis)
        }
        if (map.xAxis.size > 1 && map.zAxis.size == 1 && map.zAxis[0].size == map.xAxis.size && map.yAxis.size <= 1) {
            return Map3d(arrayOf(0.0), map.xAxis, Array(map.xAxis.size) { i -> arrayOf(map.zAxis[0][i]) })
        }
        return map
    }

    private fun isAtIlimit(
        entry: OptimizerCalculator.WotLogEntry,
        kfldrl: Map3d?,
        kfldimx: Map3d?,
        dutyStepPct: Double,
    ): Boolean {
        val relReq = entry.relativeRequestedMbar.coerceAtLeast(0.0)
        if (relReq <= 0.0) return false
        val effectiveLimit = entry.effectiveIlimitPct.takeIf { it.isFinite() }
            ?: kfldimx?.lookup(relReq, entry.rpm)?.takeIf { it.isFinite() }
            ?: return false
        if (effectiveLimit <= 1.0) return false
        val controllerDuty = if (kfldrl != null) {
            IlimitTerms.controllerDuty(entry.wgdc, entry.rpm, kfldrl)
        } else {
            entry.wgdc
        }
        return controllerDuty >= effectiveLimit - dutyStepPct
    }

    private fun countAtIlimitSamples(
        pulls: List<List<OptimizerCalculator.WotLogEntry>>,
        kfldrl: Map3d?,
        kfldimx: Map3d?,
        toleranceMbar: Double,
        dutyStepPct: Double,
    ): Int {
        var count = 0
        for (pull in pulls) {
            for (entry in pull) {
                val lde = entry.requestedMap - entry.actualMap
                val isBoosted = entry.actualMap > entry.barometricPressure + 250.0
                if (lde > toleranceMbar && entry.rpm >= 2200.0 && isBoosted &&
                    isAtIlimit(entry, kfldrl, kfldimx, dutyStepPct)
                ) {
                    count++
                }
            }
        }
        return count
    }

    private fun extractLoadSteps(
        pulls: List<List<OptimizerCalculator.WotLogEntry>>,
        toleranceMbar: Double,
    ): List<LoadStep> = buildList {
        for (pull in pulls) {
            if (pull.isEmpty()) continue
            val firstError = pull.indexOfFirst { (it.requestedMap - it.actualMap) > toleranceMbar }
            if (firstError < 0) continue
            val start = when {
                firstError == 0 -> 0
                pull[firstError].requestedMap > pull[firstError - 1].requestedMap &&
                    (1..firstError).all { k -> pull[k].requestedMap >= pull[k - 1].requestedMap } -> firstError
                else -> continue
            }
            var settle = start
            while (settle < pull.size && (pull[settle].requestedMap - pull[settle].actualMap) > toleranceMbar) {
                settle++
            }
            var postEnd = settle
            val maxPost = minOf(pull.size, settle + 15)
            while (postEnd < maxPost && (pull[postEnd].requestedMap - pull[postEnd].actualMap) <= toleranceMbar) {
                postEnd++
            }
            if (settle - start >= 2) {
                add(LoadStep(pull, start, settle, postEnd))
            }
        }
    }

    /**
     * Optimize a 1-D dynamic I-gain curve over RPM (ME7 `LDRQ1DY`) from load steps only.
     *
     * Because the ME7 log does not expose the integrator part directly, each load step is judged from its
     * arrival and post-step overshoot:
     * - Post-step overshoot -> step down (`0.78..0.92`) at the RPM points active in the step.
     * - Slow arrival with controller-domain duty below the effective I-limit -> step up (`1.10..1.25`).
     * - Controller-domain duty sitting on the effective I-limit -> never raise (hold or trim if overshooting).
     * - No load steps or fewer than [minSamples] step samples at an RPM point -> untouched.
     */
    private fun optimize1dIOnLoadSteps(
        map: Map3d,
        loadSteps: List<LoadStep>,
        kfldrl: Map3d?,
        kfldimx: Map3d?,
        minSamples: Int,
        platform: EcuPlatform,
        maxEncodable: Double?,
        dutyStepPct: Double,
    ): MapOptResult {
        val rpmOnY = map.yAxis.size > 1 && map.zAxis.size == map.yAxis.size && map.zAxis.all { it.size == 1 }
        val rpmAxis = if (rpmOnY) map.yAxis else map.xAxis
        val count = rpmAxis.size
        val sampleCounts = if (rpmOnY) Array(count) { IntArray(1) } else Array(1) { IntArray(count) }
        if (count == 0 || loadSteps.isEmpty()) {
            return MapOptResult(Map3d(map), 0, sampleCounts)
        }

        val stats = Array(count) { CellStats() }

        for (step in loadSteps) {
            val pull = step.pull
            val tStart = pull[step.startIdx].timestampSec?.takeIf { it.isFinite() }
            val tEnd = pull[step.settleIdx - 1].timestampSec?.takeIf { it.isFinite() }
            val stepDuration = if (tStart != null && tEnd != null && tEnd >= tStart) tEnd - tStart else null
            val stepLen = step.settleIdx - step.startIdx
            val isSlowStep = (stepDuration != null && stepDuration >= 0.30) ||
                (stepDuration == null && stepLen >= 5)

            for (i in step.startIdx until step.settleIdx) {
                val entry = pull[i]
                val r = nearestIndex(rpmAxis, entry.rpm)
                val cell = stats[r]
                cell.samples++
                if (rpmOnY) sampleCounts[r][0]++ else sampleCounts[0][r]++

                val isBoosted = entry.actualMap > entry.barometricPressure + 250.0
                val atCeiling = isAtIlimit(entry, kfldrl, kfldimx, dutyStepPct) || entry.wgdc >= 92.0
                if (atCeiling) {
                    cell.windupCount++
                } else if (isSlowStep && entry.rpm >= 2000.0 && isBoosted) {
                    cell.sluggishCount++
                }
            }

            if (step.settleIdx < step.postEndIdx) {
                val endBin = nearestIndex(rpmAxis, pull[step.settleIdx - 1].rpm)
                for (k in step.settleIdx until step.postEndIdx) {
                    val entry = pull[k]
                    val lde = entry.requestedMap - entry.actualMap
                    if (lde < -30.0) {
                        val absLde = abs(lde)
                        val overBin = nearestIndex(rpmAxis, entry.rpm)
                        stats[overBin].overshootCount++
                        stats[overBin].maxOvershootMbar = maxOf(stats[overBin].maxOvershootMbar, absLde)
                        if (endBin != overBin) {
                            stats[endBin].overshootCount++
                            stats[endBin].maxOvershootMbar = maxOf(stats[endBin].maxOvershootMbar, absLde)
                        }
                    }
                }
            }
        }

        val physics = EcuModules.forPlatform(platform).physics
        val rawFactors = DoubleArray(count) { 1.0 }
        val touched = BooleanArray(count)

        for (r in 0 until count) {
            val cell = stats[r]
            if (cell.samples < minSamples) continue
            val n = cell.samples.toDouble()
            val windupRate = cell.windupCount / n
            val overRate = cell.overshootCount / n
            val sluggishRate = cell.sluggishCount / n

            val factor = when {
                overRate >= 0.15 || cell.maxOvershootMbar >= 50.0 -> {
                    if (windupRate >= 0.25) {
                        0.92
                    } else {
                        val sev = ((cell.maxOvershootMbar - 30.0) / 200.0).coerceIn(0.0, 1.0)
                        (1.0 - (0.08 + 0.12 * sev)).coerceIn(0.78, 0.92)
                    }
                }
                windupRate >= 0.25 -> 1.0
                sluggishRate >= 0.30 && cell.overshootCount == 0 -> {
                    val sev = ((sluggishRate - 0.30) / 0.70).coerceIn(0.0, 1.0)
                    (1.0 + 0.10 + 0.15 * sev).coerceIn(1.10, 1.25)
                }
                else -> 1.0
            }

            if (abs(factor - 1.0) >= 0.02) {
                rawFactors[r] = factor
                touched[r] = true
            }
        }

        val newZ = Array(map.zAxis.size) { row -> map.zAxis[row].copyOf() }
        var changedCount = 0
        for (r in 0 until count) {
            if (!touched[r]) continue
            var wSum = 0.6
            var fSum = 0.6 * rawFactors[r]
            if (r > 0 && touched[r - 1]) { wSum += 0.2; fSum += 0.2 * rawFactors[r - 1] }
            if (r + 1 < count && touched[r + 1]) { wSum += 0.2; fSum += 0.2 * rawFactors[r + 1] }
            var smoothedFactor = fSum / wSum
            val windupRate = stats[r].windupCount / stats[r].samples.toDouble()
            if (windupRate >= 0.25) {
                smoothedFactor = minOf(smoothedFactor, 1.0)
            }
            smoothedFactor = minOf(smoothedFactor, 1.25)

            val oldVal = if (rpmOnY) map.zAxis[r][0] else map.zAxis[0][r]
            var candidate = oldVal * smoothedFactor
            val upperCeiling = when {
                maxEncodable != null && maxEncodable.isFinite() && maxEncodable > 0.0 -> maxEncodable
                else -> physics.defaultMaxPidGain?.takeIf { it.isFinite() && it > 0.0 }?.let { maxOf(it, oldVal) }
            }
            candidate = if (upperCeiling != null) {
                candidate.coerceIn(0.0, upperCeiling)
            } else {
                candidate.coerceAtLeast(0.0)
            }
            if (abs(candidate - oldVal) >= maxOf(0.005, abs(oldVal) * 0.015)) {
                if (rpmOnY) newZ[r][0] = candidate else newZ[0][r] = candidate
                changedCount++
            }
        }

        val upperLimitsZ = Array(map.zAxis.size) { row -> Array(map.zAxis[row].size) { Double.POSITIVE_INFINITY } }
        for (r in 0 until count) {
            val oldVal = if (rpmOnY) map.zAxis[r][0] else map.zAxis[0][r]
            val newVal = if (rpmOnY) newZ[r][0] else newZ[0][r]
            val windupRate = if (stats[r].samples >= minSamples) {
                stats[r].windupCount / stats[r].samples.toDouble()
            } else 0.0
            val limit = when {
                windupRate >= 0.25 -> newVal
                newVal > oldVal -> oldVal * 1.25
                else -> Double.POSITIVE_INFINITY
            }
            if (rpmOnY) upperLimitsZ[r][0] = limit else upperLimitsZ[0][r] = limit
        }

        val outMap = Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), newZ)
        val upperLimits = Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), upperLimitsZ)
        return MapOptResult(outMap, changedCount, sampleCounts, upperLimits)
    }

    private fun optimizeSingleMap(
        map: Map3d,
        pulls: List<List<OptimizerCalculator.WotLogEntry>>,
        kfldrl: Map3d?,
        kfldimx: Map3d?,
        toleranceMbar: Double,
        minSamples: Int,
        role: GainRole,
        platform: EcuPlatform,
        referencePMap: Map3d?,
        maxEncodable: Double? = null,
        dutyStepPct: Double = 0.005
    ): MapOptResult {
        val rows = map.yAxis.size
        val cols = map.xAxis.size
        val sampleCounts = Array(rows) { IntArray(cols) }
        if (rows == 0 || cols == 0 || map.zAxis.size != rows) {
            return MapOptResult(Map3d(map), 0, sampleCounts)
        }

        val stats = Array(rows) { Array(cols) { CellStats() } }

        for (pull in pulls) {
            var lastSign = 0
            var reachedTarget = false
            // Pre-mark indices right before an overshoot so D-gain catches the approach phase.
            val overshootSoon = BooleanArray(pull.size)
            for (i in pull.indices) {
                val lde = pull[i].requestedMap - pull[i].actualMap
                if (abs(lde) < 35.0 || lde <= 0.0) reachedTarget = true
                if (reachedTarget && lde < -30.0) {
                    for (k in maxOf(0, i - 4)..i) overshootSoon[k] = true
                }
            }

            reachedTarget = false
            var reachedTolerance = false
            for (i in pull.indices) {
                val entry = pull[i]
                val lde = entry.requestedMap - entry.actualMap
                val absLde = abs(lde)
                if (absLde < 35.0 || lde <= 0.0) reachedTarget = true
                if (lde <= toleranceMbar) reachedTolerance = true

                val r = nearestIndex(map.yAxis, entry.rpm)
                val c = nearestIndex(map.xAxis, absLde)
                val cell = stats[r][c]
                cell.samples++
                sampleCounts[r][c]++
                cell.absLdeSum += absLde

                if (reachedTarget && lde < -30.0) {
                    cell.overshootCount++
                    cell.maxOvershootMbar = maxOf(cell.maxOvershootMbar, absLde)
                }
                if (overshootSoon[i] && i > 0) {
                    val prevLde = pull[i - 1].requestedMap - pull[i - 1].actualMap
                    if (lde < prevLde - 8.0) {
                        cell.approachOvershootCount++
                    }
                }
                if (absLde > 15.0) {
                    val s = lde.sign.toInt()
                    if (s != 0 && lastSign != 0 && s != lastSign) {
                        cell.reversals++
                    }
                    if (s != 0) lastSign = s
                }

                // Distinguish true sluggish PID convergence from I-limit ceiling / turbo hardware limit
                val isBoosted = entry.actualMap > entry.barometricPressure + 250.0
                val atCeiling = isAtIlimit(entry, kfldrl, kfldimx, dutyStepPct) || entry.wgdc >= 92.0

                if (lde > toleranceMbar && entry.rpm >= 2200.0 && isBoosted) {
                    if (atCeiling) {
                        cell.windupCount++
                    } else if (role != GainRole.I || !reachedTolerance) {
                        cell.sluggishCount++
                    }
                }
            }
        }

        val physics = EcuModules.forPlatform(platform).physics
        val rawFactors = Array(rows) { DoubleArray(cols) { 1.0 } }
        val touched = Array(rows) { BooleanArray(cols) }

        for (r in 0 until rows) {
            val rpm = map.yAxis[r]
            for (c in 0 until cols) {
                val cell = stats[r][c]
                if (cell.samples < minSamples) continue
                val n = cell.samples.toDouble()
                val revRate = cell.reversals / n
                val overRate = cell.overshootCount / n
                val approachRate = cell.approachOvershootCount / n
                val sluggishRate = cell.sluggishCount / n
                val windupRate = cell.windupCount / n
                val ldeBp = map.xAxis[c]

                val factor = when (role) {
                    GainRole.P -> when {
                        revRate >= 0.14 && ldeBp <= 300.0 -> {
                            (1.0 - (0.10 + (revRate - 0.14) * 0.50)).coerceIn(0.75, 0.92)
                        }
                        overRate >= 0.15 || cell.maxOvershootMbar >= 50.0 -> {
                            val sev = ((cell.maxOvershootMbar - 30.0) / 200.0).coerceIn(0.0, 1.0)
                            (1.0 - (0.06 + 0.12 * sev)).coerceIn(0.80, 0.94)
                        }
                        sluggishRate >= 0.35 && windupRate < 0.25 && cell.overshootCount == 0 -> {
                            val sev = ((sluggishRate - 0.35) / 0.65).coerceIn(0.0, 1.0)
                            (1.0 + 0.06 + 0.12 * sev).coerceIn(1.06, 1.20)
                        }
                        else -> 1.0
                    }

                    GainRole.I -> when {
                        windupRate >= 0.25 -> {
                            // Never raise I-gain while pinned at the effective I-limit; trim slightly if it also overshoots
                            if (cell.overshootCount > 0) 0.92 else 1.0
                        }
                        revRate >= 0.14 && ldeBp <= 300.0 -> {
                            (1.0 - (0.08 + (revRate - 0.14) * 0.40)).coerceIn(0.78, 0.92)
                        }
                        overRate >= 0.15 || cell.maxOvershootMbar >= 50.0 -> {
                            val sev = ((cell.maxOvershootMbar - 30.0) / 200.0).coerceIn(0.0, 1.0)
                            (1.0 - (0.08 + 0.12 * sev)).coerceIn(0.78, 0.92)
                        }
                        sluggishRate >= 0.30 && windupRate < 0.25 && cell.overshootCount == 0 -> {
                            val sev = ((sluggishRate - 0.30) / 0.70).coerceIn(0.0, 1.0)
                            (1.0 + 0.10 + 0.15 * sev).coerceIn(1.10, 1.25)
                        }
                        else -> 1.0
                    }

                    GainRole.D -> when {
                        physics.isPidDForbiddenAtRpm(rpm) -> 1.0 // e.g. ME7 FR Finding 10: keep 0 below 2500 RPM
                        overRate >= 0.12 || approachRate >= 0.18 || cell.maxOvershootMbar >= 40.0 -> {
                            val sev = ((maxOf(cell.maxOvershootMbar - 30.0, 20.0)) / 150.0).coerceIn(0.0, 1.0)
                            (1.0 + 0.10 + 0.20 * sev).coerceIn(1.10, 1.30)
                        }
                        revRate >= 0.22 && cell.maxOvershootMbar < 35.0 -> {
                            // High-frequency derivative jitter without real overshoot -> back off D
                            (1.0 - 0.12).coerceIn(0.80, 0.92)
                        }
                        else -> 1.0
                    }
                }

                if (abs(factor - 1.0) >= 0.02) {
                    rawFactors[r][c] = factor
                    touched[r][c] = true
                }
            }
        }

        // Smooth factors gently along RPM rows for modified cells only (untouched cells stay exact).
        val newZ = Array(rows) { r -> Array(cols) { c -> map.zAxis[r][c] } }
        var changedCount = 0

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (!touched[r][c]) continue
                var wSum = 0.6
                var fSum = 0.6 * rawFactors[r][c]
                if (r > 0 && touched[r - 1][c]) { wSum += 0.2; fSum += 0.2 * rawFactors[r - 1][c] }
                if (r + 1 < rows && touched[r + 1][c]) { wSum += 0.2; fSum += 0.2 * rawFactors[r + 1][c] }
                var smoothedFactor = fSum / wSum
                if (role == GainRole.I) {
                    val windupRate = stats[r][c].windupCount / stats[r][c].samples.toDouble()
                    if (windupRate >= 0.25) {
                        smoothedFactor = minOf(smoothedFactor, 1.0)
                    }
                    smoothedFactor = minOf(smoothedFactor, 1.25)
                }

                val oldVal = map.zAxis[r][c]
                var candidate = if (role == GainRole.D && oldVal <= 1e-4 && smoothedFactor > 1.05) {
                    // Seed gently only if adjacent columns have non-zero D-gain (avoids populating 0-edge columns)
                    val neighborD = listOfNotNull(
                        map.zAxis[r].getOrNull(c - 1)?.takeIf { it > 1e-4 },
                        map.zAxis[r].getOrNull(c + 1)?.takeIf { it > 1e-4 }
                    ).average().takeIf { it.isFinite() && it > 0.0 }
                    if (neighborD != null) neighborD * 0.25 else oldVal
                } else {
                    oldVal * smoothedFactor
                }

                // Enforce platform-specific KFLDRQ2 bounds (e.g. ME7 FR Finding 10)
                if (role == GainRole.D) {
                    candidate = physics.enforcePidDConstraints(candidate, map.yAxis[r], map.xAxis[c], referencePMap)
                }

                val upperCeiling = when {
                    maxEncodable != null && maxEncodable.isFinite() && maxEncodable > 0.0 -> maxEncodable
                    else -> physics.defaultMaxPidGain?.takeIf { it.isFinite() && it > 0.0 }?.let { maxOf(it, oldVal) }
                }
                candidate = if (upperCeiling != null) {
                    candidate.coerceIn(0.0, upperCeiling)
                } else {
                    candidate.coerceAtLeast(0.0)
                }
                if (abs(candidate - oldVal) >= maxOf(0.005, abs(oldVal) * 0.015)) {
                    newZ[r][c] = candidate
                    changedCount++
                }
            }
        }

        val upperLimits = if (role == GainRole.I) {
            val upperLimitsZ = Array(rows) { r ->
                Array(cols) { c ->
                    val oldVal = map.zAxis[r][c]
                    val newVal = newZ[r][c]
                    val windupRate = if (stats[r][c].samples >= minSamples) {
                        stats[r][c].windupCount / stats[r][c].samples.toDouble()
                    } else 0.0
                    when {
                        windupRate >= 0.25 -> newVal
                        newVal > oldVal -> oldVal * 1.25
                        else -> Double.POSITIVE_INFINITY
                    }
                }
            }
            Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), upperLimitsZ)
        } else null

        val outMap = Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), newZ)
        return MapOptResult(outMap, changedCount, sampleCounts, upperLimits)
    }

    private fun buildDelta(
        name: String,
        original: Map3d,
        suggested: Map3d,
        sampleCounts: Array<IntArray>
    ): MapDelta {
        val rows = original.zAxis.size
        val cols = original.zAxis.firstOrNull()?.size ?: 0
        val absolute = Array(rows) { r ->
            Array(cols) { c -> suggested.zAxis[r][c] - original.zAxis[r][c] }
        }
        val relative = Array(rows) { r ->
            Array(cols) { c ->
                val o = original.zAxis[r][c]
                if (abs(o) > 1e-6) ((suggested.zAxis[r][c] - o) / o) * 100.0 else 0.0
            }
        }
        var cellsWithData = 0
        var modSamplesSum = 0
        var modCells = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val cnt = sampleCounts.getOrNull(r)?.getOrNull(c) ?: 0
                if (cnt > 0) cellsWithData++
                if (abs(absolute[r][c]) > 1e-4) {
                    modSamplesSum += cnt
                    modCells++
                }
            }
        }
        return MapDelta(
            mapName = name,
            current = original,
            suggested = suggested,
            delta = Map3d(original.xAxis.copyOf(), original.yAxis.copyOf(), absolute),
            deltaPercent = Map3d(original.xAxis.copyOf(), original.yAxis.copyOf(), relative),
            sampleCounts = sampleCounts,
            cellsWithData = cellsWithData,
            totalCells = rows * cols,
            avgSamplesPerModifiedCell = if (modCells > 0) modSamplesSum.toDouble() / modCells else 0.0
        )
    }

    private fun nearestIndex(axis: Array<Double>, value: Double): Int {
        var best = 0
        var bestDist = abs(axis[0] - value)
        for (i in 1 until axis.size) {
            val d = abs(axis[i] - value)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }
}
