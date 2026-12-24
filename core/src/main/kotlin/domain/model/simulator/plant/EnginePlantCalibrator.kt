package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.model.logplotter.VehicleDynoProfile
import domain.model.rlsol.Rlsol
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * System identification engine that fits an [EnginePlantModel] directly from a car's
 * real historical logs paired with its baseline [EcuCalibrationSnapshot].
 *
 * Works identically for ME7 and MED17 and degrades gracefully to physically grounded
 * defaults if logs are sparse or missing optional channels.
 */
object EnginePlantCalibrator {

    private val RPM_GRID = DoubleArray(25) { 1250.0 + it * 250.0 } // 1250..7250 RPM
    private val FUEL_RPM_GRID = doubleArrayOf(1500.0, 2250.0, 3000.0, 3750.0, 4500.0, 5250.0, 6000.0, 6750.0)
    private val FUEL_LOAD_GRID = doubleArrayOf(25.0, 50.0, 75.0, 100.0, 140.0, 180.0, 230.0, 290.0, 350.0, 420.0)
    private val KNOCK_RPM_GRID = doubleArrayOf(2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0)
    private val KNOCK_LOAD_GRID = doubleArrayOf(60.0, 90.0, 120.0, 155.0, 190.0, 230.0, 280.0, 340.0, 420.0)

    /**
     * Fit all physical sub-models from [samples] recorded on [baseCalibration].
     *
     * When [samples] have no active WGDC variation (e.g. a spring-pressure-only tune where
     * `KFLDRL` was zeroed), [supplementalTurboSamples] from earlier N75-active logs of the same
     * car may be supplied to identify the physical turbocharger's `boost = f(RPM, WGDC)` slope
     * without affecting the base revision's fueling, VE, dyno, or knock calibration.
     */
    fun calibrate(
        samples: List<EngineLogSample>,
        baseCalibration: EcuCalibrationSnapshot,
        supplementalTurboSamples: List<EngineLogSample> = emptyList(),
        supplementalTurboSourceNote: String? = null,
        dynoProfile: VehicleDynoProfile = VehicleDynoProfile.defaultFor(baseCalibration.platform)
    ): EnginePlantModel {
        val warnings = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val pulls = PlantLogLoader.segmentWotPulls(samples)
        val wotSamples = samples.filter { it.isWot }

        val refBaro = medianOrNull(samples.map { it.baroMbar }.filter { it.isFinite() && it in 600.0..1150.0 }) ?: 1013.0
        val refIat = medianOrNull(samples.map { it.iatC }.filter { it.isFinite() && it in -20.0..110.0 }) ?: 25.0

        val turboAll = if (supplementalTurboSamples.isNotEmpty()) samples + supplementalTurboSamples else samples
        val turboWot = if (supplementalTurboSamples.isNotEmpty()) wotSamples + supplementalTurboSamples.filter { it.isWot } else wotSamples
        val turboPulls = if (supplementalTurboSamples.isNotEmpty()) pulls + PlantLogLoader.segmentWotPulls(supplementalTurboSamples) else pulls
        val baseKfldrlZeroed = baseCalibration.kfldrl?.let { map ->
            val maxCell = map.zAxis.flatMap { row -> row.asList() }.filter { it.isFinite() }.maxOrNull()
            maxCell != null && maxCell <= 1.0
        } ?: false

        val turbo = fitTurboPlant(
            allSamples = turboAll,
            wotSamples = turboWot,
            pulls = turboPulls,
            refBaro = refBaro,
            refIat = refIat,
            baseKfldrlZeroed = baseKfldrlZeroed,
            warnings = warnings,
            notes = notes
        )
        if (supplementalTurboSamples.isNotEmpty() && !turbo.isExternalBoostControl && !supplementalTurboSourceNote.isNullOrBlank()) {
            notes += supplementalTurboSourceNote
        }
        val airflow = fitAirflowPlant(wotSamples, samples, baseCalibration, warnings)
        val fueling = fitFuelingPlant(samples, baseCalibration.platform, warnings)
        val dyno = fitDynoPlant(pulls, wotSamples, baseCalibration, dynoProfile, refBaro, refIat, warnings)
        val knock = fitKnockEnvelope(samples)

        val validRpms = wotSamples.map { it.rpm }.filter { it.isFinite() }
        val maxRelBoost = wotSamples.map { it.relativeBoostMbar }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val maxLoggedLoad = wotSamples.map { it.actualLoadPct }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val knockActiveCount = samples.count { it.maxKnockRetardDeg >= 0.75 && it.rpm >= 1800.0 }
        val refEthanolPct = medianOrNull(samples.map { it.ethanolPct }.filter { it.isFinite() && it in 0.0..100.0 })
        if (refEthanolPct != null) {
            notes += "Logged fuel: E${String.format(Locale.ROOT, "%.0f", refEthanolPct)}"
        }
        warnings += ecu.registry.EcuModules.forPlatform(baseCalibration.platform)
            .simulator.checkCalibrationWarnings(baseCalibration, refEthanolPct)

        // Flag obvious Base BIN <-> Log mismatches (e.g. a stock BIN paired with Stage 3 logs)
        if (wotSamples.size >= 15 && maxLoggedLoad > 120.0) {
            val baseLoadCeiling = ecu.registry.EcuModules.forPlatform(baseCalibration.platform)
                .simulator.baseLoadCeilingPct(baseCalibration, rpm = 5000.0, refIatC = refIat, gear = 3)
            if (baseLoadCeiling != null && maxLoggedLoad > baseLoadCeiling * 1.25) {
                warnings += "Logged peak load (${String.format(Locale.ROOT, "%.0f", maxLoggedLoad)}%) exceeds " +
                    "Base BIN ceiling (~${String.format(Locale.ROOT, "%.0f", baseLoadCeiling)}%) — verify Base BIN matches the logs."
            }
        }

        val summary = PlantCalibrationSummary(
            totalSamples = samples.size,
            wotSamples = wotSamples.size,
            wotPullCount = pulls.size,
            fuelSamples = fueling.fuelSampleCount,
            knockActiveSamples = knockActiveCount,
            boostRmseMbar = turbo.boostRmseMbar,
            loadRmsePct = airflow.loadRmsePct,
            minLoggedRpm = validRpms.minOrNull() ?: 2500.0,
            maxLoggedRpm = validRpms.maxOrNull() ?: 6500.0,
            maxLoggedBoostMbar = maxRelBoost,
            refBaroMbar = refBaro,
            refIatC = refIat,
            dominantGear = dyno.calibratedGear,
            warnings = warnings,
            notes = notes,
            refEthanolPct = refEthanolPct
        )

        return EnginePlantModel(
            platform = baseCalibration.platform,
            baseCalibration = baseCalibration,
            turbo = turbo,
            airflow = airflow,
            fueling = fueling,
            dyno = dyno,
            knock = knock,
            summary = summary
        )
    }

    // ── 1. Turbo / Boost Plant Identification ────────────────────────────

    private fun fitTurboPlant(
        allSamples: List<EngineLogSample>,
        wotSamples: List<EngineLogSample>,
        pulls: List<LoggedWotPull>,
        refBaro: Double,
        refIat: Double,
        baseKfldrlZeroed: Boolean,
        warnings: MutableList<String>,
        notes: MutableList<String>
    ): TurboPlantModel {
        // Use positive-boost WOT & high-load samples with valid WGDC + MAP
        val boostPts = (if (wotSamples.size >= 20) wotSamples else allSamples).filter { s ->
            s.rpm.isFinite() && s.rpm in 1200.0..7800.0 &&
                s.wgdcPct.isFinite() && s.wgdcPct in 0.0..100.0 &&
                s.actualMapMbar.isFinite() && s.actualMapMbar > s.baroMbar - 50.0 &&
                s.throttlePct.isFinite() && s.throttlePct >= 50.0
        }

        if (boostPts.size < 10) {
            warnings += "Insufficient boosted WGDC samples (${boostPts.size}); using default turbo curve."
            val p0 = DoubleArray(RPM_GRID.size) { i ->
                val rpm = RPM_GRID[i]
                (450.0 * ((rpm - 1500.0) / 1500.0).coerceIn(0.15, 1.0))
            }
            val ku = DoubleArray(RPM_GRID.size) { 14.0 }
            val pMax = DoubleArray(RPM_GRID.size) { 2400.0 }
            return TurboPlantModel(RPM_GRID, p0, ku, pMax, 0.28, 0.14, refBaro, refIat, Double.NaN)
        }

        // Pre-compute local dp/dt and time-since-pull-start per sample so steep initial tip-in
        // transients don't contaminate the steady-state boost curve (double-lagging).
        val dpDtBySample = IdentityHashMap<EngineLogSample, Double>()
        val pullElapsedBySample = IdentityHashMap<EngineLogSample, Double>()
        for (pull in pulls) {
            val pts = pull.samples
            if (pts.isEmpty()) continue
            val t0 = pts.first().timeSec
            for (i in pts.indices) {
                pullElapsedBySample[pts[i]] = pts[i].timeSec - t0
                if (i > 0) {
                    val dt = pts[i].timeSec - pts[i - 1].timeSec
                    if (dt in 0.005..0.25 && pts[i].actualMapMbar.isFinite() && pts[i - 1].actualMapMbar.isFinite()) {
                        dpDtBySample[pts[i]] = (pts[i].actualMapMbar - pts[i - 1].actualMapMbar) / dt
                    }
                }
            }
        }

        // Detect external / manual boost controller vs a spring-pressure-only base tune (zeroed KFLDRL):
        // If logged WGDC stays flat near 0-15% under boost AND KFLDRL was NOT intentionally zeroed,
        // treat as external/manual boost control. When KFLDRL IS zeroed on the base BIN, keep N75
        // simulation active so enabling KFLDRL on a candidate BIN responds realistically.
        val wgdcValues = boostPts.map { it.wgdcPct }
        val wgdcMin = wgdcValues.minOrNull() ?: 0.0
        val wgdcMax = wgdcValues.maxOrNull() ?: 0.0
        val overallMaxRel = boostPts.maxOfOrNull { (it.actualMapMbar - it.baroMbar).coerceAtLeast(0.0) } ?: 0.0
        val flatLowWgdc = overallMaxRel > 600.0 && wgdcMax <= 15.0 && (wgdcMax - wgdcMin) < 5.0
        val isSpringOnlyZeroKfldrl = flatLowWgdc && baseKfldrlZeroed
        val isExternalBoost = flatLowWgdc && !baseKfldrlZeroed
        if (isExternalBoost) {
            warnings += "Logged WGDC stayed near ${String.format(Locale.ROOT, "%.0f", wgdcMax)}% under boost — " +
                "calibrated as external/fixed boost control (KFLDRL/KFLDIMX edits will not change boost)."
        } else if (isSpringOnlyZeroKfldrl) {
            notes += "Base BIN has KFLDRL zeroed (0% WGDC logged) — spring boost calibrated from logs; " +
                "using prior WGDC slope for N75-enabled candidates."
        }

        val priorCrack = 420.0
        val priorGain = 14.0

        fun fitSteadySurface(tauForRpm: (Double) -> Double): Triple<DoubleArray, DoubleArray, DoubleArray> {
            val p0Arr = DoubleArray(RPM_GRID.size)
            val kuArr = DoubleArray(RPM_GRID.size)
            val pMaxArr = DoubleArray(RPM_GRID.size)
            val observed = BooleanArray(RPM_GRID.size)

            for (idx in RPM_GRID.indices) {
                val rpmBin = RPM_GRID[idx]
                // Check whether this RPM bin has enough near-steady points so steep spool-up ramps
                // don't drag the steady-state curve low.
                var steadyCount = 0
                for (s in boostPts) {
                    if (abs(s.rpm - rpmBin) <= 500.0) {
                        val dp = dpDtBySample[s] ?: 0.0
                        val elapsed = pullElapsedBySample[s] ?: 1.0
                        if (abs(dp) <= 500.0 && elapsed >= 0.25) steadyCount++
                    }
                }

                var sw = 0.0
                var su = 0.0
                var sp = 0.0
                var suu = 0.0
                var sup = 0.0
                var lowW = 0.0
                var lowP = 0.0
                var highW = 0.0
                var highU = 0.0
                var highP = 0.0
                var localMaxBoost = 0.0

                for (s in boostPts) {
                    val dist = abs(s.rpm - rpmBin)
                    if (dist > 750.0) continue
                    val dpDt = dpDtBySample[s] ?: 0.0
                    val elapsed = pullElapsedBySample[s] ?: 1.0
                    val rawRel = (s.actualMapMbar - s.baroMbar).coerceAtLeast(0.0)
                    // Heavily down-weight initial tip-in lag and steep spool-up transients when settled data exists
                    val transientWeight = when {
                        elapsed < 0.25 && steadyCount >= 4 -> 0.10
                        abs(dpDt) > 650.0 && steadyCount >= 4 -> 0.15
                        abs(dpDt) > 650.0 -> 0.45
                        else -> 1.0
                    }
                    val w = gaussianWeight(dist, 280.0) * transientWeight
                    val u = s.wgdcPct
                    val leadComp = (dpDt.coerceIn(-400.0, 2800.0) * tauForRpm(s.rpm))
                    val pRelSs = (rawRel + leadComp).coerceIn(0.0, 4500.0)
                    sw += w
                    su += w * u
                    sp += w * pRelSs
                    suu += w * u * u
                    sup += w * u * pRelSs
                    if (u <= 5.0) {
                        lowW += w
                        lowP += w * pRelSs
                    } else if (u >= 25.0) {
                        highW += w
                        highU += w * u
                        highP += w * pRelSs
                    }
                    if (dist <= 600.0 && rawRel > localMaxBoost) localMaxBoost = rawRel
                }

                if (sw >= 0.8) {
                    observed[idx] = true
                    val uBar = su / sw
                    val pBar = sp / sw
                    val spoolFloor = ((rpmBin - 1500.0) / 1400.0).coerceIn(0.25, 1.0)
                    if (isExternalBoost) {
                        p0Arr[idx] = pBar.coerceIn(0.0, 4200.0)
                        kuArr[idx] = 0.0
                        pMaxArr[idx] = max(localMaxBoost * 1.15, pBar * 1.10).coerceIn(1200.0, 4500.0)
                    } else if (isSpringOnlyZeroKfldrl) {
                        val p0 = pBar.coerceIn(0.0, 4200.0)
                        val ku = (priorGain * 0.70 * spoolFloor).coerceIn(4.0, 20.0)
                        p0Arr[idx] = p0
                        kuArr[idx] = ku
                        pMaxArr[idx] = max(localMaxBoost * 1.35, p0 + ku * 95.0).coerceIn(1200.0, 4500.0)
                    } else if (lowW >= 0.8) {
                        // Direct 0%-WGDC spring pressure observations exist in this RPM bin (e.g., from a
                        // zeroed-KFLDRL baseline or high-RPM PID taper): preserve the measured spring boost
                        // instead of artificially clamping p0 down, and fit ku directly to active-WGDC points.
                        val p0 = (lowP / lowW).coerceIn(0.0, 4200.0)
                        val ku = if (highW >= 0.8) {
                            val hU = (highU / highW).coerceAtLeast(15.0)
                            val hP = highP / highW
                            ((hP - p0) / hU).coerceIn(3.5 * spoolFloor, 35.0)
                        } else {
                            (priorGain * 0.65 * spoolFloor).coerceIn(4.0, 20.0)
                        }
                        p0Arr[idx] = p0
                        kuArr[idx] = ku
                        pMaxArr[idx] = max(localMaxBoost * 1.40, p0 + ku * 95.0).coerceIn(1200.0, 4500.0)
                    } else {
                        val varU = (suu / sw) - uBar * uBar
                        val covUP = (sup / sw) - uBar * pBar

                        // Ridge-regularized slope toward priorGain so narrow WGDC clusters never invert or explode
                        val ridgeLambda = 80.0
                        val rawGain = (covUP + ridgeLambda * priorGain / max(sw, 1.0)) / (varU + ridgeLambda / max(sw, 1.0))
                        val ku = rawGain.coerceIn(5.0 * spoolFloor, 35.0)

                        // Anchor intercept to pass through the observed centroid (uBar, pBar).
                        // Under active N75 control (uBar >= 35%), closed-loop PID pullback at peak boost
                        // creates negative cov(u, p) that would collapse ku and inflate p0 to 90% of peak boost;
                        // bound spring pressure p0 physically when N75 is active, while keeping full headroom
                        // for low-WGDC / stiff-spring / hybrid-MBC setups (uBar < 25%).
                        val maxSpringP0 = when {
                            uBar >= 35.0 -> min(1200.0, pBar * 0.55)
                            uBar >= 20.0 -> min(2000.0, pBar * 0.78)
                            else -> 3800.0
                        }.coerceAtLeast(0.0)
                        val p0 = (pBar - ku * uBar).coerceIn(0.0, maxSpringP0)
                        val finalKu = if (uBar > 5.0 && (p0 == 0.0 || p0 == maxSpringP0)) {
                            ((pBar - p0) / uBar).coerceIn(5.0, 42.0)
                        } else ku

                        p0Arr[idx] = p0
                        kuArr[idx] = finalKu
                        val headroomMax = max(localMaxBoost * 1.45, p0 + finalKu * 95.0)
                        pMaxArr[idx] = headroomMax.coerceIn(1200.0, 4500.0)
                    }
                }
            }

            // Fill unobserved RPM bins by carrying forward the car's own fitted envelope instead of
            // dropping high-RPM bins back to generic stock-turbo defaults!
            val firstObs = observed.indexOfFirst { it }
            val lastObs = observed.indexOfLast { it }
            if (firstObs < 0) {
                for (i in RPM_GRID.indices) {
                    val spoolFactor = ((RPM_GRID[i] - 1500.0) / 1500.0).coerceIn(0.15, 1.0)
                    p0Arr[i] = priorCrack * spoolFactor
                    kuArr[i] = if (isExternalBoost) 0.0 else priorGain * spoolFactor
                    pMaxArr[i] = 2400.0
                }
            } else {
                // Below lowest observed RPM: ramp smoothly down toward zero boost at idle/1200 RPM
                for (i in 0 until firstObs) {
                    val frac = ((RPM_GRID[i] - 1200.0) / max(RPM_GRID[firstObs] - 1200.0, 500.0)).coerceIn(0.05, 1.0)
                    p0Arr[i] = p0Arr[firstObs] * frac
                    kuArr[i] = kuArr[firstObs] * frac
                    pMaxArr[i] = pMaxArr[firstObs]
                }
                // Above highest observed RPM: carry forward with mild high-RPM flow taper (2% per 500 RPM)
                for (i in (lastObs + 1) until RPM_GRID.size) {
                    val stepsAbove = (RPM_GRID[i] - RPM_GRID[lastObs]) / 500.0
                    val taper = (1.0 - 0.02 * stepsAbove).coerceIn(0.85, 1.0)
                    p0Arr[i] = p0Arr[lastObs] * taper
                    kuArr[i] = kuArr[lastObs] * taper
                    pMaxArr[i] = pMaxArr[lastObs]
                }
                // Interior gaps (rare): linearly interpolate between nearest observed neighbors
                for (i in (firstObs + 1) until lastObs) {
                    if (observed[i]) continue
                    var l = i - 1
                    while (l > firstObs && !observed[l]) l--
                    var r = i + 1
                    while (r < lastObs && !observed[r]) r++
                    val f = (i - l).toDouble() / max(r - l, 1)
                    p0Arr[i] = p0Arr[l] + (p0Arr[r] - p0Arr[l]) * f
                    kuArr[i] = kuArr[l] + (kuArr[r] - kuArr[l]) * f
                    pMaxArr[i] = pMaxArr[l] + (pMaxArr[r] - pMaxArr[l]) * f
                }
            }

            smooth1d(p0Arr)
            smooth1d(kuArr)
            smooth1d(pMaxArr)
            return Triple(p0Arr, kuArr, pMaxArr)
        }

        // Pass 1: provisional steady surface with conservative lead comp -> identify actual tauLow & tauHigh
        val (p0Pass1, kuPass1, pMaxPass1) = fitSteadySurface { 0.18 }
        val provisional = TurboPlantModel(
            RPM_GRID, p0Pass1, kuPass1, pMaxPass1, 0.25, 0.14, refBaro, refIat, 0.0, isExternalBoost
        )

        val lowRpmTaus = mutableListOf<Double>()
        val highRpmTaus = mutableListOf<Double>()
        for (pull in pulls) {
            val pts = pull.samples
            for (i in 1 until pts.size) {
                val prev = pts[i - 1]
                val cur = pts[i]
                val dt = cur.timeSec - prev.timeSec
                if (dt !in 0.005..0.25) continue
                if (!cur.actualMapMbar.isFinite() || !prev.actualMapMbar.isFinite() || !cur.wgdcPct.isFinite()) continue
                val dpDt = (cur.actualMapMbar - prev.actualMapMbar) / dt
                val pSs = provisional.steadyStateAbsPressure(cur.rpm, cur.wgdcPct, cur.baroMbar, cur.iatC)
                val gap = pSs - cur.actualMapMbar
                if (dpDt > 250.0 && gap > 80.0) {
                    val tau = (gap / dpDt).coerceIn(0.06, 1.0)
                    if (cur.rpm < 3600.0) lowRpmTaus += tau else highRpmTaus += tau
                }
            }
        }

        val tauLow = (medianOrNull(lowRpmTaus) ?: 0.26).coerceIn(0.08, 0.60)
        val tauHigh = (medianOrNull(highRpmTaus) ?: 0.14).coerceIn(0.06, 0.40)

        // Pass 2: refine steady-state boost surface using bounded fitted tau(RPM) so steep low-RPM
        // spool ramps cannot over-inflate steady-state boost.
        val (springBoost, wgdcGain, maxRelBoost) = fitSteadySurface { rpm ->
            val blend = ((rpm - 2600.0) / 1400.0).coerceIn(0.0, 1.0)
            (tauLow + (tauHigh - tauLow) * blend).coerceAtMost(0.22)
        }

        // Compute open-loop replay RMSE across all logged WOT pulls to quantify plant accuracy
        val fitted = TurboPlantModel(
            RPM_GRID, springBoost, wgdcGain, maxRelBoost, tauLow, tauHigh, refBaro, refIat, 0.0, isExternalBoost
        )
        var sqErrSum = 0.0
        var rmseCount = 0
        for (pull in pulls) {
            val pts = pull.samples.filter { it.actualMapMbar.isFinite() && it.wgdcPct.isFinite() }
            if (pts.size < 5) continue
            var pSim = pts.first().actualMapMbar
            for (i in 1 until pts.size) {
                val dt = (pts[i].timeSec - pts[i - 1].timeSec).coerceIn(0.005, 0.25)
                val pSs = fitted.steadyStateAbsPressure(pts[i].rpm, pts[i].wgdcPct, pts[i].baroMbar, pts[i].iatC)
                val alpha = (dt / fitted.tauSec(pts[i].rpm)).coerceIn(0.0, 1.0)
                pSim += (pSs - pSim) * alpha
                val err = pSim - pts[i].actualMapMbar
                sqErrSum += err * err
                rmseCount++
            }
        }
        val boostRmse = if (rmseCount > 0) sqrt(sqErrSum / rmseCount) else Double.NaN
        return fitted.copy(boostRmseMbar = boostRmse)
    }

    // ── 2. Airflow / VE Plant Identification ─────────────────────────────

    private fun fitAirflowPlant(
        wotSamples: List<EngineLogSample>,
        allSamples: List<EngineLogSample>,
        baseCal: EcuCalibrationSnapshot,
        warnings: MutableList<String>
    ): AirflowPlantModel {
        val me7Cal = baseCal.toMe7CalibrationSet()
        val src = if (wotSamples.size >= 15) wotSamples else allSamples
        val validVe = src.filter {
            it.rpm.isFinite() && it.rpm >= 1500.0 &&
                it.actualMapMbar.isFinite() && it.actualMapMbar > 300.0 &&
                it.actualLoadPct.isFinite() && it.actualLoadPct > 15.0
        }

        // Adaptive VE identification (MED17): fit logged fupsrls_w and pbrints_w across RPM when present
        var med17FupsByRpm: DoubleArray? = null
        var med17PbrintsByRpm: DoubleArray? = null
        if (ecu.registry.EcuModules.forPlatform(baseCal.platform).physics.usesAdaptiveVeModel) {
            val fupsPts = validVe.filter { it.fupsrls.isFinite() && it.fupsrls in 0.03..0.25 }
            if (fupsPts.size >= 10) {
                val fupsArr = DoubleArray(RPM_GRID.size)
                val fupsObs = BooleanArray(RPM_GRID.size)
                for (idx in RPM_GRID.indices) {
                    val rpmBin = RPM_GRID[idx]
                    var sw = 0.0
                    var sf = 0.0
                    for (s in fupsPts) {
                        val dist = abs(s.rpm - rpmBin)
                        if (dist > 1200.0) continue
                        val w = gaussianWeight(dist, 450.0)
                        sw += w
                        sf += w * s.fupsrls
                    }
                    if (sw > 0.5) {
                        fupsObs[idx] = true
                        fupsArr[idx] = (sf / sw).coerceIn(0.04, 0.22)
                    }
                }
                val fFirst = fupsObs.indexOfFirst { it }
                val fLast = fupsObs.indexOfLast { it }
                if (fFirst >= 0) {
                    for (i in 0 until fFirst) fupsArr[i] = fupsArr[fFirst]
                    for (i in (fLast + 1) until RPM_GRID.size) fupsArr[i] = fupsArr[fLast]
                    for (i in (fFirst + 1) until fLast) {
                        if (!fupsObs[i]) fupsArr[i] = fupsArr[i - 1]
                    }
                    smooth1d(fupsArr)
                    med17FupsByRpm = fupsArr
                }

                val pbPts = validVe.filter { it.pbrintsMbar.isFinite() && it.pbrintsMbar in 0.0..1200.0 }
                if (pbPts.size >= 10) {
                    val pbArr = DoubleArray(RPM_GRID.size)
                    val pbObs = BooleanArray(RPM_GRID.size)
                    for (idx in RPM_GRID.indices) {
                        val rpmBin = RPM_GRID[idx]
                        var sw = 0.0
                        var sp = 0.0
                        for (s in pbPts) {
                            val dist = abs(s.rpm - rpmBin)
                            if (dist > 1200.0) continue
                            val w = gaussianWeight(dist, 450.0)
                            sw += w
                            sp += w * s.pbrintsMbar
                        }
                        if (sw > 0.5) {
                            pbObs[idx] = true
                            pbArr[idx] = (sp / sw).coerceIn(0.0, 1000.0)
                        }
                    }
                    val pFirst = pbObs.indexOfFirst { it }
                    val pLast = pbObs.indexOfLast { it }
                    if (pFirst >= 0) {
                        for (i in 0 until pFirst) pbArr[i] = pbArr[pFirst]
                        for (i in (pLast + 1) until RPM_GRID.size) pbArr[i] = pbArr[pLast]
                        for (i in (pFirst + 1) until pLast) {
                            if (!pbObs[i]) pbArr[i] = pbArr[i - 1]
                        }
                        smooth1d(pbArr)
                        med17PbrintsByRpm = pbArr
                    }
                }
            }
        }

        val veRatios = validVe.map { s ->
            val modelRl = if (med17FupsByRpm != null) {
                val fups = interpolateGrid(RPM_GRID, med17FupsByRpm, s.rpm)
                val pb = med17PbrintsByRpm?.let { interpolateGrid(RPM_GRID, it, s.rpm) } ?: 0.0
                ((s.actualMapMbar - pb).coerceAtLeast(0.0)) * fups
            } else {
                Rlsol.rlsol(
                    pu = s.baroMbar,
                    ps = s.actualMapMbar,
                    tans = s.iatC,
                    tmot = s.coolantC,
                    kfurl = me7Cal.kfurlAt(s.rpm),
                    plsol = s.actualMapMbar,
                    kfprg = me7Cal.kfprgAt(s.rpm),
                    fpbrkds = me7Cal.kfpbrkAt(s.actualLoadPct.coerceIn(0.0, 480.0), s.rpm),
                    ftbr = baseCal.ftbrAt(s.rpm, s.actualLoadPct, s.iatC, s.coolantC)
                )
            }
            s.rpm to (if (modelRl > 5.0) (s.actualLoadPct / modelRl).coerceIn(0.50, 1.85) else 1.0)
        }

        val veObserved = BooleanArray(RPM_GRID.size)
        val veScale = DoubleArray(RPM_GRID.size) { idx ->
            val rpmBin = RPM_GRID[idx]
            var sw = 0.0
            var sr = 0.0
            for ((rpm, ratio) in veRatios) {
                val dist = abs(rpm - rpmBin)
                if (dist > 1200.0) continue
                val w = gaussianWeight(dist, 450.0)
                sw += w
                sr += w * ratio
            }
            if (sw > 0.5) {
                veObserved[idx] = true
                (sr / sw).coerceIn(0.55, 1.80)
            } else 1.0
        }
        // Carry forward nearest observed VE scale into unobserved high/low RPM bins
        val firstVe = veObserved.indexOfFirst { it }
        val lastVe = veObserved.indexOfLast { it }
        if (firstVe >= 0) {
            for (i in 0 until firstVe) veScale[i] = veScale[firstVe]
            for (i in (lastVe + 1) until RPM_GRID.size) veScale[i] = veScale[lastVe]
        }
        smooth1d(veScale)

        // Baseline logged WOT requested load envelope (for cars whose XDF omits LDRXN)
        val rlsolPts = wotSamples.filter { it.rpm.isFinite() && it.requestedLoadPct.isFinite() && it.requestedLoadPct > 30.0 }
        val hasRlsol = rlsolPts.size >= 10
        val rlsolObserved = BooleanArray(RPM_GRID.size)
        val wotRlsol = DoubleArray(RPM_GRID.size) { idx ->
            val rpmBin = RPM_GRID[idx]
            val near = rlsolPts.filter { abs(it.rpm - rpmBin) <= 450.0 }.map { it.requestedLoadPct }
            val med = medianOrNull(near)
            if (med != null) {
                rlsolObserved[idx] = true
                med
            } else {
                baseCal.ldrxnAt(rpmBin) ?: 180.0
            }
        }
        if (hasRlsol) {
            val fRl = rlsolObserved.indexOfFirst { it }
            val lRl = rlsolObserved.indexOfLast { it }
            if (fRl >= 0) {
                for (i in 0 until fRl) wotRlsol[i] = wotRlsol[fRl]
                for (i in (lRl + 1) until RPM_GRID.size) wotRlsol[i] = wotRlsol[lRl]
            }
            smooth1d(wotRlsol)
        }

        // Compute load RMSE
        val tempModel = AirflowPlantModel(
            rpmGrid = RPM_GRID,
            veScaleByRpm = veScale,
            loggedWotRlsolByRpm = wotRlsol,
            hasLoggedWotRlsol = hasRlsol,
            loadRmsePct = 0.0,
            displacementLiters = baseCal.displacementLiters,
            med17FupsrlsByRpm = med17FupsByRpm,
            med17PbrintsByRpm = med17PbrintsByRpm
        )
        var sqErr = 0.0
        var n = 0
        for (s in validVe) {
            val pred = tempModel.trueLoadPct(s.rpm, s.actualMapMbar, s.baroMbar, s.iatC, s.coolantC, baseCal)
            val err = pred - s.actualLoadPct
            sqErr += err * err
            n++
        }
        val loadRmse = if (n > 0) sqrt(sqErr / n) else Double.NaN
        if (validVe.size < 10) {
            warnings += "Limited load/MAP samples (${validVe.size}); using nominal Bosch VE model."
        }
        return tempModel.copy(loadRmsePct = loadRmse)
    }

    // ── 3. Fueling / Trim Plant Identification ───────────────────────────

    private fun fitFuelingPlant(
        samples: List<EngineLogSample>,
        platform: EcuPlatform,
        warnings: MutableList<String>
    ): FuelingPlantModel {
        // Compute effective base fuel trim factor per sample:
        // - Closed loop: fr_w * fra_w
        // - Wideband open loop: (actualLambda / targetLambda) * fr_w * fra_w
        data class FuelObs(val rpm: Double, val load: Double, val trimFactor: Double, val targetLambda: Double)

        val obs = mutableListOf<FuelObs>()
        var wotClosedLoopCount = 0
        var wotWithClFlagCount = 0
        for (s in samples) {
            if (!s.rpm.isFinite() || s.rpm < 900.0 || !s.actualLoadPct.isFinite() || s.actualLoadPct < 10.0) continue
            if (s.isWot && s.closedLoopActive != null) {
                wotWithClFlagCount++
                if (s.closedLoopActive) wotClosedLoopCount++
            }
            val fr = if (s.stftFactor.isFinite() && s.stftFactor in 0.65..1.40) s.stftFactor else 1.0
            val fra = if (s.ltftFactor.isFinite() && s.ltftFactor in 0.70..1.35) s.ltftFactor else 1.0
            val tgtLam = if (s.targetLambda.isFinite() && s.targetLambda in 0.65..1.10) s.targetLambda else Double.NaN
            val actLam = if (s.actualLambda.isFinite() && s.actualLambda in 0.60..1.25) s.actualLambda else Double.NaN

            val trimFactor = when {
                actLam.isFinite() && tgtLam.isFinite() -> (actLam / tgtLam) * fr * fra
                s.stftFactor.isFinite() && (s.closedLoopActive != false) -> fr * fra
                else -> continue
            }
            if (!trimFactor.isFinite() || trimFactor !in 0.65..1.45) continue
            obs += FuelObs(
                rpm = s.rpm,
                load = s.actualLoadPct,
                trimFactor = trimFactor,
                targetLambda = if (tgtLam.isFinite()) tgtLam else if (s.actualLoadPct > 110.0) 0.82 else 1.0
            )
        }

        val ecuModule = ecu.registry.EcuModules.forPlatform(platform)
        // Fit logged PFI share across FUEL_RPM_GRID on dual-injection platforms when InjSys_facPrtnPfiTar is present
        val pfiPts = samples.filter { it.rpm.isFinite() && it.pfiShareFrac.isFinite() && it.pfiShareFrac in 0.0..1.0 }
        val pfiShareByRpm: DoubleArray? = if (ecuModule.workflow.capabilities.hasDualInjection && pfiPts.size >= 10) {
            DoubleArray(FUEL_RPM_GRID.size) { r ->
                val rpmBin = FUEL_RPM_GRID[r]
                var sw = 0.0
                var sp = 0.0
                for (s in pfiPts) {
                    val dr = abs(s.rpm - rpmBin)
                    if (dr > 1200.0) continue
                    val w = gaussianWeight(dr, 500.0)
                    sw += w
                    sp += w * s.pfiShareFrac
                }
                if (sw > 0.25) (sp / sw).coerceIn(0.0, 1.0) else 0.45
            }
        } else null

        val refVBat = medianOrNull(samples.map { it.batteryVolts }.filter { it.isFinite() && it in 10.0..16.0 }) ?: 14.0
        val refEth = medianOrNull(samples.map { it.ethanolPct }.filter { it.isFinite() && it in 0.0..100.0 }) ?: 10.0
        val hasWidebandClosedLoopWot = ecuModule.simulator.wotWidebandClosedLoop ||
            (wotWithClFlagCount >= 10 && wotClosedLoopCount.toDouble() / wotWithClFlagCount > 0.5)

        val globalMedian = medianOrNull(obs.map { it.trimFactor }) ?: 1.0
        val trimGrid = Array(FUEL_RPM_GRID.size) { r ->
            DoubleArray(FUEL_LOAD_GRID.size) { l ->
                val rpmBin = FUEL_RPM_GRID[r]
                val loadBin = FUEL_LOAD_GRID[l]
                var sw = 0.0
                var st = 0.0
                for (o in obs) {
                    val dr = abs(o.rpm - rpmBin)
                    val dl = abs(o.load - loadBin)
                    if (dr > 1500.0 || dl > 70.0) continue
                    val w = gaussianWeight(dr, 550.0) * gaussianWeight(dl, 28.0)
                    sw += w
                    st += w * o.trimFactor
                }
                if (sw > 0.25) (st / sw).coerceIn(0.70, 1.40) else globalMedian
            }
        }

        val lambdaGrid = Array(FUEL_RPM_GRID.size) { r ->
            DoubleArray(FUEL_LOAD_GRID.size) { l ->
                val rpmBin = FUEL_RPM_GRID[r]
                val loadBin = FUEL_LOAD_GRID[l]
                var sw = 0.0
                var sl = 0.0
                for (o in obs) {
                    val dr = abs(o.rpm - rpmBin)
                    val dl = abs(o.load - loadBin)
                    if (dr > 1500.0 || dl > 70.0) continue
                    val w = gaussianWeight(dr, 650.0) * gaussianWeight(dl, 35.0)
                    sw += w
                    sl += w * o.targetLambda
                }
                if (sw > 0.25) (sl / sw).coerceIn(0.70, 1.02)
                else if (loadBin >= 130.0) 0.82 else if (loadBin >= 100.0) 0.90 else 1.0
            }
        }

        if (obs.size < 20) {
            warnings += "Limited fueling/trim samples (${obs.size}); fueling predictions use baseline defaults."
        }

        return FuelingPlantModel(
            rpmGrid = FUEL_RPM_GRID,
            loadGrid = FUEL_LOAD_GRID,
            baseTrimFactorGrid = trimGrid,
            targetLambdaGrid = lambdaGrid,
            globalMedianTrimFactor = globalMedian,
            fuelSampleCount = obs.size,
            hasWidebandClosedLoopWot = hasWidebandClosedLoopWot,
            pfiShareByRpm = pfiShareByRpm,
            refBatteryVolts = refVBat,
            refEthanolPct = refEth
        )
    }

    // ── 4. Virtual Dyno / Pull Kinematics Identification ─────────────────

    private fun fitDynoPlant(
        pulls: List<LoggedWotPull>,
        wotSamples: List<EngineLogSample>,
        baseCal: EcuCalibrationSnapshot,
        dynoProfile: VehicleDynoProfile,
        refBaroMbar: Double,
        refIatC: Double,
        warnings: MutableList<String>
    ): DynoPlantModel {
        // Default torque per % load from physical BMEP (~94 Nm per liter at 100% relative load)
        val nominalNmPerLoad = baseCal.displacementLiters * 0.94

        // Identify dominant gear (1..7 to preserve DQ500 7th gear) first so road-load kinematics use the right ratio
        val gearCounts = pulls.map { it.gear }.filter { it in 1..7 }.groupingBy { it }.eachCount()
        val dominantGear = gearCounts.maxByOrNull { it.value }?.key ?: dynoProfile.defaultGear

        // Priority 1: ECU-reported indicated/brake torque (CoETS_trqInrLeadCo on MED17) when not torque-spoofed
        val tqPts = wotSamples.filter {
            it.torqueNm.isFinite() && it.torqueNm in 80.0..850.0 &&
                it.actualLoadPct.isFinite() && it.actualLoadPct > 40.0
        }
        val medianTqRatio = medianOrNull(tqPts.map { it.torqueNm / it.actualLoadPct })
        val hasLoggedTorque = tqPts.size >= 15 && medianTqRatio != null &&
            medianTqRatio in (nominalNmPerLoad * 0.65)..(nominalNmPerLoad * 1.35)

        // Priority 2: Road-load acceleration kinematics (gearing, weight, tire diameter, velocity & timestamps —
        // matching VirtualDynoCalculator) when ECU torque is not logged (e.g. ME7).
        val kinPts = mutableListOf<Pair<Double, Double>>() // (rpm, crankNmPerLoad)
        if (!hasLoggedTorque && pulls.isNotEmpty()) {
            val airDensity = (refBaroMbar * 100.0) / (287.05 * (refIatC + 273.15).coerceAtLeast(220.0))
            val effMassKg = dynoProfile.totalMassKg * dynoProfile.rotatingInertiaFactor
            val aeroCoeff = 0.5 * airDensity *
                dynoProfile.dragCoefficientCd.coerceIn(0.15, 0.80) *
                dynoProfile.frontalAreaM2.coerceIn(0.8, 5.0)
            val rollForceN = dynoProfile.rollingResistanceCrr * dynoProfile.totalMassKg * 9.80665
            val lossKeep = (1.0 - dynoProfile.drivetrainLossPct.coerceIn(0.0, 40.0) / 100.0).coerceAtLeast(0.5)
            val wheelCircM = (dynoProfile.tireDiameterMm / 1000.0) * PI

            for (pull in pulls) {
                val gear = if (pull.gear in 1..7) pull.gear else dominantGear
                val totalRatio = dynoProfile.totalRatioForGear(gear) ?: continue
                val pts = pull.samples.filter {
                    it.rpm.isFinite() && it.rpm >= 1800.0 &&
                        it.actualLoadPct.isFinite() && it.actualLoadPct > 40.0
                }
                for (i in pts.indices) {
                    val j = (i + 1 until pts.size).firstOrNull { pts[it].timeSec - pts[i].timeSec >= 0.20 } ?: continue
                    val dt = pts[j].timeSec - pts[i].timeSec
                    val dRpm = pts[j].rpm - pts[i].rpm
                    if (dt !in 0.15..1.0 || dRpm < 50.0) continue
                    val midRpm = 0.5 * (pts[i].rpm + pts[j].rpm)
                    val midLoad = 0.5 * (pts[i].actualLoadPct + pts[j].actualLoadPct)
                    val useLoggedVss = pts[i].speedKmh.isFinite() && pts[j].speedKmh.isFinite() &&
                        pts[i].speedKmh > 15.0 && pts[j].speedKmh > pts[i].speedKmh
                    val v1 = if (useLoggedVss) pts[i].speedKmh / 3.6 else (pts[i].rpm / 60.0 / totalRatio) * wheelCircM
                    val v2 = if (useLoggedVss) pts[j].speedKmh / 3.6 else (pts[j].rpm / 60.0 / totalRatio) * wheelCircM
                    val vMid = 0.5 * (v1 + v2)
                    val aMs2 = (v2 - v1) / dt
                    if (vMid < 5.0 || aMs2 !in 0.15..16.0) continue
                    val fWheelN = effMassKg * aMs2 + aeroCoeff * vMid * vMid + rollForceN
                    val omega = midRpm * 2.0 * PI / 60.0
                    val crankTqNm = ((fWheelN * vMid) / lossKeep) / omega
                    if (crankTqNm in 80.0..1400.0) {
                        kinPts += midRpm to (crankTqNm / midLoad)
                    }
                }
            }
        }
        val kinMinRatio = nominalNmPerLoad * 0.65
        val kinMaxRatio = nominalNmPerLoad * 1.65
        val medianKinRatio = medianOrNull(kinPts.map { it.second })
        val hasRoadLoadKinematics = !hasLoggedTorque && kinPts.size >= 10 && medianKinRatio != null &&
            medianKinRatio in kinMinRatio..kinMaxRatio

        // Priority 3: MAF airflow fallback (~1.23 crank HP per g/s -> 8785 Nm·RPM/(g/s)) when neither
        // logged ECU torque nor road-load velocity/acceleration kinematics are available.
        val mafPts = if (!hasLoggedTorque && !hasRoadLoadKinematics) {
            wotSamples.filter {
                it.mafFlowGs.isFinite() && it.mafFlowGs > 30.0 &&
                    it.rpm.isFinite() && it.rpm >= 2000.0 &&
                    it.actualLoadPct.isFinite() && it.actualLoadPct > 40.0
            }.map { s ->
                s.rpm to ((s.mafFlowGs * 8785.0 / s.rpm) / s.actualLoadPct)
            }
        } else emptyList()
        val mafMinRatio = nominalNmPerLoad * 0.70
        val mafMaxRatio = nominalNmPerLoad * 1.45
        val medianMafRatio = medianOrNull(mafPts.map { it.second })
        val hasMafAirflowDyno = mafPts.size >= 15 && medianMafRatio != null &&
            medianMafRatio in mafMinRatio..mafMaxRatio

        val nmPerLoadByRpm = DoubleArray(RPM_GRID.size) { idx ->
            val rpmBin = RPM_GRID[idx]
            when {
                hasLoggedTorque -> {
                    var sw = 0.0
                    var st = 0.0
                    for (s in tqPts) {
                        val dist = abs(s.rpm - rpmBin)
                        if (dist > 1200.0) continue
                        val w = gaussianWeight(dist, 500.0)
                        sw += w
                        st += w * (s.torqueNm / s.actualLoadPct)
                    }
                    if (sw > 0.5) (st / sw).coerceIn(1.0, 5.0) else nominalNmPerLoad
                }
                hasRoadLoadKinematics -> {
                    var sw = 0.0
                    var st = 0.0
                    for ((r, ratio) in kinPts) {
                        val dist = abs(r - rpmBin)
                        if (dist > 1200.0) continue
                        val w = gaussianWeight(dist, 500.0)
                        sw += w
                        st += w * ratio.coerceIn(kinMinRatio, kinMaxRatio)
                    }
                    if (sw > 0.5) (st / sw).coerceIn(kinMinRatio, kinMaxRatio) else medianKinRatio!!
                }
                hasMafAirflowDyno -> {
                    var sw = 0.0
                    var st = 0.0
                    for ((r, ratio) in mafPts) {
                        val dist = abs(r - rpmBin)
                        if (dist > 1200.0) continue
                        val w = gaussianWeight(dist, 500.0)
                        sw += w
                        st += w * ratio.coerceIn(mafMinRatio, mafMaxRatio)
                    }
                    if (sw > 0.5) (st / sw).coerceIn(mafMinRatio, mafMaxRatio) else medianMafRatio!!
                }
                else -> {
                    // Slight natural volumetric/friction rolloff at very high RPM
                    val highRpmFactor = 1.0 - 0.06 * ((rpmBin - 5000.0).coerceAtLeast(0.0) / 2000.0)
                    nominalNmPerLoad * highRpmFactor
                }
            }
        }
        smooth1d(nmPerLoadByRpm)

        val gearPulls = pulls.filter { it.gear == dominantGear || dominantGear == 0 }.ifEmpty { pulls }

        val inertiaEstimates = mutableListOf<Double>()
        for (pull in gearPulls) {
            val pts = pull.samples.filter { it.rpm.isFinite() && it.actualLoadPct.isFinite() && it.actualLoadPct > 40.0 }
            // Use 0.25s window differences for low-noise d(RPM)/dt
            for (i in pts.indices) {
                val j = (i + 1 until pts.size).firstOrNull { pts[it].timeSec - pts[i].timeSec >= 0.20 } ?: continue
                val dt = pts[j].timeSec - pts[i].timeSec
                val dRpm = pts[j].rpm - pts[i].rpm
                if (dt !in 0.15..1.0 || dRpm < 50.0) continue
                val midRpm = 0.5 * (pts[i].rpm + pts[j].rpm)
                val midLoad = 0.5 * (pts[i].actualLoadPct + pts[j].actualLoadPct)
                val tq = interpolateGrid(RPM_GRID, nmPerLoadByRpm, midRpm) * midLoad
                val rpmK = midRpm / 1000.0
                val drag = 18.0 + 1.8 * rpmK * rpmK
                val netTq = (tq - drag).coerceAtLeast(30.0)
                val accel = dRpm / dt
                inertiaEstimates += (netTq / accel).coerceIn(0.20, 2.50)
            }
        }

        val calibratedFromPulls = inertiaEstimates.size >= 5
        val effInertia = medianOrNull(inertiaEstimates) ?: 0.65
        if (!calibratedFromPulls) {
            warnings += "No complete WOT pulls found for inertia fit; virtual dyno pull duration uses default 3rd-gear inertia."
        }

        return DynoPlantModel(
            rpmGrid = RPM_GRID,
            torqueNmPerLoadPct = nmPerLoadByRpm,
            effectiveInertiaNmPerRpmSec = effInertia,
            dragBaseNm = 18.0,
            dragQuadCoeff = 1.8,
            calibratedGear = dominantGear,
            calibratedFromLoggedTorque = hasLoggedTorque,
            calibratedFromLoggedPulls = calibratedFromPulls,
            platform = baseCal.platform
        )
    }

    // ── 5. Knock-Retard & Timing Envelope ────────────────────────────────

    private fun fitKnockEnvelope(samples: List<EngineLogSample>): KnockEnvelopeModel {
        val countGrid = Array(KNOCK_RPM_GRID.size) { IntArray(KNOCK_LOAD_GRID.size) }
        val activeGrid = Array(KNOCK_RPM_GRID.size) { IntArray(KNOCK_LOAD_GRID.size) }
        val maxKrGrid = Array(KNOCK_RPM_GRID.size) { DoubleArray(KNOCK_LOAD_GRID.size) }
        val timingLists = Array(KNOCK_RPM_GRID.size) { Array(KNOCK_LOAD_GRID.size) { mutableListOf<Double>() } }
        val maxLoadByRpm = DoubleArray(KNOCK_RPM_GRID.size)

        for (s in samples) {
            if (!s.rpm.isFinite() || s.rpm < 1500.0 || !s.actualLoadPct.isFinite() || s.actualLoadPct < 40.0) continue
            val r = nearestIndex(KNOCK_RPM_GRID, s.rpm)
            val l = nearestIndex(KNOCK_LOAD_GRID, s.actualLoadPct)
            countGrid[r][l]++
            if (s.maxKnockRetardDeg >= 0.75) activeGrid[r][l]++
            if (s.maxKnockRetardDeg > maxKrGrid[r][l]) maxKrGrid[r][l] = s.maxKnockRetardDeg
            if (s.timingDeg.isFinite()) timingLists[r][l] += s.timingDeg
            if (s.actualLoadPct > maxLoadByRpm[r]) maxLoadByRpm[r] = s.actualLoadPct
        }

        val cells = Array(KNOCK_RPM_GRID.size) { r ->
            Array(KNOCK_LOAD_GRID.size) { l ->
                KnockCellStats(
                    rpm = KNOCK_RPM_GRID[r],
                    loadPct = KNOCK_LOAD_GRID[l],
                    sampleCount = countGrid[r][l],
                    knockActiveCount = activeGrid[r][l],
                    maxKnockRetardDeg = maxKrGrid[r][l],
                    medianLoggedTimingDeg = medianOrNull(timingLists[r][l]) ?: Double.NaN
                )
            }
        }

        return KnockEnvelopeModel(
            rpmGrid = KNOCK_RPM_GRID,
            loadGrid = KNOCK_LOAD_GRID,
            cells = cells,
            maxLoggedLoadByRpm = maxLoadByRpm
        )
    }

    // ── Utilities ────────────────────────────────────────────────────────

    private fun medianOrNull(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val m = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[m] else 0.5 * (sorted[m - 1] + sorted[m])
    }

    private fun smooth1d(arr: DoubleArray) {
        if (arr.size < 3) return
        val copy = arr.copyOf()
        for (i in 1 until arr.size - 1) {
            arr[i] = 0.25 * copy[i - 1] + 0.50 * copy[i] + 0.25 * copy[i + 1]
        }
    }
}
