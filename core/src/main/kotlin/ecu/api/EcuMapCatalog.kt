package ecu.api

import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.optimizer.MapDelta
import domain.port.CalibrationMapSlot

/**
 * Single authoritative catalog of Bosch maps belonging to one ECU family.
 *
 * Unifies:
 * 1. Setup -> Map Definitions slots ([setupSlots])
 * 2. MCP/CLI agent key-map summary list ([agentKeyMapNames])
 * 3. Closed-loop simulator BIN snapshot resolution for platform-specific maps ([resolveSnapshotExtras])
 */
interface EcuMapCatalog {

    /** One configurable map slot exposed in Setup -> Map Definitions. */
    data class MapSlot(
        val title: String,
        val slot: CalibrationMapSlot,
        val recommendedPredicate: ((TableDefinition) -> Boolean)? = null
    ) {
        val id: String get() = slot.storageKey
    }

    /** Callbacks provided by `EcuCalibrationSnapshot.fromMapList` to resolve BIN maps safely. */
    class SnapshotResolutionContext(
        val mapList: List<Pair<TableDefinition, Map3d>>,
        val effectiveHack5120: Boolean,
        val ds1MapSwitchLabel: String,
        val bySlot: (CalibrationMapSlot) -> Pair<TableDefinition, Map3d>? = { null },
        val byProfile: (String) -> Map3d?,
        val byProfilePair: (String) -> Pair<TableDefinition, Map3d>? = { null },
        val byName2d: (List<String>) -> Map3d?,
        val byName2dPair: (List<String>) -> Pair<TableDefinition, Map3d>? = { null },
        val byNameAnyPair: (List<String>) -> Pair<TableDefinition, Map3d>? = { null },
        val byBoschSymbol: (symbols: List<String>, require2d: Boolean, requireScalar: Boolean, preferNameContains: String?) -> Map3d?,
        val byBoschSymbolPair: (symbols: List<String>, require2d: Boolean, requireScalar: Boolean, preferNameContains: String?) -> Pair<TableDefinition, Map3d>? = { _, _, _, _ -> null },
        val scalar: (Map3d?) -> Double?,
        val scaleZ: (Map3d, Double) -> Map3d,
        val scaleX: (Map3d, Double) -> Map3d,
        val isCodewordOrSwitch: (TableDefinition) -> Boolean,
        val isAxisView: (TableDefinition) -> Boolean,
        /** False where the definition or the BIN is a stock one, whose switch tables the Lambda Target page leaves out. */
        val ds1SwitchTables: Boolean = true
    ) {
        fun symbol(
            vararg symbols: String,
            require2d: Boolean = false,
            requireScalar: Boolean = false,
            preferNameContains: String? = null
        ): Map3d? = byBoschSymbol(symbols.toList(), require2d, requireScalar, preferNameContains)

        fun symbolPair(
            vararg symbols: String,
            require2d: Boolean = false,
            requireScalar: Boolean = false,
            preferNameContains: String? = null
        ): Pair<TableDefinition, Map3d>? = byBoschSymbolPair(symbols.toList(), require2d, requireScalar, preferNameContains)

        fun name2d(vararg names: String): Map3d? = byName2d(names.toList())

        fun name2dPair(vararg names: String): Pair<TableDefinition, Map3d>? = byName2dPair(names.toList())

        fun nameAnyPair(vararg names: String): Pair<TableDefinition, Map3d>? = byNameAnyPair(names.toList())
    }

    /** Platform-specific maps resolved into an `EcuCalibrationSnapshot`. */
    data class PlatformSnapshotMaps(
        val kfldhbn: Map3d? = null,
        val kfurl: Map3d? = null,
        val kfprg: Map3d? = null,
        val kfldrl: Map3d? = null,
        val kfldimx: Map3d? = null,
        val kfldrq0: Map3d? = null,
        val kfldrq1: Map3d? = null,
        val kfldrq2: Map3d? = null,
        val lamfa: Map3d? = null,
        val kftarx: Map3d? = null,
        val kffwtbr: Map3d? = null,
        val fwftbrta: Map3d? = null,
        val klmdmxnmot: Map3d? = null,
        val kfmdrlmxnmot: Map3d? = null,
        val kfrlxtsrn: Map3d? = null,
        val kfvntuxs: Map3d? = null,
        val kfvvtvatu: Map3d? = null,
        val pvdsrxabs: Double? = null,
        val mdnorm: Double? = null,
        /** MED17's driver pedal map for a full-throttle pull, in Nm by pedal position and engine speed. */
        val fullPedalMap: Map3d? = null,
        val ds1BoostTarget: Map3d? = null,
        val imxAmbOffset: Map3d? = null,
        val ldrq0dy: Map3d? = null,
        val ldrq1dy: Map3d? = null,
        val ldrq1st: Map3d? = null,
        val ldrq0s: Double? = null,
        val pfiSplitWarm: Map3d? = null,
        val rkw: Map3d? = null,
        val kflbts: Map3d? = null,
        val tabgbts: Double? = null,
        val kfzw: Map3d? = null,
        val krkte: Double? = null,
        val krktePfi: Double? = null,
        val krkteGdi: Double? = null,
        val slotKrktePfi: Double? = null,
        val slotKrkteGdi: Double? = null,
        /** True when this ECU family always indexes `KFLDIMX` by relative boost (`plsolr_w`), even >= 800 hPa. */
        val kfldimxIsRelativePressure: Boolean = false,
        /** True when [kfldrl] (including `null`) is authoritative and must skip generic profile/name fallback. */
        val kfldrlAuthoritative: Boolean = false,
        /** True when [krkte] (including `null`) is authoritative and must skip generic profile/scalar fallback. */
        val krkteAuthoritative: Boolean = false,
        /** True when [lamfa] (including `null`) is authoritative and must skip generic Bosch-symbol fallback. */
        val lamfaAuthoritative: Boolean = false,
        /** What this ECU family calls [imxAmbOffset]. */
        val imxAmbOffsetName: String = "BstCtl_rIntglLimAmbT_M",
        val klaf: Map3d? = null,
        val kfwdkmsn: Map3d? = null,
        val wdkugdn: Map3d? = null,
        val kumsrl: Double? = null,
        val pspvdkug: Double? = null,
        val kfprgUsableForThrottle: Boolean = false,
        /** ME7 load ceiling (%) during an overboost fault, by engine speed. */
        val ldorxn: Map3d? = null,
    )

    /** Ordered Setup -> Map Definitions slots for this ECU family. */
    val setupSlots: List<MapSlot>

    /** Key canonical map names surfaced by the MCP/CLI `open_project` summary. */
    val agentKeyMapNames: List<String>

    /** Resolve ECU-family-specific calibration maps for closed-loop engine simulation. */
    fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps

    /** Normalized 2D PID gain map (`KFLDRQ0`/`KFLDRQ1`/`KFLDRQ2`) plus write-back denormalizer. */
    data class NormalizedPidMap(
        val pair: Pair<TableDefinition, Map3d>?,
        val forAnalysis: Map3d?,
        val zScale: Double = 1.0,
        val writeDenormalize: (Map3d) -> Map3d = { it },
        val transposed: Boolean = false,
    ) {
        /** Projects an analysis-space [MapDelta] back into native BIN axis layout and Z scale. */
        fun denormalizeDelta(delta: MapDelta): MapDelta {
            val denormCurrent = writeDenormalize(delta.current)
            val denormSuggested = writeDenormalize(delta.suggested)
            val denormDiff = writeDenormalize(delta.delta)
            val pctZ = if (transposed) {
                val rows = delta.deltaPercent.zAxis.size
                val cols = delta.deltaPercent.zAxis.firstOrNull()?.size ?: 0
                Array(cols) { c -> Array(rows) { r -> delta.deltaPercent.zAxis[r][c] } }
            } else {
                Array(delta.deltaPercent.zAxis.size) { r -> delta.deltaPercent.zAxis[r].copyOf() }
            }
            val denormPct = Map3d(denormCurrent.xAxis.copyOf(), denormCurrent.yAxis.copyOf(), pctZ)
            val denormCounts = if (transposed) {
                val rows = delta.sampleCounts.size
                val cols = delta.sampleCounts.firstOrNull()?.size ?: 0
                Array(cols) { c -> IntArray(rows) { r -> delta.sampleCounts[r][c] } }
            } else {
                Array(delta.sampleCounts.size) { r -> delta.sampleCounts[r].copyOf() }
            }
            return delta.copy(
                current = denormCurrent,
                suggested = denormSuggested,
                delta = denormDiff,
                deltaPercent = denormPct,
                sampleCounts = denormCounts,
            )
        }
    }

    /**
     * Normalized optimizer input maps in physical units (matching `EcuLogAdapter.parseOptimizerLogs`)
     * paired with write-back denormalizers so BIN writes preserve native ECU axis and Z scaling.
     */
    data class OptimizerMapNormalization(
        val kfldrlPair: Pair<TableDefinition, Map3d>? = null,
        val kfldrlForAnalysis: Map3d? = kfldrlPair?.second,
        val kfldrlWriteDenormalize: (Map3d) -> Map3d = { it },
        val kfldrlTransposed: Boolean = false,
        val kfldimxPair: Pair<TableDefinition, Map3d>? = null,
        val kfldimxForAnalysis: Map3d?,
        val kfldimxWriteDenormalize: (Map3d) -> Map3d = { it },
        val kfldimxTransposed: Boolean = false,
        val kfurlForAnalysis: Map3d?,
        val kfurlZScale: Double = 1.0,
        val normalizeKfurlScalar: (scalar: Double, rawAutoKfurl: Double?) -> Double = { scalar, _ -> scalar },
        val kfldrq0: NormalizedPidMap = NormalizedPidMap(null, null),
        val kfldrq1: NormalizedPidMap = NormalizedPidMap(null, null),
        val kfldrq2: NormalizedPidMap = NormalizedPidMap(null, null),
    )

    /**
     * Platform hook for normalizing optimizer inputs (e.g. ME7 5120-hack `KFLDIMX`, `KFURL`, and
     * `KFLDRQ0`/`KFLDRQ1`/`KFLDRQ2`) into physical mbar units and canonical `(x=lde, y=RPM)` layout,
     * and denormalizing suggested maps back to native BIN layout and scale.
     *
     * When [autoDetect5120FromBin] is `false`, 5120 scaling is driven strictly by [hack5120] (used
     * by UI screens where log-driven normalization and explicit KFLDIMX axis choice are separate).
     * When [preferExplicitPairs] is `true`, caller-supplied pairs are normalized in place without
     * substituting other definitions from [mapList].
     */
    fun normalizeOptimizerMaps(
        mapList: List<Pair<TableDefinition, Map3d>>,
        kfldimxPair: Pair<TableDefinition, Map3d>?,
        kfurlPair: Pair<TableDefinition, Map3d>?,
        kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
        kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
        kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
        hack5120: Boolean,
        selectedMaps: Map<String, MapAssignment> = emptyMap(),
        autoDetect5120FromBin: Boolean = true,
        preferExplicitPairs: Boolean = false,
        kfldrlPair: Pair<TableDefinition, Map3d>? = null,
    ): OptimizerMapNormalization = OptimizerMapNormalization(
        kfldrlPair = kfldrlPair,
        kfldrlForAnalysis = kfldrlPair?.second,
        kfldimxPair = kfldimxPair,
        kfldimxForAnalysis = kfldimxPair?.second,
        kfurlForAnalysis = kfurlPair?.second,
        kfldrq0 = NormalizedPidMap(kfldrq0Pair, kfldrq0Pair?.second),
        kfldrq1 = NormalizedPidMap(kfldrq1Pair, kfldrq1Pair?.second),
        kfldrq2 = NormalizedPidMap(kfldrq2Pair, kfldrq2Pair?.second),
    )

    /**
     * Resolve a canonical Bosch map symbol or alias (e.g. `"LDRXN"`, `"LAMFA"`, `"MLHFM"`,
     * `"KFZW"`, `"KFZWOP"`, `"KRKATE"`, `"KRKATEPFI"`, `"RKW"`, `"PFI_SPLIT_WARM"`) from [mapList]
     * using platform-specific disambiguation (non-PSI/non-AFR views, stock vs 5120 scale, active
     * DS1 map-switch slot). Returns `null` when [name] is not a canonical alias so callers fall
     * back to exact/description lookup.
     */
    fun resolveCanonicalMap(
        name: String,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean = false
    ): Pair<TableDefinition, Map3d>? = null

    /**
     * True when [mapList] contains an actively diverged multi-fuel / map-switch calibration
     * (e.g. DS1 Gasoline vs Ethanol injector-constant switch banks hold distinct values rather
     * than untouched uniform OEM stock flash), so log-driven switch-slot auto-selection applies.
     */
    fun hasActiveMapSwitchCalibration(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Boolean = false
}
