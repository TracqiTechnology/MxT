package domain.model.logplotter

import data.project.revLabel
import domain.model.optimizer.PullSegmenter.PullQuality
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Comparison summary between a baseline pull and a comparison pull over their shared RPM band. */
data class PullComparisonDelta(
    val basePullId: String,
    val comparePullId: String,
    val sharedRpmMin: Double,
    val sharedRpmMax: Double,
    val peakWhpDelta: Double,
    val peakWtqLbFtDelta: Double,
    val peakWtqNmDelta: Double,
    val avgWhpDeltaInOverlap: Double,
    val fatsDeltaSec: Double?,
    val kmh100To200DeltaSec: Double?,
    val peakBoostPsiDelta: Double?,
)

/**
 * Segments WOT acceleration pulls from a [LogTable] and computes road-load Virtual Dyno
 * horsepower, torque, atmospheric corrections (SAE J1349 / STD J607), acceleration benchmarks
 * (FATS 4200–6500 RPM, 3000–6000 RPM, 60–130 mph, 100–200 km/h), and multi-pull comparisons.
 */
object VirtualDynoCalculator {

    private const val GRAVITY_MS2 = 9.80665
    private const val GAS_CONSTANT_AIR = 287.058 // J/(kg·K)
    private const val WATTS_PER_HP = 745.699872

    /**
     * Segments all WOT acceleration pulls in [table] matching [filter], computes Virtual Dyno
     * wheel/crank power & torque curves using [profile], and evaluates benchmark timers.
     */
    fun segmentAndAnalyzePulls(
        table: LogTable,
        profile: VehicleDynoProfile,
        filter: PullFilterConfig = PullFilterConfig(),
        etRanges: List<EtRangeSpec> = EtRangeSpec.DEFAULTS,
    ): List<PlotterWotPull> {
        val rpmCh = table.canonical(CanonicalSignal.RPM) ?: return emptyList()
        // Prefer actual throttle plate angle (wdkba); fall back to pedal only if throttle is absent. A simulated pull
        // (no file) is a full-pedal pull from end to end, and its plate has no figure while the ECU holds boost back.
        val pedal = table.canonical(CanonicalSignal.PEDAL_PCT)
        val throttleCh = pedal?.takeIf { table.sourceFile == null }
            ?: table.canonical(CanonicalSignal.THROTTLE_PCT)
            ?: pedal
            ?: return emptyList()
        val gearCh = table.canonical(CanonicalSignal.GEAR)
        val n = table.rowCount
        if (n < filter.minSamples) return emptyList()

        val rawRanges = mutableListOf<IntRange>()
        var start = -1
        var peakRpm = 0.0
        var activeGear = 0
        var prevTime = Double.NaN
        var lastFiniteThr = Double.NaN
        var lastFiniteThrTime = Double.NaN
        val maxThrottleHoldSec = 0.50

        fun closeRange(endInclusive: Int) {
            if (start < 0 || endInclusive <= start) {
                start = -1
                peakRpm = 0.0
                activeGear = 0
                return
            }
            // Trim trailing decel samples after peak RPM so the pull stops cleanly at shift/lift
            var peakIdx = start
            var maxRpm = rpmCh.values[start]
            for (k in start..endInclusive) {
                val r = rpmCh.values[k]
                if (r.isFinite() && r >= maxRpm) {
                    maxRpm = r
                    peakIdx = k
                }
            }
            if (peakIdx - start + 1 >= filter.minSamples) {
                rawRanges += start..peakIdx
            }
            start = -1
            peakRpm = 0.0
            activeGear = 0
        }

        for (i in 0 until n) {
            val t = table.timeSec[i]
            val rpm = rpmCh.values[i]
            val thr = throttleCh.values[i]
            val gRaw = gearCh?.values?.getOrNull(i)
            val gearVal = if (gRaw != null && gRaw.isFinite()) gRaw.roundToInt().takeIf { it in 1..7 } ?: 0 else 0

            val dt = if (prevTime.isFinite()) t - prevTime else 0.0
            val timeGap = prevTime.isFinite() && (dt < -0.05 || dt > 1.0)
            if (timeGap) {
                if (start >= 0) closeRange(i - 1)
                lastFiniteThr = Double.NaN
                lastFiniteThrTime = Double.NaN
            }

            // On sparse asynchronous logs (e.g. DS1 100 Hz nmot_w with 10 Hz wdkba), carry forward
            // the last finite throttle reading across brief blank rows instead of shattering WOT pulls.
            val effectiveThr = if (thr.isFinite()) {
                lastFiniteThr = thr
                lastFiniteThrTime = t
                thr
            } else if (lastFiniteThr.isFinite() && lastFiniteThrTime.isFinite() && (t - lastFiniteThrTime) in 0.0..maxThrottleHoldSec) {
                lastFiniteThr
            } else {
                Double.NaN
            }

            val isWot = rpm.isFinite() && effectiveThr.isFinite() &&
                effectiveThr >= filter.minThrottlePct && rpm >= filter.minStartRpm

            if (isWot) {
                val rpmDropped = start >= 0 && rpm < peakRpm - 450.0
                val gearShifted = start >= 0 && activeGear in 1..7 && gearVal in 1..7 && gearVal != activeGear
                if (rpmDropped || gearShifted) {
                    closeRange(i - 1)
                }
                if (start < 0) {
                    start = i
                    peakRpm = rpm
                    activeGear = gearVal
                } else {
                    if (rpm > peakRpm) peakRpm = rpm
                    if (activeGear == 0 && gearVal in 1..7) activeGear = gearVal
                }
            } else if (start >= 0) {
                closeRange(i - 1)
            }
            prevTime = t
        }
        if (start >= 0) closeRange(n - 1)

        val pulls = mutableListOf<PlotterWotPull>()
        var pullNum = 0

        for (range in rawRanges) {
            // Optional RPM clipping window
            val clipped = range.filter { idx ->
                val r = rpmCh.values[idx]
                if (!r.isFinite()) false
                else (filter.rpmMinClip == null || r >= filter.rpmMinClip) &&
                    (filter.rpmMaxClip == null || r <= filter.rpmMaxClip)
            }
            if (clipped.size < filter.minSamples) continue

            val firstIdx = clipped.first()
            val lastIdx = clipped.last()
            val rpmStart = rpmCh.values[firstIdx]
            val rpmEnd = rpmCh.values[lastIdx]
            val rpmSpan = clipped.maxOf { rpmCh.values[it] } - clipped.minOf { rpmCh.values[it] }
            val duration = table.timeSec[lastIdx] - table.timeSec[firstIdx]
            if (rpmEnd <= rpmStart || rpmSpan < filter.minRpmSpan || duration < 0.25) continue

            // Modal gear from log (fallback to vehicle profile default gear)
            val gearCounts = clipped.mapNotNull { idx ->
                gearCh?.values?.getOrNull(idx)?.takeIf { it.isFinite() }?.roundToInt()?.takeIf { it in 1..7 }
            }.groupingBy { it }.eachCount()
            val loggedGear = gearCounts.maxByOrNull { it.value }?.key
            val effectiveGear = loggedGear ?: profile.defaultGear

            if (filter.gearFilter != null && effectiveGear != filter.gearFilter) continue

            // Quality classification matching PullSegmenter semantics
            var reversals = 0
            for (k in 1 until clipped.size) {
                if (rpmCh.values[clipped[k]] < rpmCh.values[clipped[k - 1]] - 15.0) reversals++
            }
            val noiseFrac = reversals.toDouble() / clipped.size
            val quality = when {
                noiseFrac > 0.20 -> PullQuality.NOISY
                rpmSpan < 800.0 -> PullQuality.SHORT
                rpmSpan < 1500.0 -> PullQuality.INCOMPLETE
                else -> PullQuality.GOOD
            }
            if (filter.goodPullsOnly && quality != PullQuality.GOOD) continue

            pullNum++
            val rowIndices = clipped.toIntArray()
            val dyno = computeDynoCurve(table, rowIndices, effectiveGear, profile)
            val metrics = computeMetrics(table, rowIndices, dyno, etRanges, filter.minThrottlePct)

            pulls += PlotterWotPull(
                pullId = "${table.id}#P$pullNum",
                logId = table.id,
                logLabel = table.label,
                revision = table.revision,
                pullNumber = pullNum,
                startRow = firstIdx,
                endRow = lastIdx,
                gear = effectiveGear,
                gearDetectedFromLog = loggedGear != null,
                rpmStart = rpmStart,
                rpmEnd = rpmEnd,
                durationSec = duration,
                sampleCount = rowIndices.size,
                quality = quality,
                dyno = dyno,
                metrics = metrics,
            )
        }

        return pulls
    }

    /**
     * Computes road-load Virtual Dyno wheel & crank horsepower/torque curves for a pull's [rowIndices].
     */
    fun computeDynoCurve(
        table: LogTable,
        rowIndices: IntArray,
        gear: Int,
        profile: VehicleDynoProfile,
    ): DynoCurveResult {
        val m = rowIndices.size
        val rpmArr = DoubleArray(m)
        val tRel = DoubleArray(m)
        val t0 = table.timeSec[rowIndices[0]]
        val rpmCh = table.canonical(CanonicalSignal.RPM)!!
        val speedCh = table.channel(DerivedChannelIds.SPEED_KMH)
        val baroCh = table.canonical(CanonicalSignal.BARO_MBAR)
        val airflowHpCh = table.channel(DerivedChannelIds.AIRFLOW_HP)

        for (k in 0 until m) {
            val idx = rowIndices[k]
            rpmArr[k] = rpmCh.values[idx]
            tRel[k] = table.timeSec[idx] - t0
        }

        // Determine speed signal (m/s).
        // ME7 8-bit `nmot` steps in 40 RPM increments, which adds staircase noise to d(RPM)/dt;
        // when `AUTO_GEAR_OR_VSS` sees coarse-quantized RPM alongside smooth 16-bit VSS (`vfil_w`),
        // prefer the higher-resolution VSS signal automatically.
        val ratio = profile.totalRatioForGear(gear)
        val tireCircM = PI * (profile.tireDiameterMm / 1000.0)
        val vssSpeedMs = speedCh?.let { buildVssSpeedMs(it, rowIndices, tRel) }
        val vssAvailable = vssSpeedMs != null
        val rpmLooksCoarse = looksCoarseQuantized(rpmArr)

        val useGearing = when (profile.speedSource) {
            DynoSpeedSource.RPM_AND_GEARING -> ratio != null && ratio > 0.1
            DynoSpeedSource.LOGGED_SPEED -> !vssAvailable && ratio != null && ratio > 0.1
            DynoSpeedSource.AUTO_GEAR_OR_VSS -> when {
                vssAvailable && rpmLooksCoarse -> false
                ratio != null && ratio > 0.1 -> true
                else -> !vssAvailable
            }
        }
        val effectiveRatio = ratio ?: 5.061
        val speedSourceUsed = if (useGearing) "RPM + G$gear (${String.format(java.util.Locale.ROOT, "%.2f", effectiveRatio)}:1)" else "Logged VSS"

        val rawSpeedMs = if (!useGearing && vssSpeedMs != null) {
            vssSpeedMs
        } else {
            DoubleArray(m) { k ->
                val idx = rowIndices[k]
                if (useGearing) {
                    (rpmArr[k] / (60.0 * effectiveRatio)) * tireCircM
                } else {
                    val kmh = speedCh?.values?.get(idx) ?: Double.NaN
                    if (kmh.isFinite()) kmh / 3.6 else (rpmArr[k] / (60.0 * effectiveRatio)) * tireCircM
                }
            }
        }

        // Smooth velocity and compute analytical derivative dv/dt via time-windowed local quadratic
        // Savitzky-Golay fit so smoothing is consistent across 10 Hz ME7, 20 Hz ME7, and 100 Hz DS1 logs.
        val level = profile.smoothingLevel.coerceIn(0, 7)
        val halfWindowSec = if (level == 0) 0.0 else 0.12 + level * 0.11
        val minHalfSamples = if (level == 0) 0 else maxOf(2, level)
        val (smoothSpeedMs, accelMs2) = localQuadraticSmoothAndDerivativeByTime(tRel, rawSpeedMs, halfWindowSec, minHalfSamples)

        // Acceleration curve (g) derives directly from logged VSS velocity when available
        // (unless the user explicitly forced RPM + gearing), falling back to RPM + gearing otherwise.
        val accelCurveMs2 = if (vssSpeedMs != null && useGearing && profile.speedSource != DynoSpeedSource.RPM_AND_GEARING) {
            localQuadraticSmoothAndDerivativeByTime(tRel, vssSpeedMs, halfWindowSec, minHalfSamples).second
        } else {
            accelMs2
        }

        // Atmospheric baro & ambient temp detection for air density and SAE/STD correction gating
        val ambientCh = table.channel(DerivedChannelIds.AMBIENT_C)
        val iatCh = table.channel(DerivedChannelIds.IAT_C)

        val loggedBaros: List<Double> = if (baroCh != null) {
            rowIndices.asList().mapNotNull { idx ->
                val raw = baroCh.values[idx]
                if (!raw.isFinite()) null
                else {
                    val v = if (raw in 300.0..580.0) raw * 2.0 else raw
                    v.takeIf { it in 650.0..1150.0 }
                }
            }
        } else emptyList()

        val loggedAmbients: List<Double> = if (ambientCh != null) {
            rowIndices.asList().mapNotNull { idx -> ambientCh.values[idx].takeIf { it.isFinite() && it in -35.0..60.0 } }
        } else emptyList()

        // Starting/minimum IAT during the pull serves as an optional intake-air baseline if no dedicated ambient sensor exists
        val loggedStartIat: Double? = if (iatCh != null) {
            rowIndices.asList().take(5).mapNotNull { idx -> iatCh.values[idx].takeIf { it.isFinite() && it in -30.0..75.0 } }.minOrNull()
        } else null

        val hasLoggedBaro = loggedBaros.isNotEmpty()
        val hasLoggedAmbient = loggedAmbients.isNotEmpty()
        val saeAvailability = when {
            hasLoggedBaro && hasLoggedAmbient -> SaeDataAvailability.LOGGED_BARO_AND_AMBIENT
            hasLoggedBaro -> SaeDataAvailability.LOGGED_BARO_ONLY
            hasLoggedAmbient -> SaeDataAvailability.LOGGED_AMBIENT_ONLY
            else -> SaeDataAvailability.MISSING_LOG_DATA
        }

        val baroMbar = if (profile.useLoggedAtmosphere && hasLoggedBaro) {
            loggedBaros.sorted()[loggedBaros.size / 2]
        } else {
            profile.baroMbar.coerceIn(650.0, 1150.0)
        }
        val tempC = when {
            profile.useLoggedAtmosphere && hasLoggedAmbient -> loggedAmbients.sorted()[loggedAmbients.size / 2]
            profile.useLoggedAtmosphere && hasLoggedBaro && loggedStartIat != null -> loggedStartIat
            else -> profile.ambientTempC.coerceIn(-35.0, 60.0)
        }
        val tempK = (tempC + 273.15).coerceIn(233.15, 343.15)
        val airDensity = (baroMbar * 100.0) / (GAS_CONSTANT_AIR * tempK) // kg/m^3

        // Only apply SAE/STD correction when enabled AND (either log has valid baro data OR user explicitly allowed manual atmosphere)
        val canApplyCorrection = profile.correctionStandard != DynoCorrectionStandard.UNCORRECTED &&
            (!profile.requireLoggedDataForSae || hasLoggedBaro)
        val correctionFactor = if (canApplyCorrection) {
            atmosphericCorrectionFactor(profile.correctionStandard, baroMbar, tempC)
        } else {
            1.0
        }

        val totalMass = profile.totalMassKg
        val effMass = totalMass * profile.rotatingInertiaFactor.coerceIn(1.0, 1.35)
        val gradeRad = atan(profile.roadGradePct / 100.0)
        val rollForce = profile.rollingResistanceCrr.coerceIn(0.005, 0.05) * totalMass * GRAVITY_MS2 * cos(gradeRad)
        val gradeForce = totalMass * GRAVITY_MS2 * sin(gradeRad)
        val aeroCoeff = 0.5 * airDensity * profile.dragCoefficientCd.coerceIn(0.15, 0.80) * profile.frontalAreaM2.coerceIn(0.8, 5.0)

        val rawWhp = DoubleArray(m)
        val accelG = DoubleArray(m)
        val speedKmh = DoubleArray(m)
        for (k in 0 until m) {
            val v = smoothSpeedMs[k].coerceAtLeast(0.0)
            val a = accelMs2[k]
            speedKmh[k] = v * 3.6
            accelG[k] = accelCurveMs2[k] / GRAVITY_MS2
            val fTotal = effMass * a + aeroCoeff * v * v + rollForce + gradeForce
            val wheelWatts = (fTotal * v).coerceAtLeast(0.0)
            rawWhp[k] = (wheelWatts / WATTS_PER_HP) * correctionFactor
        }

        // Gentle zero-phase post-smoothing on WHP when smoothingLevel >= 2 to remove residual tick jitter
        val whp = if (level >= 2 && m >= 5) {
            zeroPhaseBinomialSmooth(rawWhp, passes = (level - 1).coerceAtMost(4))
        } else {
            rawWhp
        }

        val lossKeep = (1.0 - profile.drivetrainLossPct.coerceIn(0.0, 40.0) / 100.0).coerceAtLeast(0.5)
        val wtqLbFt = DoubleArray(m)
        val wtqNm = DoubleArray(m)
        val crankHp = DoubleArray(m)
        val crankTqLbFt = DoubleArray(m)
        val crankTqNm = DoubleArray(m)
        val airflowHp = DoubleArray(m) { k ->
            airflowHpCh?.values?.get(rowIndices[k]) ?: Double.NaN
        }

        var peakWhp = 0.0
        var peakWhpRpm = rpmArr.firstOrNull() ?: 0.0
        var peakWtqLbFt = 0.0
        var peakWtqRpm = rpmArr.firstOrNull() ?: 0.0

        // Exclude extreme first/last boundary sample when locating peaks if pull has enough interior points
        val peakStart = if (m >= 8) 1 else 0
        val peakEnd = if (m >= 8) m - 2 else m - 1

        for (k in 0 until m) {
            val rpm = rpmArr[k].coerceAtLeast(500.0)
            val p = whp[k]
            val tqLb = (p * 5252.0) / rpm
            val tqN = tqLb * VehicleDynoProfile.LBFT_TO_NM
            wtqLbFt[k] = tqLb
            wtqNm[k] = tqN
            crankHp[k] = p / lossKeep
            crankTqLbFt[k] = tqLb / lossKeep
            crankTqNm[k] = tqN / lossKeep

            if (k in peakStart..peakEnd) {
                if (p > peakWhp) {
                    peakWhp = p
                    peakWhpRpm = rpmArr[k]
                }
                if (tqLb > peakWtqLbFt) {
                    peakWtqLbFt = tqLb
                    peakWtqRpm = rpmArr[k]
                }
            }
        }

        val finiteAirflow = airflowHp.filter { it.isFinite() && it > 10.0 }
        val peakAirflowHp = finiteAirflow.maxOrNull()

        return DynoCurveResult(
            rowIndices = rowIndices,
            rpm = rpmArr,
            pullTimeSec = tRel,
            speedKmh = speedKmh,
            accelG = accelG,
            whp = whp,
            wtqLbFt = wtqLbFt,
            wtqNm = wtqNm,
            crankHp = crankHp,
            crankTqLbFt = crankTqLbFt,
            crankTqNm = crankTqNm,
            airflowHp = airflowHp,
            correctionFactor = correctionFactor,
            correctionApplied = canApplyCorrection,
            saeAvailability = saeAvailability,
            baroUsedMbar = baroMbar,
            tempUsedC = tempC,
            speedSourceUsed = speedSourceUsed,
            peakWhp = peakWhp,
            peakWhpRpm = peakWhpRpm,
            peakWtqLbFt = peakWtqLbFt,
            peakWtqNm = peakWtqLbFt * VehicleDynoProfile.LBFT_TO_NM,
            peakWtqRpm = peakWtqRpm,
            peakCrankHp = peakWhp / lossKeep,
            peakCrankTqLbFt = peakWtqLbFt / lossKeep,
            peakCrankTqNm = (peakWtqLbFt * VehicleDynoProfile.LBFT_TO_NM) / lossKeep,
            peakAirflowHp = peakAirflowHp,
        )
    }

    /**
     * Extracts logged vehicle speed (m/s) across [rowIndices] when a live VSS signal is present
     * (>=70% finite samples >5 km/h with >2 km/h span), linearly interpolating isolated non-finite
     * or zero/sub-5 km/h dropout gaps against [tRel] and extrapolating truncated boundary samples
     * from the adjacent slope so velocity differentiation stays spike-free.
     */
    private fun buildVssSpeedMs(
        speedCh: LogChannel,
        rowIndices: IntArray,
        tRel: DoubleArray,
    ): DoubleArray? {
        val m = rowIndices.size
        if (m == 0) return null
        val rawMs = DoubleArray(m) { Double.NaN }
        var finiteCount = 0
        var movingCount = 0
        var minKmh = Double.POSITIVE_INFINITY
        var maxKmh = Double.NEGATIVE_INFINITY
        var firstMovingTime = Double.NaN
        var lastMovingTime = Double.NaN
        var maxMovingGap = 0.0
        for (k in 0 until m) {
            val kmh = speedCh.values[rowIndices[k]]
            if (kmh.isFinite()) {
                finiteCount++
                if (kmh > 5.0) {
                    val tk = tRel[k]
                    if (lastMovingTime.isFinite()) {
                        val gap = tk - lastMovingTime
                        if (gap > maxMovingGap) maxMovingGap = gap
                    } else {
                        firstMovingTime = tk
                    }
                    lastMovingTime = tk
                    rawMs[k] = kmh / 3.6
                    movingCount++
                    if (kmh < minKmh) minKmh = kmh
                    if (kmh > maxKmh) maxKmh = kmh
                }
            }
        }
        val totalSpan = tRel[m - 1] - tRel[0]
        val denseCoverage = movingCount >= m * 0.7
        val sparseCoverage = movingCount >= 8 &&
            movingCount >= finiteCount * 0.7 &&
            totalSpan > 0.0 &&
            (lastMovingTime - firstMovingTime) >= totalSpan * 0.70 &&
            maxMovingGap <= 0.50
        if ((!denseCoverage && !sparseCoverage) || (maxKmh - minKmh) <= 2.0) return null

        // Fill isolated missing/dropout samples: interior by clamped linear interpolation in time,
        // leading/trailing edges by linear extrapolation from the nearest valid pair (or constant if only 1).
        var k = 0
        while (k < m) {
            if (rawMs[k].isFinite()) {
                k++
                continue
            }
            val gapStart = k
            while (k < m && !rawMs[k].isFinite()) k++
            val gapEnd = k - 1
            val prevIdx = gapStart - 1
            val nextIdx = if (k < m) k else -1
            for (j in gapStart..gapEnd) {
                rawMs[j] = when {
                    prevIdx >= 0 && nextIdx >= 0 -> {
                        val dt = tRel[nextIdx] - tRel[prevIdx]
                        val frac = if (abs(dt) > 1e-6) ((tRel[j] - tRel[prevIdx]) / dt).coerceIn(0.0, 1.0) else 0.5
                        rawMs[prevIdx] + frac * (rawMs[nextIdx] - rawMs[prevIdx])
                    }
                    prevIdx >= 0 -> {
                        val prev2 = (prevIdx - 1 downTo 0).firstOrNull { rawMs[it].isFinite() }
                        val slope = if (prev2 != null) safeSlope(tRel[prev2], rawMs[prev2], tRel[prevIdx], rawMs[prevIdx]) else 0.0
                        (rawMs[prevIdx] + slope * (tRel[j] - tRel[prevIdx])).coerceAtLeast(0.0)
                    }
                    else -> {
                        val next2 = ((nextIdx + 1) until m).firstOrNull { rawMs[it].isFinite() }
                        val slope = if (next2 != null) safeSlope(tRel[nextIdx], rawMs[nextIdx], tRel[next2], rawMs[next2]) else 0.0
                        (rawMs[nextIdx] + slope * (tRel[j] - tRel[nextIdx])).coerceAtLeast(0.0)
                    }
                }
            }
        }
        return rawMs
    }

    /**
     * SAE J1349 / STD J607 atmospheric correction factor (assuming dry pressure ≈ 99% of baro
     * at nominal 40% RH when humidity is not logged). Clamped to [0.80, 1.25].
     */
    fun atmosphericCorrectionFactor(
        standard: DynoCorrectionStandard,
        baroMbar: Double,
        ambientTempC: Double,
    ): Double {
        if (standard == DynoCorrectionStandard.UNCORRECTED) return 1.0
        val dryBaroMbar = (baroMbar * 0.99).coerceIn(650.0, 1150.0)
        val tempK = (ambientTempC + 273.15).coerceIn(233.15, 343.15)
        val raw = when (standard) {
            DynoCorrectionStandard.SAE_J1349 -> 1.18 * (990.0 / dryBaroMbar) * sqrt(tempK / 298.15) - 0.18
            DynoCorrectionStandard.STD_J607 -> (1013.25 / dryBaroMbar) * sqrt(tempK / 288.71)
            DynoCorrectionStandard.UNCORRECTED -> 1.0
        }
        return raw.coerceIn(0.80, 1.25)
    }

    /**
     * Detects 8-bit coarse RPM quantization (such as ME7Logger's `nmot` with 40 RPM steps) by
     * checking whether consecutive samples frequently repeat or jump in exact >=30 RPM plateaus.
     */
    private fun looksCoarseQuantized(rpm: DoubleArray): Boolean {
        if (rpm.size < 12) return false
        var plateaus = 0
        var bigSteps = 0
        for (i in 1 until rpm.size) {
            val d = abs(rpm[i] - rpm[i - 1])
            if (d < 0.5) plateaus++
            else if (d >= 35.0 && abs(d % 40.0) < 1.0) bigSteps++
        }
        val n = (rpm.size - 1).toDouble()
        return (plateaus + bigSteps) / n >= 0.55 && plateaus / n >= 0.25
    }

    /**
     * Time-windowed local weighted quadratic regression (sample-rate-independent Savitzky-Golay).
     * At every sample `i`, gathers neighbors within `[t_i - halfWindowSec, t_i + halfWindowSec]`
     * (at least `minHalfSamples` on each side when available) and fits `y(t) ≈ c0 + c1*(t - t_i) + c2*(t - t_i)^2`.
     */
    fun localQuadraticSmoothAndDerivativeByTime(
        t: DoubleArray,
        y: DoubleArray,
        halfWindowSec: Double,
        minHalfSamples: Int = 2,
    ): Pair<DoubleArray, DoubleArray> {
        val n = t.size
        if (n == 0) return DoubleArray(0) to DoubleArray(0)
        if (n == 1) return y.copyOf() to DoubleArray(1)
        if (halfWindowSec <= 0.0 || n < 3) {
            return localQuadraticSmoothAndDerivative(t, y, halfWindow = 0)
        }

        val smoothed = DoubleArray(n)
        val deriv = DoubleArray(n)
        for (i in 0 until n) {
            val ti = t[i]
            var lo = i
            while (lo > 0 && (ti - t[lo - 1] <= halfWindowSec || i - lo < minHalfSamples)) lo--
            var hi = i
            while (hi < n - 1 && (t[hi + 1] - ti <= halfWindowSec || hi - i < minHalfSamples)) hi++
            val (s, d) = fitLocalQuadraticAt(t, y, i, lo, hi)
            smoothed[i] = s
            deriv[i] = d
        }
        return smoothed to deriv
    }

    /**
     * Local weighted quadratic regression (generalized Savitzky-Golay for uneven logger timestamps).
     * For each point `i`, fits `y(t) ≈ c0 + c1*(t - t_i) + c2*(t - t_i)^2` across `[i-k .. i+k]`,
     * returning `(smoothedY, dy/dt)` with zero phase lag even on jittery ME7Logger/DS1 timestamps.
     */
    fun localQuadraticSmoothAndDerivative(
        t: DoubleArray,
        y: DoubleArray,
        halfWindow: Int,
    ): Pair<DoubleArray, DoubleArray> {
        val n = t.size
        if (n == 0) return DoubleArray(0) to DoubleArray(0)
        if (n == 1) return y.copyOf() to DoubleArray(1)

        val smoothed = DoubleArray(n)
        val deriv = DoubleArray(n)

        if (halfWindow <= 0 || n < 3) {
            for (i in 0 until n) {
                smoothed[i] = y[i]
                deriv[i] = when (i) {
                    0 -> safeSlope(t[0], y[0], t[1], y[1])
                    n - 1 -> safeSlope(t[n - 2], y[n - 2], t[n - 1], y[n - 1])
                    else -> safeSlope(t[i - 1], y[i - 1], t[i + 1], y[i + 1])
                }
            }
            return smoothed to deriv
        }

        val effectiveK = minOf(halfWindow, (n - 1) / 2).coerceAtLeast(1)
        for (i in 0 until n) {
            val lo = (i - effectiveK).coerceAtLeast(0)
            val hi = (i + effectiveK).coerceAtMost(n - 1)
            val (s, d) = fitLocalQuadraticAt(t, y, i, lo, hi)
            smoothed[i] = s
            deriv[i] = d
        }
        return smoothed to deriv
    }

    private fun fitLocalQuadraticAt(
        t: DoubleArray,
        y: DoubleArray,
        i: Int,
        lo: Int,
        hi: Int,
    ): Pair<Double, Double> {
        val count = hi - lo + 1
        val ti = t[i]
        if (count < 3) return y[i] to safeSlope(t[lo], y[lo], t[hi], y[hi])

        val maxDt = maxOf(abs(t[hi] - ti), abs(ti - t[lo]), 1e-6)
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        var s3 = 0.0
        var s4 = 0.0
        var sy0 = 0.0
        var sy1 = 0.0
        var sy2 = 0.0

        for (j in lo..hi) {
            val dx = t[j] - ti
            val u = (abs(dx) / (maxDt * 1.05)).coerceIn(0.0, 1.0)
            val tmp = 1.0 - u * u * u
            val w = (tmp * tmp * tmp).coerceAtLeast(0.05)
            val dx2 = dx * dx
            s0 += w
            s1 += w * dx
            s2 += w * dx2
            s3 += w * dx2 * dx
            s4 += w * dx2 * dx2
            val yj = y[j]
            sy0 += w * yj
            sy1 += w * dx * yj
            sy2 += w * dx2 * yj
        }

        val solved = solve3x3(
            s0, s1, s2, sy0,
            s1, s2, s3, sy1,
            s2, s3, s4, sy2,
        )
        if (solved != null) return solved
        val denom = s0 * s2 - s1 * s1
        return if (abs(denom) > 1e-12) {
            ((s2 * sy0 - s1 * sy1) / denom) to ((s0 * sy1 - s1 * sy0) / denom)
        } else {
            y[i] to safeSlope(t[lo], y[lo], t[hi], y[hi])
        }
    }

    private fun safeSlope(t0: Double, y0: Double, t1: Double, y1: Double): Double {
        val dt = t1 - t0
        return if (abs(dt) > 1e-6) (y1 - y0) / dt else 0.0
    }

    /** Solves a 3×3 symmetric normal system via Gaussian elimination with partial pivoting, returning (c0, c1). */
    private fun solve3x3(
        a00: Double, a01: Double, a02: Double, b0: Double,
        a10: Double, a11: Double, a12: Double, b1: Double,
        a20: Double, a21: Double, a22: Double, b2: Double,
    ): Pair<Double, Double>? {
        val m = arrayOf(
            doubleArrayOf(a00, a01, a02, b0),
            doubleArrayOf(a10, a11, a12, b1),
            doubleArrayOf(a20, a21, a22, b2),
        )
        for (col in 0 until 3) {
            var pivot = col
            for (r in col + 1 until 3) {
                if (abs(m[r][col]) > abs(m[pivot][col])) pivot = r
            }
            if (abs(m[pivot][col]) < 1e-12) return null
            if (pivot != col) {
                val tmp = m[col]
                m[col] = m[pivot]
                m[pivot] = tmp
            }
            val pVal = m[col][col]
            for (r in col + 1 until 3) {
                val factor = m[r][col] / pVal
                for (c in col until 4) {
                    m[r][c] -= factor * m[col][c]
                }
            }
        }
        val x2 = m[2][3] / m[2][2]
        val x1 = (m[1][3] - m[1][2] * x2) / m[1][1]
        val x0 = (m[0][3] - m[0][1] * x1 - m[0][2] * x2) / m[0][0]
        return if (x0.isFinite() && x1.isFinite()) x0 to x1 else null
    }

    private fun zeroPhaseBinomialSmooth(src: DoubleArray, passes: Int): DoubleArray {
        var cur = src.copyOf()
        val n = src.size
        repeat(passes) {
            val next = cur.copyOf()
            for (i in 1 until n - 1) {
                next[i] = 0.25 * cur[i - 1] + 0.5 * cur[i] + 0.25 * cur[i + 1]
            }
            cur = next
        }
        return cur
    }

    private fun computeMetrics(
        table: LogTable,
        rowIndices: IntArray,
        dyno: DynoCurveResult,
        etRanges: List<EtRangeSpec> = EtRangeSpec.DEFAULTS,
        minThrottlePct: Double = 80.0,
    ): PullPerformanceMetrics {
        val boostMbarCh = table.channel(DerivedChannelIds.REL_BOOST_MBAR)
        val knockCh = table.channel(DerivedChannelIds.MAX_KNOCK_DEG)
        val timingCh = table.canonical(CanonicalSignal.TIMING_DEG)
        val afrCh = table.channel(DerivedChannelIds.AFR_ACTUAL)
        val iatCh = table.channel(DerivedChannelIds.IAT_C)

        val idxList = rowIndices.asList()
        val peakBoostMbar: Double? = boostMbarCh?.let { ch ->
            idxList.mapNotNull { idx -> ch.values[idx].takeIf(Double::isFinite) }.maxOrNull()
        }
        val maxKnock: Double? = knockCh?.let { ch ->
            idxList.mapNotNull { idx -> ch.values[idx].takeIf(Double::isFinite) }.maxOrNull()
        }
        val timings: List<Double> = timingCh?.let { ch ->
            idxList.mapNotNull { idx -> ch.values[idx].takeIf(Double::isFinite) }
        }.orEmpty()
        val afrs: List<Double> = afrCh?.let { ch ->
            idxList.mapNotNull { idx -> ch.values[idx].takeIf { v -> v.isFinite() && v in 7.0..22.0 } }
        }.orEmpty()
        val iats: List<Double> = iatCh?.let { ch ->
            idxList.mapNotNull { idx -> ch.values[idx].takeIf(Double::isFinite) }
        }.orEmpty()

        // Compute all custom ET ranges (single-gear pull first, with multi-gear VSS continuation fallback for speed ETs)
        val customEts = LinkedHashMap<String, Double?>()
        for (spec in etRanges) {
            customEts[spec.id] = evaluateEtRange(table, rowIndices, dyno, spec, minThrottlePct)
        }

        val mph60To130 = customEts[EtRangeSpec.MPH_60_130.id]
            ?: evaluateEtRange(table, rowIndices, dyno, EtRangeSpec.MPH_60_130, minThrottlePct)
        val kmh100To200 = customEts[EtRangeSpec.KMH_100_200.id]
            ?: evaluateEtRange(table, rowIndices, dyno, EtRangeSpec.KMH_100_200, minThrottlePct)

        return PullPerformanceMetrics(
            fatsSec = elapsedBetween(dyno.rpm, dyno.pullTimeSec, 4200.0, 6500.0),
            rpm3kTo6kSec = elapsedBetween(dyno.rpm, dyno.pullTimeSec, 3000.0, 6000.0),
            mph60To130Sec = mph60To130,
            kmh100To200Sec = kmh100To200,
            customEtsSec = customEts,
            peakBoostMbar = peakBoostMbar,
            peakBoostPsi = peakBoostMbar?.let { it * VehicleDynoProfile.MBAR_TO_PSI },
            maxKnockRetardDeg = maxKnock,
            minTimingDeg = timings.minOrNull(),
            maxTimingDeg = timings.maxOrNull(),
            meanWotAfr = if (afrs.isNotEmpty()) afrs.average() else null,
            minAfr = afrs.minOrNull(),
            maxIatC = iats.maxOrNull(),
            iatDeltaC = if (iats.size >= 2) iats.last() - iats.first() else null,
        )
    }

    /**
     * Evaluates an arbitrary [EtRangeSpec] (any speed range in mph/km/h or any RPM range).
     * For speed ranges that span a gear upshift (e.g. 60–130 mph or 100–200 km/h), if the single-gear
     * pull ends below [EtRangeSpec.endValue], continues seamlessly along logged VSS across brief
     * WOT gear shifts (up to 1.2s lift) so multi-gear ETs are captured accurately too.
     */
    fun evaluateEtRange(
        table: LogTable,
        rowIndices: IntArray,
        dyno: DynoCurveResult,
        spec: EtRangeSpec,
        minThrottlePct: Double = 80.0,
    ): Double? {
        if (spec.endValue <= spec.startValue) return null
        // 1. Direct evaluation inside the single-gear pull
        val direct = when (spec.kind) {
            EtRangeKind.RPM -> elapsedBetween(dyno.rpm, dyno.pullTimeSec, spec.startValue, spec.endValue)
            EtRangeKind.SPEED_KMH -> elapsedBetween(dyno.speedKmh, dyno.pullTimeSec, spec.startValue, spec.endValue)
            EtRangeKind.SPEED_MPH -> elapsedBetween(
                dyno.speedKmh,
                dyno.pullTimeSec,
                spec.startValue * VehicleDynoProfile.MPH_TO_KMH,
                spec.endValue * VehicleDynoProfile.MPH_TO_KMH,
            )
        }
        if (direct != null || spec.kind == EtRangeKind.RPM) return direct

        // 2. Multi-gear continuation using logged VSS if the car kept accelerating after upshifting
        val vssCh = table.channel(DerivedChannelIds.SPEED_KMH) ?: return null
        val thrCh = table.canonical(CanonicalSignal.THROTTLE_PCT) ?: table.canonical(CanonicalSignal.PEDAL_PCT)
        val startRow = rowIndices.firstOrNull() ?: return null
        val lowKmh = if (spec.kind == EtRangeKind.SPEED_MPH) spec.startValue * VehicleDynoProfile.MPH_TO_KMH else spec.startValue
        val highKmh = if (spec.kind == EtRangeKind.SPEED_MPH) spec.endValue * VehicleDynoProfile.MPH_TO_KMH else spec.endValue

        val speeds = ArrayList<Double>()
        val times = ArrayList<Double>()
        val t0 = table.timeSec[startRow]
        var lastWotTime = t0
        var peakSpeed = 0.0
        for (idx in startRow until table.rowCount) {
            val t = table.timeSec[idx]
            if (idx > startRow && t - table.timeSec[idx - 1] > 1.0) break
            val v = vssCh.values[idx]
            if (!v.isFinite()) continue
            val thr = thrCh?.values?.getOrNull(idx)
            val isWot = thr == null || !thr.isFinite() || thr >= minThrottlePct * 0.85
            if (isWot) {
                lastWotTime = t
            } else if (t - lastWotTime > 1.25) {
                // Prolonged lift-off (not a gear shift)
                break
            }
            if (peakSpeed > 20.0 && v < peakSpeed - 8.0) break // braking / decel
            if (v > peakSpeed) peakSpeed = v
            speeds.add(v)
            times.add(t - t0)
            if (v >= highKmh + 5.0) break
        }
        if (speeds.size < 4) return null
        return elapsedBetween(speeds.toDoubleArray(), times.toDoubleArray(), lowKmh, highKmh)
    }

    /**
     * Exact linearly-interpolated elapsed time between [lowThreshold] and [highThreshold] on a
     * rising signal [signal] sampled at [timeSec]. Returns null if the pull does not span both.
     */
    fun elapsedBetween(
        signal: DoubleArray,
        timeSec: DoubleArray,
        lowThreshold: Double,
        highThreshold: Double,
    ): Double? {
        val tLow = crossingTime(signal, timeSec, lowThreshold) ?: return null
        val tHigh = crossingTime(signal, timeSec, highThreshold) ?: return null
        val dt = tHigh - tLow
        return dt.takeIf { it.isFinite() && it > 0.05 }
    }

    private fun crossingTime(signal: DoubleArray, timeSec: DoubleArray, threshold: Double): Double? {
        for (i in 1 until signal.size) {
            val s0 = signal[i - 1]
            val s1 = signal[i]
            if (s0.isFinite() && s1.isFinite() && s0 <= threshold && s1 >= threshold && s1 > s0) {
                val frac = (threshold - s0) / (s1 - s0)
                return timeSec[i - 1] + frac * (timeSec[i] - timeSec[i - 1])
            }
        }
        return null
    }

    /** Linearly interpolates [y] at [targetX] on a monotonically rising [x] array (returns null outside range). */
    fun interpolateAt(x: DoubleArray, y: DoubleArray, targetX: Double): Double? {
        if (x.size < 2 || x.size != y.size) return null
        for (i in 1 until x.size) {
            val x0 = x[i - 1]
            val x1 = x[i]
            if (!x0.isFinite() || !x1.isFinite()) continue
            val lo = minOf(x0, x1)
            val hi = maxOf(x0, x1)
            if (targetX in lo..hi) {
                val y0 = y[i - 1]
                val y1 = y[i]
                if (!y0.isFinite() || !y1.isFinite()) return null
                val span = x1 - x0
                if (abs(span) < 1e-9) return 0.5 * (y0 + y1)
                return y0 + ((targetX - x0) / span) * (y1 - y0)
            }
        }
        return null
    }

    /** Computes peak and overlap-band deltas comparing [compare] against [base] pull. */
    fun comparePulls(base: PlotterWotPull, compare: PlotterWotPull): PullComparisonDelta? {
        val overlapMin = maxOf(base.rpmStart, compare.rpmStart)
        val overlapMax = minOf(base.rpmEnd, compare.rpmEnd)
        val avgDelta = if (overlapMax > overlapMin + 200.0) {
            var sum = 0.0
            var count = 0
            var r = overlapMin
            while (r <= overlapMax) {
                val a = interpolateAt(base.dyno.rpm, base.dyno.whp, r)
                val b = interpolateAt(compare.dyno.rpm, compare.dyno.whp, r)
                if (a != null && b != null) {
                    sum += (b - a)
                    count++
                }
                r += 100.0
            }
            if (count > 0) sum / count else 0.0
        } else {
            compare.dyno.peakWhp - base.dyno.peakWhp
        }

        return PullComparisonDelta(
            basePullId = base.pullId,
            comparePullId = compare.pullId,
            sharedRpmMin = overlapMin,
            sharedRpmMax = overlapMax,
            peakWhpDelta = compare.dyno.peakWhp - base.dyno.peakWhp,
            peakWtqLbFtDelta = compare.dyno.peakWtqLbFt - base.dyno.peakWtqLbFt,
            peakWtqNmDelta = compare.dyno.peakWtqNm - base.dyno.peakWtqNm,
            avgWhpDeltaInOverlap = avgDelta,
            fatsDeltaSec = if (base.metrics.fatsSec != null && compare.metrics.fatsSec != null) {
                compare.metrics.fatsSec - base.metrics.fatsSec
            } else null,
            kmh100To200DeltaSec = if (base.metrics.kmh100To200Sec != null && compare.metrics.kmh100To200Sec != null) {
                compare.metrics.kmh100To200Sec - base.metrics.kmh100To200Sec
            } else null,
            peakBoostPsiDelta = if (base.metrics.peakBoostPsi != null && compare.metrics.peakBoostPsi != null) {
                compare.metrics.peakBoostPsi - base.metrics.peakBoostPsi
            } else null,
        )
    }

    /** Formats a CSV summary table of the selected WOT pulls (including all custom ET ranges) for export. */
    fun formatPullsSummaryCsv(
        pulls: List<PlotterWotPull>,
        units: PlotterUnits,
        etRanges: List<EtRangeSpec> = EtRangeSpec.DEFAULTS,
    ): String = buildString {
        val fmt = { v: Double?, d: Int ->
            if (v == null || !v.isFinite()) "" else String.format(java.util.Locale.ROOT, "%.${d}f", v)
        }
        val isImp = units == PlotterUnits.IMPERIAL
        val baseHeaders = listOf(
            "Pull", "Revision", "Log", "Gear", "Quality", "RPM_Start", "RPM_End", "Duration_s",
            if (isImp) "Peak_WHP" else "Peak_WkW", "Peak_Power_RPM",
            if (isImp) "Peak_WTQ_lbft" else "Peak_WTQ_Nm", "Peak_TQ_RPM",
            if (isImp) "Crank_HP_Est" else "Crank_kW_Est",
            "Airflow_HP_Est", "Correction_Factor", "SAE_Applied", "SAE_Data", "Speed_Source",
            if (isImp) "Peak_Boost_psi" else "Peak_Boost_mbar",
            "Max_Knock_deg", "Mean_WOT_AFR", "Max_IAT_C"
        )
        val etHeaders = etRanges.map { "ET_${it.label.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')}_s" }
        appendLine((baseHeaders + etHeaders).joinToString(","))
        for (p in pulls) {
            val pwr = if (isImp) p.dyno.peakWhp else p.dyno.peakWhp * VehicleDynoProfile.HP_TO_KW
            val tq = if (isImp) p.dyno.peakWtqLbFt else p.dyno.peakWtqNm
            val crank = if (isImp) p.dyno.peakCrankHp else p.dyno.peakCrankHp * VehicleDynoProfile.HP_TO_KW
            val boost = if (isImp) p.metrics.peakBoostPsi else p.metrics.peakBoostMbar
            val baseCols = listOf(
                p.shortLabel,
                p.revision?.let { revLabel(it) } ?: "",
                "\"${p.logLabel.replace("\"", "\"\"")}\"",
                p.gear.toString(),
                p.quality.name,
                fmt(p.rpmStart, 0),
                fmt(p.rpmEnd, 0),
                fmt(p.durationSec, 2),
                fmt(pwr, 1),
                fmt(p.dyno.peakWhpRpm, 0),
                fmt(tq, 1),
                fmt(p.dyno.peakWtqRpm, 0),
                fmt(crank, 1),
                fmt(p.dyno.peakAirflowHp, 1),
                fmt(p.dyno.correctionFactor, 3),
                p.dyno.correctionApplied.toString(),
                "\"${p.dyno.saeAvailability.label}\"",
                "\"${p.dyno.speedSourceUsed}\"",
                fmt(boost, 1),
                fmt(p.metrics.maxKnockRetardDeg, 1),
                fmt(p.metrics.meanWotAfr, 2),
                fmt(p.metrics.maxIatC, 1),
            )
            val etCols = etRanges.map { spec -> fmt(p.metrics.customEtsSec[spec.id], 2) }
            appendLine((baseCols + etCols).joinToString(","))
        }
    }
}
