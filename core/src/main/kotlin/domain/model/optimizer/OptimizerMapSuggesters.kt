package domain.model.optimizer

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import domain.math.Index
import domain.math.MonotoneCubicInterpolator
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.simulator.Me7Simulator
import domain.model.simulator.MechanicalLimitDetector
import domain.model.simulator.PidSimulator
import domain.model.simulator.SafetyModeDetector
import domain.model.simulator.TransientDetector
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.ThrottleBodyChecker
import kotlin.math.abs

import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.optimizer.OptimizerCalculator.ChainDiagnosis
import domain.model.optimizer.OptimizerCalculator.FilteredLogData
import domain.model.optimizer.OptimizerCalculator.KfmiopSuggestion
import domain.model.optimizer.OptimizerCalculator.Med17FuelingHealthSummary
import domain.model.optimizer.OptimizerCalculator.WotLogEntry

internal object OptimizerMapSuggesters {
    private const val MBAR_TO_PSI = 0.0145038
    private const val FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR = 0.04
    private const val FEED_FORWARD_MAX_STEP_PCT = 25.0

    /** Gives every column of a repeated breakpoint the value its samples, binned in the first of them, produced. */
    private fun copyToRepeatedBreakpoints(axis: Array<Double>, row: Array<Double>, counts: IntArray) {
        for (c in axis.indices) {
            val first = Index.equalBreakpoints(axis, c).first
            if (first == c || counts[first] == 0) continue
            row[c] = row[first]
            counts[c] = counts[first]
        }
    }

    /**
     * Suggest KFLDRL feed-forward corrections. Each full-throttle row asks KFLDIMX for the controller duty
     * `ldtvr_w` of its requested boost (`plsolr_w`, hPa), and the ECU reads KFLDRL there between its
     * breakpoints, in both directions. The cells are solved so that this reading gives the duty the row needs:
     *
     * - Rows on their request (`|actual - requested| <= toleranceMbar`, in the entries' own pressures, of which
     *   [pressureUnit] make a real hPa) need the duty they held (`ldtvm`).
     *   Where an engine-speed and duty interval holds none, the other rows take a bounded proportional step
     *   (`±0.04 %/mbar`, clamped to `±25%`) towards the request. A step the table cannot hold leaves its cells
     *   as the file has them and names the speed ([MapDelta.note]).
     * - The whole proposal is refused ([MapDelta.refusal]) only where rows on their request read more than
     *   0.5 % less than they held even with every cell they read at 100 %.
     * - The cells fit the rows in the least squares. Each is held to the file's value as strongly as the rows
     *   scatter, so that noise cannot throw a cell few rows read. An interval missed by more than its rows
     *   scatter names the speed.
     * - The `0% -> 0%` spring anchor stays, equal breakpoints hold one value, and no duty falls along a
     *   speed the logs reach. Cells the logs do not reach keep the file's values where that allows.
     */
    fun suggestKfldrlFeedForwardDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        toleranceMbar: Double = 30.0,
        pressureUnit: Double = 1.0
    ): MapDelta {
        val samples = wotEntries.filter { it.relativeBoostPsi > 0.0 }.map { entry ->
            val ldtvr = OptimizerLogFilter.lookupMap2d(kfldimxMap, entry.rpm, entry.relativeRequestedMbar).coerceIn(0.0, 100.0)
            val errorMbar = entry.requestedMap - entry.actualMap
            val onTarget = abs(errorMbar) <= toleranceMbar
            val duty = if (onTarget) entry.wgdc.coerceIn(0.0, 100.0) else {
                // The gain is per hPa of real pressure, the entries' own are [pressureUnit] of one.
                val step = (errorMbar / pressureUnit * FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR)
                    .coerceIn(-FEED_FORWARD_MAX_STEP_PCT, FEED_FORWARD_MAX_STEP_PCT)
                entry.wgdc + step
            }
            FeedForwardKfldrlSolver.Sample(entry.rpm, ldtvr, duty, onTarget)
        }
        val solved = FeedForwardKfldrlSolver.solve(kfldrlMap, samples)
        val suggested = Map3d(kfldrlMap.xAxis, kfldrlMap.yAxis, solved.values)
        return MapDelta.build("KFLDRL", kfldrlMap, suggested, solved.sampleCounts).copy(refusal = solved.refusal, note = solved.note)
    }


    /**
     * Suggest KFLDRL corrections and return a MapDelta with per-cell confidence.
     */
    fun suggestKfldrlDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0
    ): MapDelta {
        val rpmAxis = kfldrlMap.yAxis
        val pressureAxis = kfldrlMap.xAxis
        val suggested = Array(rpmAxis.size) { Array(pressureAxis.size) { 0.0 } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(pressureAxis.size) }

        val wgdcSum = Array(rpmAxis.size) { DoubleArray(pressureAxis.size) }

        val boostEntries = wotEntries.filter { it.relativeBoostPsi > 0 }

        for (entry in boostEntries) {
            val rpmIdx = Index.getInsertIndex(rpmAxis.toList(), entry.rpm)
            val pressureIdx = Index.equalBreakpoints(pressureAxis, Index.getInsertIndex(pressureAxis.toList(), entry.relativeBoostPsi)).first

            wgdcSum[rpmIdx][pressureIdx] += entry.wgdc
            sampleCounts[rpmIdx][pressureIdx]++
        }

        for (rpmIdx in rpmAxis.indices) {
            // Compute raw averages for bins with data
            for (pIdx in pressureAxis.indices) {
                if (sampleCounts[rpmIdx][pIdx] > 0) {
                    suggested[rpmIdx][pIdx] = wgdcSum[rpmIdx][pIdx] / sampleCounts[rpmIdx][pIdx]
                } else {
                    suggested[rpmIdx][pIdx] = kfldrlMap.zAxis[rpmIdx][pIdx]
                }
            }

            // Apply monotone cubic smoothing across measured bins
            val measuredIndices = pressureAxis.indices.filter { sampleCounts[rpmIdx][it] > 0 }
            if (measuredIndices.size >= 3) {
                val knownX = measuredIndices.map { pressureAxis[it] }.toDoubleArray()
                val knownY = measuredIndices.map { suggested[rpmIdx][it] }.toDoubleArray()
                for (pIdx in pressureAxis.indices) {
                    if (sampleCounts[rpmIdx][pIdx] > 0) {
                        // Re-evaluate measured bins through smooth curve
                        suggested[rpmIdx][pIdx] = MonotoneCubicInterpolator.interpolate(knownX, knownY, pressureAxis[pIdx])
                    }
                }
            }

            copyToRepeatedBreakpoints(pressureAxis, suggested[rpmIdx], sampleCounts[rpmIdx])

            // Enforce monotonicity for unmeasured bins
            for (pIdx in 1 until pressureAxis.size) {
                if (suggested[rpmIdx][pIdx] < suggested[rpmIdx][pIdx - 1] && sampleCounts[rpmIdx][pIdx] == 0) {
                    suggested[rpmIdx][pIdx] = suggested[rpmIdx][pIdx - 1]
                }
            }
        }

        val suggestedMap = Map3d(pressureAxis, rpmAxis, suggested)
        return MapDelta.build("KFLDRL", kfldrlMap, suggestedMap, sampleCounts)
    }

    /**
     * Legacy suggestKfldrl that returns just the Map3d.
     */
    fun suggestKfldrl(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0
    ): Map3d {
        return suggestKfldrlDelta(wotEntries, kfldrlMap, toleranceMbar).suggested
    }

    /**
     * Suggest KFLDIMX from steady-state (on-target) WGDC data.
     *
     * H3: FR reference (me7-raw.txt): "KFLDIMX: mit den stationären Tastverhältniswerten beschreiben"
     * (populate with steady-state duty cycle values). On a WOT pull, I is maxed out due to
     * integrator windup, so it simply follows IMX.
     *
     * Algorithm:
     * 1. Filter WOT entries where boost is on-target (|actual - requested| < tolerance) — these
     *    represent steady-state conditions where the PID I-term has converged to the WGDC needed.
     * 2. For each (RPM, pressure) bin, the max observed WGDC IS the steady-state I-limiter value.
     * 3. Add configurable overhead margin (default 5%, matching FR LDDIMXN typical range of 3-15%).
     * 4. A bin without steady-state data takes the KFLDRL suggestion plus overhead; without a KFLDRL
     *    suggestion it keeps its current value.
     *
     * M2 dependency: Uses spool vs tracking classification — only TRACKING samples inform KFLDIMX.
     */
    fun suggestKfldimxDelta(
        wotEntries: List<WotLogEntry>,
        suggestedKfldrlDelta: MapDelta?,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        trackingToleranceMbar: Double = 50.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa", // ignored (#174): the axis is plsolr_w in hPa
        currentKfldrl: Map3d? = null,
        invertThroughKfldrl: Boolean = false
    ): MapDelta {
        val suggestedKfldrl = suggestedKfldrlDelta?.suggested
        val sampleCounts = Array(kfldimxMap.yAxis.size) { IntArray(kfldimxMap.xAxis.size) }

        // Separate on-target (tracking) entries from spool-up entries
        val trackingEntries = wotEntries.filter { it.isTracking(trackingToleranceMbar) && it.relativeBoostPsi > 0 }
        val hasEnoughTrackingData = trackingEntries.size >= 10

        val suggestedZ: Array<Array<Double>>

        if (hasEnoughTrackingData) {
            val steadyStateWgdc = Array(kfldimxMap.yAxis.size) { DoubleArray(kfldimxMap.xAxis.size) }
            val steadyCounts = Array(kfldimxMap.yAxis.size) { IntArray(kfldimxMap.xAxis.size) }

            for (entry in trackingEntries) {
                val rpmIdx = Index.getInsertIndex(kfldimxMap.yAxis.toList(), entry.rpm)
                val pressureIdx = Index.equalBreakpoints(
                    kfldimxMap.xAxis, Index.getInsertIndex(kfldimxMap.xAxis.toList(), entry.relativeRequestedMbar)
                ).first
                val controllerDuty = if (invertThroughKfldrl && currentKfldrl != null) {
                    invertKfldrlDuty(currentKfldrl, entry.rpm, entry.wgdc)
                } else {
                    entry.wgdc
                }
                val dutyForImx = if (entry.ilimitOffsetPct != 0.0) {
                    (controllerDuty - entry.ilimitOffsetPct).coerceIn(0.0, 100.0)
                } else {
                    controllerDuty
                }
                if (dutyForImx > steadyStateWgdc[rpmIdx][pressureIdx]) {
                    steadyStateWgdc[rpmIdx][pressureIdx] = dutyForImx
                }
                steadyCounts[rpmIdx][pressureIdx]++
            }

            val margin = 1.0 + overheadPercent / 100.0
            suggestedZ = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    sampleCounts[rpmIdx][pIdx] = steadyCounts[rpmIdx][pIdx]
                    if (steadyCounts[rpmIdx][pIdx] > 0) {
                        (steadyStateWgdc[rpmIdx][pIdx] * margin).coerceIn(0.0, 100.0)
                    } else {
                        // No steady-state data for this bin — fall back to KFLDRL method
                        val kfldrlVal = suggestedKfldrl
                            ?.let { interpolateKfldrlValue(it, kfldimxMap, rpmIdx, pIdx) } ?: 0.0
                        if (kfldrlVal > 0) (kfldrlVal * margin).coerceIn(0.0, 100.0) else kfldimxMap.zAxis[rpmIdx][pIdx]
                    }
                }
            }
        } else {
            // Fallback: Legacy KFLDRL × overhead method (insufficient tracking data)
            val multiplier = 1.0 + overheadPercent / 100.0
            suggestedZ = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    sampleCounts[rpmIdx][pIdx] = suggestedKfldrlDelta
                        ?.let { interpolateKfldrlSamples(it, kfldimxMap, rpmIdx, pIdx) } ?: 0
                    val kfldrlVal = suggestedKfldrl
                        ?.let { interpolateKfldrlValue(it, kfldimxMap, rpmIdx, pIdx) } ?: 0.0
                    if (kfldrlVal > 0) (kfldrlVal * multiplier).coerceIn(0.0, 100.0) else kfldimxMap.zAxis[rpmIdx][pIdx]
                }
            }
        }

        for (rpmIdx in suggestedZ.indices) copyToRepeatedBreakpoints(kfldimxMap.xAxis, suggestedZ[rpmIdx], sampleCounts[rpmIdx])

        val suggestedMap = Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggestedZ)
        return MapDelta.build("KFLDIMX", kfldimxMap, suggestedMap, sampleCounts)
    }

    /**
     * Invert post-linearization WGDC (ldtvm / tvldste_w) back through KFLDRL(rpm, ldtvr_w) -> ldtvm
     * to recover the pre-KFLDRL controller duty (ldtvr_w) that KFLDIMX actually clamps.
     */
    fun invertKfldrlDuty(kfldrl: Map3d, rpm: Double, measuredActuatorDuty: Double): Double {
        if (kfldrl.xAxis.size < 2 || kfldrl.yAxis.isEmpty() || kfldrl.zAxis.isEmpty()) return measuredActuatorDuty
        val rpmIdx = Index.getInsertIndex(kfldrl.yAxis.toList(), rpm).coerceIn(0, kfldrl.zAxis.lastIndex)
        val outRow = kfldrl.zAxis[rpmIdx]
        val inAxis = kfldrl.xAxis
        if (outRow.size != inAxis.size) return measuredActuatorDuty
        if (measuredActuatorDuty <= outRow.first()) return inAxis.first().coerceIn(0.0, 100.0)
        if (measuredActuatorDuty >= outRow.last()) return inAxis.last().coerceIn(0.0, 100.0)
        for (i in 0 until outRow.size - 1) {
            val y0 = outRow[i]
            val y1 = outRow[i + 1]
            if (y1 > y0 && measuredActuatorDuty in y0..y1) {
                val t = (measuredActuatorDuty - y0) / (y1 - y0)
                return (inAxis[i] + t * (inAxis[i + 1] - inAxis[i])).coerceIn(0.0, 100.0)
            }
        }
        return measuredActuatorDuty.coerceIn(0.0, 100.0)
    }

    /** Look up KFLDRL value for a KFLDIMX bin, handling axis mismatch. */
    private fun interpolateKfldrlValue(
        suggestedKfldrl: Map3d, kfldimxMap: Map3d, rpmIdx: Int, pIdx: Int
    ): Double {
        return if (kfldimxMap.yAxis.size == suggestedKfldrl.yAxis.size &&
            kfldimxMap.xAxis.size == suggestedKfldrl.xAxis.size
        ) {
            suggestedKfldrl.zAxis[rpmIdx][pIdx]
        } else {
            val kfldrlRpmIdx = Index.getInsertIndex(suggestedKfldrl.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            val kfldrlPIdx = Index.getInsertIndex(suggestedKfldrl.xAxis.toList(),
                kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI)
            suggestedKfldrl.zAxis[kfldrlRpmIdx][kfldrlPIdx]
        }
    }

    /** Look up KFLDRL sample count for a KFLDIMX bin, handling axis mismatch. */
    private fun interpolateKfldrlSamples(
        kfldrlDelta: MapDelta, kfldimxMap: Map3d, rpmIdx: Int, pIdx: Int
    ): Int {
        return if (kfldimxMap.yAxis.size == kfldrlDelta.suggested.yAxis.size &&
            kfldimxMap.xAxis.size == kfldrlDelta.suggested.xAxis.size
        ) {
            kfldrlDelta.sampleCounts[rpmIdx][pIdx]
        } else {
            val kfldrlRpmIdx = Index.getInsertIndex(kfldrlDelta.suggested.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            val kfldrlPIdx = Index.getInsertIndex(kfldrlDelta.suggested.xAxis.toList(),
                kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI)
            if (kfldrlRpmIdx < kfldrlDelta.sampleCounts.size &&
                kfldrlPIdx < kfldrlDelta.sampleCounts[0].size)
                kfldrlDelta.sampleCounts[kfldrlRpmIdx][kfldrlPIdx] else 0
        }
    }

    /**
     * Legacy suggestKfldimx that returns just the Map3d.
     */
    fun suggestKfldimx(
        suggestedKfldrl: Map3d,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa" // ignored (#174)
    ): Map3d {
        val multiplier = 1.0 + overheadPercent / 100.0
        if (kfldimxMap.yAxis.size == suggestedKfldrl.yAxis.size &&
            kfldimxMap.xAxis.size == suggestedKfldrl.xAxis.size
        ) {
            val suggested = Array(kfldimxMap.yAxis.size) { rpmIdx ->
                Array(kfldimxMap.xAxis.size) { pIdx ->
                    val v = suggestedKfldrl.zAxis[rpmIdx][pIdx]
                    if (v > 0) v * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
                }
            }
            return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggested)
        }
        val suggested = Array(kfldimxMap.yAxis.size) { rpmIdx ->
            val kfldrlRpmIdx = Index.getInsertIndex(suggestedKfldrl.yAxis.toList(), kfldimxMap.yAxis[rpmIdx])
            Array(kfldimxMap.xAxis.size) { pIdx ->
                val pressurePsi = kfldimxMap.xAxis[pIdx] * MBAR_TO_PSI
                val kfldrlPIdx = Index.getInsertIndex(suggestedKfldrl.xAxis.toList(), pressurePsi)
                val v = suggestedKfldrl.zAxis[kfldrlRpmIdx][kfldrlPIdx]
                if (v > 0) v * multiplier else kfldimxMap.zAxis[rpmIdx][pIdx]
            }
        }
        return Map3d(kfldimxMap.xAxis, kfldimxMap.yAxis, suggested)
    }

    // ── Phase 2 : VE Model (KFPBRK) with MapDelta ─────────────────────

    /**
     * Suggest KFPBRK corrections and return a MapDelta with per-cell confidence.
     */
    fun suggestKfpbrkDelta(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): MapDelta? {
        val rpmAxis = kfpbrkMap.yAxis
        val xAxis = kfpbrkMap.xAxis
        val suggested = Array(rpmAxis.size) { Array(xAxis.size) { 0.0 } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(xAxis.size) }
        var hasData = false

        for (rpmIdx in rpmAxis.indices) {
            val rpmTarget = rpmAxis[rpmIdx]

            if (simulationResults != null) {
                val simValid = simulationResults.filter { sr ->
                    abs(sr.rpm - rpmTarget) < rpmTolerance &&
                        abs(sr.actualPvdks - sr.actualPssol) <= toleranceMbar &&
                        sr.actualRl > 0 &&
                        sr.kfpbrkCorrectionFactor.isFinite() &&
                        sr.kfpbrkCorrectionFactor > 0
                }

                if (simValid.isNotEmpty()) {
                    hasData = true
                    val avgCorrection = simValid.map { it.kfpbrkCorrectionFactor }.average()
                    val safeCorrection = if (avgCorrection.isFinite()) avgCorrection else 1.0
                    for (xIdx in xAxis.indices) {
                        suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx] * safeCorrection
                        sampleCounts[rpmIdx][xIdx] = simValid.size
                    }
                    continue
                }
            }

            val valid = wotEntries.filter { e ->
                abs(e.rpm - rpmTarget) < rpmTolerance &&
                    abs(e.actualMap - e.requestedMap) <= toleranceMbar &&
                    e.actualLoad > 0
            }

            if (valid.isEmpty()) {
                for (xIdx in xAxis.indices) {
                    suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx]
                }
                continue
            }

            hasData = true
            val avgRatio = valid.map { e -> e.requestedLoad / e.actualLoad }.average()
            val safeRatio = if (avgRatio.isFinite()) avgRatio else 1.0

            for (xIdx in xAxis.indices) {
                suggested[rpmIdx][xIdx] = kfpbrkMap.zAxis[rpmIdx][xIdx] * safeRatio
                sampleCounts[rpmIdx][xIdx] = valid.size
            }
        }

        if (!hasData) return null
        val suggestedMap = Map3d(xAxis, rpmAxis, suggested)
        return MapDelta.build("KFPBRK", kfpbrkMap, suggestedMap, sampleCounts)
    }

    /**
     * Legacy suggestKfpbrk that returns just the Map3d.
     */
    fun suggestKfpbrk(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): Map3d? {
        return suggestKfpbrkDelta(wotEntries, kfpbrkMap, toleranceMbar, rpmTolerance, simulationResults)?.suggested
    }

    // ── Phase 2b : KFMIOP/KFMIRL Suggestions (Link 1 Fix) ──────────────

    /**
     * Suggest KFMIOP corrections for RPMs where the torque structure caps rlsol.
     *
     * KFMIOP maps (load%, RPM) → torque. If at a given RPM rlsol < LDRXN * 0.95,
     * the torque structure is limiting load. We scale the maximum torque output at
     * that RPM so that the load request can reach LDRXN.
     *
     * Algorithm: for each RPM row, find the peak torque value. If samples at that
     * RPM are torque-limited, compute the ratio (LDRXN / avg_rlsol) and scale
     * all torque cells in that row proportionally.
     */
    fun suggestKfmiopDelta(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ): MapDelta? =
        suggestKfmiopRows(simulationResults, kfmiopMap, ldrxnTarget, rpmTolerance, maxEncodable).delta

    private fun torqueRowAboveMaximum(rpm: Double, factor: Double, peak: Double, max: Double): String {
        val rpmText = if (rpm % 1.0 == 0.0) rpm.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, rpm)
        return "WARNING: KFMIOP row $rpmText rpm left unchanged: the logs ask for x${"%.3f".format(java.util.Locale.ROOT, factor)}, " +
            "which would take its largest torque to ${"%.1f".format(java.util.Locale.ROOT, peak)} %, above the maximum encodable " +
            "${"%.3f".format(java.util.Locale.ROOT, max)} %. KFMIOP torque is normalised to MDNORM, which sets the torque scale: " +
            "check MDNORM, or rescale KFMIOP with the KFMIOP tool, then run the Optimizer again."
    }

    /** KFMIOP suggestion plus the rows it left as they are (see [suggestKfmiopRows]). */

    fun suggestKfmiopRows(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null,
        /** Scale each row to the target of its own capped samples, not to [ldrxnTarget]. */
        useRowTargets: Boolean = false
    ): KfmiopSuggestion {
        val leftUnchanged = mutableListOf<String>()
        val keptRpm = mutableListOf<Double>()
        val rpmAxis = kfmiopMap.yAxis
        val xAxis = kfmiopMap.xAxis
        val suggested = Array(rpmAxis.size) { r -> Array(xAxis.size) { c -> kfmiopMap.zAxis[r][c] } }
        val sampleCounts = Array(rpmAxis.size) { IntArray(xAxis.size) }
        var hasChanges = false

        for (rpmIdx in rpmAxis.indices) {
            val rpmTarget = rpmAxis[rpmIdx]
            val nearBy = simulationResults.filter { abs(it.rpm - rpmTarget) < rpmTolerance }
            if (nearBy.isEmpty()) continue

            val capped = nearBy.filter { it.torqueLimited }
            if (capped.isEmpty()) {
                // Not torque-limited at this RPM — keep original values
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
                continue
            }

            // Compute scale factor: how much we need to expand the torque range
            val avgRlsol = capped.map { it.rlsol }.average()
            if (avgRlsol <= 0) continue

            // Scale so the peak torque supports LDRXN instead of just avgRlsol
            val target = if (useRowTargets) capped.map { it.ldrxnTarget }.average() else ldrxnTarget
            val scaleFactor = target / avgRlsol
            // Safety cap: don't scale more than 30%
            val safeFactor = scaleFactor.coerceAtMost(1.30)

            val peak = kfmiopMap.zAxis[rpmIdx].maxOrNull() ?: 0.0
            if (safeFactor > 1.005 && maxEncodable != null && peak * safeFactor > maxEncodable + 1e-9) {
                // #170: the scaled row would pass the largest value the map stores. Never clamp (#145) and
                // never scale down to fit: the row stays as it is and the tuner is told why.
                leftUnchanged += torqueRowAboveMaximum(rpmTarget, safeFactor, peak * safeFactor, maxEncodable)
                keptRpm += rpmTarget
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
            } else if (safeFactor > 1.005) {
                hasChanges = true
                for (xIdx in xAxis.indices) {
                    suggested[rpmIdx][xIdx] = kfmiopMap.zAxis[rpmIdx][xIdx] * safeFactor
                    sampleCounts[rpmIdx][xIdx] = capped.size
                }
            } else {
                for (xIdx in xAxis.indices) {
                    sampleCounts[rpmIdx][xIdx] = nearBy.size
                }
            }
        }

        if (!hasChanges) return KfmiopSuggestion(null, leftUnchanged, keptRpm)
        val suggestedMap = Map3d(xAxis, rpmAxis, suggested)
        return KfmiopSuggestion(MapDelta.build("KFMIOP", kfmiopMap, suggestedMap, sampleCounts), leftUnchanged, keptRpm)
    }

    /**
     * Suggest KFMIRL as the inverse of the suggested KFMIOP.
     *
     * KFMIRL maps (torque, RPM) -> load %. The Funktionsrahmen has it "invers zum Kennfeld KFMIOP"
     * (me7-raw.txt:128517). It is built with [domain.model.kfmirl.KfmirlInverse], the inverse the KFMIRL
     * screen uses (#171): linear per torque segment, rows paired by rpm value, column 0 and the cells KFMIOP
     * carries no information for kept from the base KFMIRL.
     */
    fun suggestKfmirlDelta(
        suggestedKfmiop: Map3d,
        kfmirlMap: Map3d
    ): MapDelta {
        val inverse = domain.model.kfmirl.KfmirlInverse.calculate(suggestedKfmiop, kfmirlMap)
        // Sample counts: use uniform count since inverse is a mathematical operation
        val sampleCounts = Array(kfmirlMap.yAxis.size) { IntArray(kfmirlMap.xAxis.size) { 100 } }
        return MapDelta.build("KFMIRL", kfmirlMap, inverse, sampleCounts)
    }

}
