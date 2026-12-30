package domain.model.ldrpid

import domain.math.map.Map3d
import kotlin.math.min

/**
 * Shared `KFLDIOPU` + `KFLDIWL` integrator-limit rule (Bosch ME7 LDRPID, me7-raw.txt ~:143580-143635;
 * MED17.1.62 fig. 558, text ~:108479-108559) used by both Boost Control ([IlimitTerms]) and the
 * closed-loop simulator (`EcuCalibrationSnapshot`).
 *
 * Kept free of `EcuCalibrationSnapshot` imports so file dependencies stay strictly one-way
 * (`IlimitTerms.kt -> EcuCalibrationSnapshot.kt -> IlimitWarmUpTerms.kt`).
 */
object IlimitWarmUpTerms {

    const val WARM_COOLANT_MIN_C = 70.0

    data class AltitudeWarmUpResult(
        val offsetPct: Double,
        val missingWarmCoolant: Boolean,
    )

    /**
     * Warm-cell value of `KFLDIWL`: the corner at highest air mass (X) and highest start temperature (Y),
     * or `null` when [kfldiwl] is absent, empty, or that cell is non-finite.
     */
    fun kfldiwlWarmValue(kfldiwl: Map3d?): Double? {
        if (kfldiwl == null || kfldiwl.xAxis.isEmpty() || kfldiwl.yAxis.isEmpty() || kfldiwl.zAxis.isEmpty()) {
            return null
        }
        val xMaxIdx = kfldiwl.xAxis.indices.maxByOrNull { kfldiwl.xAxis[it] } ?: return null
        val yMaxIdx = kfldiwl.yAxis.indices.maxByOrNull { kfldiwl.yAxis[it] } ?: return null
        return kfldiwl.zAxis.getOrNull(yMaxIdx)?.getOrNull(xMaxIdx)?.takeIf { it.isFinite() }
    }

    /** Highest finite start-temperature breakpoint on `KFLDIWL`'s Y axis (°C), or [defaultThresholdC]. */
    fun kfldiwlWarmThresholdC(kfldiwl: Map3d?, defaultThresholdC: Double = WARM_COOLANT_MIN_C): Double =
        kfldiwl?.yAxis?.filter { it.isFinite() }?.maxOrNull() ?: defaultThresholdC

    /**
     * Warm from [minWarmC] (70 °C), or from `KFLDIWL`'s highest start temperature (its Y axis) where that is lower.
     * Non-finite coolant temperatures are never treated as warm.
     */
    fun isWarmCoolant(
        coolantC: Double,
        kfldiwl: Map3d?,
        minWarmC: Double = WARM_COOLANT_MIN_C,
    ): Boolean {
        if (!coolantC.isFinite()) return false
        return coolantC >= min(minWarmC, kfldiwlWarmThresholdC(kfldiwl, minWarmC))
    }

    /**
     * Combined `KFLDIOPU` + `KFLDIWL` contribution to the controller-domain I-term limit (%).
     *
     * - Without `KFLDIWL`: returns [lookupKfldiopu] when [kfldiopuStandaloneAllowed] is true and finite, else
     *   [missingAltitudeDefault].
     * - With `KFLDIWL`: requires both `KFLDIOPU` and a warm engine ([isWarmCoolant]); otherwise returns
     *   [missingWarmUpDefault] (and sets `missingWarmCoolant = true` when `KFLDIOPU` is present). If either the
     *   `KFLDIOPU` lookup or `KFLDIWL`'s warm cell is non-finite, neither half of the cancelling pair is applied.
     */
    fun altitudeWarmUp(
        kfldiopu: Map3d?,
        kfldiwl: Map3d?,
        rpm: Double,
        baroPhysicalHpa: Double,
        coolantC: Double,
        kfldiopuStandaloneAllowed: Boolean,
        minWarmC: Double = WARM_COOLANT_MIN_C,
        missingAltitudeDefault: Double = 0.0,
        missingWarmUpDefault: Double = 0.0,
        lookupKfldiopu: (baroHpa: Double, rpm: Double) -> Double?,
    ): AltitudeWarmUpResult {
        if (kfldiwl == null) {
            if (!kfldiopuStandaloneAllowed || kfldiopu == null || !rpm.isFinite() || !baroPhysicalHpa.isFinite()) {
                return AltitudeWarmUpResult(missingAltitudeDefault, missingWarmCoolant = false)
            }
            val altitude = lookupKfldiopu(baroPhysicalHpa, rpm)?.takeIf { it.isFinite() }
                ?: return AltitudeWarmUpResult(missingAltitudeDefault, missingWarmCoolant = false)
            return AltitudeWarmUpResult(altitude, missingWarmCoolant = false)
        }
        if (kfldiopu == null) {
            return AltitudeWarmUpResult(missingWarmUpDefault, missingWarmCoolant = false)
        }
        if (!isWarmCoolant(coolantC, kfldiwl, minWarmC) || !rpm.isFinite() || !baroPhysicalHpa.isFinite()) {
            return AltitudeWarmUpResult(missingWarmUpDefault, missingWarmCoolant = true)
        }
        val altitude = lookupKfldiopu(baroPhysicalHpa, rpm)?.takeIf { it.isFinite() }
            ?: return AltitudeWarmUpResult(missingWarmUpDefault, missingWarmCoolant = true)
        val warm = kfldiwlWarmValue(kfldiwl)
            ?: return AltitudeWarmUpResult(missingWarmUpDefault, missingWarmCoolant = true)
        return AltitudeWarmUpResult(altitude + warm, missingWarmCoolant = false)
    }
}
