package domain.model.logplotter

import data.logs.LogKind
import data.model.EcuPlatform
import data.project.revLabel
import domain.model.optimizer.PullSegmenter
import java.io.File
import kotlinx.serialization.Serializable

/**
 * Display unit system for the Log Plotter and Virtual Dyno.
 */
enum class PlotterUnits(val label: String) {
    IMPERIAL("Imperial (WHP · lb-ft · psi · mph)"),
    METRIC("Metric (kW · Nm · mbar · km/h)");

    val powerLabel: String get() = if (this == IMPERIAL) "HP" else "kW"
    val wheelPowerLabel: String get() = if (this == IMPERIAL) "WHP" else "WkW"
    val crankPowerLabel: String get() = if (this == IMPERIAL) "BHP" else "kW"
    val torqueLabel: String get() = if (this == IMPERIAL) "lb-ft" else "Nm"
    val boostLabel: String get() = if (this == IMPERIAL) "psi" else "mbar"
    val speedLabel: String get() = if (this == IMPERIAL) "mph" else "km/h"
    val tempLabel: String get() = if (this == IMPERIAL) "°F" else "°C"
    val weightLabel: String get() = if (this == IMPERIAL) "lb" else "kg"
}

/** Atmospheric correction standard applied to Virtual Dyno wheel power & torque. */
@Serializable
enum class DynoCorrectionStandard(val label: String) {
    UNCORRECTED("Uncorrected"),
    SAE_J1349("SAE J1349"),
    STD_J607("STD J607"),
}

/**
 * Describes whether a pull's log actually carried the atmospheric sensors needed for SAE/STD
 * correction, or fell back to manual/uncorrected.
 */
enum class SaeDataAvailability(val label: String) {
    /** Log carried both plausible barometric pressure and ambient air temperature. */
    LOGGED_BARO_AND_AMBIENT("Logged baro + ambient"),
    /** Log carried plausible barometric pressure; temperature taken from pre-pull IAT or manual ambient. */
    LOGGED_BARO_ONLY("Logged baro + IAT/ambient"),
    /** Log carried ambient temperature only (no valid baro channel). */
    LOGGED_AMBIENT_ONLY("Logged ambient only"),
    /** Log lacked valid baro and ambient sensors. */
    MISSING_LOG_DATA("No baro/ambient in log"),
}

/** Source of road speed used by the Virtual Dyno road-load equation. */
@Serializable
enum class DynoSpeedSource(val label: String) {
    AUTO_GEAR_OR_VSS("Auto (Gearing ↔ VSS)"),
    RPM_AND_GEARING("RPM + Gearing"),
    LOGGED_SPEED("Logged VSS"),
}

/** X-axis mode for plotting logs and overlaid WOT pulls. */
enum class PlotterXAxis(val label: String) {
    RPM("RPM"),
    PULL_TIME("Pull Time (s)"),
    TIME("Log Time (s)"),
    SPEED("Speed"),
}

/** One-click view presets tailored for tuning diagnostics and dyno comparison. */
enum class PlotterPreset(val label: String) {
    DYNO("Dyno (HP & TQ)"),
    BOOST_SPOOL("Boost & Spool"),
    FUELING_AFR("Fueling & AFR"),
    IGNITION_KNOCK("Ignition & Knock"),
    CUSTOM("Custom Channels"),
}

/** Axis unit for a custom elapsed-time (ET) acceleration benchmark range. */
enum class EtRangeKind(val unitLabel: String) {
    SPEED_MPH("mph"),
    SPEED_KMH("km/h"),
    RPM("RPM"),
}

/**
 * User-configurable elapsed-time (ET) acceleration benchmark range (e.g. `60–90 mph`,
 * `60–130 mph`, `100–200 km/h`, `4200–6500 RPM` FATS).
 */
data class EtRangeSpec(
    val id: String,
    val label: String,
    val kind: EtRangeKind,
    val startValue: Double,
    val endValue: Double,
) {
    companion object {
        val FATS = EtRangeSpec("fats_4200_6500", "FATS (4200–6500 RPM)", EtRangeKind.RPM, 4200.0, 6500.0)
        val MPH_60_90 = EtRangeSpec("mph_60_90", "60–90 mph", EtRangeKind.SPEED_MPH, 60.0, 90.0)
        val MPH_60_130 = EtRangeSpec("mph_60_130", "60–130 mph", EtRangeKind.SPEED_MPH, 60.0, 130.0)
        val KMH_100_200 = EtRangeSpec("kmh_100_200", "100–200 km/h", EtRangeKind.SPEED_KMH, 100.0, 200.0)
        val RPM_3K_6K = EtRangeSpec("rpm_3000_6000", "3000–6000 RPM", EtRangeKind.RPM, 3000.0, 6000.0)

        val DEFAULTS: List<EtRangeSpec> = listOf(FATS, MPH_60_90, MPH_60_130, KMH_100_200)

        fun create(kind: EtRangeKind, startValue: Double, endValue: Double, customLabel: String = ""): EtRangeSpec {
            val lo = minOf(startValue, endValue)
            val hi = maxOf(startValue, endValue)
            val fmtLo = if (lo == lo.toLong().toDouble()) lo.toLong().toString() else String.format(java.util.Locale.US, "%.1f", lo)
            val fmtHi = if (hi == hi.toLong().toDouble()) hi.toLong().toString() else String.format(java.util.Locale.US, "%.1f", hi)
            val label = customLabel.trim().ifBlank { "$fmtLo–$fmtHi ${kind.unitLabel}" }
            val id = "${kind.name.lowercase(java.util.Locale.ROOT)}_${fmtLo}_${fmtHi}"
            return EtRangeSpec(id = id, label = label, kind = kind, startValue = lo, endValue = hi)
        }
    }
}

/** Well-known derived channel IDs computed automatically by [UniversalLogLoader] and [VirtualDynoCalculator]. */
object DerivedChannelIds {
    const val REL_BOOST_PSI = "__rel_boost_psi"
    const val REL_BOOST_MBAR = "__rel_boost_mbar"
    const val REQ_BOOST_PSI = "__req_boost_psi"
    const val REQ_BOOST_MBAR = "__req_boost_mbar"
    const val BOOST_ERROR_MBAR = "__boost_err_mbar"
    const val BOOST_ERROR_PSI = "__boost_err_psi"
    const val MAX_KNOCK_DEG = "__max_knock_deg"
    const val AFR_ACTUAL = "__afr_act"
    const val AFR_REQUESTED = "__afr_req"
    const val LAMBDA_ERROR = "__lambda_err"
    const val AIRFLOW_HP = "__airflow_hp"
    const val IDC_PCT = "__idc_pct"
    const val SPEED_MPH = "__speed_mph"
    const val SPEED_KMH = "__speed_kmh"
    const val IAT_F = "__iat_f"
    const val IAT_C = "__iat_c"
    const val AMBIENT_C = "__ambient_c"
    const val ACCEL_RPM_S = "__accel_rpm_s"
    const val DYNO_WHP = "__dyno_whp"
    const val DYNO_WKW = "__dyno_wkw"
    const val DYNO_WTQ_LBFT = "__dyno_wtq_lbft"
    const val DYNO_WTQ_NM = "__dyno_wtq_nm"
    const val DYNO_CRANK_HP = "__dyno_crank_hp"
    const val DYNO_CRANK_KW = "__dyno_crank_kw"
    const val DYNO_CRANK_TQ_LBFT = "__dyno_crank_tq_lbft"
    const val DYNO_CRANK_TQ_NM = "__dyno_crank_tq_nm"
    const val DYNO_ACCEL_G = "__dyno_accel_g"
}

/** Canonical signal roles detected automatically across ME7Logger, DS1 MED17, MxT Logger, and Zeitronix CSVs. */
enum class CanonicalSignal {
    RPM,
    THROTTLE_PCT,
    PEDAL_PCT,
    ACT_MAP_MBAR,
    REQ_MAP_MBAR,
    BARO_MBAR,
    AMBIENT_TEMP_C,
    WGDC_PCT,
    ACT_LOAD_PCT,
    REQ_LOAD_PCT,
    TIMING_DEG,
    ACT_LAMBDA,
    REQ_LAMBDA,
    STFT_FACTOR,
    LTFT_FACTOR,
    MAF_GS,
    MAF_V,
    IAT_C,
    COOLANT_C,
    EGT_C,
    SPEED_KMH,
    GEAR,
    INJ_PULSE_MS,
    RAIL_PRESSURE,
    ETHANOL_PCT,
    ECU_TORQUE_NM,
}

/** A single numeric channel column in a [LogTable] (either raw from CSV or derived). */
data class LogChannel(
    val id: String,
    val name: String,
    val unit: String = "",
    val alias: String = "",
    val isDerived: Boolean = false,
    val values: DoubleArray,
) {
    val displayName: String
        get() = if (alias.isNotBlank() && !alias.equals(name, ignoreCase = true)) "$name ($alias)" else name

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LogChannel) return false
        return id == other.id && name == other.name && unit == other.unit && isDerived == other.isDerived &&
            values.contentEquals(other.values)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + values.contentHashCode()
        return result
    }
}

/**
 * Full parsed log table holding every raw numeric channel from the CSV plus canonical signal mappings
 * and derived engineering channels.
 */
data class LogTable(
    val id: String,
    val label: String,
    val revision: Int?,
    /** Null for a table no file holds: a simulated pull. */
    val sourceFile: File?,
    val kind: LogKind,
    val timeSec: DoubleArray,
    val channels: List<LogChannel>,
    val canonicalMap: Map<CanonicalSignal, String>,
    val knockChannelIds: List<String>,
) {
    val rowCount: Int get() = timeSec.size

    private val byId: Map<String, LogChannel> = channels.associateBy { it.id }

    fun channel(id: String): LogChannel? = byId[id]

    fun canonical(signal: CanonicalSignal): LogChannel? = canonicalMap[signal]?.let { byId[it] }

    val durationSec: Double
        get() = if (timeSec.size >= 2) (timeSec.last() - timeSec.first()).coerceAtLeast(0.0) else 0.0
}

/**
 * Road-load vehicle, transmission, tire, and atmospheric setup for Virtual Dyno wheel & crank power
 * estimation. Stores **individual transmission gear ratios** AND **final drive ratio(s)** separately
 * so tuners can enter exact gearbox & diff specs (including dual-final-drive DSG boxes like DQ500).
 */
@Serializable
data class VehicleDynoProfile(
    val name: String,
    val curbWeightKg: Double,
    val occupantCargoKg: Double = 90.0,
    val dragCoefficientCd: Double,
    val frontalAreaM2: Double,
    val rollingResistanceCrr: Double = 0.015,
    val tireSizeSpec: String,
    val tireDiameterMm: Double,
    /** Individual transmission gear ratios indexed by gear number 1..7 (before final drive). */
    val gearRatios: Map<Int, Double>,
    /** Primary differential / final drive ratio (e.g. 4.111 for Audi 01E). */
    val finalDriveRatio: Double,
    /** Optional secondary final drive ratio for dual-FD gearboxes (e.g. DQ500 G2/3/6/7 = 3.444). */
    val secondaryFinalDriveRatio: Double? = null,
    /** Gears that use [secondaryFinalDriveRatio] instead of [finalDriveRatio]. */
    val secondaryFinalDriveGears: Set<Int> = emptySet(),
    val defaultGear: Int = 3,
    val drivetrainLossPct: Double = 20.0,
    val rotatingInertiaFactor: Double = 1.06,
    val roadGradePct: Double = 0.0,
    val ambientTempC: Double = 20.0,
    val baroMbar: Double = 1013.25,
    /** Prefer logged barometric pressure & ambient temp when present in the log. */
    val useLoggedAtmosphere: Boolean = true,
    /**
     * When true, SAE/STD correction is only applied if the log actually provides valid atmospheric
     * barometric data (otherwise leaves that pull at 1.00× uncorrected instead of inventing a factor).
     */
    val requireLoggedDataForSae: Boolean = true,
    val correctionStandard: DynoCorrectionStandard = DynoCorrectionStandard.UNCORRECTED,
    val speedSource: DynoSpeedSource = DynoSpeedSource.AUTO_GEAR_OR_VSS,
    val smoothingLevel: Int = 3,
    val showCrankEstimate: Boolean = false,
) {
    val totalMassKg: Double get() = (curbWeightKg + occupantCargoKg).coerceAtLeast(400.0)
    val totalMassLb: Double get() = totalMassKg * KG_TO_LB
    val curbWeightLb: Double get() = curbWeightKg * KG_TO_LB
    val occupantCargoLb: Double get() = occupantCargoKg * KG_TO_LB

    /** Final drive ratio applicable to [gear]. */
    fun finalDriveForGear(gear: Int): Double =
        if (secondaryFinalDriveRatio != null && gear in secondaryFinalDriveGears) secondaryFinalDriveRatio
        else finalDriveRatio

    /** Overall drive ratio (`gearRatio × finalDriveForGear(gear)`) for [gear]. */
    fun totalRatioForGear(gear: Int): Double? {
        val g = gearRatios[gear] ?: gearRatios[defaultGear] ?: gearRatios.values.firstOrNull() ?: return null
        val effGear = if (gear in gearRatios) gear else defaultGear
        return g * finalDriveForGear(effGear)
    }

    /** Convenience map of overall ratios for all defined gears. */
    val totalGearRatios: Map<Int, Double>
        get() = gearRatios.mapValues { (g, r) -> r * finalDriveForGear(g) }

    /** Why no car has these settings, or null when they can be used. */
    fun unusableReason(): String? {
        fun outside(name: String, value: Double, range: ClosedFloatingPointRange<Double>, unit: String = ""): String? =
            if (value in range) null else "$name must be ${range.start} to ${range.endInclusive}$unit"
        return outside("Curb weight", curbWeightKg, 500.0..4500.0, " kg")
            ?: outside("Driver and fuel", occupantCargoKg, 0.0..600.0, " kg")
            ?: outside("Drag Cd", dragCoefficientCd, 0.15..0.80)
            ?: outside("Frontal area", frontalAreaM2, 0.8..5.0, " m²")
            ?: outside("Rolling Crr", rollingResistanceCrr, 0.005..0.05)
            ?: "Tyre size is not one MxT can read".takeIf { parseTireDiameterMm(tireSizeSpec) == null }
            ?: outside("Tyre diameter", tireDiameterMm, 400.0..1100.0, " mm")
            ?: "There must be at least one gear ratio".takeIf { gearRatios.isEmpty() }
            ?: gearRatios.entries.firstNotNullOfOrNull { (gear, ratio) -> outside("G$gear ratio", ratio, 0.4..6.0) }
            ?: "Default gear $defaultGear has no gear ratio".takeIf { defaultGear !in gearRatios }
            ?: outside("Final drive", finalDriveRatio, 1.5..8.0)
            ?: secondaryFinalDriveRatio?.let { outside("Second final drive", it, 1.5..8.0) }
            ?: outside("Drivetrain loss", drivetrainLossPct, 0.0..35.0, " %")
            ?: outside("Rotating inertia factor", rotatingInertiaFactor, 1.0..2.0)
            ?: outside("Road grade", roadGradePct, -15.0..15.0, " %")
            ?: outside("Ambient temperature", ambientTempC, -30.0..60.0, " °C")
            ?: outside("Barometric pressure", baroMbar, 650.0..1150.0, " mbar")
            ?: "Smoothing must be 0 to 7".takeIf { smoothingLevel !in 0..7 }
    }

    val usable: Boolean get() = unusableReason() == null

    /** [preset]'s vehicle, keeping how this profile reads and corrects a log. */
    fun withPreset(preset: VehicleDynoProfile): VehicleDynoProfile = preset.copy(
        correctionStandard = correctionStandard,
        speedSource = speedSource,
        smoothingLevel = smoothingLevel,
        showCrankEstimate = showCrankEstimate,
        requireLoggedDataForSae = requireLoggedDataForSae,
        useLoggedAtmosphere = useLoggedAtmosphere,
    )

    companion object {
        const val KG_TO_LB = 2.20462262185
        const val LB_TO_KG = 1.0 / KG_TO_LB
        const val M2_TO_FT2 = 10.7639104167
        const val FT2_TO_M2 = 1.0 / M2_TO_FT2
        const val HP_TO_KW = 0.745699872
        const val KW_TO_HP = 1.0 / HP_TO_KW
        const val NM_TO_LBFT = 0.7375621493
        const val LBFT_TO_NM = 1.3558179483
        const val MBAR_TO_PSI = 0.0145037738
        const val KMH_TO_MPH = 0.6213711922
        const val MPH_TO_KMH = 1.609344

        /**
         * Parses a standard tire spec (e.g. `"225/45R17"`, `"235/35-19"`, `"25.0 in"`, `"635 mm"`)
         * into overall outer diameter in millimetres. Returns null if unparseable.
         */
        fun parseTireDiameterMm(spec: String): Double? {
            val trimmed = spec.trim()
            if (trimmed.isEmpty()) return null
            val metric = Regex("""^(\d{3})\s*/\s*(\d{2,3})\s*[RrZz\-]?\s*(\d{2})$""").matchEntire(trimmed)
            if (metric != null) {
                val widthMm = metric.groupValues[1].toDouble()
                val aspect = metric.groupValues[2].toDouble() / 100.0
                val rimIn = metric.groupValues[3].toDouble()
                return rimIn * 25.4 + 2.0 * widthMm * aspect
            }
            val inches = Regex("""^(\d+(?:[.,]\d+)?)\s*(?:in|")$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            if (inches != null) {
                val v = inches.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
                return (v * 25.4).takeIf { it in 400.0..1100.0 }
            }
            val mm = Regex("""^(\d+(?:[.,]\d+)?)\s*(?:mm)?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
            if (mm != null) {
                val v = mm.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
                return v.takeIf { it in 400.0..1100.0 }
            }
            return null
        }

        val B5_S4 = VehicleDynoProfile(
            name = "Audi B5 S4 (2.7T · 01E 6MT)",
            curbWeightKg = 1630.0, // 3,593 lb
            occupantCargoKg = 90.0,
            dragCoefficientCd = 0.31,
            frontalAreaM2 = 2.05, // 22.1 ft²
            rollingResistanceCrr = 0.015,
            tireSizeSpec = "225/45R17",
            tireDiameterMm = parseTireDiameterMm("225/45R17")!!,
            gearRatios = mapOf(
                1 to 3.500,
                2 to 1.889,
                3 to 1.231,
                4 to 0.967,
                5 to 0.806,
                6 to 0.684,
            ),
            finalDriveRatio = 4.111,
            defaultGear = 3,
            drivetrainLossPct = 20.0,
        )

        val RS3_8V = VehicleDynoProfile(
            name = "Audi RS3 8V / TTRS 8S (2.5T · DQ500)",
            curbWeightKg = 1590.0, // 3,505 lb
            occupantCargoKg = 90.0,
            dragCoefficientCd = 0.33,
            frontalAreaM2 = 2.19, // 23.6 ft²
            rollingResistanceCrr = 0.015,
            tireSizeSpec = "235/35R19",
            tireDiameterMm = parseTireDiameterMm("235/35R19")!!,
            // DQ500 individual gear ratios with dual final drive (FD1=4.769 for G1/4/5; FD2=3.444 for G2/3/6/7)
            gearRatios = mapOf(
                1 to 3.563,
                2 to 2.526,
                3 to 1.679,
                4 to 1.022,
                5 to 0.788,
                6 to 0.761,
                7 to 0.635,
            ),
            finalDriveRatio = 4.769,
            secondaryFinalDriveRatio = 3.444,
            secondaryFinalDriveGears = setOf(2, 3, 6, 7),
            defaultGear = 3,
            drivetrainLossPct = 18.0,
        )

        val B5_RS4 = VehicleDynoProfile(
            name = "Audi B5 RS4 (2.7T · 01E 6MT)",
            curbWeightKg = 1620.0,
            occupantCargoKg = 90.0,
            dragCoefficientCd = 0.34,
            frontalAreaM2 = 2.12,
            rollingResistanceCrr = 0.015,
            tireSizeSpec = "255/35R18",
            tireDiameterMm = parseTireDiameterMm("255/35R18")!!,
            gearRatios = B5_S4.gearRatios,
            finalDriveRatio = 4.111,
            defaultGear = 3,
            drivetrainLossPct = 20.0,
        )

        val GOLF_R_S3 = VehicleDynoProfile(
            name = "VW Golf R / Audi S3 (2.0T · AWD)",
            curbWeightKg = 1515.0, // 3,340 lb
            occupantCargoKg = 90.0,
            dragCoefficientCd = 0.32,
            frontalAreaM2 = 2.19,
            rollingResistanceCrr = 0.015,
            tireSizeSpec = "235/35R19",
            tireDiameterMm = parseTireDiameterMm("235/35R19")!!,
            gearRatios = mapOf(
                1 to 3.400,
                2 to 2.050,
                3 to 1.333,
                4 to 0.950,
                5 to 0.737,
                6 to 0.595,
            ),
            finalDriveRatio = 4.235,
            defaultGear = 3,
            drivetrainLossPct = 18.0,
        )

        val S6_C7_5 = VehicleDynoProfile(
            name = "Audi C7.5 S6 / S7 (4.0T · DL501 7DCT)",
            curbWeightKg = 2035.0, // 4,486 lb
            occupantCargoKg = 90.0,
            dragCoefficientCd = 0.29,
            frontalAreaM2 = 2.31, // 24.9 ft²
            rollingResistanceCrr = 0.015,
            tireSizeSpec = "255/35R20",
            tireDiameterMm = parseTireDiameterMm("255/35R20")!!,
            gearRatios = mapOf(
                1 to 3.692,
                2 to 2.150,
                3 to 1.406,
                4 to 1.025,
                5 to 0.787,
                6 to 0.625,
                7 to 0.519,
            ),
            finalDriveRatio = 4.093,
            defaultGear = 3,
            drivetrainLossPct = 18.0,
        )

        val ALL_PRESETS: List<VehicleDynoProfile> = listOf(B5_S4, S6_C7_5, RS3_8V, B5_RS4, GOLF_R_S3)

        fun defaultFor(platform: EcuPlatform, carName: String = ""): VehicleDynoProfile {
            val lower = carName.lowercase(java.util.Locale.ROOT)
            if (lower.contains("s6") || lower.contains("s7") || lower.contains("rs6") || lower.contains("rs7") || lower.contains("4.0")) {
                return S6_C7_5
            }
            return ecu.registry.EcuModules.forPlatform(platform).simulator.defaultLogPlotterPreset
        }
    }
}

/** Configuration controlling WOT pull segmentation and chart filtering. */
data class PullFilterConfig(
    val minThrottlePct: Double = 80.0,
    val minStartRpm: Double = 1800.0,
    val minRpmSpan: Double = 1000.0,
    val minSamples: Int = 10,
    val gearFilter: Int? = null,
    val goodPullsOnly: Boolean = false,
    val rpmMinClip: Double? = null,
    val rpmMaxClip: Double? = null,
)

/** Per-sample computed Virtual Dyno curves for a single WOT pull. */
data class DynoCurveResult(
    /** Row indices into the owning [LogTable]. */
    val rowIndices: IntArray,
    val rpm: DoubleArray,
    val pullTimeSec: DoubleArray,
    val speedKmh: DoubleArray,
    val accelG: DoubleArray,
    val whp: DoubleArray,
    val wtqLbFt: DoubleArray,
    val wtqNm: DoubleArray,
    val crankHp: DoubleArray,
    val crankTqLbFt: DoubleArray,
    val crankTqNm: DoubleArray,
    val airflowHp: DoubleArray,
    val correctionFactor: Double,
    val correctionApplied: Boolean,
    val saeAvailability: SaeDataAvailability,
    val baroUsedMbar: Double,
    val tempUsedC: Double,
    val speedSourceUsed: String,
    val peakWhp: Double,
    val peakWhpRpm: Double,
    val peakWtqLbFt: Double,
    val peakWtqNm: Double,
    val peakWtqRpm: Double,
    val peakCrankHp: Double,
    val peakCrankTqLbFt: Double,
    val peakCrankTqNm: Double,
    val peakAirflowHp: Double?,
)

/** Key benchmark and health summary metrics for one WOT pull, including arbitrary custom ETs. */
data class PullPerformanceMetrics(
    /** Iconic B5 S4 / ME7 benchmark: 4200 → 6500 RPM elapsed time (seconds). */
    val fatsSec: Double?,
    /** Universal turbo spool/pull benchmark: 3000 → 6000 RPM elapsed time (seconds). */
    val rpm3kTo6kSec: Double?,
    /** 60 → 130 mph elapsed time (seconds). */
    val mph60To130Sec: Double?,
    /** 100 → 200 km/h elapsed time (seconds). */
    val kmh100To200Sec: Double?,
    /** Custom elapsed-time benchmarks keyed by [EtRangeSpec.id] -> elapsed seconds (null if range not spanned). */
    val customEtsSec: Map<String, Double?> = emptyMap(),
    val peakBoostMbar: Double?,
    val peakBoostPsi: Double?,
    val maxKnockRetardDeg: Double?,
    val minTimingDeg: Double?,
    val maxTimingDeg: Double?,
    val meanWotAfr: Double?,
    val minAfr: Double?,
    val maxIatC: Double?,
    val iatDeltaC: Double?,
)

/** One detected WOT acceleration pull within a [LogTable], enriched with Virtual Dyno curves and metrics. */
data class PlotterWotPull(
    val pullId: String,
    val logId: String,
    val logLabel: String,
    val revision: Int?,
    val pullNumber: Int,
    val startRow: Int,
    val endRow: Int,
    val gear: Int,
    val gearDetectedFromLog: Boolean,
    val rpmStart: Double,
    val rpmEnd: Double,
    val durationSec: Double,
    val sampleCount: Int,
    val quality: PullSegmenter.PullQuality,
    val dyno: DynoCurveResult,
    val metrics: PullPerformanceMetrics,
) {
    /** Which side of a simulated run this pull is, so that it cannot be taken for a logged one; null for a logged pull. */
    val runSide: String?
        get() = when (logId) {
            PlotterRun.BASE_ID -> "Sim base"
            PlotterRun.CANDIDATE_ID -> "Sim candidate"
            else -> null
        }

    val shortLabel: String
        get() {
            runSide?.let { return "$it (G$gear)" }
            val revPart = revision?.let { "${revLabel(it)} · " } ?: ""
            val gearPart = if (gear > 0) "G$gear" else "G?"
            return "${revPart}P$pullNumber ($gearPart)"
        }
}

// ─────────────────────────────────────────────────────────────────────────────
// Aggregate Set / Cohort Comparison Models (e.g. 2.7T Engine vs 2.8T Engine)
// ─────────────────────────────────────────────────────────────────────────────

/** A file/revision/folder entry belonging to a named [LogCohortDefinition]. */
data class CohortLogFile(
    val id: String,
    val file: File,
    val label: String,
    val revision: Int? = null,
    val hack5120: Boolean = false,
)

/** User-defined group of logs/revisions/folders to aggregate as one comparison cohort. */
data class LogCohortDefinition(
    val id: String,
    val name: String,
    val colorIndex: Int,
    /** Revisions of the open car selected into this cohort. */
    val revisions: Set<Int> = emptySet(),
    /** Optional folders whose `.csv`/`.log` files are scanned recursively/directly into this cohort. */
    val folders: List<File> = emptyList(),
    /** Individual external CSV files explicitly added to this cohort. */
    val files: List<File> = emptyList(),
    /** Optional other car IDs (from the same customer) whose logs are included in this cohort. */
    val otherCarIds: Set<String> = emptySet(),
    /** Optional per-cohort vehicle/drivetrain override (null = use shared Dyno Setup profile). */
    val profileOverride: VehicleDynoProfile? = null,
)

/** Summary distribution statistics for a scalar metric across a cohort's pulls. */
data class MetricSummaryStats(
    val count: Int,
    val mean: Double,
    val median: Double,
    val stdDev: Double,
    val min: Double,
    val max: Double,
)

/** One RPM bin on a cohort's aggregated dyno/telemetry curve (mean ± stdDev + min/max). */
data class AggregateRpmBin(
    val rpm: Double,
    val pullCount: Int,
    val whpMean: Double,
    val whpStd: Double,
    val wtqLbFtMean: Double,
    val wtqLbFtStd: Double,
    val wtqNmMean: Double,
    val wtqNmStd: Double,
    val crankHpMean: Double,
    val crankHpStd: Double,
    val crankTqLbFtMean: Double,
    val crankTqLbFtStd: Double,
    val crankTqNmMean: Double,
    val crankTqNmStd: Double,
    val boostPsiMean: Double?,
    val boostPsiStd: Double?,
    val boostMbarMean: Double?,
    val boostMbarStd: Double?,
    val timingDegMean: Double?,
    val afrMean: Double?,
    val knockDegMean: Double?,
)

/** Full aggregated statistical result for one [LogCohortDefinition] across all its logs & pulls. */
data class AggregatedCohortResult(
    val cohortId: String,
    val name: String,
    val colorIndex: Int,
    val logCount: Int,
    val pullCount: Int,
    val saeAppliedCount: Int,
    val saeSkippedMissingDataCount: Int,
    val pulls: List<PlotterWotPull>,
    /** RPM-binned curves (every 50 RPM) with mean and ±1σ envelopes. */
    val rpmBins: List<AggregateRpmBin>,
    val peakWhp: MetricSummaryStats?,
    val peakWtqLbFt: MetricSummaryStats?,
    val peakWtqNm: MetricSummaryStats?,
    val peakCrankHp: MetricSummaryStats?,
    val peakCrankTqLbFt: MetricSummaryStats?,
    val peakCrankTqNm: MetricSummaryStats?,
    val peakBoostPsi: MetricSummaryStats?,
    val peakBoostMbar: MetricSummaryStats?,
    val maxKnockDeg: MetricSummaryStats?,
    val correctionFactor: MetricSummaryStats?,
    /** Per-ET-range aggregate stats keyed by [EtRangeSpec.id]. */
    val etStats: Map<String, MetricSummaryStats>,
)

/** Statistical comparison between a candidate cohort and a baseline cohort (e.g. 2.8T vs 2.7T). */
data class CohortDeltaSummary(
    val baseCohortId: String,
    val compareCohortId: String,
    val compareName: String,
    val peakWhpMeanDelta: Double?,
    val peakWhpPctDelta: Double?,
    val peakCrankHpMeanDelta: Double?,
    val peakWtqLbFtMeanDelta: Double?,
    val peakWtqNmMeanDelta: Double?,
    /** Mean WHP difference integrated across the shared RPM overlap band. */
    val avgWhpDeltaInOverlap: Double?,
    val whpWelchPValue: Double?,
    /** Per-ET-range delta stats keyed by [EtRangeSpec.id]. */
    val etDeltas: Map<String, EtDeltaStat>,
)

/** Delta for one ET range between baseline and comparison cohorts (negative delta = faster!). */
data class EtDeltaStat(
    val rangeId: String,
    val label: String,
    val baseMeanSec: Double,
    val compareMeanSec: Double,
    /** `compareMean - baseMean` (negative means comparison cohort is FASTER). */
    val deltaSec: Double,
    /** Percentage change (`delta / baseMean * 100`, negative = faster). */
    val deltaPct: Double,
    val welchPValue: Double?,
    val baseCount: Int,
    val compareCount: Int,
)
