package ui.screens.dualinjection

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.injector.KrkteScalingResult
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.BinKrkateContext
import domain.model.pfi.FuelRailDiagnosticResult
import domain.model.pfi.LogDrivenPfiTuneResult
import domain.model.pfi.Med17InjectorResult
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PfiShareResult
import domain.model.pfi.ReversePfiResult
import domain.port.BinWriteOutcome
import ecu.api.MapWriteTargetPolicy
import ui.components.parseDecimalOrNull

/** Sub-views inside MED17 `CalibrationStepId.INJECTORS`. */
enum class Med17InjectorsView(val label: String, val tag: String) {
    PORT_INJECTOR("Port Injector", "port"),
    DIRECT_INJECTOR("Direct Injector", "direct"),
    DEAD_TIME("Dead Time", "dead-time"),
}

/** Sub-views inside MED17 `CalibrationStepId.PFI_SHARE`. */
enum class Med17PfiShareView(val tag: String) {
    SUGGESTED("suggested"),
    CURRENT("draft"),
    CHANGE("change"),
}

/** Legacy ViewModel enums kept for out-of-scope domain test compatibility. */
enum class ReverseCalcMode { LOG_DRIVEN, ANALYTICAL }
enum class Ds1KrkateSlotScope { ALL_GASOLINE, ALL_ETHANOL, ALL_SWITCH_AND_NATIVE }

/** Legacy pending-write payload kept for out-of-scope ViewModel test compatibility (never shown as a UI modal). */
sealed interface DualInjectionPendingWrite {
    val title: String
    val message: String

    data class PortDs1Batch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>,
    ) : DualInjectionPendingWrite
}

/** Shared engine and flex-fuel endpoint inputs used by both Port and Direct Injector calculators. */
data class Med17EngineFuelInputs(
    val airDensity: String = "1.2929",
    val displacement: String = "2.48",
    val cylinders: String = "5",
    val e0Density: String = "0.755",
    val e0Afr: String = "14.7",
    val e100Density: String = "0.789",
    val e100Afr: String = "9.0",
)

private val EMPTY_PFI_CATALOG = MapWriteTargetPolicy.SwitchCatalog(
    family = MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI,
    nativeTables = emptyList(),
    gasolineSlots = emptyList(),
    ethanolSlots = emptyList(),
)

private val EMPTY_GDI_CATALOG = MapWriteTargetPolicy.SwitchCatalog(
    family = MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI,
    nativeTables = emptyList(),
    gasolineSlots = emptyList(),
    ethanolSlots = emptyList(),
)

data class PortInjectorTabState(
    val flowRate: String = "145.0",
    val ratedPressure: String = "3.0",
    val ecuReferencePressure: String = "3.0",
    val result: Med17InjectorResult? = null,
    val errorMessage: String? = null,
    val pfiMap: Pair<TableDefinition, Map3d>? = null,
    val catalog: MapWriteTargetPolicy.SwitchCatalog = EMPTY_PFI_CATALOG,
    val switches: List<Int> = emptyList(),
    val selectedSwitch: Int = 0,
    val allSwitches: Boolean = false,
    val beforeE0: Double? = null,
    val beforeE100: Double? = null,
    val writeOutcome: BinWriteOutcome? = null,
    // Dead Time (TVUB_PFI) state
    val tvubPfiMap: Pair<TableDefinition, Map3d>? = null,
    val tvubDeadTime14v: String = "",
    val tvubPairs: String = "",
    val tvubCalculatedMap: Map3d? = null,
    val tvubEdited: Boolean = false,
    val tvubError: String? = null,
    val tvubWriteOutcome: BinWriteOutcome? = null,
    // Legacy compatibility fields for out-of-scope domain VM tests
    val oldFlowRate: String = "145.0",
    val oldPressure: String = "3.0",
    val newFlowRate: String = "",
    val newPressure: String = "3.0",
    val scalingResult: KrkteScalingResult? = null,
    val ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    val ds1Scope: Ds1KrkateSlotScope = Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
) {
    val hasDefinition: Boolean get() = catalog.hasSwitchSlots || pfiMap != null
    val hasDualFuelSlots: Boolean get() = catalog.ethanolSlots.isNotEmpty()
    val hasTvubDefinition: Boolean get() = tvubPfiMap != null
}

data class DirectInjectorTabState(
    val flowRate: String = "1077.0",
    val ratedPressure: String = "240.0",
    val ecuReferencePressure: String = "240.0",
    val result: Med17InjectorResult? = null,
    val errorMessage: String? = null,
    val gdiMap: Pair<TableDefinition, Map3d>? = null,
    val catalog: MapWriteTargetPolicy.SwitchCatalog = EMPTY_GDI_CATALOG,
    val switches: List<Int> = emptyList(),
    val selectedSwitch: Int = 0,
    val allSwitches: Boolean = false,
    val beforeE0: Double? = null,
    val beforeE100: Double? = null,
    val writeOutcome: BinWriteOutcome? = null,
) {
    val hasDefinition: Boolean get() = catalog.hasSwitchSlots || gdiMap != null
    val hasDualFuelSlots: Boolean get() = catalog.ethanolSlots.isNotEmpty()
}

data class SplitCalculatorTabState(
    val selectedView: Med17PfiShareView = Med17PfiShareView.SUGGESTED,
    val targetDiOnTimeMs: String = "6.0",
    val targetDiUserEdited: Boolean = false,
    val portKrkte: String = "",
    val diKrkte: String = "",
    val lastAutoPortKrkte: String? = null,
    val lastAutoDiKrkte: String? = null,
    val pressureAlreadyCompensated: Boolean = false,
    val referencePfiPressure: String = "3.0",
    val operatingPfiRailPressure: String = "4.0",
    val operatingManifoldPressure: String = "0.0",
    val referenceGdiPressure: String = "240.0",
    val operatingGdiPressure: String = "240.0",
    val pfiSplitCatalog: PfiShareCalculator.Ds1PfiShareCatalog = PfiShareCalculator.Ds1PfiShareCatalog(
        nativeWarm = null,
        warmGasoline = emptyList(),
        warmEthanol = emptyList(),
        avgTempGasoline = emptyList(),
        avgTempEthanol = emptyList(),
    ),
    val pfiSplitWarmMap: Pair<TableDefinition, Map3d>? = null,
    val switches: List<Int> = emptyList(),
    val selectedSwitch: Int = 0,
    val allSwitches: Boolean = false,
    val loggedSwitch: Int? = null,
    val userOverrodeSwitch: Boolean = false,
    val binKrkateContext: BinKrkateContext? = null,
    val hasLogDiTime: Boolean = false,
    val loggedFileCount: Int = 0,
    val railDiagnostics: FuelRailDiagnosticResult? = null,
    val reverseResult: ReversePfiResult? = null,
    val logDrivenResult: LogDrivenPfiTuneResult? = null,
    val currentTableMap: Map3d? = null,
    val suggestedTableMap: Map3d? = null,
    val changeTableMap: Map3d? = null,
    val suggestedEdited: Boolean = false,
    val loggedDiPoints: List<Pair<Double, Double>> = emptyList(),
    val suggestedDiPoints: List<Pair<Double, Double>> = emptyList(),
    val errorMessage: String? = null,
    val logStatus: String? = null,
    val showProgress: Boolean = false,
    val splitWriteOutcome: BinWriteOutcome? = null,
    val reverseCalcMode: ReverseCalcMode = ReverseCalcMode.LOG_DRIVEN,
    val resolvedPfiTargets: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val pfiResult: PfiShareResult = PfiShareCalculator.calculateRpmDependentShare(),
) {
    val hasDefinition: Boolean get() = pfiSplitCatalog.hasDs1Slots || pfiSplitCatalog.nativeWarm != null || pfiSplitWarmMap != null
    val hasLogError: Boolean get() = logStatus?.startsWith("Could not read log") == true
}

/**
 * Immutable UI state rendered by [Med17InjectorsScreen] and [Med17PfiShareScreen].
 */
data class DualInjectionUiState(
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val binReading: Boolean = false,
    val rereadPending: Boolean = false,
    val hasPortInjection: Boolean = true,
    val engineFuel: Med17EngineFuelInputs = Med17EngineFuelInputs(),
    val port: PortInjectorTabState = PortInjectorTabState(),
    val direct: DirectInjectorTabState = DirectInjectorTabState(),
    val split: SplitCalculatorTabState = SplitCalculatorTabState(),
    val pendingWrite: DualInjectionPendingWrite? = null,
) {
    val canWritePortKrkte: Boolean
        get() = binLoaded && !binReading && !rereadPending && port.hasDefinition &&
            port.result != null && port.errorMessage == null
    val canWriteDirectKrkte: Boolean
        get() = binLoaded && !binReading && !rereadPending && direct.hasDefinition &&
            direct.result != null && direct.errorMessage == null
    val canWritePortTvub: Boolean
        get() = binLoaded && !binReading && !rereadPending && port.hasTvubDefinition &&
            port.tvubCalculatedMap != null && port.tvubError == null
    val canWritePfiShare: Boolean
        get() = binLoaded && !binReading && !rereadPending && split.hasDefinition &&
            split.suggestedTableMap != null && split.errorMessage == null && !split.showProgress && !split.hasLogError
}

/**
 * Pure parsing helpers for [DualInjectionViewModel].
 */
object DualInjectionUiMapper {

    fun parseTvubPairs(input: String): Map<Double, Double> {
        if (input.isBlank()) return emptyMap()
        val result = linkedMapOf<Double, Double>()
        for (rawPair in splitTvubEntries(input)) {
            val pair = rawPair.trim()
            if (pair.isEmpty()) continue
            val parts = pair.split(":")
            require(parts.size == 2) { "Invalid TVUB pair '$pair'. Expected voltage:deadtime (e.g. 14.0:0.88)." }
            val v = parts[0].parseDecimalOrNull() ?: throw IllegalArgumentException("TVUB voltage must be finite.")
            val dt = parts[1].parseDecimalOrNull() ?: throw IllegalArgumentException("TVUB dead time must be finite.")
            require(v > 0.0 && dt >= 0.0) { "TVUB voltage must be > 0 and dead time >= 0." }
            result[v] = dt
        }
        return result
    }

    private fun splitTvubEntries(input: String): List<String> {
        if (';' in input || '\n' in input) return input.split(';', '\n')
        if (input.count { it == ':' } <= 1) return listOf(input)
        val nextPairPattern = Regex("""^\s*[+-]?\d+(?:[.,]\d+)?\s*:""")
        val out = mutableListOf<String>()
        var start = 0
        var seenColon = false
        for (i in input.indices) {
            when (input[i]) {
                ':' -> seenColon = true
                ',' -> if (seenColon && nextPairPattern.containsMatchIn(input.substring(i + 1))) {
                    out += input.substring(start, i)
                    start = i + 1
                    seenColon = false
                }
            }
        }
        out += input.substring(start)
        return out
    }

    fun parseRequiredFiniteDouble(raw: String, label: String): Double {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$label is required" }
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite number")
        require(parsed.isFinite()) { "$label must be a finite number" }
        return parsed
    }

    fun parseRequiredPositiveDouble(raw: String, label: String): Double {
        val parsed = parseRequiredFiniteDouble(raw, label)
        require(parsed > 0.0) { "$label must be positive" }
        return parsed
    }

    fun parseRequiredPositiveInt(raw: String, label: String): Int {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$label is required" }
        val parsed = trimmed.toIntOrNull()
            ?: throw IllegalArgumentException("$label must be a whole number")
        require(parsed > 0) { "$label must be positive" }
        return parsed
    }

    fun parseOptionalNonNegativeDouble(raw: String, label: String): Double {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0.0
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite non-negative number")
        require(parsed.isFinite() && parsed >= 0.0) {
            "$label must be a finite non-negative number"
        }
        return parsed
    }
}
