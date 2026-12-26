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

internal object OptimizerLogFilter {
    fun summarizeMed17FuelingHealth(
        rawMed17Values: Map<Med17LogFileContract.Header, List<Double>>?,
        minThrottleAngle: Double = 80.0,
        diHpfpCeilingMs: Double = 6.0,
        diHpfpPlatformLabel: String = if (diHpfpCeilingMs <= 5.2) "DNWA" else "DAZA"
    ): Med17FuelingHealthSummary? {
        if (rawMed17Values.isNullOrEmpty()) return null
        val rpmCol = rawMed17Values[Med17LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
        val wdkCol = rawMed17Values[Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val n = minOf(rpmCol.size, wdkCol.size)
        if (n == 0) return null

        val diCol = rawMed17Values[Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER].orEmpty()
        val pfiCol = rawMed17Values[Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER].orEmpty()
        val stftCol = rawMed17Values[Med17LogFileContract.Header.STFT_MIXED_COLUMN_HEADER].orEmpty()
        val actLamCol = rawMed17Values[Med17LogFileContract.Header.WIDE_BAND_O2_HEADER].orEmpty()
        val reqLamCol = rawMed17Values[Med17LogFileContract.Header.REQUESTED_LAMBDA_HEADER].orEmpty()
        val hpfpCol = rawMed17Values[Med17LogFileContract.Header.FUEL_PRESSURE_DIRECT_HEADER].orEmpty()

        val diVals = mutableListOf<Double>()
        var diOverSix = 0
        val pfiVals = mutableListOf<Double>()
        val stftPcts = mutableListOf<Double>()
        val lamErrors = mutableListOf<Double>()
        val hpfpBars = mutableListOf<Double>()

        for (i in 0 until n) {
            if (!rpmCol[i].isFinite() || !wdkCol[i].isFinite() || wdkCol[i] < minThrottleAngle) continue
            diCol.getOrNull(i)?.takeIf { it.isFinite() && it > 0.05 && it < 40.0 }?.let { di ->
                diVals.add(di)
                if (di > diHpfpCeilingMs) diOverSix++
            }
            pfiCol.getOrNull(i)?.takeIf { it.isFinite() && it >= 0.0 }?.let { raw ->
                val pct = if (raw <= 1.05) raw * 100.0 else raw.coerceIn(0.0, 100.0)
                pfiVals.add(pct)
            }
            stftCol.getOrNull(i)?.takeIf { it.isFinite() && it in 0.5..1.5 }?.let { mult ->
                stftPcts.add((mult - 1.0) * 100.0)
            }
            val act = actLamCol.getOrNull(i)
            val req = reqLamCol.getOrNull(i)
            if (act != null && req != null && act.isFinite() && req.isFinite() && act in 0.5..1.5 && req in 0.5..1.5) {
                lamErrors.add(act - req)
            }
            hpfpCol.getOrNull(i)?.takeIf { it.isFinite() && it > 5.0 }?.let { raw ->
                val bar = when {
                    raw in 5.0..40.0 -> raw * 10.0
                    raw > 1000.0 -> raw / 1000.0
                    else -> raw
                }
                if (bar in 30.0..400.0) hpfpBars.add(bar)
            }
        }

        val activeSwitch = domain.model.pfi.PfiShareCalculator.extractLoggedMapSwitch(rawMed17Values, minThrottleAngle)
        val ethanolPct = domain.model.pfi.PfiShareCalculator.extractLoggedEthanolPercent(rawMed17Values, minThrottleAngle)
        val maxDi = diVals.maxOrNull()
        val meanPfi = pfiVals.takeIf { it.isNotEmpty() }?.average()
        val meanStft = stftPcts.takeIf { it.isNotEmpty() }?.average()
        val meanLamErr = lamErrors.takeIf { it.isNotEmpty() }?.average()
        val minHpfp = hpfpBars.minOrNull()
        val maxHpfp = hpfpBars.maxOrNull()
        val hpfpDroop = if (minHpfp != null && maxHpfp != null && maxHpfp > 50.0) {
            ((maxHpfp - minHpfp) / maxHpfp * 100.0).coerceAtLeast(0.0)
        } else null

        if (activeSwitch == null && ethanolPct == null && maxDi == null && meanPfi == null &&
            meanStft == null && meanLamErr == null && minHpfp == null) {
            return null
        }

        val alerts = mutableListOf<String>()
        if (maxDi != null && maxDi > diHpfpCeilingMs) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "DI on-time peaked at %.2f ms (%d WOT samples > %.1f ms %s HPFP ceiling) — open Dual Injection → Split Calculator to auto-tune PFI share.",
                    maxDi, diOverSix, diHpfpCeilingMs, diHpfpPlatformLabel
                )
            )
        }
        if (hpfpDroop != null && hpfpDroop > 10.0 && minHpfp != null) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "HPFP rail pressure drooped %.1f%% (min %.0f bar) — shift more fuel to PFI or check HPFP headroom.",
                    hpfpDroop, minHpfp
                )
            )
        }
        if (meanStft != null && abs(meanStft) > 4.0) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "Mean WOT STFT is %+.1f%% — run Calibration → Fuel Trim (rk_w) to bring trims within ±3%%.",
                    meanStft
                )
            )
        }
        if (meanLamErr != null && meanLamErr > 0.03) {
            alerts.add(
                String.format(
                    java.util.Locale.ROOT,
                    "Wideband averaged %+.3f λ leaner than requested at WOT — verify fueling trims and injector headroom.",
                    meanLamErr
                )
            )
        }

        return Med17FuelingHealthSummary(
            activeMapSwitch = activeSwitch,
            ethanolPercent = ethanolPct,
            maxDiOnTimeMs = maxDi,
            diOverSixMsCount = diOverSix,
            diHpfpCeilingMs = diHpfpCeilingMs,
            meanWotPfiSharePct = meanPfi,
            meanWotStftPct = meanStft,
            meanWotLambdaError = meanLamErr,
            minHpfpBar = minHpfp,
            hpfpDroopPct = hpfpDroop,
            alerts = alerts
        )
    }


    fun filterWotEntriesWithOptionalData(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): FilteredLogData {
        val emptyResult = FilteredLogData(emptyList(), null, null, null, null)
        val rpms = values[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return emptyResult
        val requestedLoads = values[Me7LogFileContract.Header.REQUESTED_LOAD_HEADER] ?: return emptyResult
        val actualLoads = values[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] ?: return emptyResult
        val requestedMaps = values[Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER] ?: return emptyResult
        val actualMaps = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: return emptyResult
        val wgdcs = values[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER] ?: return emptyResult
        val throttleAngles = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return emptyResult
        val baroPressures = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: return emptyResult

        val altLoads = values[Me7LogFileContract.Header.ACTUAL_LOAD_HEADER]
        // ME7's 8-bit `rl` clips hard at 255 * 0.75 = 191.25%. On extreme 5120 / big-turbo builds
        // (5120-halved baro or 16-bit `rl_w` climbing above 275%), automatically switch to 16-bit `rl_w`
        // so VE/boost analysis sees true engine load while preserving the `rl` contract on classic logs.
        val is5120Baro = domain.model.me7.Hack5120Mode.detectHintFromBaro(baroPressures) != null
        val altSaturated = altLoads != null && altLoads.size == rpms.size &&
            actualLoads.indices.any { i ->
                throttleAngles[i] >= minThrottleAngle &&
                    altLoads[i] >= 190.5 &&
                    (actualLoads[i] > 275.0 || (is5120Baro && actualLoads[i] > altLoads[i] + 5.0))
            }
        val useAltLoads = altLoads != null && altLoads.size == rpms.size && !altSaturated

        val allMafValues = values[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]
        val hasMaf = allMafValues != null && allMafValues.size == rpms.size
        val allInjectorTimes = values[Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]
        val hasInjector = allInjectorTimes != null && allInjectorTimes.size == rpms.size
        val allMafVoltages = values[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]
        val hasMafVoltage = allMafVoltages != null && allMafVoltages.size == rpms.size

        // Optional enrichment signals for enhanced diagnostics
        val allTimestamps = values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]
        val hasTimestamps = allTimestamps != null && allTimestamps.size == rpms.size
        val allIntakeTemps = values[Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER]
        val hasIntakeTemp = allIntakeTemps != null && allIntakeTemps.size == rpms.size
        val allMaxPressures = values[Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER]
        val hasMaxPressure = allMaxPressures != null && allMaxPressures.size == rpms.size
        val allGears = values[Me7LogFileContract.Header.SELECTED_GEAR_HEADER]
        val hasGear = allGears != null && allGears.size == rpms.size
        val allRelativeRequests = values[Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER]
        val hasRelativeRequest = allRelativeRequests != null && allRelativeRequests.size == rpms.size

        val entries = mutableListOf<WotLogEntry>()
        val wotMaf = if (hasMaf) mutableListOf<Double>() else null
        val wotInjector = if (hasInjector) mutableListOf<Double>() else null
        val wotRpms = if (hasInjector) mutableListOf<Double>() else null
        val wotMafVoltages = if (hasMafVoltage) mutableListOf<Double>() else null

        for (i in rpms.indices) {
            if (throttleAngles[i] >= minThrottleAngle) {
                val iatVal = if (hasIntakeTemp) allIntakeTemps!![i].takeIf { it.isFinite() } ?: 20.0 else 20.0
                val maxPVal = if (hasMaxPressure) allMaxPressures!![i].takeIf { it.isFinite() && it > 0.0 } else null
                val gearVal = if (hasGear) allGears!![i].takeIf { it.isFinite() && it >= 1.0 }?.toInt() else null
                val tsVal = if (hasTimestamps) allTimestamps!![i].takeIf { it.isFinite() } else null
                entries.add(
                    WotLogEntry(
                        rpm = rpms[i],
                        requestedLoad = requestedLoads[i],
                        actualLoad = if (useAltLoads) altLoads!![i] else actualLoads[i],
                        requestedMap = requestedMaps[i],
                        actualMap = actualMaps[i],
                        barometricPressure = baroPressures[i],
                        wgdc = wgdcs[i],
                        throttleAngle = throttleAngles[i],
                        intakeAirTemp = iatVal,
                        maxRequestedPressure = maxPVal,
                        gear = gearVal,
                        loggedRelativeRequest = if (hasRelativeRequest) allRelativeRequests!![i].takeUnless { it.isNaN() } else null,
                        engineLoadRlW = actualLoads[i],
                        actualLoadSource = if (useAltLoads) Me7LogFileContract.ACTUAL_LOAD_LABEL else Me7LogFileContract.ENGINE_LOAD_LABEL,
                        timestampSec = tsVal,
                        loggedIntakeTemp = if (hasIntakeTemp) allIntakeTemps!![i].takeIf { it.isFinite() } else null
                    )
                )
                wotMaf?.add(allMafValues!![i])
                wotInjector?.add(allInjectorTimes!![i])
                wotRpms?.add(rpms[i])
                wotMafVoltages?.add(allMafVoltages!![i])
            }
        }

        return FilteredLogData(entries, wotMaf, wotInjector, wotRpms, wotMafVoltages)
    }

    fun filterWotEntries(
        values: Map<Me7LogFileContract.Header, List<Double>>,
        minThrottleAngle: Double = 80.0
    ): List<WotLogEntry> {
        return filterWotEntriesWithOptionalData(values, minThrottleAngle).wotEntries
    }

    // ── Phase 1 : Boost Control (KFLDRL + KFLDIMX) with MapDelta ──────

    /**
     * Auto-detect whether this BIN uses repurposed Feed-Forward Pre-Control (NefMoto topic 12352:
     * KFLDIMX rows are uniform across RPM so KFLDIMX maps plsolr_w → ldtvr_w and KFLDRL acts as the
     * 2D feed-forward WGDC map) or stock Bosch Linearized PID (RPM-varying KFLDIMX).
     */
    fun detectBoostControlMode(kfldimxMap: Map3d?, kfldrlMap: Map3d?): BoostControlMode {
        if (kfldrlMap == null || kfldimxMap == null) return BoostControlMode.BOSCH_LINEARIZED_PID
        val z = kfldimxMap.zAxis
        if (z.size < 2) return BoostControlMode.BOSCH_LINEARIZED_PID
        val cols = z[0].size
        if (cols < 2 || z.any { it.size != cols }) return BoostControlMode.BOSCH_LINEARIZED_PID

        val colMeans = DoubleArray(cols)
        for (c in 0 until cols) {
            var minV = Double.POSITIVE_INFINITY
            var maxV = Double.NEGATIVE_INFINITY
            var sum = 0.0
            var count = 0
            for (r in z.indices) {
                val v = z[r][c]
                if (!v.isFinite()) return BoostControlMode.BOSCH_LINEARIZED_PID
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                sum += v
                count++
            }
            if (count == 0 || (maxV - minV) > 1.0) return BoostControlMode.BOSCH_LINEARIZED_PID
            colMeans[c] = sum / count
        }
        // Must span a meaningful duty range across boost breakpoints (not an all-flat/all-zero table)
        val dutySpan = colMeans.last() - colMeans.first()
        val nonDecreasing = (1 until cols).all { colMeans[it] >= colMeans[it - 1] - 0.5 }
        return if (dutySpan >= 5.0 && nonDecreasing) {
            BoostControlMode.FEED_FORWARD_PRECONTROL
        } else {
            BoostControlMode.BOSCH_LINEARIZED_PID
        }
    }

    /**
     * Resolve the effective boost control strategy ([BoostControlMode.FEED_FORWARD_PRECONTROL] or
     * [BoostControlMode.BOSCH_LINEARIZED_PID]) from a user selection and the available maps.
     */
    fun resolveBoostControlMode(
        requested: BoostControlMode,
        kfldimxMap: Map3d?,
        kfldrlMap: Map3d?
    ): BoostControlMode = when (requested) {
        BoostControlMode.AUTO -> detectBoostControlMode(kfldimxMap, kfldrlMap)
        BoostControlMode.FEED_FORWARD_PRECONTROL ->
            if (kfldrlMap != null && kfldimxMap != null) BoostControlMode.FEED_FORWARD_PRECONTROL
            else BoostControlMode.BOSCH_LINEARIZED_PID
        BoostControlMode.BOSCH_LINEARIZED_PID -> BoostControlMode.BOSCH_LINEARIZED_PID
    }

    /**
     * Bilinear 2D lookup on [map] at ([rpm] on yAxis, [xVal] on xAxis), clamped to axis bounds.
     */
    fun lookupMap2d(map: Map3d, rpm: Double, xVal: Double): Double {
        if (map.yAxis.isEmpty() || map.xAxis.isEmpty() || map.zAxis.isEmpty()) return 0.0
        val (r0, r1, rt) = bracketAxis(map.yAxis, rpm)
        val (c0, c1, ct) = bracketAxis(map.xAxis, xVal)
        val v00 = map.zAxis[r0][c0]
        val v01 = map.zAxis[r0][c1]
        val v10 = map.zAxis[r1][c0]
        val v11 = map.zAxis[r1][c1]
        val top = v00 + ct * (v01 - v00)
        val bot = v10 + ct * (v11 - v10)
        return top + rt * (bot - top)
    }

    private fun bracketAxis(axis: Array<Double>, value: Double): Triple<Int, Int, Double> {
        if (axis.size == 1 || value <= axis.first()) return Triple(0, 0, 0.0)
        if (value >= axis.last()) return Triple(axis.lastIndex, axis.lastIndex, 0.0)
        for (i in 0 until axis.lastIndex) {
            val a = axis[i]
            val b = axis[i + 1]
            if (value in a..b) {
                val span = b - a
                val t = if (span > 1e-9) (value - a) / span else 0.0
                return Triple(i, i + 1, t)
            }
        }
        return Triple(axis.lastIndex, axis.lastIndex, 0.0)
    }


    /** Whether boosted WOT log samples stayed near 0% WGDC (zeroed KFLDRL during logging or external boost control). */
    fun isZeroWgdcCondition(wotEntries: List<WotLogEntry>): Boolean {
        val boostEntries = wotEntries.filter { it.relativeBoostPsi > 0.0 }
        if (boostEntries.size < 10) return false
        val zeroCount = boostEntries.count { it.wgdc <= 0.5 }
        return zeroCount.toDouble() / boostEntries.size >= 0.90
    }

    /**
     * KFLDRL's x axis is the controller duty ldtvr_w (LDRPID block diagram: KFLDRL (SNM16LDUW, STV10LDSW)
     * fed by ldtvr_w, me7-raw.txt:143465-143472), whatever the XDF labels the axis (#174), so KFLDRL
     * cannot be suggested from boost pressure (ME7 Funktionsrahmen, me7-raw.txt:144358-144359):
     * "Dies wird mit dem Kennfeld KFLDRL erreicht, welches ein vom Regler eingehendes Tastverhältnis
     * über eine entgegengesetzt applizierte Nichtlinearität so transformiert, daß aus Reglersicht die
     * Regelstrecke linear erscheint." Its calibration (APP LDRPID 25.10, :144430-144442) is a dyno run
     * with the duty steered by CWMDAPP at fully open throttle beyond maximum boost: pvdkds = f(ldtvm),
     * a line through the 0 % and 95 % points, and the ldtvm read at each grid duty goes into KFLDRL.
     */

}
