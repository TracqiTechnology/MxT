package domain.model.alphan

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSolver
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Alpha-N (Speed-Density) Diagnostic Tool.
 *
 * Compares mshfm_w (MAF-measured airflow) against msdk_w (throttle-model-estimated
 * airflow) to assess alpha-n readiness and classify error sources.
 *
 * When manifold pressure (pvdks_w) and barometric pressure (pus_w) are available in
 * the log, also solves for optimal KFURL, KFPRG, and per-RPM KFPBRK correction
 * factors that would bring the VE model into alignment with reality.
 *
 * **Advantage over WOT-only Optimizer:** Alpha-n logs span idle → cruise → WOT, giving
 * better coverage of KFPRG (dominant at low load where residual gas fraction is highest)
 * and full-range KFURL characterization.
 *
 * **Background:** ME7 runs two parallel load paths. The MAF (mshfm_w) is the primary
 * signal; the throttle model (msdk_w) is the backup. When the MAF is unplugged or
 * fails, the ECU switches to msdk_w exclusively. If msdk_w is inaccurate, the car
 * runs poorly (wrong fueling, wrong timing, wrong boost).
 *
 * The ECU continuously adapts msdk_w to match mshfm_w via:
 * - msndko_w (additive offset for leak air) — me7-raw.txt line 52954
 * - fkmsdk_w (multiplicative factor) — me7-raw.txt line 52950
 *
 * When the MAF is unplugged, these adaptations freeze. They must be learned
 * correctly beforehand for alpha-n to work.
 *
 * @see documentation/me7-alpha-n-calibration.md
 */
object AlphaNDiagnostic {

    // ── Constants ─────────────────────────────────────────────────────

    /** Default KFURL value (%/hPa) — ME7 M-box typical. */
    private const val DEFAULT_KFURL = 0.106

    /** Default KFPRG value (hPa) — ME7 M-box typical. */
    private const val DEFAULT_KFPRG = 70.0

    /** Default KFPBRK value (dimensionless) — ME7 M-box typical. */
    private const val DEFAULT_KFPBRK = 1.016

    /**
     * KUMSRL for 2.7L 6-cylinder: converts mass flow (kg/h) to relative load (%).
     * rl = mshfm_w / (KUMSRL × nmot)
     * For a 2.7L V6, KUMSRL ≈ 0.003535 (derived from displacement/120/efficiency).
     */
    private const val DEFAULT_KUMSRL = 0.003535

    // ── Enums ─────────────────────────────────────────────────────────

    /** Severity rating for alpha-n readiness. */
    enum class Severity {
        /** msdk_w matches mshfm_w within 5% — alpha-n will run well */
        GOOD,
        /** msdk_w deviates 5-15% — alpha-n will run but may be rough */
        WARNING,
        /** msdk_w deviates >15% — alpha-n will run poorly or stall */
        CRITICAL
    }

    /** Classification of the dominant error type between mshfm_w and msdk_w. */
    enum class ErrorType {
        /** Error is roughly constant across all airflow values — additive offset (msndko_w) */
        ADDITIVE,
        /** Error scales proportionally with airflow — multiplicative factor (fkmsdk_w / KFMSNWDK) */
        MULTIPLICATIVE,
        /** Error varies with RPM but not with airflow — VE model error (KFURL/KFPBRK) */
        RPM_DEPENDENT,
        /** Mixed or unclassifiable error pattern */
        MIXED,
        /** Not enough data to classify */
        INSUFFICIENT_DATA
    }

    /** Confidence level for VE model suggestions. */
    enum class Confidence {
        /** < 5 samples per bin — use with extreme caution */
        LOW,
        /** 5–20 samples per bin — reasonable estimate, verify with WOT logs */
        MEDIUM,
        /** > 20 samples per bin — high confidence from dense data */
        HIGH
    }

    // ── Data classes ──────────────────────────────────────────────────

    /** Per-RPM bin analysis result. */
    data class RpmBinResult(
        val rpmCenter: Double,
        val sampleCount: Int,
        val avgMshfm: Double,
        val avgMsdk: Double,
        val avgErrorPercent: Double,
        val avgErrorAbsolute: Double,  // kg/h
        val maxErrorPercent: Double,
        val rmsErrorPercent: Double
    )

    /** Suggested KFURL correction with error metrics. */
    data class KfurlSuggestion(
        /** Best-fit scalar KFURL across all data */
        val optimalKfurl: Double,
        /** RMSE (% load) with default KFURL */
        val currentRmse: Double,
        /** RMSE (% load) with suggested KFURL */
        val suggestedRmse: Double,
        /** Percentage error reduction */
        val errorReductionPercent: Double,
        /** Per-RPM optimal KFURL values (RPM → KFURL), or null if insufficient data */
        val perRpmValues: List<Pair<Double, Double>>?
    ) {
        internal fun dividedBy(scale: Double) =
            copy(optimalKfurl = optimalKfurl / scale, perRpmValues = perRpmValues?.map { (rpm, kfurl) -> rpm to kfurl / scale })
    }

    /** Suggested KFPRG correction with error metrics. */
    data class KfprgSuggestion(
        /** Best-fit scalar KFPRG (hPa) across all data */
        val optimalKfprg: Double,
        /** RMSE (% load) with default KFPRG */
        val currentRmse: Double,
        /** RMSE (% load) with suggested KFPRG */
        val suggestedRmse: Double,
        /** Percentage error reduction */
        val errorReductionPercent: Double,
        /** Per-RPM optimal KFPRG values (RPM → hPa), or null if insufficient data */
        val perRpmValues: List<Pair<Double, Double>>?
    )

    /** Per-RPM KFPBRK correction factor. */
    data class KfpbrkCorrection(
        val rpmCenter: Double,
        /** Multiply current KFPBRK by this factor at this RPM */
        val correctionFactor: Double,
        val sampleCount: Int,
        val confidence: Confidence
    )

    /** Complete alpha-n diagnostic result. */
    data class AlphaNResult(
        /** Overall severity rating */
        val severity: Severity,
        /** Dominant error type classification */
        val errorType: ErrorType,
        /** Overall average error (%) between mshfm_w and msdk_w */
        val avgErrorPercent: Double,
        /** Overall RMS error (%) */
        val rmsErrorPercent: Double,
        /** Maximum absolute error (%) observed */
        val maxErrorPercent: Double,
        /** Per-RPM bin breakdown */
        val rpmBins: List<RpmBinResult>,
        /** Total samples analyzed */
        val totalSamples: Int,
        /** Actionable recommendations */
        val recommendations: List<String>,
        /** Per-sample data (for charting): RPM, mshfm, msdk */
        val errorSeries: List<Triple<Double, Double, Double>>,
        /** Estimated multiplicative correction factor (if MULTIPLICATIVE error) */
        val estimatedMultiplicativeCorrection: Double?,
        /** Estimated additive correction in kg/h (if ADDITIVE error) */
        val estimatedAdditiveCorrection: Double?,
        // ── VE Model Suggestions (when pvdks_w + pus_w available) ──
        /** Suggested KFURL correction, or null if insufficient pressure data */
        val kfurlSuggestion: KfurlSuggestion? = null,
        /** Suggested KFPRG correction, or null if insufficient pressure data */
        val kfprgSuggestion: KfprgSuggestion? = null,
        /** Per-RPM KFPBRK correction factors, or null if insufficient data */
        val kfpbrkCorrections: List<KfpbrkCorrection>? = null,
        /** Whether pressure data was available for VE model solving */
        val hasPressureData: Boolean = false,
        // ── Map3d outputs for table display and BIN write ──
        /** Current KFURL Map3d read from BIN (input table) */
        val currentKfurlMap: Map3d? = null,
        /** Suggested KFURL Map3d with solver-corrected values (output table) */
        val suggestedKfurlMap: Map3d? = null,
        /** Current KFPBRK Map3d read from BIN (input table) */
        val currentKfpbrkMap: Map3d? = null,
        /** Suggested KFPBRK Map3d with correction factors applied (output table) */
        val suggestedKfpbrkMap: Map3d? = null
    )

    // ── Internal sample with pressure data ────────────────────────────

    private data class Sample(
        val rpm: Double,
        val mshfm: Double,
        val msdk: Double,
        val throttle: Double
    )

    private data class PressureSample(
        val rpm: Double,
        val mshfmLoad: Double,   // MAF-derived load (truth) — rl_w or g/s→% conversion
        val pvdks: Double,       // pre-throttle pressure (mbar) — pvdks_w = "Druck Vor DrosselKlappe Sensor"
        val pus: Double,         // barometric pressure (mbar)
        val wdkba: Double,       // throttle plate angle (°) — needed for WOT filtering
        val tans: Double = 20.0  // intake air temperature (°C)
    )

    // ── Main analyze() ────────────────────────────────────────────────

    /**
     * Analyze alpha-n accuracy from log data containing both mshfm_w and msdk_w.
     *
     * When pvdks_w and pus_w are also present, runs VE model solvers (KFURL, KFPRG,
     * KFPBRK) to suggest specific map corrections.
     *
     * @param logData Parsed log data map from AlphaNLogParser
     * @param minThrottleAngle Minimum throttle angle to include (default 5°)
     * @param rpmBinWidth RPM bin width for per-RPM analysis (default 500)
     * @param currentKfurl Current KFURL value for comparison (default 0.106)
     * @param currentKfprg Current KFPRG value for comparison (default 70.0 hPa)
     * @param kfpbrkMap Optional KFPBRK Map3d read from BIN for per-cell lookup
     * @param displacement Engine displacement in liters (default 2.7)
     * @param currentKfurlMap Optional KFURL Map3d read from BIN — used to build suggested output map with matching axes
     * @param kfurlScale What a value of [currentKfurlMap] is multiplied by to get %/hPa of real pressure: not 1 where its
     *   definition is for the other MAP sensor. The suggestion, its text and its map are in the scale of [currentKfurlMap].
     * @return AlphaNResult with diagnostics and VE suggestions, or null if required data missing
     */
    fun analyze(
        logData: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 5.0,
        rpmBinWidth: Double = 500.0,
        currentKfurl: Double = DEFAULT_KFURL,
        currentKfprg: Double = DEFAULT_KFPRG,
        kfpbrkMap: Map3d? = null,
        displacement: Double = 2.7,
        currentKfurlMap: Map3d? = null,
        kfurlScale: Double = 1.0
    ): AlphaNResult? {
        val rpms = logData[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return null
        val mshfmValues = logData[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER] ?: return null
        val msdkValues = logData[Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER] ?: return null
        val throttleAngles = logData[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]
        val pvdksValues = logData[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]
        val pusValues = logData[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]

        if (rpms.size != mshfmValues.size || rpms.size != msdkValues.size) return null
        if (rpms.isEmpty()) return null

        // Filter: require finite signals, minimum throttle angle if available, and mshfm > 1 kg/h to avoid div/0
        val safeBinWidth = if (rpmBinWidth.isFinite() && rpmBinWidth > 0.0) rpmBinWidth else 500.0
        val safeDisplacement = if (displacement.isFinite() && displacement > 0.0) displacement else 2.7
        val samples = mutableListOf<Sample>()
        for (i in rpms.indices) {
            val rpm = rpms[i]
            val mshfm = mshfmValues[i]
            val msdk = msdkValues[i]
            val throttle = throttleAngles?.getOrNull(i) ?: 90.0
            if (!rpm.isFinite() || !mshfm.isFinite() || !msdk.isFinite() || !throttle.isFinite()) continue
            if (throttle >= minThrottleAngle && mshfm > 1.0 && rpm > 500.0 && rpm <= 25000.0) {
                samples.add(Sample(rpm, mshfm, msdk, throttle))
            }
        }

        if (samples.size < 10) {
            return AlphaNResult(
                severity = Severity.CRITICAL,
                errorType = ErrorType.INSUFFICIENT_DATA,
                avgErrorPercent = 0.0,
                rmsErrorPercent = 0.0,
                maxErrorPercent = 0.0,
                rpmBins = emptyList(),
                totalSamples = samples.size,
                recommendations = listOf(
                    "Insufficient data: need at least 10 samples with both mshfm_w and msdk_w logged.",
                    "Ensure your ME7Logger config includes both mshfm_w and msdk_w channels."
                ),
                errorSeries = emptyList(),
                estimatedMultiplicativeCorrection = null,
                estimatedAdditiveCorrection = null
            )
        }

        // Compute per-sample errors
        val errorPercents = samples.map { s ->
            if (s.mshfm > 1.0) (s.mshfm - s.msdk) / s.mshfm * 100.0 else 0.0
        }
        val errorAbsolutes = samples.map { s -> s.mshfm - s.msdk }

        val avgError = errorPercents.average()
        val rmsError = sqrt(errorPercents.map { it * it }.average())
        val maxError = errorPercents.maxOfOrNull { abs(it) } ?: 0.0

        // Error series for charting
        val errorSeries = samples.map { Triple(it.rpm, it.mshfm, it.msdk) }

        // Per-RPM bin analysis
        val minRpm = samples.minOf { it.rpm }
        val maxRpm = samples.maxOf { it.rpm }
        val rpmBins = mutableListOf<RpmBinResult>()

        var rpmCenter = (minRpm / safeBinWidth).toInt() * safeBinWidth + safeBinWidth / 2
        var binIterations = 0
        while (rpmCenter.isFinite() && rpmCenter <= maxRpm + safeBinWidth / 2 && binIterations < 500) {
            binIterations++
            val binSamples = samples.filter { abs(it.rpm - rpmCenter) < safeBinWidth / 2 }
            if (binSamples.isNotEmpty()) {
                val binErrors = binSamples.map { s ->
                    if (s.mshfm > 1.0) (s.mshfm - s.msdk) / s.mshfm * 100.0 else 0.0
                }
                val binAbsErrors = binSamples.map { s -> s.mshfm - s.msdk }
                rpmBins.add(
                    RpmBinResult(
                        rpmCenter = rpmCenter,
                        sampleCount = binSamples.size,
                        avgMshfm = binSamples.map { it.mshfm }.average(),
                        avgMsdk = binSamples.map { it.msdk }.average(),
                        avgErrorPercent = binErrors.average(),
                        avgErrorAbsolute = binAbsErrors.average(),
                        maxErrorPercent = binErrors.maxOfOrNull { abs(it) } ?: 0.0,
                        rmsErrorPercent = sqrt(binErrors.map { it * it }.average())
                    )
                )
            }
            val nextCenter = rpmCenter + safeBinWidth
            if (!nextCenter.isFinite() || nextCenter <= rpmCenter) break
            rpmCenter = nextCenter
        }

        // Classify error type
        val errorType = classifyErrorType(samples, rpmBins)

        // Estimate corrections (require msdk > 0.1 to prevent divide-by-zero Infinity)
        val multiplicativeCorrection = if (errorType == ErrorType.MULTIPLICATIVE || errorType == ErrorType.MIXED) {
            val validSamples = samples.filter { it.mshfm > 5.0 && it.msdk > 0.1 }
            if (validSamples.isNotEmpty()) {
                validSamples.map { it.mshfm / it.msdk }.average().takeIf { it.isFinite() }
            } else null
        } else null

        val additiveCorrection = if (errorType == ErrorType.ADDITIVE || errorType == ErrorType.MIXED) {
            errorAbsolutes.average()
        } else null

        // Severity
        val absAvgError = abs(avgError)
        val severity = when {
            absAvgError <= 5.0 && rmsError <= 7.0 -> Severity.GOOD
            absAvgError <= 15.0 && rmsError <= 20.0 -> Severity.WARNING
            else -> Severity.CRITICAL
        }

        // ── VE Model Solving (when pressure data available) ───────────
        val hasPressure = pvdksValues != null && pusValues != null &&
            pvdksValues.size == rpms.size && pusValues.size == rpms.size

        var kfurlSuggestion: KfurlSuggestion? = null
        var kfprgSuggestion: KfprgSuggestion? = null
        var kfpbrkCorrections: List<KfpbrkCorrection>? = null

        // Also check for rl_w (actual load in %) — preferred over KUMSRL conversion
        val rlValues = logData[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]
        val hasRlValues = rlValues != null && rlValues.size == rpms.size
        val tansValues = logData[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]
        val hasTansValues = tansValues != null && tansValues.size == rpms.size

        // Auto-detect rl_w units: ME7Logger normally outputs % (34.875 at idle, 82.4 at cruise).
        // Some ECU variants or tools may output as fraction (0.34875 at idle, 0.824 at cruise).
        // If max(rl_w) < 3.0, it's a fraction and needs ×100 to become %.
        val finiteRlMax = if (hasRlValues) rlValues!!.filter { it.isFinite() }.maxOrNull() else null
        val rlScale = if (finiteRlMax != null && finiteRlMax < 3.0) 100.0 else 1.0

        // Auto-detect mshfm_w in kg/h vs g/s for the fallback load calculation
        val maxFiniteMshfm = mshfmValues.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val mshfmToGramsPerSec = if (maxFiniteMshfm > 650.0) 1.0 / 3.6 else 1.0

        if (hasPressure && severity != Severity.GOOD) {
            // Auto-detect raw 5120-hack logs where pus_w is halved (~380..560 hPa) and un-halve
            // pressures to physical hPa so the barometric sanity guard does not discard 100% of rows.
            val finiteBaro = pusValues!!.filter { it.isFinite() && it > 0.0 }.sorted()
            val baro5120Scale = if (finiteBaro.isNotEmpty() && finiteBaro[finiteBaro.size / 2] in 350.0..560.0) 2.0 else 1.0
            // Build pressure samples with load truth
            // Prefer rl_w (already in % load, directly from ECU) over KUMSRL g/s→% conversion
            val pressureSamples = mutableListOf<PressureSample>()
            for (i in rpms.indices) {
                val rpm = rpms[i]
                val mshfm = mshfmValues[i]
                val throttle = throttleAngles?.getOrNull(i) ?: 90.0
                if (!rpm.isFinite() || !mshfm.isFinite() || !throttle.isFinite()) continue
                if (throttle >= minThrottleAngle && mshfm > 1.0 && rpm > 500.0 && rpm <= 25000.0) {
                    val pvdks = pvdksValues!![i] * baro5120Scale
                    val pus = pusValues[i] * baro5120Scale
                    val iatC = if (hasTansValues) tansValues!![i].takeIf { it.isFinite() && it in -40.0..150.0 } ?: 20.0 else 20.0
                    if (pvdks.isFinite() && pus.isFinite() && pvdks > 100 && pus > 800) {
                        val rlVal = if (hasRlValues) rlValues!![i] else Double.NaN
                        val scaledRl = if (rlVal.isFinite()) rlVal * rlScale else Double.NaN
                        val load: Double = if (scaledRl.isFinite() && scaledRl > 0.5) {
                            // Use rl_w directly — already in % relative load (with auto-scaling applied BEFORE threshold!)
                            scaledRl
                        } else {
                            // Fallback: convert mshfm_w (g/s, or kg/h auto-converted) → relative load (%)
                            // Bosch FR 100% relative load = theoretical dry air filling at 0 °C, 1013.25 hPa (1.2929 mg/cc)
                            val nCyl = if (safeDisplacement > 2.0) 6.0 else 4.0  // heuristic
                            val strokesPerSec = rpm * nCyl / 120.0
                            val mshfmGramsPerSec = mshfm * mshfmToGramsPerSec
                            val mshfmMgPerHub = mshfmGramsPerSec * 1000.0 / strokesPerSec
                            val displacementCc = safeDisplacement * 1000.0
                            val airDensityMgPerCc = 1.2929  // mg/cc at 0°C, 1013.25 hPa (Bosch FR standard)
                            val theoreticalMgPerHub = (displacementCc / nCyl) * airDensityMgPerCc
                            mshfmMgPerHub / theoreticalMgPerHub * 100.0
                        }
                        if (load.isFinite() && load > 0.0) {
                            pressureSamples.add(PressureSample(rpm, load, pvdks, pus, throttle, iatC))
                        }
                    }
                }
            }

            if (pressureSamples.size >= 20) {
                val measuredSamples = pressureSamples.map { s ->
                    KfurlSolver.MeasuredPressureSample(
                        rpm = s.rpm,
                        actualLoadPct = s.mshfmLoad,
                        manifoldPressureHpa = s.pvdks,
                        baroHpa = s.pus,
                        throttleDeg = s.wdkba,
                        iatC = s.tans
                    )
                }

                val kfurlSolved = KfurlSolver.solveFromMeasuredPressure(
                    samples = measuredSamples,
                    currentKfurl = currentKfurl,
                    kfprgHpa = currentKfprg,
                    kfpbrkMap = kfpbrkMap,
                    rpmBinWidth = safeBinWidth
                )
                kfurlSuggestion = kfurlSolved?.let { r ->
                    KfurlSuggestion(
                        optimalKfurl = r.optimalKfurl,
                        currentRmse = r.baselineRmse,
                        suggestedRmse = r.rmse,
                        errorReductionPercent = r.errorReductionPercent,
                        perRpmValues = r.perRpmKfurl?.rpmValues
                    )
                }
                val bestKfurl = kfurlSuggestion?.optimalKfurl ?: currentKfurl

                val wotForSolvers = measuredSamples.filter { it.throttleDeg >= 80.0 }
                val solverSamples = when {
                    wotForSolvers.size >= 20 -> wotForSolvers
                    else -> {
                        val highLoadFallback = measuredSamples.filter { it.actualLoadPct > 80.0 }
                        if (highLoadFallback.size >= 20) highLoadFallback else measuredSamples
                    }
                }

                kfprgSuggestion = when (
                    val prgOutcome = KfprgSolver.fitFromMeasuredPressure(
                        samples = solverSamples,
                        kfurl = bestKfurl,
                        kfpbrkMap = kfpbrkMap,
                        rpmBinWidth = safeBinWidth,
                        currentKfprg = currentKfprg
                    )
                ) {
                    is KfprgSolver.FitOutcome.Fitted -> KfprgSuggestion(
                        optimalKfprg = prgOutcome.result.optimalKfprg,
                        currentRmse = prgOutcome.result.baselineRmse,
                        suggestedRmse = prgOutcome.result.rmse,
                        errorReductionPercent = prgOutcome.result.errorReductionPercent,
                        perRpmValues = prgOutcome.result.perRpmKfprg?.rpmValues
                    )
                    is KfprgSolver.FitOutcome.AtSearchLimit,
                    KfprgSolver.FitOutcome.InsufficientData -> null
                }
                val bestKfprg = kfprgSuggestion?.optimalKfprg ?: currentKfprg
                kfpbrkCorrections = solveKfpbrkFromMeasured(solverSamples, { bestKfurl }, { bestKfprg }, kfpbrkMap, safeBinWidth)
                kfurlSuggestion = kfurlSuggestion?.dividedBy(kfurlScale)
            }
        }

        // Recommendations (enhanced with VE suggestions)
        val recommendations = buildRecommendations(
            severity, errorType, avgError, rpmBins,
            multiplicativeCorrection, additiveCorrection,
            currentKfurl / kfurlScale, kfurlSuggestion, kfprgSuggestion, kfpbrkCorrections, hasPressure
        )

        // ── Build Map3d outputs for table display / BIN write ─────────
        val suggestedKfurlMap = if (currentKfurlMap != null && kfurlSuggestion != null) {
            KfurlSolver.buildSuggestedMap(
                currentMap = currentKfurlMap,
                optimalKfurl = kfurlSuggestion.optimalKfurl,
                perRpmValues = kfurlSuggestion.perRpmValues,
                kfurlZScale = 1.0
            )
        } else null
        val suggestedKfpbrkMap = buildSuggestedKfpbrkMap(kfpbrkMap, kfpbrkCorrections)

        return AlphaNResult(
            severity = severity,
            errorType = errorType,
            avgErrorPercent = avgError,
            rmsErrorPercent = rmsError,
            maxErrorPercent = maxError,
            rpmBins = rpmBins,
            totalSamples = samples.size,
            recommendations = recommendations,
            errorSeries = errorSeries,
            estimatedMultiplicativeCorrection = multiplicativeCorrection,
            estimatedAdditiveCorrection = additiveCorrection,
            kfurlSuggestion = kfurlSuggestion,
            kfprgSuggestion = kfprgSuggestion,
            kfpbrkCorrections = kfpbrkCorrections,
            hasPressureData = hasPressure,
            currentKfurlMap = currentKfurlMap,
            suggestedKfurlMap = suggestedKfurlMap,
            currentKfpbrkMap = kfpbrkMap,
            suggestedKfpbrkMap = suggestedKfpbrkMap
        )
    }

    // ── VE Model Solvers (KFPBRK; KFURL & KFPRG delegated to KfurlSolver / KfprgSolver) ──

    /**
     * Compute per-RPM `KFPBRK` correction factors from measured manifold-pressure samples and apply them
     * to [kfpbrkMap]. Shared between [analyze] and `VE Model` for logs that lack `pssol_w`.
     */
    fun suggestKfpbrkFromMeasuredPressure(
        samples: List<KfurlSolver.MeasuredPressureSample>,
        kfurlAt: (rpm: Double) -> Double,
        kfprgAt: (rpm: Double) -> Double,
        kfpbrkMap: Map3d?,
        rpmBinWidth: Double = 500.0
    ): Map3d? {
        val corrections = solveKfpbrkFromMeasured(samples, kfurlAt, kfprgAt, kfpbrkMap, rpmBinWidth)
        return buildSuggestedKfpbrkMap(kfpbrkMap, corrections)
    }

    /**
     * Compute per-RPM KFPBRK correction factors.
     * At each RPM bin: correctionFactor = avg(actualLoadPct / predictedLoad).
     * Values > 1.0 mean KFPBRK should be increased; < 1.0 means decreased.
     */
    private fun solveKfpbrkFromMeasured(
        samples: List<KfurlSolver.MeasuredPressureSample>,
        kfurlAt: (rpm: Double) -> Double,
        kfprgAt: (rpm: Double) -> Double,
        kfpbrkMap: Map3d?,
        rpmBinWidth: Double
    ): List<KfpbrkCorrection>? {
        if (samples.size < 10) return null

        val minRpm = samples.minOf { it.rpm }
        val maxRpm = samples.maxOf { it.rpm }
        val corrections = mutableListOf<KfpbrkCorrection>()

        var rc = (minRpm / rpmBinWidth).toInt() * rpmBinWidth + rpmBinWidth / 2
        while (rc <= maxRpm + rpmBinWidth / 2) {
            val binSamples = samples.filter { abs(it.rpm - rc) < rpmBinWidth / 2 }
            if (binSamples.size >= 3) {
                val ratios = binSamples.mapNotNull { s ->
                    val fpbrkds = kfpbrkMap?.lookup(s.actualLoadPct, s.rpm) ?: DEFAULT_KFPBRK
                    val predictedLoad = KfprgSolver.rlFromManifoldPressure(
                        s.baroHpa, s.manifoldPressureHpa, s.iatC, 96.0, kfurlAt(s.rpm), kfprgAt(s.rpm), fpbrkds
                    )
                    if (predictedLoad > 1.0) s.actualLoadPct / predictedLoad else null
                }
                if (ratios.isNotEmpty()) {
                    val avgRatio = ratios.average()
                    val confidence = when {
                        binSamples.size > 20 -> Confidence.HIGH
                        binSamples.size >= 5 -> Confidence.MEDIUM
                        else -> Confidence.LOW
                    }
                    corrections.add(KfpbrkCorrection(rc, avgRatio, binSamples.size, confidence))
                }
            }
            rc += rpmBinWidth
        }
        return corrections.ifEmpty { null }
    }

    // ── Map3d Output Builders ───────────────────────────────────────

    /**
     * Build a suggested KFPBRK Map3d by applying per-RPM correction factors
     * to the current KFPBRK map.
     *
     * KFPBRK is a 2D map (RPM × load% → correction factor).
     * For each row (RPM breakpoint), we find the nearest solver RPM bin's
     * correction factor and multiply all cells in that row.
     */
    private fun buildSuggestedKfpbrkMap(
        currentMap: Map3d?,
        corrections: List<KfpbrkCorrection>?
    ): Map3d? {
        if (currentMap == null || corrections == null) return null
        if (corrections.isEmpty()) return null
        if (!corrections.any { abs(it.correctionFactor - 1.0) > 0.02 }) return null

        val z = currentMap.zAxis
        if (z.isEmpty()) return null

        val rpmAxis = currentMap.yAxis
        val newZ = Array(z.size) { z[it].copyOf() }

        for (row in rpmAxis.indices) {
            val rpm = rpmAxis[row]
            val factor = interpolateKfpbrkAtRpm(rpm, corrections)
            for (col in newZ[row].indices) {
                if (z[row][col] == 0.0) continue  // preserve zero (unused) cells
                newZ[row][col] = z[row][col] * factor
            }
        }

        return Map3d(currentMap.xAxis, currentMap.yAxis, newZ)
    }

    /**
     * Interpolate a KFPBRK correction factor at a given RPM from the per-RPM solver results.
     * Uses linear interpolation between the two nearest solver RPM bins.
     * Falls back to 1.0 (no correction) if out of range.
     */
    private fun interpolateKfpbrkAtRpm(rpm: Double, corrections: List<KfpbrkCorrection>): Double {
        if (corrections.isEmpty()) return 1.0
        if (corrections.size == 1) return corrections[0].correctionFactor

        val sorted = corrections.sortedBy { it.rpmCenter }

        if (rpm <= sorted.first().rpmCenter) return sorted.first().correctionFactor
        if (rpm >= sorted.last().rpmCenter) return sorted.last().correctionFactor

        for (i in 0 until sorted.size - 1) {
            val c0 = sorted[i]
            val c1 = sorted[i + 1]
            if (rpm in c0.rpmCenter..c1.rpmCenter) {
                val t = if (c1.rpmCenter > c0.rpmCenter) (rpm - c0.rpmCenter) / (c1.rpmCenter - c0.rpmCenter) else 0.0
                return c0.correctionFactor + t * (c1.correctionFactor - c0.correctionFactor)
            }
        }
        return 1.0
    }

    // ── Error Classification ──────────────────────────────────────────

    /**
     * Classify the dominant error type between mshfm_w and msdk_w.
     */
    private fun classifyErrorType(
        @Suppress("UNUSED_PARAMETER") samples: List<Sample>,
        rpmBins: List<RpmBinResult>
    ): ErrorType {
        if (rpmBins.size < 2) return ErrorType.INSUFFICIENT_DATA

        val binErrors = rpmBins.filter { it.sampleCount >= 3 }.map { it.avgErrorPercent }
        if (binErrors.size < 2) return ErrorType.INSUFFICIENT_DATA

        val errorRange = (binErrors.maxOrNull() ?: 0.0) - (binErrors.minOrNull() ?: 0.0)
        val errorMean = abs(binErrors.average())

        val absErrors = rpmBins.filter { it.sampleCount >= 3 }.map { it.avgErrorAbsolute }
        val absRange = (absErrors.maxOrNull() ?: 0.0) - (absErrors.minOrNull() ?: 0.0)

        val absVariationCoeff = if (abs(absErrors.average()) > 0.1)
            absRange / abs(absErrors.average()) else 100.0
        val pctVariationCoeff = if (errorMean > 0.1)
            errorRange / errorMean else 100.0

        return when {
            errorRange > 10.0 -> ErrorType.RPM_DEPENDENT
            absVariationCoeff < pctVariationCoeff * 0.5 -> ErrorType.ADDITIVE
            pctVariationCoeff < 0.5 -> ErrorType.MULTIPLICATIVE
            else -> ErrorType.MIXED
        }
    }

    // ── Recommendations Builder ───────────────────────────────────────

    private fun buildRecommendations(
        severity: Severity,
        errorType: ErrorType,
        avgError: Double,
        rpmBins: List<RpmBinResult>,
        multiplicativeCorrection: Double?,
        additiveCorrection: Double?,
        currentKfurl: Double,
        kfurlSuggestion: KfurlSuggestion?,
        kfprgSuggestion: KfprgSuggestion?,
        kfpbrkCorrections: List<KfpbrkCorrection>?,
        hasPressureData: Boolean
    ): List<String> {
        val recs = mutableListOf<String>()

        when (severity) {
            Severity.GOOD -> {
                recs.add("OK: Alpha-n accuracy is good (avg ${String.format(java.util.Locale.ROOT, "%.1f", abs(avgError))}% error). " +
                    "The car should run smoothly if the MAF is unplugged.")
                recs.add("Ensure adaptations (msndko_w, fkmsdk_w) are fully learned before unplugging MAF.")
            }
            Severity.WARNING -> {
                recs.add("WARNING: Alpha-n has moderate deviation (avg ${String.format(java.util.Locale.ROOT, "%.1f", abs(avgError))}% error). " +
                    "The car will run but may be rough at some operating points.")
            }
            Severity.CRITICAL -> {
                recs.add("ERROR: Alpha-n has significant deviation (avg ${String.format(java.util.Locale.ROOT, "%.1f", abs(avgError))}% error). " +
                    "The car will likely run poorly with MAF unplugged.")
            }
        }

        when (errorType) {
            ErrorType.ADDITIVE -> {
                recs.add("Error type: ADDITIVE — constant offset regardless of airflow.")
                recs.add("Root cause: msndko_w (learned leak air) or MSLG (static leak air constant) is incorrect.")
                if (additiveCorrection != null) {
                    recs.add("Estimated correction: ${String.format(java.util.Locale.ROOT, "%.1f", additiveCorrection)} kg/h additive offset.")
                }
                recs.add("Action: Reset ECU adaptations and let msndko_w re-learn with MAF connected.")
                recs.add("If error persists after re-learning, check for vacuum leaks or incorrect MSLG.")
            }
            ErrorType.MULTIPLICATIVE -> {
                recs.add("Error type: MULTIPLICATIVE — error scales with airflow.")
                recs.add("Root cause: fkmsdk_w (learned multiplier) or KFMSNWDK (throttle body flow map) is incorrect.")
                if (multiplicativeCorrection != null) {
                    recs.add("Estimated correction factor: ${String.format(java.util.Locale.ROOT, "%.3f", multiplicativeCorrection)} " +
                        "(${String.format(java.util.Locale.ROOT, "%.1f", (multiplicativeCorrection - 1.0) * 100)}% adjustment needed).")
                }
                recs.add("Action: Reset ECU adaptations and let fkmsdk_w re-learn with MAF connected.")
                recs.add("If fkmsdk_w hits its limit (check FKMSDKMX/FKMSDKMN), KFMSNWDK needs re-calibration.")
            }
            ErrorType.RPM_DEPENDENT -> {
                recs.add("Error type: RPM-DEPENDENT — varies across RPM range.")
                recs.add("Root cause: KFURL (VE slope) or KFPBRK (VE correction) needs RPM-specific adjustment.")

                // Find the worst RPM bins
                val worstBins = rpmBins.filter { it.sampleCount >= 3 }
                    .sortedByDescending { abs(it.avgErrorPercent) }
                    .take(3)
                if (worstBins.isNotEmpty()) {
                    recs.add("Worst RPM ranges:")
                    for (bin in worstBins) {
                        recs.add("  ${bin.rpmCenter.toInt()} RPM: ${String.format(java.util.Locale.ROOT, "%.1f", bin.avgErrorPercent)}% " +
                            "error (${bin.sampleCount} samples)")
                    }
                }
                recs.add("Action: Use Optimizer to analyze KFURL per-RPM and KFPBRK corrections.")
                recs.add("Note: This error type suggests cams, head, or intake changes that altered VE at specific RPMs.")
            }
            ErrorType.MIXED -> {
                recs.add("Error type: MIXED — combination of additive and multiplicative errors.")
                recs.add("Action: Reset ECU adaptations first. If error persists, review KFMSNWDK and BGSRM VE maps.")
                if (multiplicativeCorrection != null) {
                    recs.add("Estimated multiplicative correction: ${String.format(java.util.Locale.ROOT, "%.3f", multiplicativeCorrection)}")
                }
                if (additiveCorrection != null) {
                    recs.add("Estimated additive correction: ${String.format(java.util.Locale.ROOT, "%.1f", additiveCorrection)} kg/h")
                }
            }
            ErrorType.INSUFFICIENT_DATA -> {
                recs.add("Insufficient data for classification. Log more operating points with both mshfm_w and msdk_w.")
            }
        }

        // ── VE Model Suggestions ──────────────────────────────────────
        if (kfurlSuggestion != null && kfurlSuggestion.errorReductionPercent > 2.0) {
            recs.add("")
            recs.add("── VE Model Suggestions (from pressure data) ──")
            recs.add("KFURL: current ~${String.format(java.util.Locale.ROOT, "%.4f", currentKfurl)}, " +
                "suggested ${String.format(java.util.Locale.ROOT, "%.4f", kfurlSuggestion.optimalKfurl)} " +
                "(${String.format(java.util.Locale.ROOT, "%.1f", kfurlSuggestion.errorReductionPercent)}% VE error reduction)")
            val perRpm = kfurlSuggestion.perRpmValues
            if (perRpm != null && perRpm.size >= 2) {
                val range = perRpm.maxOf { it.second } - perRpm.minOf { it.second }
                if (range > 0.005) {
                    recs.add("KFURL varies with RPM (range ${String.format(java.util.Locale.ROOT, "%.4f", range)}):")
                    for ((rpm, kfurl) in perRpm) {
                        recs.add("  ${rpm.toInt()} RPM → ${String.format(java.util.Locale.ROOT, "%.4f", kfurl)}")
                    }
                }
            }
        }

        if (kfprgSuggestion != null && kfprgSuggestion.errorReductionPercent > 2.0) {
            recs.add("KFPRG: current ~${String.format(java.util.Locale.ROOT, "%.0f", DEFAULT_KFPRG)} hPa, " +
                "suggested ${String.format(java.util.Locale.ROOT, "%.0f", kfprgSuggestion.optimalKfprg)} hPa " +
                "(${String.format(java.util.Locale.ROOT, "%.1f", kfprgSuggestion.errorReductionPercent)}% VE error reduction)")
            recs.add("INFO: Alpha-n data includes part-throttle points — KFPRG suggestion may be more " +
                "accurate than WOT-only Optimizer results (residual gas is dominant at low load).")
            val perRpm = kfprgSuggestion.perRpmValues
            if (perRpm != null && perRpm.size >= 2) {
                val range = perRpm.maxOf { it.second } - perRpm.minOf { it.second }
                if (range > 5.0) {
                    recs.add("KFPRG varies with RPM (range ${String.format(java.util.Locale.ROOT, "%.0f", range)} hPa):")
                    for ((rpm, kfprg) in perRpm) {
                        recs.add("  ${rpm.toInt()} RPM → ${String.format(java.util.Locale.ROOT, "%.0f", kfprg)} hPa")
                    }
                }
            }
        }

        if (kfpbrkCorrections != null && kfpbrkCorrections.any { abs(it.correctionFactor - 1.0) > 0.02 }) {
            recs.add("KFPBRK per-RPM correction factors:")
            for (c in kfpbrkCorrections) {
                val confLabel = when (c.confidence) {
                    Confidence.HIGH -> "HIGH"
                    Confidence.MEDIUM -> "MEDIUM"
                    Confidence.LOW -> "LOW"
                }
                recs.add("  ${c.rpmCenter.toInt()} RPM → ×${String.format(java.util.Locale.ROOT, "%.3f", c.correctionFactor)} " +
                    "(${c.sampleCount} samples, $confLabel confidence)")
            }
            recs.add("WARNING: KFPBRK suggestions are preliminary — verify with Optimizer WOT logs for higher confidence.")
        }

        if (!hasPressureData && severity != Severity.GOOD) {
            recs.add("")
            recs.add("INFO: Log pvdks_w and pus_w to enable VE model suggestions (KFURL, KFPRG, KFPBRK corrections).")
        }

        // Always add the WDKUGDN clarification
        if (severity != Severity.GOOD) {
            recs.add("")
            recs.add("WARNING: Do NOT adjust WDKUGDN to fix alpha-n accuracy. WDKUGDN defines the throttle " +
                "body choke point — only change it if you've changed the physical throttle body diameter. " +
                "See documentation/me7-alpha-n-calibration.md for details.")
        }

        return recs
    }
}

