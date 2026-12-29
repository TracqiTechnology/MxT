package ecu.med17

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.ldrpid.IlimitMaps
import domain.model.ldrpid.IlimitTerms
import domain.model.optimizer.withFileTargets
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.model.optimizer.OptimizerCalculator.OptimizerResult
import domain.model.optimizer.SuggestedMaps
import domain.model.optimizer.PidGainOptimizer
import domain.model.optimizer.PullSegmenter
import domain.model.optimizer.SignalChain
import domain.model.plsol.Plsol
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.Me7Simulator
import domain.model.simulator.MechanicalLimitDetector
import domain.model.simulator.PidSimulator
import domain.model.simulator.SafetyModeDetector
import domain.model.simulator.ThrottleBodyChecker
import domain.model.simulator.TransientDetector
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuOptimizerAdapter
import ecu.shared.OptimizerBoostMaps
import java.util.Locale
import kotlin.math.abs

/**
 * Optimizer pipeline for Bosch MED17: 2-checked-link signal chain (`TORQUE`, `BOOST`) with
 * ECU-adapted PLSOL/VE steps, `fupsrls_w` convergence check, parallel `%/1000 hPa` PID gain
 * optimization, and unified DI/PFI/STFT/HPFP fueling health summary.
 */
object Med17OptimizerAdapter : EcuOptimizerAdapter {

    override val supported: Boolean = true
    override val hasStaticVeTab: Boolean = false
    override val checkedLinks: List<SignalChain.LinkId> = listOf(
        SignalChain.LinkId.TORQUE,
        SignalChain.LinkId.BOOST
    )

    /**
     * Simulate's line between MED17's two limits ([Med17SimulatorAdapter.computeTargetLoadCeiling]): torque holds a row
     * back only where the torque limit is below 96 % of KFRLXTSRN, or the file has no KFRLXTSRN.
     */
    override fun limitBelowTorque(calibration: EcuCalibrationSnapshot, rpm: Double, iatC: Double, gear: Int): String? {
        val temperature = calibration.kfrlxtsrnAt(rpm, iatC) ?: return null
        val torque = calibration.med17MaxTorquePctAt(rpm, gear)?.let { calibration.kfmirlAt(rpm, it) }
        return if (torque != null && torque < temperature * TORQUE_HOLDS_BACK_BELOW) null else "KFRLXTSRN"
    }

    private const val TORQUE_HOLDS_BACK_BELOW = 0.96

    override fun analyze(request: EcuOptimizerAdapter.AnalysisRequest): OptimizerResult {
        val values = request.values
        val kfldrlMap = request.kfldrlMap
        val kfldimxMap = request.kfldimxMap
        val kfmiopMap = request.kfmiopMap
        val kfmirlMap = request.kfmirlMap
        val toleranceMbar = request.toleranceMbar
        val minThrottleAngle = request.minThrottleAngle
        val kfldimxOverheadPercent = request.kfldimxOverheadPercent
        val logSummaries = request.logSummaries
        val kfldrq0Map = request.kfldrq0Map
        val kfldrq1Map = request.kfldrq1Map
        val kfldrq2Map = request.kfldrq2Map
        val fupsrlsValues = request.fupsrlsValues ?: request.rawMed17Values?.get(Med17LogFileContract.Header.FUPSRLS_HEADER)
        val kfmiopMaxEncodable = request.kfmiopMaxEncodable
        val invertThroughKfldrl = request.invertThroughKfldrl
        val boostControlMode = request.boostControlMode
        val rawMed17Values = request.rawMed17Values

        val filteredData = OptimizerCalculator.filterWotEntriesWithOptionalData(values, minThrottleAngle)
        val (wotEntries, ldrxnTarget) = withFileTargets(filteredData.wotEntries, request.ldrxnTarget, request.targetAt)

        // ── KFLDRL / KFLDIMX suggestions ────────────────────────────
        val detectedMode = OptimizerCalculator.detectBoostControlMode(kfldimxMap, kfldrlMap)
        val effectiveMode = OptimizerCalculator.resolveBoostControlMode(boostControlMode, kfldimxMap, kfldrlMap)
        val isFeedForwardMode = effectiveMode == BoostControlMode.FEED_FORWARD_PRECONTROL

        // KFLDRL and KFLDIMX are Boost Control's own proposal.
        val boost = OptimizerBoostMaps.of(request, effectiveMode, wotEntries)
        val kfldrlDelta = boost.kfldrl
        val kfldimxDelta = boost.kfldimx

        // ── MED17 native simulation rows (speed-density BGRLSOL psrs_w + KFLDRL/KFLDIMX) ────
        val rawRpm = rawMed17Values?.get(Med17LogFileContract.Header.RPM_COLUMN_HEADER)
            ?: values[Me7LogFileContract.Header.RPM_COLUMN_HEADER]
        val rawThrottle = rawMed17Values?.get(Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER)
            ?: values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
        val rawPbrints = rawMed17Values?.get(Med17LogFileContract.Header.PBRINTS_HEADER)
        val rawFups = fupsrlsValues
        val rawInj = rawMed17Values?.get(Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER)
        val wotIndices = if (rawThrottle != null) {
            val bound = if (rawRpm != null) minOf(rawRpm.size, rawThrottle.size) else rawThrottle.size
            (0 until bound).filter { rawThrottle[it].isFinite() && rawThrottle[it] >= minThrottleAngle }
        } else null
        val medianFups = (wotIndices?.mapNotNull { rawFups?.getOrNull(it) } ?: rawFups)
            ?.filter { it.isFinite() && it > 0.01 }?.sorted()
            ?.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }
        val medianPbrints = (wotIndices?.mapNotNull { rawPbrints?.getOrNull(it) } ?: rawPbrints)
            ?.filter { it.isFinite() && it >= 0.0 }?.sorted()
            ?.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] } ?: 0.0

        val syntheticSimResults = wotEntries.mapIndexed { idx, entry ->
            val rawIdx = wotIndices?.getOrNull(idx)
            val fups = (rawIdx?.let { rawFups?.getOrNull(it) }?.takeIf { it.isFinite() && it > 0.01 }) ?: medianFups
            val pbrints = (rawIdx?.let { rawPbrints?.getOrNull(it) }?.takeIf { it.isFinite() && it >= 0.0 }) ?: medianPbrints
            val simPsrs = if (fups != null) Plsol.psrs(entry.requestedLoad, fups, pbrints) else 0.0
            val simRl = if (fups != null) ((entry.actualMap - pbrints).coerceAtLeast(0.0) * fups).coerceAtLeast(0.0) else 0.0
            val predWgdc = if (kfldrlMap != null && kfldimxMap != null) {
                val relReq = entry.relativeRequestedMbar.coerceAtLeast(0.0)
                val imxDuty = kfldimxMap.lookup(relReq, entry.rpm).takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 0.0
                kfldrlMap.lookup(imxDuty, entry.rpm).takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: imxDuty
            } else 0.0
            val isCapped = OptimizerCalculator.isMed17TorqueCapped(entry, ldrxnTarget)
            val target = entry.targetLoad(ldrxnTarget)
            Me7Simulator.SimulationResult(
                rpm = entry.rpm,
                ldrxnTarget = target ?: Double.NaN,
                rlsol = entry.requestedLoad,
                torqueLimited = isCapped,
                torqueHeadroom = if (isCapped) target!! - entry.requestedLoad else 0.0,
                simulatedPssol = simPsrs,
                actualPssol = entry.requestedMap,
                pssolError = 0.0,
                simulatedPlsol = simPsrs,
                actualPvdks = entry.actualMap,
                boostError = maxOf(entry.requestedMap - entry.actualMap, 0.0),
                predictedWgdc = predWgdc,
                actualWgdc = entry.wgdc,
                kfldrlCorrection = 0.0,
                simulatedRlFromPressure = simRl,
                actualRl = entry.actualLoad,
                kfpbrkCorrectionFactor = 1.0,
                dominantError = when {
                    isCapped -> Me7Simulator.ErrorSource.TORQUE_CAPPED
                    OptimizerCalculator.isMed17BoostOff(entry, toleranceMbar) -> Me7Simulator.ErrorSource.BOOST_SHORTFALL
                    else -> Me7Simulator.ErrorSource.ON_TARGET
                },
                totalLoadDeficit = if (isCapped) target!! - entry.requestedLoad else 0.0
            )
        }

        val kfmiopSuggestion = if (kfmiopMap != null && syntheticSimResults.any { it.torqueLimited }) {
            OptimizerCalculator.suggestKfmiopRows(syntheticSimResults, kfmiopMap, ldrxnTarget, maxEncodable = kfmiopMaxEncodable,
                useRowTargets = request.targetAt != null)
        } else null
        val kfmiopDelta = kfmiopSuggestion?.delta

        val kfmirlDelta = if (kfmiopDelta != null && kfmirlMap != null) {
            OptimizerCalculator.suggestKfmirlDelta(kfmiopDelta.suggested, kfmirlMap)
        } else null

        val suggestedMaps = SuggestedMaps(
            kfldrl = kfldrlDelta,
            kfldimx = kfldimxDelta,
            kfpbrk = null,
            kfmiop = kfmiopDelta,
            kfmirl = kfmirlDelta
        )

        val pressureErrors = OptimizerCalculator.computePressureErrors(wotEntries)
        val loadErrors = OptimizerCalculator.computeLoadErrors(wotEntries)
        val chainDiagnosis = OptimizerCalculator.buildMed17ChainDiagnosis(wotEntries, ldrxnTarget, toleranceMbar, kfldrlDelta != null)
        val perRpmAnalysis = OptimizerCalculator.buildPerRpmAnalysis(syntheticSimResults, kfldrlMap?.yAxis)
        val interventionWarnings = OptimizerCalculator.checkInterventions(wotEntries, ldrxnTarget, isMed17 = true)

        val pulls = PullSegmenter.segmentPulls(wotEntries, ldrxnTarget = ldrxnTarget)
        val pullConsistency = PullSegmenter.checkConsistency(pulls)
        val safetyModes = SafetyModeDetector.detect(wotEntries)
        val transients = TransientDetector.detect(wotEntries, ldrxnTarget)
        val environmental = EnvironmentalCorrector.analyzeSummary(wotEntries)
        val wotInjectorOnTimes = filteredData.injectorOnTimes
            ?.takeIf { list -> list.any { it.isFinite() && it > 0.0 } }
            ?: if (rawInj != null && wotIndices != null && wotIndices.size == wotEntries.size && rawInj.size >= (wotIndices.lastOrNull()?.plus(1) ?: 0)) {
                wotIndices.map { rawInj[it] }.takeIf { list -> list.any { it.isFinite() && it > 0.0 } }
            } else null
        val mechanicalLimits = MechanicalLimitDetector.detect(
            wotEntries = wotEntries,
            mafValues = null,
            injectorOnTimes = wotInjectorOnTimes,
            rpms = wotEntries.map { it.rpm },
            mafVoltages = null
        )
        val throttleCheck = ThrottleBodyChecker.check(wotEntries, turboMaxed = mechanicalLimits.turboMaxed)

        val ilimitMaps = request.boost?.ilimitMaps ?: IlimitMaps.resolve(request.allTables)
        val ilimitChannels = request.boost?.ilimitChannels ?: Med17LogAdapter.ilimitChannelsFor(rawMed17Values)
        val pidWotEntries = if (kfldimxMap != null) {
            wotEntries.mapIndexed { idx, entry ->
                val rawIdx = wotIndices?.getOrNull(idx)
                val rawRelReq = IlimitTerms.kfldimxInputRequest(
                    cwldimxAboveZero = ilimitMaps.cwldimxAboveZero,
                    loggedRelativeRequest = entry.loggedRelativeRequest ?: Double.NaN,
                    requestedPressure = entry.requestedMap,
                    ambientPressure = entry.barometricPressure,
                    loggedBaseBoost = rawIdx?.let { ilimitChannels.baseBoostPressure.getOrNull(it) } ?: Double.NaN,
                )
                val relReq = if (rawRelReq.isFinite()) rawRelReq.coerceAtLeast(0.0) else Double.NaN
                val effectiveLimit = IlimitTerms.effectiveLimit(
                    row = IlimitTerms.RowInput(
                        rpm = entry.rpm,
                        relReqInMapUnits = relReq,
                        baroPhysicalHpa = entry.barometricPressure,
                        tansC = entry.loggedIntakeTemp ?: entry.intakeAirTemp,
                        coolantC = rawIdx?.let { ilimitChannels.coolantC.getOrNull(it) } ?: Double.NaN,
                        batteryVoltage = rawIdx?.let { ilimitChannels.batteryVoltage.getOrNull(it) } ?: Double.NaN,
                        loggedIlimitRef = rawIdx?.let { ilimitChannels.iLimitRef.getOrNull(it) } ?: Double.NaN,
                        loggedIlimitCorr = rawIdx?.let { ilimitChannels.iLimitCorr.getOrNull(it) } ?: Double.NaN,
                        loggedIlimit = rawIdx?.let { ilimitChannels.iLimit.getOrNull(it) } ?: Double.NaN,
                    ),
                    fileKfldimx = kfldimxMap,
                    maps = ilimitMaps,
                    fallbackRelReq = (entry.requestedMap - entry.barometricPressure).coerceAtLeast(0.0),
                )
                entry.copy(effectiveIlimitPct = effectiveLimit)
            }
        } else wotEntries
        val med17PullEntryLists = pulls.mapNotNull { p ->
            if (p.sampleCount >= 5) pidWotEntries.subList(p.startIdx, (p.endIdx + 1).coerceAtMost(pidWotEntries.size))
            else null
        }.ifEmpty { if (pidWotEntries.size >= 5) listOf(pidWotEntries) else emptyList() }
        val pidOptimization = if (kfldrq0Map != null || kfldrq1Map != null || kfldrq2Map != null) {
            PidGainOptimizer.optimize(
                pulls = med17PullEntryLists,
                kfldrq0 = kfldrq0Map,
                kfldrq1 = kfldrq1Map,
                kfldrq2 = kfldrq2Map,
                kfldrl = kfldrlMap,
                kfldimx = kfldimxMap,
                platform = EcuPlatform.MED17,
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
                    platform = EcuPlatform.MED17
                )
            } else pidOptimization?.baselineSimulation
        } else null

        val v4Warnings = mutableListOf<String>()
        v4Warnings.addAll(kfmiopSuggestion?.leftUnchanged.orEmpty())
        v4Warnings.addAll(boost.warnings)
        v4Warnings.addAll(mechanicalLimits.warnings)
        v4Warnings.addAll(safetyModes.warnings)
        v4Warnings.addAll(transients.warnings)
        v4Warnings.addAll(environmental.warnings)
        if (throttleCheck.restricted) {
            v4Warnings.add("WARNING: Throttle restriction: ${throttleCheck.detail}")
        }
        pullConsistency.forEach { (pullIdx, note) ->
            v4Warnings.add("INFO: Pull ${pullIdx + 1}: $note")
        }
        pidSimulation?.diagnosis?.recommendations?.forEach { rec ->
            v4Warnings.add("INFO: PID: $rec")
        }

        v4Warnings.addAll(OptimizerCalculator.checkFupsrlsConvergence(fupsrlsValues))

        if (pidSimulation != null && environmental.avgBaroPressure < 950.0) {
            val altitudeM = (1 - Math.pow(environmental.avgBaroPressure / 1013.25, 0.190284)) * 44330
            v4Warnings.add(
                "INFO: PID: High altitude (~${String.format(Locale.ROOT, "%.0f", altitudeM)}m, baro ${String.format(Locale.ROOT, "%.0f", environmental.avgBaroPressure)} mbar): " +
                    "PID gains may need altitude adjustment. Consider KFLDRQ0H/Q1H/Q2H if available in your ECU."
            )
        }

        v4Warnings.addAll(OptimizerCalculator.buildConvergenceGuidance(wotEntries, suggestedMaps))
        v4Warnings.addAll(OptimizerCalculator.buildGearCoverageWarnings(wotEntries))
        v4Warnings.addAll(OptimizerCalculator.buildHighRpmOverboostWarnings(wotEntries))
        v4Warnings.addAll(OptimizerCalculator.buildCamChangoverWarnings(wotEntries, isMed17 = true))

        val prediction = OptimizerCalculator.predictMed17Outcome(
            wotEntries, syntheticSimResults, suggestedMaps, ldrxnTarget, toleranceMbar
        )
        val (diHpfpCeilingMs, diHpfpPlatformLabel) = resolveDiHpfpCeiling(
            directInjectorFlowCcMin = request.directInjectorFlowCcMin,
            allTables = request.allTables
        )
        val med17FuelingHealth = OptimizerCalculator.summarizeMed17FuelingHealth(
            rawMed17Values = rawMed17Values,
            minThrottleAngle = minThrottleAngle,
            diHpfpCeilingMs = diHpfpCeilingMs,
            diHpfpPlatformLabel = diHpfpPlatformLabel
        )

        return OptimizerResult(
            suggestedKfldrl = kfldrlDelta?.suggested,
            suggestedKfldimx = kfldimxDelta?.suggested,
            kfpbrkMultipliers = null,
            pressureErrors = pressureErrors,
            loadErrors = loadErrors,
            warnings = interventionWarnings + v4Warnings + med17FuelingHealth?.alerts.orEmpty(),
            wotEntries = wotEntries,
            simulationResults = syntheticSimResults,
            mechanicalLimits = mechanicalLimits,
            simulatedPressureSeries = emptyList(),
            simulatedLoadSeries = emptyList(),
            chainDiagnosis = chainDiagnosis,
            suggestedMaps = suggestedMaps,
            kfmiopKeptRpm = kfmiopSuggestion?.keptRpm.orEmpty(),
            perRpmAnalysis = perRpmAnalysis,
            prediction = prediction,
            logSummaries = logSummaries,
            pulls = pulls,
            pullConsistency = pullConsistency,
            safetyModes = safetyModes,
            transients = transients,
            environmental = environmental,
            throttleCheck = throttleCheck,
            convergenceHistory = null,
            kfurlSolverResult = null,
            pidSimulation = pidSimulation,
            pidOptimization = pidOptimization,
            med17FuelingHealth = med17FuelingHealth,
            kfprgSolverResult = null,
            kfldrlRefusal = boost.kfldrlNote.takeUnless { isFeedForwardMode },
            boostControlMode = effectiveMode,
            detectedBoostControlMode = detectedMode,
            kfldimxNote = boost.kfldimxNote,
            ldrxnTarget = ldrxnTarget,
            toleranceMbar = toleranceMbar
        )
    }

    /**
     * Resolves the platform-appropriate HPFP direct-injector on-time ceiling (ms) for MED17 2.5T TFSI:
     * - DNWA (`404H` / `404L`, stock `1333 cc/min` GDI injectors / `GDI+-PFI` definitions): `5.0 ms`
     * - DAZA (`404E` / `404A` / `404G`, stock `1077 cc/min` GDI injectors): `6.0 ms`
     */
    internal fun resolveDiHpfpCeiling(
        directInjectorFlowCcMin: Double?,
        allTables: List<Pair<TableDefinition, Map3d>>
    ): Pair<Double, String> {
        val hasDnwaMainDefs = allTables.any { (def, _) ->
            (def.tableName.contains("Ignition GDI+-PFI", ignoreCase = true) &&
                def.tableName.contains("(MAIN)", ignoreCase = true)) ||
                def.tableName.contains("DNWA", ignoreCase = true)
        }
        val hasDazaMainDefs = !hasDnwaMainDefs && allTables.any { (def, _) ->
            def.tableName.contains("Ignition GDI ex cam control", ignoreCase = true) &&
                def.tableName.contains("(MAIN)", ignoreCase = true)
        }
        val krkateGdiScalar = allTables.firstOrNull { (def, _) ->
            def.tableDescription.trim().equals("KRKATE ms/%", ignoreCase = true) ||
                def.tableName.equals("Conv rel fuel mass rk into effective inj time te", ignoreCase = true)
        }?.second?.zAxis?.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() && it in 0.010..0.060 }

        // Definitive XDF engine-variant markers win over user-edited GDI flow rates so an upgraded-GDI
        // DAZA car keeps DAZA's 6.0 ms HPFP cam ceiling and a custom-flow DNWA car keeps DNWA's 5.0 ms ceiling.
        val isDnwa = when {
            hasDnwaMainDefs -> true
            hasDazaMainDefs -> false
            directInjectorFlowCcMin != null && directInjectorFlowCcMin >= 1250.0 -> true
            directInjectorFlowCcMin != null &&
                directInjectorFlowCcMin in 500.0..1200.0 &&
                abs(directInjectorFlowCcMin - 1077.0) > 5.0 -> false
            krkateGdiScalar != null && krkateGdiScalar < 0.029 -> true
            else -> false
        }
        return if (isDnwa) 5.0 to "DNWA" else 6.0 to "DAZA"
    }
}
