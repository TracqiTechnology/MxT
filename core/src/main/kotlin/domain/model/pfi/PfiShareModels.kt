package domain.model.pfi

import kotlin.math.sqrt

/**
 * Status of an injector at a given operating point.
 */
enum class InjectorStatus {
    /** Both injectors within safe limits. */
    OK,
    /** DI on-time is within 80–100% of the HPFP limit. */
    DI_NEAR_LIMIT,
    /** DI on-time exceeds the HPFP limit. */
    DI_OVER_LIMIT,
    /** PFI on-time exceeds 85% of the available injection window. */
    PFI_NEAR_LIMIT
}

enum class GridValueProvenance {
    MEASURED,
    INTERPOLATED,
    DEFAULT_CURVE
}

enum class PressureCompensationMode {
    REFERENCE_TO_OPERATING,
    ALREADY_COMPENSATED
}

/**
 * Pressure context for KRKATE values entered at a known reference pressure.
 *
 * PFI pressures are gauge values; injector differential pressure is rail minus
 * manifold pressure. GDI rail pressures are absolute.
 */
data class InjectionPressureContext(
    val mode: PressureCompensationMode = PressureCompensationMode.REFERENCE_TO_OPERATING,
    val referencePfiDifferentialBar: Double = Med17InjectorCalculator.DEFAULT_PFI_REFERENCE_PRESSURE_BAR,
    val operatingPfiRailGaugeBar: Double = 4.0,
    val operatingManifoldGaugeBar: Double = 0.0,
    val referenceGdiRailBarAbsolute: Double = Med17InjectorCalculator.DEFAULT_GDI_REFERENCE_PRESSURE_BAR,
    val operatingGdiRailBarAbsolute: Double = 240.0
) {
    val operatingPfiDifferentialBar: Double
        get() = operatingPfiRailGaugeBar - operatingManifoldGaugeBar

    fun validate() {
        if (mode == PressureCompensationMode.ALREADY_COMPENSATED) return
        require(referencePfiDifferentialBar.isFinite() && referencePfiDifferentialBar > 0.0) {
            "PFI reference differential pressure must be finite and positive"
        }
        require(operatingPfiDifferentialBar.isFinite() && operatingPfiDifferentialBar > 0.0) {
            "PFI operating differential pressure must be positive (rail gauge pressure must exceed manifold pressure)"
        }
        require(referenceGdiRailBarAbsolute.isFinite() && referenceGdiRailBarAbsolute > 0.0) {
            "GDI reference rail pressure must be finite and positive"
        }
        require(operatingGdiRailBarAbsolute.isFinite() && operatingGdiRailBarAbsolute > 0.0) {
            "GDI operating rail pressure must be finite and positive"
        }
    }

    fun effectivePortKrkte(referenceKrkte: Double): Double {
        validate()
        return if (mode == PressureCompensationMode.ALREADY_COMPENSATED) {
            referenceKrkte
        } else {
            referenceKrkte * sqrt(referencePfiDifferentialBar / operatingPfiDifferentialBar)
        }
    }

    fun effectiveDirectKrkte(referenceKrkte: Double): Double {
        validate()
        return if (mode == PressureCompensationMode.ALREADY_COMPENSATED) {
            referenceKrkte
        } else {
            referenceKrkte * sqrt(referenceGdiRailBarAbsolute / operatingGdiRailBarAbsolute)
        }
    }
}

data class InjectionOnTimeResult(
    val pfiSharePercent: Double,
    val portOnTimeMs: Double,
    val directOnTimeMs: Double,
    val availableWindowMs: Double,
    val effectivePortKrkte: Double,
    val effectiveDirectKrkte: Double,
    val status: InjectorStatus
)

/**
 * A single row of an RPM sweep timing table.
 */
data class RpmSweepRow(
    val rpm: Double,
    val pfiSharePercent: Double,
    val portOnTimeMs: Double,
    val directOnTimeMs: Double,
    val totalFuelMs: Double,
    val status: InjectorStatus
)

/**
 * BIN KRKATE context resolved from the loaded MED17 BIN + optional DS1 log
 * (`ethanolpercent` and `mapswitch`).
 */
data class BinKrkateContext(
    val mapSwitchIndex: Int?,
    val ethanolPercent: Double?,
    val pfiGasKrkate: Double?,
    val pfiEthKrkate: Double?,
    val blendedPfiKrkate: Double?,
    val gdiGasKrkate: Double?,
    val gdiEthKrkate: Double?,
    val blendedGdiKrkate: Double?,
    val sourceDescription: String
)

/**
 * Result of log-driven PFI share auto-tuning from real DS1 logs (`ti_l`,
 * `InjSys_facPrtnPfiTar`, `ethanolpercent`, `mapswitch`) + BIN E0/E100 KRKATEs.
 */
data class LogDrivenPfiTuneResult(
    val reverseResult: ReversePfiResult,
    val loggedDiOnTime2d: Array<DoubleArray>,
    val predictedDiOnTime2d: Array<DoubleArray>,
    val predictedPfiDuty2d: Array<DoubleArray>,
    val sampleCounts: Array<IntArray>,
    val measuredCells: Int,
    val overTargetCells: Int,
    val maxLoggedDiMs: Double,
    val ethanolPercent: Double?,
    val mapSwitch: Int?,
    val mixedWithoutCurve: Boolean = false,
)

/**
 * Result of the reverse PFI share calculator: for each (RPM, load) cell,
 * the suggested PFI share that keeps DI on-time at or below a target.
 */
data class ReversePfiResult(
    val rpmAxis: DoubleArray,
    val loadAxis: DoubleArray,
    val suggestedPfiShare: Array<DoubleArray>,
    val constraintFlags: Array<Array<InjectorStatus>>
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReversePfiResult) return false
        return rpmAxis.contentEquals(other.rpmAxis) &&
            loadAxis.contentEquals(other.loadAxis) &&
            suggestedPfiShare.contentDeepEquals(other.suggestedPfiShare) &&
            constraintFlags.contentDeepEquals(other.constraintFlags)
    }

    override fun hashCode(): Int {
        var h = rpmAxis.contentHashCode()
        h = 31 * h + loadAxis.contentHashCode()
        h = 31 * h + suggestedPfiShare.contentDeepHashCode()
        h = 31 * h + constraintFlags.contentDeepHashCode()
        return h
    }
}

/**
 * Result of an RPM-dependent PFI share calculation.
 *
 * @property rpmAxis          RPM breakpoints (sorted ascending)
 * @property pfiSharePercent  PFI share at each RPM breakpoint (0–100 %)
 * @property loggedRpmAxis    RPM breakpoints extracted from log data (null when no log was used)
 * @property loggedPfiPercent PFI share from log at each [loggedRpmAxis] point (null when no log)
 */
data class PfiShareResult(
    val rpmAxis: DoubleArray,
    val pfiSharePercent: DoubleArray,
    val loggedRpmAxis: DoubleArray? = null,
    val loggedPfiPercent: DoubleArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PfiShareResult) return false
        return rpmAxis.contentEquals(other.rpmAxis) &&
            pfiSharePercent.contentEquals(other.pfiSharePercent) &&
            loggedRpmAxis.contentNullEquals(other.loggedRpmAxis) &&
            loggedPfiPercent.contentNullEquals(other.loggedPfiPercent)
    }

    override fun hashCode(): Int {
        var h = rpmAxis.contentHashCode()
        h = 31 * h + pfiSharePercent.contentHashCode()
        h = 31 * h + (loggedRpmAxis?.contentHashCode() ?: 0)
        h = 31 * h + (loggedPfiPercent?.contentHashCode() ?: 0)
        return h
    }

    private fun DoubleArray?.contentNullEquals(other: DoubleArray?): Boolean = when {
        this == null && other == null -> true
        this != null && other != null -> contentEquals(other)
        else -> false
    }
}

/**
 * Result of a 2D RPM × Load PFI share calculation.
 *
 * @property rpmAxis             RPM breakpoints (sorted ascending)
 * @property loadAxis            Load breakpoints (sorted ascending, %)
 * @property pfiSharePercent2d   PFI share grid [rpmIdx][loadIdx] in percent (0–100)
 * @property sampleCounts        Per-cell sample count [rpmIdx][loadIdx]
 * @property totalSamples        Total log samples processed
 * @property rpmOnlyCurve        1D RPM-only curve for backward compatibility
 */
data class PfiShare2dResult(
    val rpmAxis: DoubleArray,
    val loadAxis: DoubleArray,
    val pfiSharePercent2d: Array<DoubleArray>,
    val sampleCounts: Array<IntArray>,
    val totalSamples: Int,
    val rpmOnlyCurve: PfiShareResult,
    val effectiveSampleWeights: Array<DoubleArray> = emptyArray(),
    val provenance: Array<Array<GridValueProvenance>> = emptyArray()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PfiShare2dResult) return false
        return rpmAxis.contentEquals(other.rpmAxis) &&
            loadAxis.contentEquals(other.loadAxis) &&
            pfiSharePercent2d.contentDeepEquals(other.pfiSharePercent2d) &&
            sampleCounts.contentDeepEquals(other.sampleCounts) &&
            totalSamples == other.totalSamples &&
            rpmOnlyCurve == other.rpmOnlyCurve &&
            effectiveSampleWeights.contentDeepEquals(other.effectiveSampleWeights) &&
            provenance.contentDeepEquals(other.provenance)
    }

    override fun hashCode(): Int {
        var h = rpmAxis.contentHashCode()
        h = 31 * h + loadAxis.contentHashCode()
        h = 31 * h + pfiSharePercent2d.contentDeepHashCode()
        h = 31 * h + sampleCounts.contentDeepHashCode()
        h = 31 * h + totalSamples
        h = 31 * h + rpmOnlyCurve.hashCode()
        h = 31 * h + effectiveSampleWeights.contentDeepHashCode()
        h = 31 * h + provenance.contentDeepHashCode()
        return h
    }
}
