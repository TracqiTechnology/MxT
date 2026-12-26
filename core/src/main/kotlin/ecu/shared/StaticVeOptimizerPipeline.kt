package ecu.shared

import data.model.EcuPlatform
import domain.model.optimizer.IterativeConvergence
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.optimizer.OptimizerCalculator.OptimizerResult
import domain.model.optimizer.PidGainOptimizer
import domain.model.optimizer.PullSegmenter
import domain.model.optimizer.SignalChain
import domain.model.optimizer.SuggestedMaps
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.Me7Simulator
import domain.model.simulator.MechanicalLimitDetector
import domain.model.simulator.PidSimulator
import domain.model.simulator.SafetyModeDetector
import domain.model.simulator.ThrottleBodyChecker
import domain.model.simulator.TransientDetector
import ecu.api.EcuOptimizerAdapter
import ecu.registry.EcuModules
import java.util.Locale

/**
 * Reusable static-VE optimizer pipeline (`TORQUE -> PLSOL -> BOOST -> VE` with `KFURL`/`KFPBRK`,
 * MAF mechanical limits, iterative convergence, and PID optimization) shared by `:ecu-me7`
 * and `:ecu-med9` with platform-specific [pidPlatform].
 */
open class StaticVeOptimizerPipeline(
    private val pidPlatform: EcuPlatform = EcuPlatform.ME7
) : EcuOptimizerAdapter {

    override val supported: Boolean = true
    override val hasStaticVeTab: Boolean = true
    override val checkedLinks: List<SignalChain.LinkId> = listOf(
        SignalChain.LinkId.TORQUE,
        SignalChain.LinkId.PLSOL,
        SignalChain.LinkId.BOOST,
        SignalChain.LinkId.VE
    )

    override fun analyze(request: EcuOptimizerAdapter.AnalysisRequest): OptimizerResult {
        val values = request.values
        val kfldrlMap = request.kfldrlMap
        val kfldimxMap = request.kfldimxMap
        val kfpbrkMap = request.kfpbrkMap
        val physics = EcuModules.forPlatform(pidPlatform).physics
        val kfmiopMap = request.kfmiopMap?.let { physics.normalizeKfmiop(it, request.kfmiopDefinition) }
        val kfmirlMap = request.kfmirlMap?.let { physics.normalizeKfmirl(it, request.kfmirlDefinition) }
        val ldrxnTarget = request.ldrxnTarget
        val toleranceMbar = request.toleranceMbar
        val minThrottleAngle = request.minThrottleAngle
        val kfldimxOverheadPercent = request.kfldimxOverheadPercent
        val kfurl = request.kfurl
        val kfurlMap = request.kfurlMap
        val logSummaries = request.logSummaries
        val kfldrq0Map = request.kfldrq0Map
        val kfldrq1Map = request.kfldrq1Map
        val kfldrq2Map = request.kfldrq2Map
        val ldrq0dy = request.ldrq0dy
        val kfmiopMaxEncodable = request.kfmiopMaxEncodable
        val invertThroughKfldrl = request.invertThroughKfldrl
        val boostControlMode = request.boostControlMode

        val filteredData = OptimizerCalculator.filterWotEntriesWithOptionalData(values, minThrottleAngle)
        val wotEntries = filteredData.wotEntries

        // ── Boost Control Strategy Detection ─────────────────────
        val detectedMode = OptimizerCalculator.detectBoostControlMode(kfldimxMap, kfldrlMap)
        val effectiveMode = OptimizerCalculator.resolveBoostControlMode(boostControlMode, kfldimxMap, kfldrlMap)
        val isFeedForwardMode = effectiveMode == BoostControlMode.FEED_FORWARD_PRECONTROL

        val kfldrlRefusal = if (!isFeedForwardMode && kfldrlMap != null) OptimizerCalculator.KFLDRL_DUTY_AXIS_REFUSAL else null
        val activeKfldrlForSim = kfldrlMap?.takeIf { isFeedForwardMode }

        val calibration = Me7Simulator.CalibrationSet(
            kfpbrk = kfpbrkMap,
            kfldrl = activeKfldrlForSim,
            kfldimx = kfldimxMap,
            kfurl = kfurl,
            kfurlMap = kfurlMap,
            ldrxn = ldrxnTarget
        )

        val simulationResults = Me7Simulator.simulateAll(wotEntries, calibration)

        // ── Mechanical limit detection ───────────────────────────
        val mechanicalLimits = MechanicalLimitDetector.detect(
            wotEntries = wotEntries,
            mafValues = filteredData.mafValues,
            injectorOnTimes = filteredData.injectorOnTimes,
            rpms = filteredData.wotRpms,
            mafVoltages = filteredData.mafVoltages
        )

        // ── MapDelta-based suggestions ──────────────────────────
        val feedForward = if (isFeedForwardMode && kfldrlMap != null && kfldimxMap != null) {
            OptimizerCalculator.suggestKfldrlFeedForwardDelta(wotEntries, kfldrlMap, kfldimxMap, toleranceMbar)
        } else null
        // A demand over 100 % duty is refused whole: nothing of it is proposed.
        val kfldrlDelta = feedForward?.takeIf { it.refusal == null }

        val zeroWgdcBlocked = !isFeedForwardMode && OptimizerCalculator.isZeroWgdcCondition(wotEntries)
        val kfldimxNote = when {
            isFeedForwardMode && kfldimxMap != null -> OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE
            zeroWgdcBlocked && kfldimxMap != null -> OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE
            else -> null
        }

        val kfldimxDelta = if (!isFeedForwardMode && !zeroWgdcBlocked && kfldimxMap != null) {
            OptimizerCalculator.suggestKfldimxDelta(
                wotEntries, kfldrlDelta, kfldimxMap, kfldimxOverheadPercent,
                currentKfldrl = kfldrlMap,
                invertThroughKfldrl = invertThroughKfldrl
            )
        } else null

        val kfpbrkDelta = if (kfpbrkMap != null) {
            OptimizerCalculator.suggestKfpbrkDelta(wotEntries, kfpbrkMap, toleranceMbar, simulationResults = simulationResults)
        } else null

        val kfmiopSuggestion = if (kfmiopMap != null && simulationResults.any { it.torqueLimited }) {
            OptimizerCalculator.suggestKfmiopRows(simulationResults, kfmiopMap, ldrxnTarget, maxEncodable = kfmiopMaxEncodable)
        } else null
        val kfmiopDelta = kfmiopSuggestion?.delta

        val kfmirlDelta = if (kfmiopDelta != null && kfmirlMap != null) {
            OptimizerCalculator.suggestKfmirlDelta(kfmiopDelta.suggested, kfmirlMap)
        } else null

        val suggestedMaps = SuggestedMaps(
            kfldrl = kfldrlDelta,
            kfldimx = kfldimxDelta,
            kfpbrk = kfpbrkDelta,
            kfmiop = kfmiopDelta,
            kfmirl = kfmirlDelta
        )

        val pressureErrors = OptimizerCalculator.computePressureErrors(wotEntries)
        val loadErrors = OptimizerCalculator.computeLoadErrors(wotEntries)

        val interventionWarnings = OptimizerCalculator.checkInterventions(wotEntries, ldrxnTarget, isMed17 = false)
        val allWarnings = interventionWarnings + listOfNotNull(feedForward?.refusal?.let { "WARNING: $it" }) +
            mechanicalLimits.warnings + kfmiopSuggestion?.leftUnchanged.orEmpty()

        val simulatedPressureSeries = simulationResults.map { Pair(it.rpm, it.simulatedPssol) }
        val simulatedLoadSeries = simulationResults
            .filter { it.simulatedRlFromPressure > 0 }
            .map { Pair(it.rpm, it.simulatedRlFromPressure) }

        val chainDiagnosis = OptimizerCalculator.buildChainDiagnosis(simulationResults, ldrxnTarget, kfurl, kfldrlDelta != null)
        val perRpmAnalysis = OptimizerCalculator.buildPerRpmAnalysis(simulationResults, kfldrlMap?.yAxis)

        val prediction = if (wotEntries.isNotEmpty() && simulationResults.isNotEmpty()) {
            OptimizerCalculator.predictOutcome(wotEntries, simulationResults, suggestedMaps, calibration, kfurl)
        } else null

        val pulls = PullSegmenter.segmentPulls(wotEntries, ldrxnTarget = ldrxnTarget)
        val pullConsistency = PullSegmenter.checkConsistency(pulls)
        val safetyModes = SafetyModeDetector.detect(wotEntries)
        val transients = TransientDetector.detect(wotEntries, ldrxnTarget)
        val environmental = EnvironmentalCorrector.analyzeSummary(wotEntries)
        val throttleCheck = ThrottleBodyChecker.check(wotEntries, mechanicalLimits.turboMaxed)

        val kfurlSolverResult = if (wotEntries.size >= 10) KfurlSolver.solve(wotEntries) else null
        val kfprgSolverResult = if (wotEntries.size >= 10) {
            KfprgSolver.solve(
                wotEntries = wotEntries,
                kfurl = kfurlSolverResult?.optimalKfurl ?: kfurl,
                kfpbrkMap = kfpbrkMap
            )
        } else null

        val convergenceHistory = if (wotEntries.size >= 20 && (kfldrlMap != null || kfpbrkMap != null)) {
            IterativeConvergence.converge(
                wotEntries = wotEntries,
                initialCalibration = calibration,
                kfldrlMap = activeKfldrlForSim,
                kfldimxMap = if (isFeedForwardMode) null else kfldimxMap,
                kfldimxLookupMap = if (isFeedForwardMode) kfldimxMap else null,
                kfpbrkMap = kfpbrkMap,
                kfmiopMap = kfmiopMap,
                kfmirlMap = kfmirlMap,
                ldrxnTarget = ldrxnTarget,
                toleranceMbar = toleranceMbar,
                kfldimxOverheadPercent = kfldimxOverheadPercent
            )
        } else null

        val pullEntryLists = pulls.mapNotNull { p ->
            if (p.sampleCount >= 5) wotEntries.subList(p.startIdx, (p.endIdx + 1).coerceAtMost(wotEntries.size))
            else null
        }.ifEmpty { if (wotEntries.size >= 5) listOf(wotEntries) else emptyList() }
        val pidOptimization = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            PidGainOptimizer.optimize(
                pulls = pullEntryLists,
                kfldrq0 = kfldrq0Map,
                kfldrq1 = kfldrq1Map,
                kfldrq2 = kfldrq2Map,
                kfldrl = kfldrlMap,
                kfldimx = kfldimxMap,
                platform = pidPlatform,
                toleranceMbar = toleranceMbar,
                maxEncodableQ0 = request.kfldrq0MaxEncodable,
                maxEncodableQ1 = request.kfldrq1MaxEncodable,
                maxEncodableQ2 = request.kfldrq2MaxEncodable
            )
        } else null
        val pidSimulation = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            val bestPull = pulls.filter { it.quality == PullSegmenter.PullQuality.GOOD }
                .maxByOrNull { it.sampleCount }
                ?: pulls.maxByOrNull { it.sampleCount }

            if (bestPull != null && bestPull.sampleCount >= 10) {
                val pullEntries = wotEntries.subList(
                    bestPull.startIdx,
                    (bestPull.endIdx + 1).coerceAtMost(wotEntries.size)
                )
                PidSimulator.simulate(
                    pullEntries = pullEntries,
                    kfldrq0 = kfldrq0Map,
                    kfldrq1 = kfldrq1Map,
                    kfldrq2 = kfldrq2Map,
                    kfldrl = kfldrlMap,
                    kfldimx = kfldimxMap,
                    ldrq0dy = ldrq0dy,
                    platform = pidPlatform
                )
            } else pidOptimization?.baselineSimulation
        } else null

        val v4Warnings = mutableListOf<String>()
        v4Warnings.addAll(safetyModes.warnings)
        v4Warnings.addAll(transients.warnings)
        v4Warnings.addAll(environmental.warnings)
        if (throttleCheck.restricted) {
            v4Warnings.add("WARNING: Throttle restriction: ${throttleCheck.detail}")
        }
        if (kfurlSolverResult != null && kfurlSolverResult.errorReductionPercent > 10) {
            v4Warnings.add(
                "INFO: KFURL solver suggests ${String.format(Locale.ROOT, "%.4f", kfurlSolverResult.optimalKfurl)} " +
                    "(current: $kfurl) — would reduce pssol RMSE by ${String.format(Locale.ROOT, "%.0f", kfurlSolverResult.errorReductionPercent)}%"
            )
        }
        if (kfurlSolverResult?.perRpmKfurl != null && kfurlSolverResult.perRpmKfurl.improvementPercent > 5) {
            val perRpm = kfurlSolverResult.perRpmKfurl
            val rpmRange = perRpm.rpmValues.joinToString(", ") {
                "${it.first.toInt()}>${String.format(Locale.ROOT, "%.4f", it.second)}"
            }
            v4Warnings.add(
                "INFO: RPM-dependent KFURL would improve pssol RMSE by additional " +
                    "${String.format(Locale.ROOT, "%.1f", perRpm.improvementPercent)}% vs scalar. " +
                    "Per-RPM values: $rpmRange (me7-raw.txt line 54368)"
            )
        }
        if (kfprgSolverResult != null && kfprgSolverResult.errorReductionPercent > 5) {
            v4Warnings.add(
                "INFO: KFPRG solver suggests ${String.format(Locale.ROOT, "%.1f", kfprgSolverResult.optimalKfprg)} hPa " +
                    "(default: 70.0) — would reduce VE model RMSE by ${String.format(Locale.ROOT, "%.0f", kfprgSolverResult.errorReductionPercent)}%"
            )
        }
        if (kfprgSolverResult?.perRpmKfprg != null && kfprgSolverResult.perRpmKfprg.improvementPercent > 5) {
            val perRpm = kfprgSolverResult.perRpmKfprg
            val rpmRange = perRpm.rpmValues.joinToString(", ") {
                "${it.first.toInt()}>${String.format(Locale.ROOT, "%.1f", it.second)}"
            }
            v4Warnings.add(
                "INFO: RPM-dependent KFPRG would improve VE model RMSE by additional " +
                    "${String.format(Locale.ROOT, "%.1f", perRpm.improvementPercent)}% vs scalar. " +
                    "Per-RPM values: $rpmRange hPa (me7-raw.txt line 54365)"
            )
        }
        if (convergenceHistory != null && convergenceHistory.diverged) {
            v4Warnings.add("WARNING: Iterative convergence diverged — corrections may be oscillating. Consider reducing LDRXN target.")
        }
        pullConsistency.forEach { (pullIdx, note) ->
            v4Warnings.add("INFO: Pull ${pullIdx + 1}: $note")
        }
        pidSimulation?.diagnosis?.recommendations?.forEach { rec ->
            v4Warnings.add("INFO: PID: $rec")
        }

        v4Warnings.addAll(OptimizerCalculator.buildConvergenceGuidance(wotEntries, suggestedMaps))
        v4Warnings.addAll(OptimizerCalculator.buildGearCoverageWarnings(wotEntries))
        v4Warnings.addAll(OptimizerCalculator.buildHighRpmOverboostWarnings(wotEntries))
        v4Warnings.addAll(OptimizerCalculator.buildCamChangoverWarnings(wotEntries, isMed17 = false))

        return OptimizerResult(
            suggestedKfldrl = kfldrlDelta?.suggested,
            suggestedKfldimx = kfldimxDelta?.suggested,
            kfpbrkMultipliers = kfpbrkDelta?.suggested,
            pressureErrors = pressureErrors,
            loadErrors = loadErrors,
            warnings = allWarnings + v4Warnings,
            wotEntries = wotEntries,
            simulationResults = simulationResults,
            mechanicalLimits = mechanicalLimits,
            simulatedPressureSeries = simulatedPressureSeries,
            simulatedLoadSeries = simulatedLoadSeries,
            chainDiagnosis = chainDiagnosis,
            suggestedMaps = suggestedMaps,
            perRpmAnalysis = perRpmAnalysis,
            prediction = prediction,
            logSummaries = logSummaries,
            pulls = pulls,
            pullConsistency = pullConsistency,
            safetyModes = safetyModes,
            transients = transients,
            environmental = environmental,
            throttleCheck = throttleCheck,
            convergenceHistory = convergenceHistory,
            kfurlSolverResult = kfurlSolverResult,
            pidSimulation = pidSimulation,
            pidOptimization = pidOptimization,
            kfprgSolverResult = kfprgSolverResult,
            kfldrlRefusal = kfldrlRefusal,
            boostControlMode = effectiveMode,
            detectedBoostControlMode = detectedMode,
            kfldimxNote = kfldimxNote,
            ldrxnTarget = ldrxnTarget,
            toleranceMbar = toleranceMbar
        )
    }
}
