package domain.port

import data.project.CarHardware
import domain.model.logplotter.VehicleDynoProfile
import domain.model.fueltrim.FuelTrimSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * Immutable domain value object for Closed-Loop MLHFM filter parameters, decoupled from
 * `java.util.prefs.Preferences`.
 */
data class ClosedLoopFilterSettings(
    val minThrottleAngle: Double = 0.0,
    val minRpm: Double = 0.0,
    val maxDerivative: Double = 50.0,
    val mlofsKgH: Double = 0.0,
    val useRobustEstimator: Boolean = false
)

/**
 * Immutable domain value object for Open-Loop MLHFM filter & airflow estimation parameters.
 */
data class OpenLoopFilterSettings(
    val minThrottleAngle: Double = 80.0,
    val minRpm: Double = 2000.0,
    val minMe7Points: Int = 75,
    val minAfrPoints: Int = 150,
    val maxAfr: Double = 16.0,
    val fuelInjectorSize: Double = 349.0,
    val gasolineGramsPerCubicCentimeter: Double = 0.7,
    val numFuelInjectors: Double = 6.0,
    val stoichAfr: Double = 14.7,
    val transportLagMs: Double = 0.0,
    val mlofsKgH: Double = 0.0,
    val widebandMe75Mode: Boolean = false,
    val cleanBinning: Boolean = false,
    val tvubDeadTimeMs: Double = 0.0
)

/**
 * Immutable domain value object for KFMIOP target pressure preferences.
 */
data class KfmiopSettings(
    val maxMapPressure: Double = 2550.0,
    val maxBoostPressure: Double = 2100.0
)

/**
 * Immutable domain value object for PLSOL / MED17 adaptive VE pressure-to-load parameters.
 */
data class PlsolModelSettings(
    val kfurl: Double = 0.1037,
    val pbrints: Double = 0.0
)

/**
 * Full persisted PLSOL calculator settings (`PlsolPreferences`).
 */
data class PlsolSettings(
    val barometricPressure: Double = 1013.0,
    val intakeAirTemperature: Double = 20.0,
    val kfurl: Double = 0.1037,
    val pbrints: Double = DEFAULT_PBRINTS_HPA,
    val typedPbrints: Double? = null,
    val displacement: Double = 2.7,
    val rpm: Int = 6000
) {
    companion object {
        const val DEFAULT_PBRINTS_HPA: Double = 0.0
    }
}

/**
 * Immutable domain value object for Primary Fueling (KRKTE/KRKATE) calculator preferences.
 */
data class PrimaryFuelingSettings(
    val airDensity: Double = 1.2929,
    val displacement: Double = 2.6976,
    val numCylinders: Int = 6,
    val stoichiometricAfr: Double = 14.7,
    val gasolineGramsPerCubicCentimeter: Double = 0.7,
    val fuelInjectorSize: Double = 349.0,
    val e0Density: Double = 0.755,
    val e0Afr: Double = 14.7,
    val e100Density: Double = 0.789,
    val e100Afr: Double = 9.0
)

/**
 * Immutable domain value object for MED17 Dual Injection (PFI + GDI) preferences.
 */
data class DualInjectionSettings(
    val portInjectorFlowRateCcMin: Double = 145.0,
    val portInjectorFuelPressureBar: Double = 4.0,
    val portInjectorDeadTimeMs: Double = 0.0,
    val directInjectorFlowRateCcMin: Double = 1077.0,
    val directInjectorFuelPressureBar: Double = 240.0,
    val directInjectorDeadTimeMs: Double = 0.0,
    val portSharePercentDefault: Double = 30.0,
    val krkateAlreadyPressureCompensated: Boolean = false,
    val referencePortDifferentialPressureBar: Double = 3.0,
    val operatingManifoldPressureBarGauge: Double = 0.0,
    val referenceDirectPressureBarAbsolute: Double = 240.0,
    val numPortInjectors: Int = 5,
    val numDirectInjectors: Int = 5
)

/**
 * Immutable snapshot of configured ME7 log column names needed by WDKUGDN cam-angle binning.
 */
data class WdkugdnLogHeaders(
    val intakeCamAngle: String = "wnwsrm_w",
    val rpm: String = "nmot",
    val throttleAngle: String = "wdkba"
)

/**
 * Immutable domain value object for Optimizer analysis preferences (`OptimizerPreferences`).
 */
data class OptimizerSettings(
    val mapToleranceMbar: Double = 30.0,
    val ldrxnTarget: Double = 191.0,
    val kfldimxOverheadPercent: Double = 8.0,
    val minThrottleAngle: Double = 80.0,
    val kfurl: Double = 0.106
)

/**
 * Domain port for per-car calibration settings and active profile updates.
 */
interface CarSettingsRepository {
    /** The tuner's choice of boost control for this car: Bosch PID until they pick Feed-forward. */
    val feedForward: StateFlow<Boolean>

    /** Saves the choice with the car; [feedForward] keeps its value if the save fails. */
    fun setFeedForward(enabled: Boolean)

    /** What is bolted to the car; a null value is not said yet. */
    val hardware: StateFlow<CarHardware>

    /**
     * Applies [change] to the car's latest hardware and saves it; the calculator settings follow. Throws, changing
     * nothing, when there is no car, a value is one no part can have, or the save fails.
     */
    fun updateHardware(change: (CarHardware) -> CarHardware)

    /** The MAF housing diameter (mm) each MLHFM curve of this car was made for, by the curve's fingerprint. */
    val mlhfmHousingByCurve: StateFlow<Map<String, Double>>

    /** Throws, changing nothing, when there is no car or the save fails. */
    fun recordMlhfmHousing(curveKey: String, diameterMm: Double)

    /** The Virtual Dyno settings in force for the car, saved or preset; null without a car. */
    val dynoProfile: StateFlow<VehicleDynoProfile?>
    /** Saves [profile] with the car. Throws, changing nothing, when it is not usable or cannot be saved. */
    fun saveDynoProfile(profile: VehicleDynoProfile)

    val profileVersion: StateFlow<Int>
    /** ME7 5120-hack mode of the BIN that is open. Each revision has its own. */
    val hack5120: StateFlow<Boolean>
    val wdkugdnLogHeaders: StateFlow<WdkugdnLogHeaders>
    val closedLoopSettings: StateFlow<ClosedLoopFilterSettings>
    val openLoopSettings: StateFlow<OpenLoopFilterSettings>
    val fuelTrimSettings: StateFlow<FuelTrimSettings>
    val kfmiopSettings: StateFlow<KfmiopSettings>
    val plsolModelSettings: StateFlow<PlsolModelSettings>
    val plsolSettings: StateFlow<PlsolSettings>
    val primaryFuelingSettings: StateFlow<PrimaryFuelingSettings>
    val dualInjectionSettings: StateFlow<DualInjectionSettings>
    val optimizerSettings: StateFlow<OptimizerSettings>

    fun loadClosedLoopSettings(): ClosedLoopFilterSettings
    fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings)

    fun loadOpenLoopSettings(): OpenLoopFilterSettings
    /**
     * Saves the filter and [hardwareChange] to the car in one save: both, or, throwing, neither.
     */
    fun saveOpenLoopSettings(settings: OpenLoopFilterSettings, hardwareChange: (CarHardware) -> CarHardware = { it })

    fun loadFuelTrimSettings(): FuelTrimSettings
    fun saveFuelTrimSettings(settings: FuelTrimSettings)

    fun loadKfmiopSettings(): KfmiopSettings
    fun saveKfmiopSettings(settings: KfmiopSettings)

    fun loadPlsolModelSettings(): PlsolModelSettings
    fun savePlsolModelSettings(settings: PlsolModelSettings)

    fun loadPlsolSettings(): PlsolSettings
    fun savePlsolSettings(settings: PlsolSettings)

    fun loadManualPspvdkug(): String = ""
    fun saveManualPspvdkug(value: String) {}

    fun loadPrimaryFuelingSettings(): PrimaryFuelingSettings
    fun savePrimaryFuelingSettings(settings: PrimaryFuelingSettings)

    fun loadDualInjectionSettings(): DualInjectionSettings
    fun saveDualInjectionSettings(settings: DualInjectionSettings)

    fun loadOptimizerSettings(): OptimizerSettings
    fun saveOptimizerSettings(settings: OptimizerSettings)

    fun setHack5120(enabled: Boolean)

    /** Throttle Handoff's window of the open file (its draft's or its revision's), null when none was written. */
    fun loadHandoffWindowSeconds(): Double?

    /** Whether a window can be kept now: only a draft takes one, a revision's never changes. */
    fun keepsHandoffWindow(): Boolean

    /** Keeps [seconds] with the open draft; call after its write succeeded, as a first write starts the draft. */
    fun saveHandoffWindowSeconds(seconds: Double)

    fun loadWdkugdnLogHeaders(): WdkugdnLogHeaders
}
