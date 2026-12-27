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

internal object OptimizerDiagnostics {
    private const val MBAR_TO_PSI = 0.0145038
    private fun Double.format(): String = String.format(java.util.Locale.ROOT, "%.2f", this)

    // ── Phase 3 : Intervention Check ──────────────────────────────────

    fun checkInterventions(
        wotEntries: List<WotLogEntry>,
        ldrxnTarget: Double,
        isMed17: Boolean = false
    ): List<String> {
        val warnings = mutableListOf<String>()
        if (wotEntries.isEmpty()) return warnings

        val capped = wotEntries.filter { e -> e.lowerLimit == null && e.targetLoad(ldrxnTarget)?.let { e.requestedLoad < it * 0.95 } == true }
        if (capped.isNotEmpty()) {
            val target = capped.mapNotNull { it.targetLoad(ldrxnTarget) }.average()
            val pct = capped.size.toDouble() / wotEntries.size * 100
            val avgRlsol = capped.map { it.requestedLoad }.average()

            // H1: Distinguish KFLDHBN (boost ceiling) from torque structure limiting
            // FR: rlmax_w = min(rlmxko_w, ldrlts_w, ldrlms_w)
            // When pvdxs_w ≈ pvds_w, the boost ceiling (KFLDHBN/BGRLMXS) is the limiter
            val ceilingLimited = capped.filter { it.boostCeilingLimiting }
            val ceilingPct = if (capped.isNotEmpty()) ceilingLimited.size.toDouble() / capped.size * 100 else 0.0

            if (ceilingPct > 50.0) {
                warnings.add(
                    "Boost Ceiling Limiting: pvdxs_w (max requested pressure) ≈ pvds_w (requested pressure) in " +
                        "${String.format(java.util.Locale.ROOT, "%.0f", ceilingPct)}% of load-limited samples. " +
                        "KFLDHBN / BGRLMXS is capping boost request, not the torque structure. " +
                        "Increase KFLDHBN pressure ratio limit (ME7) or check BGRLMXS paths (MED17)."
                )
            } else {
                warnings.add(
                    if (isMed17) {
                        "Torque Intervention Detected: rlsol is below target load (${target.format()}%) " +
                            "in ${String.format(java.util.Locale.ROOT, "%.1f", pct)}% of WOT samples (avg rlsol = ${avgRlsol.format()}%). " +
                            "Check KFMIOP/KFMIRL, KLMDMXNMOT, or DS1 torque/load limits."
                    } else {
                        "Torque Intervention Detected: rlsol is below LDRXN target (${target.format()}) " +
                            "in ${String.format(java.util.Locale.ROOT, "%.1f", pct)}% of WOT samples (avg rlsol = ${avgRlsol.format()}). " +
                            "Check KFMIOP / KFMIZUFIL to ensure torque requests support this load."
                    }
                )
                if (!isMed17 && pct > 5.0) {
                    warnings.add(
                        "INFO: MAF Scaling Check: >${String.format(java.util.Locale.ROOT, "%.0f", pct)}% torque intervention often " +
                            "indicates MAF/MLHFM underscaling rather than KFMIOP miscalibration. " +
                            "An underscaled MAF causes actual torque (mibas) to read low, widening the gap " +
                            "between requested and actual torque. Verify MLHFM scaling before adjusting KFMIOP."
                    )
                }
            }
        }

        val boostMissing = wotEntries.filter { e -> e.actualMap < e.requestedMap - 50 }
        if (boostMissing.size > wotEntries.size * 0.5) {
            val avgError = boostMissing.map { it.requestedMap - it.actualMap }.average()
            warnings.add(
                "Boost Target Not Reached: Actual pressure is below requested pressure by an average of " +
                    "${avgError.format()} mbar in ${String.format(java.util.Locale.ROOT, "%.1f", boostMissing.size.toDouble() / wotEntries.size * 100)}% " +
                    "of WOT samples. This may indicate a mechanical limitation (turbo spool, wastegate, boost leak) " +
                    "or incorrect KFLDRL base duty cycle."
            )
        }

        return warnings
    }

    // ── Chart data ────────────────────────────────────────────────────

    fun computePressureErrors(wotEntries: List<WotLogEntry>): List<Pair<Double, Double>> {
        return wotEntries.map { e -> Pair(e.rpm, e.requestedMap - e.actualMap) }
    }

    fun computeLoadErrors(wotEntries: List<WotLogEntry>): List<Pair<Double, Double>> {
        return wotEntries.filter { it.actualLoad > 0 }
            .map { e -> Pair(e.rpm, e.requestedLoad / e.actualLoad) }
    }

    // ── Per-RPM Breakpoint Analysis ───────────────────────────────────

    /**
     * Build per-RPM analysis for each chain link.
     */
    fun buildPerRpmAnalysis(
        simulationResults: List<Me7Simulator.SimulationResult>,
        rpmBreakpoints: Array<Double>?,
        rpmTolerance: Double = 250.0
    ): Map<String, List<RpmBreakpointAnalysis>> {
        if (simulationResults.isEmpty()) return emptyMap()

        // If no breakpoints provided, derive from data (500 RPM bins)
        val breakpoints = rpmBreakpoints ?: run {
            val minRpm = simulationResults.minOf { it.rpm }
            val maxRpm = simulationResults.maxOf { it.rpm }
            val step = 500.0
            val list = mutableListOf<Double>()
            var rpm = (minRpm / step).toInt() * step
            while (rpm <= maxRpm + step) {
                list.add(rpm)
                rpm += step
            }
            list.toTypedArray()
        }

        val link1 = mutableListOf<RpmBreakpointAnalysis>()
        val link2 = mutableListOf<RpmBreakpointAnalysis>()
        val link3 = mutableListOf<RpmBreakpointAnalysis>()
        val link4 = mutableListOf<RpmBreakpointAnalysis>()

        for (bp in breakpoints) {
            val nearBy = simulationResults.filter { abs(it.rpm - bp) < rpmTolerance }
            if (nearBy.isEmpty()) continue
            val count = nearBy.size
            val confidence = when {
                count < 5 -> MapDelta.Confidence.LOW
                count <= 20 -> MapDelta.Confidence.MEDIUM
                else -> MapDelta.Confidence.HIGH
            }

            // Link 1: torque headroom
            link1.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = nearBy.map { it.torqueHeadroom }.average(),
                maxError = nearBy.maxOf { it.torqueHeadroom },
                correction = nearBy.count { it.torqueLimited }.toDouble() / count * 100,
                confidence = confidence
            ))

            // Link 2: pssol error
            val finiteErrors = nearBy.map { it.pssolError }.filter { it.isFinite() }
            link2.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = if (finiteErrors.isNotEmpty()) finiteErrors.average() else 0.0,
                maxError = if (finiteErrors.isNotEmpty()) finiteErrors.maxOf { abs(it) } else 0.0,
                correction = if (finiteErrors.isNotEmpty()) finiteErrors.average() else 0.0,
                confidence = confidence
            ))

            // Link 3: boost error
            link3.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = nearBy.map { it.boostError }.average(),
                maxError = nearBy.maxOf { it.boostError },
                correction = nearBy.map { it.kfldrlCorrection }.average(),
                confidence = confidence
            ))

            // Link 4: VE mismatch
            link4.add(RpmBreakpointAnalysis(
                rpm = bp,
                sampleCount = count,
                avgError = nearBy.map { (it.kfpbrkCorrectionFactor - 1.0) * 100 }.average(),
                maxError = nearBy.maxOf { abs(it.kfpbrkCorrectionFactor - 1.0) * 100 },
                correction = nearBy.map { it.kfpbrkCorrectionFactor }.average(),
                confidence = confidence
            ))
        }

        return mapOf(
            "Link 1" to link1,
            "Link 2" to link2,
            "Link 3" to link3,
            "Link 4" to link4
        )
    }

    // ── Prediction Engine ─────────────────────────────────────────────

    /**
     * Predict what logs will look like after applying the suggested corrections.
     *
     * For each WOT entry:
     * - Estimate corrected pvdks from KFLDRL correction
     * - Estimate corrected rl_w from KFPBRK correction
     * - Re-run chain diagnosis on predicted values
     */
    fun predictOutcome(
        wotEntries: List<WotLogEntry>,
        simulationResults: List<Me7Simulator.SimulationResult>,
        suggestedMaps: SuggestedMaps,
        calibration: Me7Simulator.CalibrationSet,
        kfurl: Double
    ): PredictionResult {
        if (wotEntries.isEmpty() || simulationResults.isEmpty()) {
            return PredictionResult(
                predictedPressureSeries = emptyList(),
                predictedLoadSeries = emptyList(),
                currentAvgLoadDeficit = 0.0,
                predictedAvgLoadDeficit = 0.0,
                currentAvgPressureError = 0.0,
                predictedAvgPressureError = 0.0,
                predictedChainHealth = ChainDiagnosis(),
                convergenceImprovement = 0.0
            )
        }

        val predictedPressure = mutableListOf<Pair<Double, Double>>()
        val predictedLoad = mutableListOf<Pair<Double, Double>>()
        val predictedResults = mutableListOf<Me7Simulator.SimulationResult>()

        for (i in simulationResults.indices) {
            val sim = simulationResults[i]
            val entry = wotEntries[i]

            val boostImprovement = when {
                suggestedMaps.kfldrl != null -> 0.80
                suggestedMaps.kfldimx != null && suggestedMaps.kfldimx.cellsModified > 0 -> 0.45
                else -> 0.0
            }
            val correctedBoostError = sim.boostError * (1.0 - boostImprovement)
            val predictedPvdks = sim.actualPssol - correctedBoostError

            // Estimate corrected rl_w:
            // If KFPBRK correction factor is X, after correction it should be ~1.0
            val veImprovement = if (suggestedMaps.kfpbrk != null) 0.85 else 0.0
            val correctedVeError = (sim.kfpbrkCorrectionFactor - 1.0) * (1.0 - veImprovement)
            val predictedRl = if (sim.simulatedRlFromPressure > 0) {
                // Compute what rl_w would be at the predicted pressure with corrected VE
                val op = Me7Simulator.OperatingPoint(rpm = entry.rpm, barometricPressure = entry.barometricPressure)
                val rlAtPredictedPressure = Me7Simulator.computeRlFromPressure(
                    pressure = predictedPvdks, op = op, kfurl = kfurl,
                    previousPressure = entry.barometricPressure
                )
                rlAtPredictedPressure * (1.0 + correctedVeError)
            } else sim.actualRl

            predictedPressure.add(Pair(entry.rpm, predictedPvdks))
            predictedLoad.add(Pair(entry.rpm, predictedRl))

            // Build a predicted simulation result for chain diagnosis
            val predTorqueLimited = entry.requestedLoad < calibration.ldrxn * 0.95
                && entry.rpm >= 3500.0
            val predPssolError = sim.pssolError // PLSOL model doesn't change
            val predBoostError = correctedBoostError
            val predKfpbrkCorr = 1.0 + correctedVeError

            predictedResults.add(sim.copy(
                actualPvdks = predictedPvdks,
                boostError = predBoostError,
                actualRl = predictedRl,
                kfpbrkCorrectionFactor = predKfpbrkCorr,
                dominantError = Me7Simulator.diagnoseChain(predTorqueLimited, predPssolError, predBoostError, predKfpbrkCorr),
                totalLoadDeficit = calibration.ldrxn - predictedRl
            ))
        }

        val currentAvgLoadDeficit = simulationResults.map { it.totalLoadDeficit }.average()
        val predictedAvgLoadDeficit = predictedResults.map { it.totalLoadDeficit }.average()
        val currentAvgPressureError = simulationResults.map { it.boostError }.average()
        val predictedAvgPressureError = predictedResults.map { it.boostError }.average()

        val predictedChainHealth = buildChainDiagnosis(predictedResults, calibration.ldrxn, kfurl)

        val improvement = convergenceImprovement(
            currentAvgLoadDeficit, currentAvgPressureError, predictedAvgLoadDeficit, predictedAvgPressureError
        )

        return PredictionResult(
            predictedPressureSeries = predictedPressure,
            predictedLoadSeries = predictedLoad,
            currentAvgLoadDeficit = currentAvgLoadDeficit,
            predictedAvgLoadDeficit = predictedAvgLoadDeficit,
            currentAvgPressureError = currentAvgPressureError,
            predictedAvgPressureError = predictedAvgPressureError,
            predictedChainHealth = predictedChainHealth,
            convergenceImprovement = improvement
        )
    }

    /**
     * How much of the current error the predicted run removes, in percent from 0 to 100: the load deficit (%) plus a
     * tenth of the pressure error (mbar), of one run against the other.
     */
    fun convergenceImprovement(
        currentLoadDeficit: Double,
        currentPressureError: Double,
        predictedLoadDeficit: Double,
        predictedPressureError: Double
    ): Double {
        val current = abs(currentLoadDeficit) + abs(currentPressureError) / 10.0
        val predicted = abs(predictedLoadDeficit) + abs(predictedPressureError) / 10.0
        return if (current > 0) ((1.0 - predicted / current) * 100.0).coerceIn(0.0, 100.0) else 0.0
    }

    /**
     * Simplified MED17 prediction: boost-only.
     *
     * For each WOT entry, estimates the boost error reduction if the suggested
     * KFLDRL is applied. No VE model simulation — only boost control chain.
     * Conservative 80% improvement factor accounts for PID dynamics.
     */
    fun predictMed17Outcome(
        wotEntries: List<WotLogEntry>,
        syntheticSimResults: List<Me7Simulator.SimulationResult>,
        suggestedMaps: SuggestedMaps,
        ldrxnTarget: Double,
        toleranceMbar: Double
    ): PredictionResult? {
        val hasBoostSuggestion = suggestedMaps.kfldrl != null ||
            (suggestedMaps.kfldimx != null && suggestedMaps.kfldimx.cellsModified > 0)
        val hasTorqueSuggestion = suggestedMaps.kfmiop != null && suggestedMaps.kfmiop.cellsModified > 0
        if (wotEntries.isEmpty() || (!hasBoostSuggestion && !hasTorqueSuggestion)) return null

        val boostImprovement = when {
            suggestedMaps.kfldrl != null -> 0.80
            suggestedMaps.kfldimx != null && suggestedMaps.kfldimx.cellsModified > 0 -> 0.45
            else -> 0.0
        }
        val predictedPressure = mutableListOf<Pair<Double, Double>>()
        val predictedLoad = mutableListOf<Pair<Double, Double>>()
        val predictedSimResults = mutableListOf<Me7Simulator.SimulationResult>()

        for (i in wotEntries.indices) {
            val entry = wotEntries[i]
            val sim = syntheticSimResults[i]

            // Boost error: requested - actual pressure
            val boostError = maxOf(entry.requestedMap - entry.actualMap, 0.0)
            val correctedBoostError = boostError * (1.0 - boostImprovement)
            val predictedPvdks = entry.actualMap + (boostError - correctedBoostError)

            predictedPressure.add(Pair(entry.rpm, predictedPvdks))
            // Load prediction: no VE model, so keep actual load but note improvement
            predictedLoad.add(Pair(entry.rpm, entry.actualLoad))

            val target = entry.targetLoad(ldrxnTarget)
            val isCapped = entry.rpm >= 3500.0 && entry.lowerLimit == null && target != null && entry.requestedLoad < target * 0.95
            predictedSimResults.add(sim.copy(
                actualPvdks = predictedPvdks,
                boostError = correctedBoostError,
                dominantError = when {
                    isCapped -> Me7Simulator.ErrorSource.TORQUE_CAPPED
                    correctedBoostError > toleranceMbar -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
                    else -> Me7Simulator.ErrorSource.ON_TARGET
                },
                totalLoadDeficit = if (isCapped) target!! - entry.requestedLoad else 0.0
            ))
        }

        val currentAvgPressureError = syntheticSimResults.map { it.boostError }.average()
        val predictedAvgPressureError = predictedSimResults.map { it.boostError }.average()
        // Load deficit stays the same for MED17 (no VE model to correct)
        val currentAvgLoadDeficit = syntheticSimResults.map { it.totalLoadDeficit }.average()
        val predictedAvgLoadDeficit = currentAvgLoadDeficit

        val predictedChainHealth = buildMed17ChainDiagnosis(
            wotEntries.mapIndexed { idx, entry ->
                // Create synthetic entries with predicted pressure for chain diagnosis
                entry.copy(actualMap = predictedPressure[idx].second)
            },
            ldrxnTarget, toleranceMbar
        )

        val currentTotalError = abs(currentAvgPressureError)
        val predictedTotalError = abs(predictedAvgPressureError)
        val improvement = if (currentTotalError > 0) {
            (1.0 - predictedTotalError / currentTotalError) * 100.0
        } else 0.0

        return PredictionResult(
            predictedPressureSeries = predictedPressure,
            predictedLoadSeries = predictedLoad,
            currentAvgLoadDeficit = currentAvgLoadDeficit,
            predictedAvgLoadDeficit = predictedAvgLoadDeficit,
            currentAvgPressureError = currentAvgPressureError,
            predictedAvgPressureError = predictedAvgPressureError,
            predictedChainHealth = predictedChainHealth,
            convergenceImprovement = improvement.coerceIn(0.0, 100.0)
        )
    }

    // ── Chain Diagnosis ──────────────────────────────────────────────

    private fun boostShortfallAdvice(kfldrlSuggested: Boolean): String =
        if (kfldrlSuggested) "Apply suggested KFLDRL corrections to increase base duty cycle."
        else "Check the boost control calibration and hardware; no KFLDRL suggestion is offered."


    fun buildChainDiagnosis(
        simulationResults: List<Me7Simulator.SimulationResult>,
        ldrxnTarget: Double,
        kfurl: Double,
        kfldrlSuggested: Boolean = true
    ): ChainDiagnosis {
        if (simulationResults.isEmpty()) return ChainDiagnosis()

        val total = simulationResults.size.toDouble()

        val torqueCapped = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.TORQUE_CAPPED }
        val pssolWrong = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.PSSOL_WRONG }
        val boostShort = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.BOOST_SHORTFALL }
        val veMismatch = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.VE_MISMATCH }
        val onTarget = simulationResults.count { it.dominantError == Me7Simulator.ErrorSource.ON_TARGET }

        val torquePct = torqueCapped / total * 100
        val pssolPct = pssolWrong / total * 100
        val boostPct = boostShort / total * 100
        val vePct = veMismatch / total * 100
        val okPct = onTarget / total * 100

        val errorCounts = mapOf(
            Me7Simulator.ErrorSource.TORQUE_CAPPED to torqueCapped,
            Me7Simulator.ErrorSource.PSSOL_WRONG to pssolWrong,
            Me7Simulator.ErrorSource.BOOST_SHORTFALL to boostShort,
            Me7Simulator.ErrorSource.VE_MISMATCH to veMismatch
        )
        val dominant = if (onTarget == simulationResults.size) {
            Me7Simulator.ErrorSource.ON_TARGET
        } else {
            errorCounts.maxByOrNull { it.value }?.key ?: Me7Simulator.ErrorSource.ON_TARGET
        }

        val avgDeficit = simulationResults.map { it.totalLoadDeficit }.average()

        val recs = mutableListOf<String>()

        // Count samples in the low-RPM torque ramp region for context
        val lowRpmSamples = simulationResults.count { it.rpm < 3500.0 }
        val lowRpmBelowLdrxn = simulationResults.count {
            it.rpm < 3500.0 && it.rlsol < it.ldrxnTarget * 0.95
        }

        if (torquePct > 20) {
            val torqueLimitedResults = simulationResults.filter { it.torqueLimited }
            val avgHeadroom = if (torqueLimitedResults.isNotEmpty()) {
                torqueLimitedResults.map { it.torqueHeadroom }.average()
            } else 0.0
            recs.add(
                "WARNING: Torque structure is capping load in ${String.format(java.util.Locale.ROOT, "%.0f", torquePct)}% of WOT samples (above 3500 RPM). " +
                    "rlsol averages ${String.format(java.util.Locale.ROOT, "%.1f", avgHeadroom)}% below LDRXN (${ldrxnTarget.format()}%). " +
                    "Increase KFMIOP/KFMIRL ranges to support the target load."
            )
        }

        // Add context about low-RPM torque ramp if significant
        if (lowRpmBelowLdrxn > 0 && lowRpmSamples > 0) {
            val lowRpmPct = lowRpmBelowLdrxn.toDouble() / total * 100
            recs.add(
                "INFO: ${lowRpmBelowLdrxn} samples (${String.format(java.util.Locale.ROOT, "%.0f", lowRpmPct)}%) are below 3500 RPM where " +
                    "rlsol < LDRXN is expected (KFMIOP torque ramp limits load at low RPM). " +
                    "This is normal ECU behavior, not a calibration issue."
            )
        }

        if (boostPct > 10) {
            val avgBoostError = simulationResults.filter { it.boostError > 0 }.map { it.boostError }.average()
            recs.add(
                "BOOST: Boost shortfall in ${String.format(java.util.Locale.ROOT, "%.0f", boostPct)}% of WOT samples. " +
                    "Actual pressure falls short of pvds_w by avg ${String.format(java.util.Locale.ROOT, "%.0f", avgBoostError)} mbar. " +
                    boostShortfallAdvice(kfldrlSuggested)
            )
        }

        if (vePct > 10) {
            val avgVeError = simulationResults.filter { abs(it.kfpbrkCorrectionFactor - 1.0) > 0.01 }
                .map { (it.kfpbrkCorrectionFactor - 1.0) * 100 }.average()
            recs.add(
                "VE: VE model mismatch in ${String.format(java.util.Locale.ROOT, "%.0f", vePct)}% of WOT samples. " +
                    "KFPBRK is off by avg ${String.format(java.util.Locale.ROOT, "%+.1f", avgVeError)}%. " +
                    "Apply suggested KFPBRK corrections so the ECU correctly converts pressure to load."
            )
        }

        if (pssolPct > 10) {
            val validErrors = simulationResults
                .map { it.pssolError }
                .filter { it.isFinite() && abs(it) > 10 }
            val avgPssolError = if (validErrors.isNotEmpty()) validErrors.average() else 0.0
            recs.add(
                "ERROR: PLSOL model predicts wrong pressure in ${String.format(java.util.Locale.ROOT, "%.0f", pssolPct)}% of WOT samples. " +
                    "Simulated pssol deviates from logged pssol by avg ${String.format(java.util.Locale.ROOT, "%+.0f", avgPssolError)} mbar. " +
                    "Check KFURL value (currently ${String.format(java.util.Locale.ROOT, "%.4f", kfurl)}) — it may not match your engine's VE."
            )
        }

        if (recs.isEmpty() && okPct > 80) {
            recs.add(
                "OK: Signal chain is healthy: ${String.format(java.util.Locale.ROOT, "%.0f", okPct)}% of WOT samples are on-target. " +
                    "LDRXN=${ldrxnTarget.format()}% is being achieved."
            )
        }

        return ChainDiagnosis(
            torqueCappedPercent = torquePct,
            pssolErrorPercent = pssolPct,
            boostShortfallPercent = boostPct,
            veMismatchPercent = vePct,
            onTargetPercent = okPct,
            dominantError = dominant,
            avgTotalLoadDeficit = avgDeficit,
            recommendations = recs
        )
    }

    /** MED17 torque check: rlsol is below 95 % of the target at 3500 rpm or above, and no lower limit explains it. */
    fun isMed17TorqueCapped(entry: WotLogEntry, ldrxnTarget: Double): Boolean =
        entry.rpm >= Me7Simulator.TORQUE_RAMP_RPM_THRESHOLD && entry.lowerLimit == null &&
            entry.targetLoad(ldrxnTarget)?.let { entry.requestedLoad < it * Me7Simulator.TORQUE_CAP_THRESHOLD } == true

    /** MED17 boost check: the measured pressure is further than [toleranceMbar] from pvds_w, either way. */
    fun isMed17BoostOff(entry: WotLogEntry, toleranceMbar: Double): Boolean =
        abs(entry.requestedMap - entry.actualMap) > toleranceMbar

    /**
     * MED17-specific chain diagnosis. Unlike [buildChainDiagnosis] which uses mutually
     * exclusive SimulationResult.dominantError counts, this computes percentages
     * independently from the raw WOT entries. Torque-cap and boost-shortfall conditions
     * can overlap (an entry can be both capped AND short on boost).
     *
     * MED17 always reports pssolErrorPercent = 0 and veMismatchPercent = 0 because
     * MED17 uses adaptive fupsrl_w / pbrints_w, not static KFPBRK / KFURL.
     */
    fun buildMed17ChainDiagnosis(
        wotEntries: List<WotLogEntry>,
        ldrxnTarget: Double,
        toleranceMbar: Double,
        kfldrlSuggested: Boolean = true
    ): ChainDiagnosis {
        val med17InfoRec = "INFO: MED17 mode — PSSOL and VE model diagnostics are skipped. " +
            "MED17 uses adaptive fupsrl_w/pbrints_w, not static KFPBRK/KFURL."

        if (wotEntries.isEmpty()) return ChainDiagnosis(
            recommendations = listOf(med17InfoRec)
        )

        val total = wotEntries.size.toDouble()

        val torqueCapped = wotEntries.count { isMed17TorqueCapped(it, ldrxnTarget) }
        val boostShort = wotEntries.count { isMed17BoostOff(it, toleranceMbar) }

        val torquePct = torqueCapped / total * 100
        val boostPct = boostShort / total * 100
        val okPct = maxOf(100.0 - torquePct - boostPct, 0.0)

        val dominant = when {
            torquePct > boostPct && torquePct > 20 -> Me7Simulator.ErrorSource.TORQUE_CAPPED
            boostPct > torquePct && boostPct > 10 -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
            torquePct > 20 -> Me7Simulator.ErrorSource.TORQUE_CAPPED
            boostPct > 10 -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
            else -> Me7Simulator.ErrorSource.ON_TARGET
        }

        val avgDeficit = wotEntries.mapNotNull { it.targetLoad(ldrxnTarget)?.minus(it.actualLoad) }
            .ifEmpty { listOf(0.0) }.average()

        val recs = mutableListOf<String>()

        val lowRpmBelowLdrxn = wotEntries.count {
            it.rpm < 3500.0 && it.targetLoad(ldrxnTarget)?.let { t -> it.requestedLoad < t * 0.95 } == true
        }

        if (torquePct > 20) {
            val torqueLimitedEntries = wotEntries.filter { isMed17TorqueCapped(it, ldrxnTarget) }
            val avgHeadroom = if (torqueLimitedEntries.isNotEmpty()) {
                torqueLimitedEntries.mapNotNull { it.targetLoad(ldrxnTarget)?.minus(it.requestedLoad) }.average()
            } else 0.0

            // H1: KFLDHBN vs KFMIOP differentiation
            // FR: rlmax_w = min(rlmxko_w, ldrlts_w, ldrlms_w)
            // When pvdxs_w (max allowed pressure) ≈ pvds_w (requested pressure), the
            // boost ceiling (KFLDHBN/BGRLMXS) is limiting, not the torque structure.
            val ceilingLimitedEntries = torqueLimitedEntries.filter { it.boostCeilingLimiting }
            val ceilingPct = if (torqueLimitedEntries.isNotEmpty()) {
                ceilingLimitedEntries.size.toDouble() / torqueLimitedEntries.size * 100
            } else 0.0

            if (ceilingPct > 50) {
                recs.add(
                    "WARNING: Boost ceiling (BGRLMXS/KFLDHBN) is limiting load in ${String.format(java.util.Locale.ROOT, "%.0f", torquePct)}% " +
                        "of WOT samples. pvdxs_w (max allowed pressure) matches pvds_w in ${String.format(java.util.Locale.ROOT, "%.0f", ceilingPct)}% " +
                        "of torque-limited entries. The load cap is NOT from KFMIOP/KFMIRL — it is the " +
                        "pressure ratio ceiling (BGRLMXS on MED17, KFLDHBN on ME7). " +
                        "Increase the pressure limit or check turbo protection settings."
                )
            } else {
                recs.add(
                    "WARNING: Torque structure is capping load in ${String.format(java.util.Locale.ROOT, "%.0f", torquePct)}% of WOT samples (above 3500 RPM). " +
                        "rlsol averages ${String.format(java.util.Locale.ROOT, "%.1f", avgHeadroom)}% below LDRXN (${ldrxnTarget.format()}%). " +
                        "Increase KFMIOP/KFMIRL ranges to support the target load."
                )
            }
        }

        if (lowRpmBelowLdrxn > 0) {
            val lowRpmPct = lowRpmBelowLdrxn / total * 100
            recs.add(
                "INFO: ${lowRpmBelowLdrxn} samples (${String.format(java.util.Locale.ROOT, "%.0f", lowRpmPct)}%) are below 3500 RPM where " +
                    "rlsol < LDRXN is expected (KFMIOP torque ramp limits load at low RPM). " +
                    "This is normal ECU behavior, not a calibration issue."
            )
        }

        if (boostPct > 10) {
            val boostErrors = wotEntries
                .filter { abs(it.requestedMap - it.actualMap) > toleranceMbar }
                .map { maxOf(it.requestedMap - it.actualMap, 0.0) }
            val avgBoostError = if (boostErrors.isNotEmpty()) boostErrors.average() else 0.0
            recs.add(
                "BOOST: Boost shortfall in ${String.format(java.util.Locale.ROOT, "%.0f", boostPct)}% of WOT samples. " +
                    "Actual pressure falls short of pvds_w by avg ${String.format(java.util.Locale.ROOT, "%.0f", avgBoostError)} mbar. " +
                    boostShortfallAdvice(kfldrlSuggested)
            )
        }

        if (recs.isEmpty() && okPct > 80) {
            recs.add(
                "OK: Signal chain is healthy: ${String.format(java.util.Locale.ROOT, "%.0f", okPct)}% of WOT samples are on-target. " +
                    "LDRXN=${ldrxnTarget.format()}% is being achieved."
            )
        }

        recs.add(med17InfoRec)

        return ChainDiagnosis(
            torqueCappedPercent = torquePct,
            pssolErrorPercent = 0.0,
            boostShortfallPercent = boostPct,
            veMismatchPercent = 0.0,
            onTargetPercent = okPct,
            dominantError = dominant,
            avgTotalLoadDeficit = avgDeficit,
            recommendations = recs
        )
    }


    // ── Data-mining-driven diagnostics ─────────────────────────────────

    /**
     * Empirical finding: Only 37% of logs achieve <50 mbar boost error.
     * Typical convergence requires 3–5 KFLDRL iterations.
     * Warn the user when persistent error suggests more iterations are needed.
     */
    fun buildConvergenceGuidance(
        wotEntries: List<WotLogEntry>,
        suggestedMaps: SuggestedMaps
    ): List<String> {
        if (wotEntries.isEmpty()) return emptyList()
        val warnings = mutableListOf<String>()

        val boostErrors = wotEntries.map { abs(it.requestedMap - it.actualMap) }
        val avgError = boostErrors.average()
        val trackingPct = wotEntries.count { it.isTracking(50.0) }.toDouble() / wotEntries.size * 100

        if (avgError > 100 && suggestedMaps.kfldrl != null) {
            warnings.add(
                "INFO: Convergence Guidance: Average boost error is ${String.format(java.util.Locale.ROOT, "%.0f", avgError)} mbar. " +
                    "Empirical data shows 3–5 KFLDRL iterations are typical to reach <50 mbar error, " +
                    "with each iteration reducing error by ~40 mbar on average. " +
                    "Only ${String.format(java.util.Locale.ROOT, "%.0f", trackingPct)}% of WOT samples are on-target (tracking)."
            )
        }

        // Warn when KFLDRL is suggested but KFLDIMX is not changing
        if (suggestedMaps.kfldrl != null && suggestedMaps.kfldimx != null) {
            val imxMaxDelta = suggestedMaps.kfldimx!!.let { delta ->
                delta.suggested.zAxis.zip(delta.current.zAxis).maxOfOrNull { (sRow, oRow) ->
                    sRow.zip(oRow).maxOfOrNull { abs(it.first - it.second) } ?: 0.0
                } ?: 0.0
            }
            if (imxMaxDelta < 1.0) {
                warnings.add(
                    "INFO: KFLDIMX Reminder: KFLDRL is changing but KFLDIMX shows minimal delta. " +
                        "Empirical data shows 62% of tuners neglect KFLDIMX when adjusting KFLDRL. " +
                        "KFLDIMX (I-limiter) must follow KFLDRL for stable steady-state boost."
                )
            }
        }

        return warnings
    }

    /**
     * Empirical finding: 3rd gear is 85%+ of WOT data; 2nd/4th have ~70% more boost error.
     * Warn when log data is gear-biased or has insufficient gear coverage.
     */
    fun buildGearCoverageWarnings(wotEntries: List<WotLogEntry>): List<String> {
        val gearEntries = wotEntries.filter { it.gear != null && it.gear in 1..6 }
        if (gearEntries.size < 20) return emptyList()

        val warnings = mutableListOf<String>()
        val gearCounts = gearEntries.groupBy { it.gear!! }
        val uniqueGears = gearCounts.keys
        val dominantGear = gearCounts.maxByOrNull { it.value.size }

        if (uniqueGears.size < 2) {
            warnings.add(
                "INFO: Gear Coverage: All ${gearEntries.size} WOT samples are in gear ${uniqueGears.first()}. " +
                    "Boost behavior varies significantly by gear — consider logging in at least 2 gears " +
                    "(3rd + 4th recommended) for better boost control calibration across the RPM range."
            )
        } else if (dominantGear != null) {
            val dominantPct = dominantGear.value.size.toDouble() / gearEntries.size * 100
            if (dominantPct > 90) {
                val gearList = gearCounts.entries.sortedByDescending { it.value.size }
                    .joinToString(", ") { "G${it.key}=${it.value.size}" }
                warnings.add(
                    "INFO: Gear Bias: ${String.format(java.util.Locale.ROOT, "%.0f", dominantPct)}% of WOT samples are in gear ${dominantGear.key} ($gearList). " +
                        "Boost error tends to be higher in underrepresented gears due to different load profiles."
                )
            }
        }

        return warnings
    }

    /**
     * Check fupsrls_w (live VE correction factor) for convergence.
     * High variance indicates the adaptive VE model hasn't settled, making
     * all pressure→load conversions unreliable.
     */
    fun checkFupsrlsConvergence(fupsrlsValues: List<Double>?): List<String> {
        val valid = fupsrlsValues?.filter { it.isFinite() }.orEmpty()
        if (valid.isEmpty()) return emptyList()

        val mean = valid.average()
        if (mean == 0.0) return emptyList()

        val variance = valid.map { (it - mean) * (it - mean) }.average()
        val stddev = kotlin.math.sqrt(variance)
        val cv = stddev / kotlin.math.abs(mean)

        val warnings = mutableListOf<String>()
        if (cv > 0.05) {
            warnings.add("WARNING: VE adaptation (fupsrls_w) shows high variance — may not have converged. " +
                "Mean: ${String.format(java.util.Locale.ROOT, "%.3f", mean)}, range: ${String.format(java.util.Locale.ROOT, "%.3f", valid.min())}–${String.format(java.util.Locale.ROOT, "%.3f", valid.max())}, " +
                "CV: ${String.format(java.util.Locale.ROOT, "%.1f", cv * 100)}%. Allow more adaptation drives before tuning.")
        }
        return warnings
    }

    // ── Physics-based boost diagnostics ────────────────────────────────

    /**
     * Detect high-RPM overboost: when actual boost consistently exceeds requested at
     * high RPM, the turbos are outrunning the wastegate. The PID is commanding the
     * wastegate open but the turbo's exhaust energy at high RPM produces more boost
     * than the wastegate can bleed off.
     *
     * This is a universal turbo physics issue (not vehicle-specific) caused by the
     * exponential relationship between exhaust enthalpy and RPM.
     *
     * FR reference (me7-raw.txt): KFDLULS — Delta pressure for overboost protection.
     */
    fun buildHighRpmOverboostWarnings(wotEntries: List<WotLogEntry>): List<String> {
        if (wotEntries.size < 20) return emptyList()

        val maxRpm = wotEntries.maxOf { it.rpm }
        val highRpmThreshold = maxRpm * 0.8

        val highRpmEntries = wotEntries.filter { it.rpm >= highRpmThreshold }
        if (highRpmEntries.size < 10) return emptyList()

        // Overboost = actual > requested (negative error in our convention: requested - actual)
        val overboostEntries = highRpmEntries.filter { it.actualMap > it.requestedMap + 30 }
        val overboostPct = overboostEntries.size.toDouble() / highRpmEntries.size * 100

        if (overboostPct < 30) return emptyList()

        val avgOverboost = overboostEntries.map { it.actualMap - it.requestedMap }.average()
        val avgWgdc = overboostEntries.map { it.wgdc }.average()

        val warnings = mutableListOf<String>()

        // Check if error is getting worse with RPM (trending)
        val rpmBins = highRpmEntries.groupBy { (it.rpm / 200).toInt() * 200 }
            .filter { it.value.size >= 3 }
            .toSortedMap()

        val binErrors = rpmBins.map { (rpm, entries) ->
            rpm.toDouble() to entries.map { it.actualMap - it.requestedMap }.average()
        }

        val isTrending = binErrors.size >= 3 &&
            binErrors.last().second > binErrors.first().second + 50

        if (isTrending) {
            warnings.add(
                "WARNING: High-RPM Overboost: ${String.format(java.util.Locale.ROOT, "%.0f", overboostPct)}% of samples above " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", highRpmThreshold)} RPM show overboosting by avg " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", avgOverboost)} mbar (avg WGDC: ${String.format(java.util.Locale.ROOT, "%.0f", avgWgdc)}%). " +
                    "Error increases with RPM — turbos may be outrunning the wastegate. " +
                    "Consider tapering LDRXN above ${String.format(java.util.Locale.ROOT, "%.0f", highRpmThreshold)} RPM or " +
                    "reviewing KFLDRL high-RPM columns to reduce base duty cycle."
            )
        } else {
            warnings.add(
                "INFO: High-RPM Overboost: ${String.format(java.util.Locale.ROOT, "%.0f", overboostPct)}% of samples above " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", highRpmThreshold)} RPM show overboosting by avg " +
                    "${String.format(java.util.Locale.ROOT, "%.0f", avgOverboost)} mbar. " +
                    "Review KFLDRL high-RPM columns and KFDLULS overboost protection threshold."
            )
        }

        return warnings
    }

    /**
     * Detect VVT cam changeover notch: a narrow RPM band where boost error abruptly
     * changes sign, caused by KFPBRK/KFNW cam position changes altering the
     * combustion chamber pressure correction factor.
     *
     * FR reference (me7-raw.txt): "KFPBRK — Correction factor for combustion chamber
     * pressure", "KFNW — cam changeover RPM". The cam changeover modifies the
     * pressure→load conversion, causing a transient mismatch in the PID's boost
     * request that appears as a notch in the boost curve.
     *
     * This is universal to any ME7 ECU with variable valve timing.
     */
    fun buildCamChangoverWarnings(wotEntries: List<WotLogEntry>, isMed17: Boolean = false): List<String> {
        if (wotEntries.size < 30) return emptyList()

        // Group by 200 RPM bins and compute mean signed boost error per bin
        val rpmBins = wotEntries
            .filter { it.rpm in 2000.0..5500.0 }
            .groupBy { (it.rpm / 200).toInt() * 200 }
            .filter { it.value.size >= 5 }
            .toSortedMap()

        if (rpmBins.size < 5) return emptyList()

        val binErrors = rpmBins.map { (rpm, entries) ->
            rpm to entries.map { it.requestedMap - it.actualMap }.average()
        }

        // Look for sign changes with large magnitude swing in a narrow RPM range
        val warnings = mutableListOf<String>()

        for (i in 1 until binErrors.size - 1) {
            val prev = binErrors[i - 1]
            val curr = binErrors[i]
            val next = binErrors[i + 1]

            // Notch: error dips negative (overboost) then recovers, or spikes positive then recovers
            val signChange = (prev.second > 0 && curr.second < -30 && next.second > -20) ||
                (prev.second < 0 && curr.second > 30 && next.second < 20)
            val magnitudeSwing = abs(curr.second - prev.second) > 60

            if (signChange && magnitudeSwing) {
                val notchRpm = curr.first
                warnings.add(
                    if (isMed17) {
                        "INFO: VVT Cam Changeover Notch: Boost error sign flip at ~${notchRpm} RPM " +
                            "(${String.format(java.util.Locale.ROOT, "%+.0f", prev.second)} → ${String.format(java.util.Locale.ROOT, "%+.0f", curr.second)} → " +
                            "${String.format(java.util.Locale.ROOT, "%+.0f", next.second)} mbar). " +
                            "Cam phasing transition alters volumetric efficiency (fupsrls_w). " +
                            "Review VVT cam changeover and KFLDRL/KFLDIMX around ${notchRpm} RPM."
                    } else {
                        "INFO: VVT Cam Changeover Notch: Boost error sign flip at ~${notchRpm} RPM " +
                            "(${String.format(java.util.Locale.ROOT, "%+.0f", prev.second)} → ${String.format(java.util.Locale.ROOT, "%+.0f", curr.second)} → " +
                            "${String.format(java.util.Locale.ROOT, "%+.0f", next.second)} mbar). " +
                            "This is likely caused by the KFPBRK/KFNW cam position change altering the " +
                            "pressure→load conversion. Consider moving the cam changeover RPM (KFNW/KFNWWL) " +
                            "above this region, or using KFLDHBN to limit boost request instead of LDRXN."
                    }
                )
                break
            }
        }

        return warnings
    }
}
