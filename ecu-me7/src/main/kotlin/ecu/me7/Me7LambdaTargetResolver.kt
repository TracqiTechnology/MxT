package ecu.me7

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.lambdatarget.LambdaLoadCurve
import domain.model.lambdatarget.LambdaTargetFile
import domain.model.lambdatarget.LambdaTargetKey
import domain.model.lambdatarget.LambdaTargetMode
import domain.model.lambdatarget.LambdaTargetResolver
import domain.model.lambdatarget.LambdaTargetTable
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.port.CalibrationState
import java.util.Locale

/**
 * Resolves ME7 `LAMFA` (driver-requested lambda) and read-only `LDRXN` (load onset curve)
 * from [CalibrationState] with strict lambda validation and explicit rejection of pressure-only
 * `LDRXN` fallbacks.
 */
object Me7LambdaTargetResolver : LambdaTargetResolver {

    private val PRESSURE_REGEX = Regex("""(?<![a-z])(psi|m?bar|hpa)(?![a-z])""", RegexOption.IGNORE_CASE)
    private val AFR_REGEX = Regex("""(?<![a-z])afr(?![a-z])""", RegexOption.IGNORE_CASE)
    private val AFR_EQUATION_REGEX = Regex("""14\.7|14\.64|14\.68|(?<![a-z])afr(?![a-z])""", RegexOption.IGNORE_CASE)

    override fun resolve(state: CalibrationState, hack5120: Boolean): LambdaTargetFile {
        val warnings = mutableListOf<String>()
        var missingCount = 0

        for (w in state.withheldDefinitions) {
            val upper = w.name.uppercase(Locale.ROOT)
            if (upper.startsWith("LAMFA") || upper.startsWith("LDRXN")) {
                warnings += "${w.name}: ${w.reason}"
            }
        }

        val tables = linkedMapOf<LambdaTargetKey, LambdaTargetTable>()
        val lamfaPair = resolveStrictLamfa(state.tables, hack5120, warnings)
        if (lamfaPair != null) {
            val (def, map) = lamfaPair
            val orientation = detectOrientation(map)
            if (orientation != null) {
                val (rpmInRows, fractional) = orientation
                tables[LambdaTargetKey.Me7Lamfa] = LambdaTargetTable(
                    key = LambdaTargetKey.Me7Lamfa,
                    definition = def,
                    map = map,
                    rpmInRows = rpmInRows,
                    title = "LAMFA",
                    fractionalRequestAxis = fractional,
                )
            } else {
                missingCount++
                warnings += "LAMFA has unusable axes"
            }
        } else {
            missingCount++
        }

        val (loadCurve, loadIssue) = resolveStrictLdrxn(state.tables, hack5120)
        if (loadIssue != null && tables.isNotEmpty()) {
            warnings += loadIssue
        }

        return LambdaTargetFile(
            mode = LambdaTargetMode.ME7_LAMFA,
            tables = tables,
            loadCurve = loadCurve,
            loadCurveIssue = loadIssue,
            warnings = warnings.distinct(),
            missingCount = missingCount,
        )
    }

    internal fun resolveStrictLamfa(
        tables: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean,
        warnings: MutableList<String>,
    ): Pair<TableDefinition, Map3d>? {
        val nonAfrTables = tables.filterNot { (def, _) -> isAfrDefinition(def) }
        val resolved = Me7ProtectionMaps.resolve(nonAfrTables, Me7MapSpec.LAMFA, hack5120)
        if (resolved != null) {
            val (def, map) = resolved
            if (!isValidLambdaTable(def, map)) {
                warnings += "${def.tableName} has unusable dimensions or axes"
                return null
            }
            return resolved
        }
        val anyLamfa = Me7ProtectionMaps.resolve(tables, Me7MapSpec.LAMFA, hack5120)
        if (anyLamfa != null && isAfrDefinition(anyLamfa.first)) {
            warnings += "${anyLamfa.first.tableName} is not a lambda table (AFR view rejected)"
        }
        return null
    }

    private fun isAfrDefinition(def: TableDefinition): Boolean {
        if (AFR_REGEX.containsMatchIn("${def.tableName} ${def.tableDescription} ${def.zAxis.unit}")) return true
        return AFR_EQUATION_REGEX.containsMatchIn(def.zAxis.equation)
    }

    private fun isValidLambdaTable(def: TableDefinition, map: Map3d): Boolean {
        if (map.zAxis.size < 2 || (map.zAxis.firstOrNull()?.size ?: 0) < 2) return false
        if (map.yAxis.size != map.zAxis.size || map.xAxis.size != map.zAxis[0].size) return false
        if (isAfrDefinition(def)) return false
        return map.zAxis.any { row -> row.any { it.isFinite() } }
    }

    /**
     * Detects whether RPM is on rows (`yAxis`) or columns (`xAxis`), and whether the request axis
     * is stored as a fraction (`last <= 2.0`).
     */
    private fun detectOrientation(map: Map3d): Pair<Boolean, Boolean>? {
        val xMax = map.xAxis.filter { it.isFinite() }.maxOrNull() ?: return null
        val yMax = map.yAxis.filter { it.isFinite() }.maxOrNull() ?: return null
        val rpmInRows = yMax >= xMax
        val rpmAxis = if (rpmInRows) map.yAxis else map.xAxis
        val reqAxis = if (rpmInRows) map.xAxis else map.yAxis
        if (rpmAxis.isEmpty() || reqAxis.isEmpty()) return null
        if (rpmAxis.any { !it.isFinite() } || reqAxis.any { !it.isFinite() }) return null
        val reqLast = reqAxis.max()
        val fractional = reqLast <= 2.0
        return rpmInRows to fractional
    }

    private fun resolveStrictLdrxn(
        tables: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean,
    ): Pair<LambdaLoadCurve?, String?> {
        val resolved = Me7ProtectionMaps.resolve(tables, Me7MapSpec.LDRXN, hack5120)
            ?: return null to "LDRXN is not in this definition — edit cells by hand"
        val (def, map) = resolved
        val combinedText = "${def.tableName} ${def.tableDescription} ${def.zAxis.unit}"
        if (PRESSURE_REGEX.containsMatchIn(combinedText)) {
            return null to "LDRXN is pressure-scaled only — edit cells by hand"
        }
        val curve = extract1dCurve(def, map)
            ?: return null to "LDRXN has unusable axes — edit cells by hand"
        return curve to null
    }

    private fun extract1dCurve(def: TableDefinition, map: Map3d): LambdaLoadCurve? {
        val rows = map.zAxis.size
        val cols = map.zAxis.firstOrNull()?.size ?: 0
        if (rows == 0 || cols == 0) return null
        val (rpm, load) = when {
            rows == 1 && map.xAxis.size == cols -> map.xAxis.toList() to map.zAxis[0].toList()
            cols == 1 && map.yAxis.size == rows -> map.yAxis.toList() to List(rows) { r -> map.zAxis[r][0] }
            else -> return null
        }
        if (rpm.size < 2 || rpm.any { !it.isFinite() } || load.any { !it.isFinite() }) return null
        val pairs = rpm.zip(load).sortedBy { it.first }
        return LambdaLoadCurve(
            definition = def,
            map = map,
            rpm = pairs.map { it.first },
            loadPct = pairs.map { it.second },
        )
    }
}
