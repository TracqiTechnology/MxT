package data.profile

import kotlinx.serialization.Serializable

@Serializable
data class ConfigurationProfile(
    val name: String = "",
    val description: String = "",
    val ecuPlatform: String = "ME7",
    val ecuPartNumbers: List<String> = emptyList(),
    val mapDefinitions: Map<String, MapDefinitionRef> = emptyMap(),
    val primaryFueling: PrimaryFuelingConfig = PrimaryFuelingConfig(),
    val plsol: PlsolConfig = PlsolConfig(),
    val kfmiop: KfmiopConfig = KfmiopConfig(),
    val kfvpdksd: KfvpdksdConfig = KfvpdksdConfig(),
    val wdkugdn: WdkugdnConfig = WdkugdnConfig(),
    val closedLoopFueling: ClosedLoopFuelingConfig = ClosedLoopFuelingConfig(),
    val openLoopFueling: OpenLoopFuelingConfig = OpenLoopFuelingConfig(),
    val dualInjection: DualInjectionConfig = DualInjectionConfig(),
    val fuelTrim: FuelTrimConfig = FuelTrimConfig(),
    val optimizer: OptimizerConfig = OptimizerConfig(),
    val logHeaders: Map<String, String> = emptyMap(),
    val med17LogHeaders: Map<String, String> = emptyMap(),
    val multiMapDefinitions: Map<String, List<MapDefinitionRef>> = emptyMap(),
    /** Not set on the MED17 car this profile was saved from; [primaryFueling] holds a default nobody typed there. */
    val displacementUnset: Boolean = false,
    /** The same of the cylinder count. */
    val cylindersUnset: Boolean = false,
    /** True when the profile file held no `dualInjection` block (leaves the car's injector sizes alone). */
    val dualInjectionUnset: Boolean = false,
) {
    /** ME7's default displacement and cylinder count, neither said to be typed or not, are no engine. */
    private val hasNoEngine: Boolean
        get() = !displacementUnset && !cylindersUnset && PrimaryFuelingConfig().let {
            primaryFueling.displacement == it.displacement && primaryFueling.numCylinders == it.numCylinders
        }

    internal val bringsDisplacement: Boolean get() = !displacementUnset && !hasNoEngine
    internal val bringsCylinders: Boolean get() = !cylindersUnset && !hasNoEngine
    internal val bringsInjection: Boolean get() = !dualInjectionUnset
}

@Serializable
data class MapDefinitionRef(
    val tableName: String = "",
    val tableDescription: String = "",
    val unit: String = ""
)

@Serializable
data class PrimaryFuelingConfig(
    val airDensity: Double = 1.2929,
    val displacement: Double = 2.6976,
    val numCylinders: Int = 6,
    val stoichiometricAfr: Double = 14.7,
    val gasolineGramsPerCcm: Double = 0.7,
    val fuelInjectorSize: Double = 349.0,
    val e0Density: Double = 0.755,
    val e0Afr: Double = 14.7,
    val e100Density: Double = 0.789,
    val e100Afr: Double = 9.0
)

@Serializable
data class PlsolConfig(
    val barometricPressure: Double = 1013.0,
    val intakeAirTemperature: Double = 20.0,
    val kfurl: Double = 0.1037,
    val pbrints: Double = 0.0,
    val typedPbrints: Double? = null,
    val displacement: Double = 2.7,
    val rpm: Int = 6000
)

@Serializable
data class KfmiopConfig(
    val maxMapPressure: Double = 2550.0,
    val maxBoostPressure: Double = 2100.0
)

@Serializable
data class KfvpdksdConfig(
    val maxWastegateCrackingPressure: Double = 200.0,
    val manualPspvdkug: String = ""
)

@Serializable
data class WdkugdnConfig(
    val displacement: Double = 2.7
)

@Serializable
data class ClosedLoopFuelingConfig(
    val minThrottleAngle: Double = 0.0,
    val minRpm: Double = 0.0,
    val maxDerivative: Double = 50.0,
    val mlofsKgH: Double = 0.0,
    val useRobustEstimator: Boolean = false
)

@Serializable
data class OpenLoopFuelingConfig(
    val minThrottleAngle: Double = 80.0,
    val minRpm: Double = 2000.0,
    val minMe7Points: Int = 75,
    val minAfrPoints: Int = 150,
    val maxAfr: Double = 16.0,
    val fuelInjectorSize: Double = 349.0,
    val gasolineGramsPerCcm: Double = 0.7,
    val numFuelInjectors: Double = 6.0,
    val stoichAfr: Double = 14.7,
    val transportLagMs: Double = 0.0,
    val mlofsKgH: Double = 0.0,
    val widebandMe75Mode: Boolean = false,
    val cleanBinning: Boolean = false,
    val tvubDeadTimeMs: Double = 0.0
)

@Serializable
data class DualInjectionConfig(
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

@Serializable
data class FuelTrimConfig(
    val trimThresholdPercent: Double = 3.0,
    val minimumSamples: Int = 3,
    val outlierTolerancePercent: Double = 5.0,
    val maximumRpmChangePerSecond: Double = 1000.0,
    val requireClosedLoopWhenAvailable: Boolean = true,
    val maximumLambdaDeviation: Double = 0.02,
    val includeWotWideband: Boolean = false
)

@Serializable
data class OptimizerConfig(
    val mapToleranceMbar: Double = 30.0,
    val ldrxnTarget: Double = 191.0,
    val kfldimxOverheadPercent: Double = 8.0,
    val minThrottleAngle: Double = 80.0,
    val kfurl: Double = 0.106
)

