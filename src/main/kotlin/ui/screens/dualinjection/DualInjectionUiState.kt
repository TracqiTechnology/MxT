package ui.screens.dualinjection

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.injector.KrkteScalingResult
import domain.model.injector.TvubResult
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.*
import domain.port.BinWriteOutcome
import ui.components.parseDecimalOrNull

enum class PfiShareSource { MANUAL, DEFAULT_CURVE, LOGGED_CURVE, LOGGED_SURFACE }
enum class ReverseCalcMode { LOG_DRIVEN, ANALYTICAL }
enum class Ds1KrkateSlotScope { ALL_GASOLINE, ALL_ETHANOL, ALL_SWITCH_AND_NATIVE }

internal const val STD_BARO_BAR = 1.01325

/** Prepared confirmation dialog payloads for Dual Injection writes across all 3 tabs. */
sealed interface DualInjectionPendingWrite {
    val title: String
    val message: String

    data class PortKrkte(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val newValue: Double
    ) : DualInjectionPendingWrite

    data class PortTvub(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val resampledMap: Map3d
    ) : DualInjectionPendingWrite

    data class PortDs1Batch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>
    ) : DualInjectionPendingWrite

    data class DirectKrkte(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val newValue: Double
    ) : DualInjectionPendingWrite

    data class DirectDs1Batch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>
    ) : DualInjectionPendingWrite

    data class SplitShareBatch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>
    ) : DualInjectionPendingWrite
}

data class PortInjectorTabState(
    val oldFlowRate: String = "145.0",
    val oldPressure: String = "3.0",
    val oldDeadTime: String = "",
    val newFlowRate: String = "",
    val newPressure: String = "3.0",
    val newDeadTime: String = "",
    val newTvubPairs: String = "",
    val scalingResult: KrkteScalingResult? = null,
    val tvubResult: TvubResult? = null,
    val errorMessage: String? = null,
    val pfiMap: Pair<TableDefinition, Map3d>? = null,
    val tvubPfiMap: Pair<TableDefinition, Map3d>? = null,
    val currentKrktePfi: Double? = null,
    val ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    val ds1Scope: Ds1KrkateSlotScope = Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
    val writeOutcome: BinWriteOutcome? = null,
    val ds1WriteOutcome: BinWriteOutcome? = null,
    val tvubWriteOutcome: BinWriteOutcome? = null
) {
    val pfiMapConfigured: Boolean get() = pfiMap != null
    val ds1TargetCount: Int
        get() = when (ds1Scope) {
            Ds1KrkateSlotScope.ALL_GASOLINE -> ds1Slots.gasolineSlots.size
            Ds1KrkateSlotScope.ALL_ETHANOL -> ds1Slots.ethanolSlots.size
            Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> ds1Slots.totalCount + if (pfiMap != null) 1 else 0
        }
}

data class DirectInjectorTabState(
    val oldFlowRate: String = "1077.0",
    val oldPressure: String = "240.0",
    val newFlowRate: String = "",
    val newPressure: String = "240.0",
    val scalingResult: KrkteScalingResult? = null,
    val errorMessage: String? = null,
    val gdiMap: Pair<TableDefinition, Map3d>? = null,
    val currentKrkteGdi: Double? = null,
    val ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    val ds1Scope: Ds1KrkateSlotScope = Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
    val writeOutcome: BinWriteOutcome? = null,
    val ds1WriteOutcome: BinWriteOutcome? = null
) {
    val gdiMapConfigured: Boolean get() = gdiMap != null
    val ds1TargetCount: Int
        get() = when (ds1Scope) {
            Ds1KrkateSlotScope.ALL_GASOLINE -> ds1Slots.gasolineSlots.size
            Ds1KrkateSlotScope.ALL_ETHANOL -> ds1Slots.ethanolSlots.size
            Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> ds1Slots.totalCount + if (gdiMap != null) 1 else 0
        }
}

data class SplitCalculatorTabState(
    val portKrkte: String = "",
    val diKrkte: String = "",
    val lastAutoPortKrkte: String? = null,
    val lastAutoDiKrkte: String? = null,
    val targetLoad: String = "150.0",
    val targetRpm: String = "5000.0",
    val pfiShareSource: PfiShareSource = PfiShareSource.DEFAULT_CURVE,
    val manualPfiShare: String = "30.0",
    val pressureAlreadyCompensated: Boolean = false,
    val referencePfiPressure: String = "3.0",
    val operatingPfiRailPressure: String = "4.0",
    val operatingManifoldPressure: String = "0.0",
    val referenceGdiPressure: String = "240.0",
    val operatingGdiPressure: String = "240.0",
    val useAbsolutePfiPressures: Boolean = false,
    val targetLambdaText: String = "1.0",
    val portDeadTimeText: String = "0.0",
    val diWindowCrankDegText: String = "",
    val useExtendedLoadBins: Boolean = false,
    val pfiResult: PfiShareResult = PfiShareCalculator.calculateRpmDependentShare(),
    val pfi2dResult: PfiShare2dResult? = null,
    val hasLogDiTime: Boolean = false,
    val railDiagnostics: FuelRailDiagnosticResult? = null,
    val show2dView: Boolean = false,
    val errorMessage: String? = null,
    val logStatus: String? = null,
    val showProgress: Boolean = false,
    val binKrkateContext: BinKrkateContext? = null,
    val pfiSplitCatalog: PfiShareCalculator.Ds1PfiShareCatalog = PfiShareCalculator.Ds1PfiShareCatalog(
        nativeWarm = null,
        warmGasoline = emptyList(),
        warmEthanol = emptyList(),
        avgTempGasoline = emptyList(),
        avgTempEthanol = emptyList()
    ),
    val pfiSplitWarmMap: Pair<TableDefinition, Map3d>? = null,
    val pfiWriteScope: PfiShareCalculator.PfiWriteScope = PfiShareCalculator.PfiWriteScope.NATIVE_ONLY,
    val includeNativePfiWithDs1: Boolean = false,
    val resolvedPfiTargets: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val splitWriteOutcome: BinWriteOutcome? = null,
    val sweepLoad: String = "100.0",
    val sweepRows: List<RpmSweepRow> = emptyList(),
    val showReverseCalc: Boolean = false,
    val reverseTargetDi: String = "5.0",
    val reverseCalcMode: ReverseCalcMode = ReverseCalcMode.ANALYTICAL,
    val reverseResult: ReversePfiResult? = null,
    val logDrivenResult: LogDrivenPfiTuneResult? = null
) {
    val hasMeasured2dSurface: Boolean
        get() = pfi2dResult?.provenance?.any { row -> row.any { it == GridValueProvenance.MEASURED } } == true

    val activeDiWindowCrankDeg: Double?
        get() = diWindowCrankDegText.trim().parseDecimalOrNull()?.takeIf { it > 0.0 }
}

/**
 * Immutable UI state rendered by [DualInjectionScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never accesses
 * `BinParser`, `BinWriter`, `BinFilePreferences`, `DualInjectionPreferences`,
 * `KrktePfiPreferences`, `KrkteGdiPreferences`, `TvubPfiPreferences`, `ProfileManager`,
 * or `Med17LogParser`.
 */
data class DualInjectionUiState(
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val port: PortInjectorTabState = PortInjectorTabState(),
    val direct: DirectInjectorTabState = DirectInjectorTabState(),
    val split: SplitCalculatorTabState = SplitCalculatorTabState(),
    val pendingWrite: DualInjectionPendingWrite? = null
) {
    val canWritePortKrkte: Boolean
        get() = binLoaded && port.pfiMapConfigured && port.scalingResult != null && port.currentKrktePfi != null
    val canWriteDirectKrkte: Boolean
        get() = binLoaded && direct.gdiMapConfigured && direct.scalingResult != null && direct.currentKrkteGdi != null
}

/**
 * Pure parsing & math helpers for [DualInjectionViewModel].
 */
object DualInjectionUiMapper {

    fun effectiveDiLimitMs(rpm: Double, diWindowDeg: Double?, diMaxMs: Double = 6.0): Double =
        if (diWindowDeg != null && rpm > 0.0) minOf(diMaxMs, (diWindowDeg / (6.0 * rpm)) * 1000.0) else diMaxMs

    fun parseTvubPairs(input: String): Map<Double, Double> {
        if (input.isBlank()) return emptyMap()
        val result = linkedMapOf<Double, Double>()
        for (rawPair in splitTvubEntries(input)) {
            val pair = rawPair.trim()
            if (pair.isEmpty()) continue
            val parts = pair.split(":")
            require(parts.size == 2) { "Invalid TVUB pair '$pair'. Expected voltage:deadtime (e.g., 14.0:0.78)." }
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
