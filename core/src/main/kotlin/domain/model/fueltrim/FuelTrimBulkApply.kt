package domain.model.fueltrim

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.math.abs

/**
 * Utility for applying fuel trim corrections to multiple rk_w tables.
 *
 * Each correction is a percentage adjustment per RPM × Load cell.
 * Application is multiplicative: `new = old * (1 + correction / 100)`.
 */
object FuelTrimBulkApply {

    /**
     * Enumerate all rk_w tables from [mapList] and parse their metadata.
     *
     * @return List of [RkwTableMetadata] with corresponding [TableDefinition] and [Map3d].
     */
    fun enumerateRkwTables(
        mapList: List<Pair<TableDefinition, Map3d>>
    ): List<RkwTableWithData> {
        return mapList.mapNotNull { (def, map) ->
            val meta = RkwTableMetadata.parse(def.tableName, def.tableDescription)
            if (meta != null) RkwTableWithData(meta, def, map) else null
        }
    }

    /**
     * True when every cell in [map]'s Z matrix decodes to the all-`0xFF` erased-NOR-flash raw word
     * of [def]'s Z-axis (for example `0xFFFF` -> `1.999969...` on factor `rk_w`, or `199.9969...%`
     * on percentage-scaled `rk_w`). Calibrated tables — whether neutral (`1.0` / `100%` at `0x8000`)
     * or near ceiling (`0xFA00 = 1.953125`) — return `false` so genuine overflows are still
     * atomically refused by `BinWriter`.
     */
    fun isUninitializedErasedFlash(def: TableDefinition, map: Map3d): Boolean {
        if (map.zAxis.isEmpty() || map.zAxis.any { it.isEmpty() }) return false
        val z = def.zAxis
        if (z.isFloat || z.sizeBits !in setOf(8, 16, 32)) return false
        val erasedRaw = if (z.isSigned) -1.0 else ((1L shl z.sizeBits) - 1L).toDouble()
        val adjRaw = if (z.isSigned) -2.0 else (erasedRaw - 1.0)
        val eval = runCatching {
            if (z.equation.isBlank() || z.equation == z.varId) doubleArrayOf(erasedRaw, adjRaw)
            else data.parser.bin.EquationEvaluator.evaluateArray(doubleArrayOf(erasedRaw, adjRaw), z.equation, z.varId)
        }.getOrNull() ?: return false
        val erasedVal = eval.getOrNull(0) ?: return false
        val adjVal = eval.getOrNull(1) ?: return false
        if (!erasedVal.isFinite() || !adjVal.isFinite()) return false
        val halfStep = maxOf(abs(erasedVal - adjVal) * 0.5, 1e-9)
        return map.zAxis.all { row -> row.all { v -> v.isFinite() && abs(v - erasedVal) <= halfStep } }
    }

    /** Returns a DS1 overwrite warning when native rk_w tables would be shadowed by map-switch slots. */
    fun nativeOverwriteWarning(mapList: List<Pair<TableDefinition, Map3d>>): String? =
        ecu.registry.EcuModules.forPlatform(data.model.EcuPlatform.MED17).writeTargetPolicy.nativeWriteOverwriteWarning(
            ecu.api.MapWriteTargetPolicy.CalibrationMapFamily.RKW_TRIM,
            mapList
        )

    /**
     * Apply corrections to a target rk_w map.
     *
     * Corrections are from the source analysis grid (sourceRpmBins × sourceLoadBins).
     * For each cell in the target map, find the nearest correction bin and apply
     * the multiplicative adjustment.
     *
     * @param targetMap    The rk_w Map3d to correct (will be deep-copied).
     * @param corrections  Correction percentages `[rpmIdx][loadIdx]` from the source grid.
     * @param sourceRpmBins  RPM bins of the correction grid.
     * @param sourceLoadBins Load bins of the correction grid.
     * @return New Map3d with corrections applied.
     */
    fun applyCorrections(
        targetMap: Map3d,
        corrections: Array<DoubleArray>,
        sourceRpmBins: DoubleArray,
        sourceLoadBins: DoubleArray
    ): Map3d {
        val output = Map3d(targetMap)
        if (sourceRpmBins.isEmpty() || sourceLoadBins.isEmpty() || corrections.isEmpty()) return output
        for (r in output.zAxis.indices) {
            val rpmVal = if (r < output.yAxis.size) output.yAxis[r] else continue
            for (c in output.zAxis[r].indices) {
                val loadVal = if (c < output.xAxis.size) output.xAxis[c] else continue
                val rpmIdx = FuelTrimAnalyzer.nearestBinIndex(rpmVal, sourceRpmBins)
                val loadIdx = FuelTrimAnalyzer.nearestBinIndex(loadVal, sourceLoadBins)
                val correction = corrections.getOrNull(rpmIdx)?.getOrNull(loadIdx) ?: continue
                if (correction.isFinite() && correction != 0.0) {
                    output.zAxis[r][c] = targetMap.zAxis[r][c] * (1.0 + correction / 100.0)
                }
            }
        }
        return output
    }

    /**
     * Group rk_w tables by fuel type.
     */
    fun groupByFuelType(
        tables: List<RkwTableWithData>
    ): Map<RkwTableMetadata.FuelType, List<RkwTableWithData>> {
        return tables.groupBy { it.metadata.fuelType }
    }

    /**
     * Select tables matching a fuel type filter.
     */
    fun selectByFuelType(
        tables: List<RkwTableWithData>,
        fuelType: RkwTableMetadata.FuelType
    ): Set<String> {
        return tables.filter { it.metadata.fuelType == fuelType }
            .map { it.metadata.tableName }
            .toSet()
    }

    /**
     * Select tables matching map-switch status.
     */
    fun selectByMapSwitch(
        tables: List<RkwTableWithData>,
        isMapSwitch: Boolean
    ): Set<String> {
        return tables.filter { it.metadata.isMapSwitch == isMapSwitch }
            .map { it.metadata.tableName }
            .toSet()
    }

    /**
     * Select tables matching an HO variant.
     */
    fun selectByHoVariant(
        tables: List<RkwTableWithData>,
        hoVariant: Int
    ): Set<String> {
        return tables.filter { it.metadata.hoVariant == hoVariant }
            .map { it.metadata.tableName }
            .toSet()
    }

    /**
     * Bug #6: select every rk_w table of one map-switch index — both fuels and
     * all HO variants. Native tables (mapSwitchIndex == -1) are excluded.
     */
    fun selectByMapSwitchIndex(
        tables: List<RkwTableWithData>,
        index: Int
    ): Set<String> {
        if (index < 0) return emptySet()
        return tables.filter { it.metadata.mapSwitchIndex == index }
            .map { it.metadata.tableName }
            .toSet()
    }

    /**
     * Select all table names.
     */
    fun selectAll(tables: List<RkwTableWithData>): Set<String> {
        return tables.map { it.metadata.tableName }.toSet()
    }
}

/**
 * An rk_w table with its parsed metadata, XDF definition, and current map data.
 */
data class RkwTableWithData(
    val metadata: RkwTableMetadata,
    val tableDefinition: TableDefinition,
    val map: Map3d
)
