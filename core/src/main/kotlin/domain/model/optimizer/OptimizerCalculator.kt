package domain.model.optimizer

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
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

/**
 * Suggestion engine that analyzes WOT logs and recommends corrections to
 * all maps in the LDRXN → actual_load signal chain.
 *
 * Integrates the ME7 simulation engine to predict ECU behavior from
 * calibration maps and compare against actual log data.
 *
 * @see domain.model.simulator.Me7Simulator
 * @see documentation/TECHNICAL_BREAKDOWN.md
 */
object OptimizerCalculator {

    /** Conversion factor: 1 mbar = 0.0145038 PSI */
    private const val MBAR_TO_PSI = 0.0145038

    /** Proportional WGDC step (% per mbar of boost error) for off-target cells in feed-forward KFLDRL optimization. */
    private const val FEED_FORWARD_ERROR_GAIN_PCT_PER_MBAR = 0.04

    /** Maximum single-iteration WGDC adjustment (%) for off-target cells in feed-forward KFLDRL optimization. */
    private const val FEED_FORWARD_MAX_STEP_PCT = 25.0

    const val KFLDRL_DUTY_AXIS_REFUSAL =
        "No KFLDRL suggestion: its x axis is the controller duty ldtvr_w (%), not boost pressure. " +
            "The Funktionsrahmen calibrates KFLDRL from a controlled-duty dyno sweep (CWMDAPP, pvdkds " +
            "over ldtvm, 0 % to 95 %), which closed-loop WOT logs do not contain."

    const val KFLDIMX_FEED_FORWARD_NOTE =
        "Feed-Forward Pre-Control mode: KFLDIMX acts as the fixed requested-boost (plsolr_w) → " +
            "controller-duty (ldtvr_w) coordinate map and is kept unchanged. Boost corrections are written to KFLDRL."

    const val KFLDIMX_ZERO_WGDC_NOTE =
        "No KFLDIMX suggestion: logged WGDC stayed near 0% (zeroed KFLDRL or external boost control) — " +
            "overwriting KFLDIMX with 0% would disable PID I-term authority."

    /**
     * Strategy used by the Optimizer to tune ME7/MED17 boost control maps (KFLDRL & KFLDIMX).
     */
    enum class BoostControlMode {
        /**
         * Auto-detect from KFLDIMX structure:
         * - Uniform rows across RPM (NefMoto topic 12352 / repurposed pre-control) → [FEED_FORWARD_PRECONTROL]
         * - RPM-varying KFLDIMX (stock Bosch FR PID) → [BOSCH_LINEARIZED_PID]
         */
        AUTO,

        /**
         * Repurposed feed-forward pre-control (NefMoto topic 12352 / README Stage 3):
         * KFLDIMX maps requested boost (plsolr_w) → controller duty (ldtvr_w) uniformly across RPM,
         * and KFLDRL(nmot, ldtvr_w) is the 2D feed-forward WGDC table optimized from WOT logs.
         */
        FEED_FORWARD_PRECONTROL,

        /**
         * Stock Bosch Funktionsrahmen PID:
         * KFLDRL linearizes valve duty (ldtvr_w → ldtvm) from a controlled-duty sweep (LDRPID tab);
         * the Optimizer tunes KFLDIMX(nmot, plsolr_w) from steady-state tracking samples.
         */
        BOSCH_LINEARIZED_PID
    }

    /**
     * A row's target load as the file has it; [pct] is null where the file names none for the row. [lowerLimit] names
     * the map that allows the row less than its torque limit does: a row below such a target is not held back by torque.
     */
    data class FileTarget(val pct: Double?, val lowerLimit: String? = null)

    /** Single row of relevant WOT data extracted from a log. */
    data class WotLogEntry(
        val rpm: Double,
        val requestedLoad: Double,      // rlsol_w
        val actualLoad: Double,         // rl_w (or rl)
        val requestedMap: Double,       // pssol_w (mbar absolute)
        val actualMap: Double,          // pvdks_w (mbar absolute)
        val barometricPressure: Double, // pus_w (mbar)
        val wgdc: Double,               // ldtvm (%)
        val throttleAngle: Double,      // wdkba
        val intakeAirTemp: Double = 20.0,         // tans (°C), default standard conditions
        val maxRequestedPressure: Double? = null,  // pvdxs_w (mbar) — max allowed pressure from KFLDHBN/BGRLMXS
        val gear: Int? = null,                     // gangi — selected gear
        val loggedRelativeRequest: Double? = null, // plsolr_w (hPa), when the log has it
        /** The logged rl_w, which [actualLoad] is unless the log also has rl. The chain's headline averages it. */
        val engineLoadRlW: Double = actualLoad,
        /** The logged column [actualLoad] was read from: "rl" when the log has it, else "rl_w". */
        val actualLoadSource: String = "rl_w",
        /** Logged timestamp in seconds when present (used by PidSimulator for real dt integration). */
        val timestampSec: Double? = null,
        /** The logged tans (°C), null where the log has none and [intakeAirTemp] is the standard value. */
        val loggedIntakeTemp: Double? = null,
        /** This row's target read from the file; null where the analysis has one typed target for every row. */
        val fileTarget: FileTarget? = null,
        /** Controller-domain additive ECU I-limit offset (%) to subtract before solving KFLDIMX. */
        val ilimitOffsetPct: Double = 0.0,
        /** Effective controller-domain I-limit (%) on this row (`ldimx_w`, or `KFLDIMX + terms`); NaN falls back to `KFLDIMX`. */
        val effectiveIlimitPct: Double = Double.NaN
    ) {
        /** The load (%) this row should reach: the file's own where it was read, else [typed]. Null when the file names none. */
        fun targetLoad(typed: Double): Double? = if (fileTarget == null) typed else fileTarget.pct

        /** See [FileTarget.lowerLimit]. */
        val lowerLimit: String? get() = fileTarget?.lowerLimit

        /** plsolr_w, the relative boost setpoint (hPa): the logged value, else pssol_w - pus_w. */
        val relativeRequestedMbar: Double get() = loggedRelativeRequest ?: (requestedMap - barometricPressure)

        /** Actual relative boost pressure in PSI (above atmospheric). */
        val relativeBoostPsi: Double get() = (actualMap - barometricPressure) * MBAR_TO_PSI

        /** Whether boost is within tolerance of target (tracking, not spooling). */
        fun isTracking(toleranceMbar: Double = 50.0): Boolean =
            abs(requestedMap - actualMap) <= toleranceMbar

        /** Whether the boost ceiling (KFLDHBN/BGRLMXS) appears to be limiting. */
        val boostCeilingLimiting: Boolean get() {
            val maxP = maxRequestedPressure ?: return false
            return maxP > 0 && abs(requestedMap - maxP) < 20.0
        }
    }

    /** Complete result bundle from the optimizer. */
    /**
     * Unified MED17 WOT fueling, PFI split, ethanol/map-switch, and HPFP rail health summary
     * surfaced in the Optimizer Overview tab so tuners see boost + fueling + DI headroom in one pass.
     */
    data class Med17FuelingHealthSummary(
        val activeMapSwitch: Int?,
        val ethanolPercent: Double?,
        val maxDiOnTimeMs: Double?,
        /** Rows with a direct on-time past [diHpfpCeilingMs]. */
        val diOverSixMsCount: Int,
        val meanWotPfiSharePct: Double?,
        val meanWotStftPct: Double?,
        val meanWotLambdaError: Double?,
        val minHpfpBar: Double?,
        val hpfpDroopPct: Double?,
        val alerts: List<String>,
        val diHpfpCeilingMs: Double
    )

    fun summarizeMed17FuelingHealth(
        rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>?,
        minThrottleAngle: Double = 80.0,
        diHpfpCeilingMs: Double = 6.0,
        diHpfpPlatformLabel: String = if (diHpfpCeilingMs <= 5.2) "DNWA" else "DAZA"
    ): Med17FuelingHealthSummary? =
        OptimizerLogFilter.summarizeMed17FuelingHealth(
            rawMed17Values = rawMed17Values,
            minThrottleAngle = minThrottleAngle,
            diHpfpCeilingMs = diHpfpCeilingMs,
            diHpfpPlatformLabel = diHpfpPlatformLabel
        )

    data class OptimizerResult(
        val suggestedKfldrl: Map3d?,
        val suggestedKfldimx: Map3d?,
        val kfpbrkMultipliers: Map3d?,
        val pressureErrors: List<Pair<Double, Double>>,
        val loadErrors: List<Pair<Double, Double>>,
        val warnings: List<String>,
        val wotEntries: List<WotLogEntry>,
        // Simulation engine results
        val simulationResults: List<Me7Simulator.SimulationResult> = emptyList(),
        val mechanicalLimits: MechanicalLimitDetector.MechanicalLimits = MechanicalLimitDetector.MechanicalLimits(),
        val simulatedPressureSeries: List<Pair<Double, Double>> = emptyList(),
        val simulatedLoadSeries: List<Pair<Double, Double>> = emptyList(),
        // Chain diagnosis (v2)
        val chainDiagnosis: ChainDiagnosis = ChainDiagnosis(),
        // v3: Full auto-calibration output
        val suggestedMaps: SuggestedMaps = SuggestedMaps(),
        val perRpmAnalysis: Map<String, List<RpmBreakpointAnalysis>> = emptyMap(),
        val prediction: PredictionResult? = null,
        val logSummaries: List<LogSummary> = emptyList(),
        // v4: Advanced analysis
        val pulls: List<PullSegmenter.WotPull> = emptyList(),
        val pullConsistency: Map<Int, String> = emptyMap(),
        val safetyModes: SafetyModeDetector.SafetyModeResult? = null,
        val transients: TransientDetector.TransientResult? = null,
        val environmental: EnvironmentalCorrector.EnvironmentalSummary? = null,
        val throttleCheck: ThrottleBodyChecker.ThrottleCheckResult? = null,
        val convergenceHistory: IterativeConvergence.ConvergenceHistory? = null,
        val kfurlSolverResult: KfurlSolver.SolverResult? = null,
        val pidSimulation: PidSimulator.PidSimulationResult? = null,
        val pidOptimization: PidGainOptimizer.PidOptimizationResult? = null,
        /** MED17: unified fueling / DI on-time / PFI share / HPFP health summary from WOT logs. */
        val med17FuelingHealth: Med17FuelingHealthSummary? = null,
        // v6: KFPRG solver
        val kfprgSolverResult: KfprgSolver.SolverResult? = null,
        /** Why no KFLDRL is suggested, when the configured KFLDRL cannot be calibrated from these logs. */
        val kfldrlRefusal: String? = null,
        /** Effective boost control strategy used for this analysis ([BoostControlMode.FEED_FORWARD_PRECONTROL] or [BoostControlMode.BOSCH_LINEARIZED_PID]). */
        val boostControlMode: BoostControlMode = BoostControlMode.BOSCH_LINEARIZED_PID,
        /** Strategy auto-detected from the BIN's KFLDIMX structure. */
        val detectedBoostControlMode: BoostControlMode = BoostControlMode.BOSCH_LINEARIZED_PID,
        /** Informational note explaining why KFLDIMX was kept unchanged (e.g., Feed-Forward Pre-Control mode or 0% WGDC logs). */
        val kfldimxNote: String? = null,
        /** KFMIOP engine speeds left as the file has them, because the load asked cannot be stored. */
        val kfmiopKeptRpm: List<Double> = emptyList(),
        /** MED17: which measured pressure the logs' actual boost came from. */
        val boostChannel: String? = null,
        /** LDRXN the analysis judged the logs against (%). */
        val ldrxnTarget: Double = 191.0,
        /** MAP tolerance the analysis judged MED17 boost tracking by (mbar). */
        val toleranceMbar: Double = 30.0,
        /**
         * #317: the other definition of KFLDIMX's load axis whose scale this result was binned and is to be
         * written on, or null for KFLDIMX's own axis. A KFLDIMX write encodes through [scaledKfldimx] of this.
         */
        val kfldimxAxis: KfldimxAxisConflict? = null
    )

    // ── Helpers ────────────────────────────────────────────────────────

    data class FilteredLogData(
        val wotEntries: List<WotLogEntry>,
        val mafValues: List<Double>?,
        val injectorOnTimes: List<Double>?,
        val wotRpms: List<Double>?,
        val mafVoltages: List<Double>?
    )

    fun filterWotEntriesWithOptionalData(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): FilteredLogData =
        OptimizerLogFilter.filterWotEntriesWithOptionalData(values, minThrottleAngle)

    fun filterWotEntries(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): List<WotLogEntry> =
        OptimizerLogFilter.filterWotEntries(values, minThrottleAngle)

    fun detectBoostControlMode(kfldimxMap: Map3d?, kfldrlMap: Map3d?): BoostControlMode =
        OptimizerLogFilter.detectBoostControlMode(kfldimxMap, kfldrlMap)

    fun resolveBoostControlMode(
        requested: BoostControlMode,
        kfldimxMap: Map3d?,
        kfldrlMap: Map3d?
    ): BoostControlMode =
        OptimizerLogFilter.resolveBoostControlMode(requested, kfldimxMap, kfldrlMap)

    fun lookupMap2d(map: Map3d, rpm: Double, xVal: Double): Double =
        OptimizerLogFilter.lookupMap2d(map, rpm, xVal)

    fun isZeroWgdcCondition(wotEntries: List<WotLogEntry>): Boolean =
        OptimizerLogFilter.isZeroWgdcCondition(wotEntries)

    fun suggestKfldrlFeedForwardDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        kfldimxMap: Map3d,
        toleranceMbar: Double = 30.0,
        pressureUnit: Double = 1.0
    ): MapDelta =
        OptimizerMapSuggesters.suggestKfldrlFeedForwardDelta(wotEntries, kfldrlMap, kfldimxMap, toleranceMbar, pressureUnit)

    fun suggestKfldrlDelta(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0
    ): MapDelta =
        OptimizerMapSuggesters.suggestKfldrlDelta(wotEntries, kfldrlMap, toleranceMbar)

    fun suggestKfldrl(
        wotEntries: List<WotLogEntry>,
        kfldrlMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0
    ): Map3d =
        OptimizerMapSuggesters.suggestKfldrl(wotEntries, kfldrlMap, toleranceMbar, rpmTolerance)

    fun suggestKfldimxDelta(
        wotEntries: List<WotLogEntry>,
        suggestedKfldrlDelta: MapDelta?,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        trackingToleranceMbar: Double = 50.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa", // ignored (#174): the axis is plsolr_w in hPa
        currentKfldrl: Map3d? = null,
        invertThroughKfldrl: Boolean = false
    ): MapDelta =
        OptimizerMapSuggesters.suggestKfldimxDelta(wotEntries, suggestedKfldrlDelta, kfldimxMap, overheadPercent, trackingToleranceMbar, kfldimxXUnit, currentKfldrl, invertThroughKfldrl)

    fun invertKfldrlDuty(kfldrl: Map3d, rpm: Double, measuredActuatorDuty: Double): Double =
        OptimizerMapSuggesters.invertKfldrlDuty(kfldrl, rpm, measuredActuatorDuty)

    fun suggestKfldimx(
        suggestedKfldrl: Map3d,
        kfldimxMap: Map3d,
        overheadPercent: Double = 8.0,
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa" // ignored (#174)
    ): Map3d =
        OptimizerMapSuggesters.suggestKfldimx(suggestedKfldrl, kfldimxMap, overheadPercent, kfldimxXUnit)

    fun suggestKfpbrkDelta(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): MapDelta? =
        OptimizerMapSuggesters.suggestKfpbrkDelta(wotEntries, kfpbrkMap, toleranceMbar, rpmTolerance, simulationResults)

    fun suggestKfpbrk(
        wotEntries: List<WotLogEntry>,
        kfpbrkMap: Map3d,
        toleranceMbar: Double = 30.0,
        rpmTolerance: Double = 200.0,
        simulationResults: List<Me7Simulator.SimulationResult>? = null
    ): Map3d? =
        OptimizerMapSuggesters.suggestKfpbrk(wotEntries, kfpbrkMap, toleranceMbar, rpmTolerance, simulationResults)

    fun suggestKfmiopDelta(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ): MapDelta? =
        OptimizerMapSuggesters.suggestKfmiopDelta(simulationResults, kfmiopMap, ldrxnTarget, rpmTolerance, maxEncodable)

    data class KfmiopSuggestion(
        val delta: MapDelta?,
        val leftUnchanged: List<String>,
        /** The engine speeds [leftUnchanged] names. */
        val keptRpm: List<Double> = emptyList()
    )

    fun suggestKfmiopRows(
        simulationResults: List<Me7Simulator.SimulationResult>,
        kfmiopMap: Map3d,
        ldrxnTarget: Double,
        rpmTolerance: Double = 250.0,
        maxEncodable: Double? = null
    ,
        useRowTargets: Boolean = false): KfmiopSuggestion =
        OptimizerMapSuggesters.suggestKfmiopRows(simulationResults, kfmiopMap, ldrxnTarget, rpmTolerance, maxEncodable, useRowTargets)

    fun suggestKfmirlDelta(
        suggestedKfmiop: Map3d,
        kfmirlMap: Map3d
    ): MapDelta =
        OptimizerMapSuggesters.suggestKfmirlDelta(suggestedKfmiop, kfmirlMap)

    fun checkInterventions(
        wotEntries: List<WotLogEntry>,
        ldrxnTarget: Double,
        isMed17: Boolean = false
    ): List<String> =
        OptimizerDiagnostics.checkInterventions(wotEntries, ldrxnTarget, isMed17)

    fun computePressureErrors(wotEntries: List<WotLogEntry>): List<Pair<Double, Double>> =
        OptimizerDiagnostics.computePressureErrors(wotEntries)

    fun computeLoadErrors(wotEntries: List<WotLogEntry>): List<Pair<Double, Double>> =
        OptimizerDiagnostics.computeLoadErrors(wotEntries)

    fun buildPerRpmAnalysis(
        simulationResults: List<Me7Simulator.SimulationResult>,
        rpmBreakpoints: Array<Double>?,
        rpmTolerance: Double = 250.0
    ): Map<String, List<RpmBreakpointAnalysis>> =
        OptimizerDiagnostics.buildPerRpmAnalysis(simulationResults, rpmBreakpoints, rpmTolerance)

    fun predictOutcome(
        wotEntries: List<WotLogEntry>,
        simulationResults: List<Me7Simulator.SimulationResult>,
        suggestedMaps: SuggestedMaps,
        calibration: Me7Simulator.CalibrationSet,
        kfurl: Double
    ): PredictionResult =
        OptimizerDiagnostics.predictOutcome(wotEntries, simulationResults, suggestedMaps, calibration, kfurl)

    fun predictMed17Outcome(
        wotEntries: List<WotLogEntry>,
        syntheticSimResults: List<Me7Simulator.SimulationResult>,
        suggestedMaps: SuggestedMaps,
        ldrxnTarget: Double,
        toleranceMbar: Double
    ): PredictionResult? =
        OptimizerDiagnostics.predictMed17Outcome(wotEntries, syntheticSimResults, suggestedMaps, ldrxnTarget, toleranceMbar)

    data class ChainDiagnosis(
        val torqueCappedPercent: Double = 0.0,
        val pssolErrorPercent: Double = 0.0,
        val boostShortfallPercent: Double = 0.0,
        val veMismatchPercent: Double = 0.0,
        val onTargetPercent: Double = 0.0,
        val dominantError: Me7Simulator.ErrorSource = Me7Simulator.ErrorSource.ON_TARGET,
        val avgTotalLoadDeficit: Double = 0.0,
        val recommendations: List<String> = emptyList()
    )

    fun buildChainDiagnosis(
        simulationResults: List<Me7Simulator.SimulationResult>,
        ldrxnTarget: Double,
        kfurl: Double,
        kfldrlSuggested: Boolean = true
    ): ChainDiagnosis =
        OptimizerDiagnostics.buildChainDiagnosis(simulationResults, ldrxnTarget, kfurl, kfldrlSuggested)

    fun isMed17TorqueCapped(entry: WotLogEntry, ldrxnTarget: Double): Boolean =
        OptimizerDiagnostics.isMed17TorqueCapped(entry, ldrxnTarget)

    fun isMed17BoostOff(entry: WotLogEntry, toleranceMbar: Double): Boolean =
        OptimizerDiagnostics.isMed17BoostOff(entry, toleranceMbar)

    fun buildMed17ChainDiagnosis(
        wotEntries: List<WotLogEntry>,
        ldrxnTarget: Double,
        toleranceMbar: Double,
        kfldrlSuggested: Boolean = true
    ): ChainDiagnosis =
        OptimizerDiagnostics.buildMed17ChainDiagnosis(wotEntries, ldrxnTarget, toleranceMbar, kfldrlSuggested)

    // ── Top-level entry point ─────────────────────────────────────────

    fun analyze(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d?,
        kfldimxMap: Map3d?,
        kfpbrkMap: Map3d?,
        kfmiopMap: Map3d? = null,
        kfmirlMap: Map3d? = null,
        ldrxnTarget: Double = 191.0,
        toleranceMbar: Double = 30.0,
        minThrottleAngle: Double = 80.0,
        kfldimxOverheadPercent: Double = 8.0,
        kfurl: Double = 0.106,
        kfurlMap: Map3d? = null,        // Finding 2: RPM-dependent KFURL Kennlinie
        logSummaries: List<LogSummary> = emptyList(),
        // v4: PID gain maps (optional)
        kfldrq0Map: Map3d? = null,
        kfldrq1Map: Map3d? = null,
        kfldrq2Map: Map3d? = null,
        ldrq0dy: Double = 1.0,
        // Ignored (#174): the axes are plsolr_w (hPa) and the controller duty, whatever the XDF labels them.
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa",
        @Suppress("UNUSED_PARAMETER") kfldrlXUnit: String = "",
        /** The largest value KFMIOP's z can store (#170); null when not known. */
        kfmiopMaxEncodable: Double? = null,
        /** When true, invert measured actuator duty (ldtvm) through KFLDRL⁻¹ to obtain pre-linearization I-limit. */
        invertThroughKfldrl: Boolean = false,
        /** Boost control optimization strategy (AUTO detects repurposed uniform KFLDIMX vs stock Bosch PID). */
        boostControlMode: BoostControlMode = BoostControlMode.AUTO,
        /** Under Bosch PID, KFLDIMX from the duty on target with KFLDRL kept; false linearizes both. */
        kfldimxFromSteadyDuty: Boolean = true
    ): OptimizerResult = requireNotNull(
        ecu.registry.EcuModules.forPlatform(EcuPlatform.ME7).optimizer.analyze(
            ecu.api.EcuOptimizerAdapter.AnalysisRequest(
                values = values,
                kfldrlMap = kfldrlMap,
                kfldimxMap = kfldimxMap,
                kfpbrkMap = kfpbrkMap,
                kfmiopMap = kfmiopMap,
                kfmirlMap = kfmirlMap,
                kfldrq0Map = kfldrq0Map,
                kfldrq1Map = kfldrq1Map,
                kfldrq2Map = kfldrq2Map,
                ldrq0dy = ldrq0dy,
                kfurl = kfurl,
                kfurlMap = kfurlMap,
                ldrxnTarget = ldrxnTarget,
                toleranceMbar = toleranceMbar,
                minThrottleAngle = minThrottleAngle,
                kfldimxOverheadPercent = kfldimxOverheadPercent,
                logSummaries = logSummaries,
                kfmiopMaxEncodable = kfmiopMaxEncodable,
                invertThroughKfldrl = invertThroughKfldrl,
                kfldimxFromSteadyDuty = kfldimxFromSteadyDuty,
                boostControlMode = boostControlMode
            )
        )
    )

    private fun Double.format(): String = String.format(java.util.Locale.ROOT, "%.2f", this)

    /**
     * MED17 analysis path (delegates to the registered MED17 [ecu.api.EcuOptimizerAdapter]).
     */
    fun analyzeMed17(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        kfldrlMap: Map3d?,
        kfldimxMap: Map3d?,
        kfmiopMap: Map3d? = null,
        kfmirlMap: Map3d? = null,
        ldrxnTarget: Double = 191.0,
        toleranceMbar: Double = 30.0,
        minThrottleAngle: Double = 80.0,
        kfldimxOverheadPercent: Double = 8.0,
        logSummaries: List<LogSummary> = emptyList(),
        kfldrq0Map: Map3d? = null,
        kfldrq1Map: Map3d? = null,
        kfldrq2Map: Map3d? = null,
        fupsrlsValues: List<Double>? = null,
        // Ignored (#174): the axes are plsolr_w (hPa) and the controller duty, whatever the XDF labels them.
        @Suppress("UNUSED_PARAMETER") kfldimxXUnit: String = "hPa",
        @Suppress("UNUSED_PARAMETER") kfldrlXUnit: String = "",
        /** The largest value KFMIOP's z can store (#170); null when not known. */
        kfmiopMaxEncodable: Double? = null,
        /** When true, invert measured actuator duty through KFLDRL⁻¹ to obtain pre-linearization I-limit. */
        invertThroughKfldrl: Boolean = false,
        /** Boost control optimization strategy (AUTO detects repurposed uniform KFLDIMX vs stock Bosch PID). */
        boostControlMode: BoostControlMode = BoostControlMode.AUTO,
        /** Optional raw MED17 channels for unified DI on-time, PFI share, STFT, and HPFP health summary. */
        rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>? = null,
        /** Optional GDI static flow rate (cc/min) and parsed table list for DNWA (5.0 ms) vs DAZA (6.0 ms) HPFP ceiling detection. */
        directInjectorFlowCcMin: Double? = null,
        allTables: List<Pair<TableDefinition, Map3d>> = emptyList(),
        /** Under Bosch PID, KFLDIMX from the duty on target with KFLDRL kept; false linearizes both. */
        kfldimxFromSteadyDuty: Boolean = true
    ): OptimizerResult = requireNotNull(
        ecu.registry.EcuModules.forPlatform(EcuPlatform.MED17).optimizer.analyze(
            ecu.api.EcuOptimizerAdapter.AnalysisRequest(
                values = values,
                rawMed17Values = rawMed17Values,
                kfldrlMap = kfldrlMap,
                kfldimxMap = kfldimxMap,
                kfmiopMap = kfmiopMap,
                kfmirlMap = kfmirlMap,
                kfldrq0Map = kfldrq0Map,
                kfldrq1Map = kfldrq1Map,
                kfldrq2Map = kfldrq2Map,
                fupsrlsValues = fupsrlsValues,
                ldrxnTarget = ldrxnTarget,
                toleranceMbar = toleranceMbar,
                minThrottleAngle = minThrottleAngle,
                kfldimxOverheadPercent = kfldimxOverheadPercent,
                logSummaries = logSummaries,
                kfmiopMaxEncodable = kfmiopMaxEncodable,
                invertThroughKfldrl = invertThroughKfldrl,
                kfldimxFromSteadyDuty = kfldimxFromSteadyDuty,
                boostControlMode = boostControlMode,
                directInjectorFlowCcMin = directInjectorFlowCcMin,
                allTables = allTables
            )
        )
    )

    fun buildConvergenceGuidance(
        wotEntries: List<WotLogEntry>,
        suggestedMaps: SuggestedMaps
    ): List<String> =
        OptimizerDiagnostics.buildConvergenceGuidance(wotEntries, suggestedMaps)

    fun buildGearCoverageWarnings(wotEntries: List<WotLogEntry>): List<String> =
        OptimizerDiagnostics.buildGearCoverageWarnings(wotEntries)

    fun checkFupsrlsConvergence(fupsrlsValues: List<Double>?): List<String> =
        OptimizerDiagnostics.checkFupsrlsConvergence(fupsrlsValues)

    fun buildHighRpmOverboostWarnings(wotEntries: List<WotLogEntry>): List<String> =
        OptimizerDiagnostics.buildHighRpmOverboostWarnings(wotEntries)

    fun buildCamChangoverWarnings(wotEntries: List<WotLogEntry>, isMed17: Boolean = false): List<String> =
        OptimizerDiagnostics.buildCamChangoverWarnings(wotEntries, isMed17)

}
