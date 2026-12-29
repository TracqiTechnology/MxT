package ecu.med17

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1Fuel
import domain.model.lambdatarget.LambdaRichLimitCurve
import domain.model.lambdatarget.LambdaRichLimitMap
import domain.model.lambdatarget.LambdaTargetFile
import domain.model.lambdatarget.LambdaTargetKey
import domain.model.lambdatarget.LambdaTargetMode
import domain.model.lambdatarget.LambdaTargetResolver
import domain.model.lambdatarget.LambdaTargetTable
import domain.model.lambdatarget.LambdaThresholdCurve
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.ValveLift
import domain.model.platform.CalibrationPlatform
import domain.port.CalibrationState
import java.util.Locale

/**
 * Resolves MED17 lambda-target tables (DS1 per-switch/fuel or stock flap/valve-lift states),
 * optional exhaust-temperature activation curve (`KLTAIKRBTS`), and read-only rich-limit floors
 * (`CoEng_ratLamHomMin_Crv`, `KFLBTSBG`).
 *
 * Follows strict symbol/slot matching (never falling back across DS1 slots), deduplicates aliases
 * by address, rejects AFR/axis/codeword/helper tables, and keeps stock definitions native even when
 * library switch definitions are present in [CalibrationState.tables].
 *
 * MED17 Funktionsrahmen (`med17/Funktionsrahmen_MED17.1.62_audiR5TFSI_EA855EVOSPORT.txt`):
 * - LAMBTS activation & `KLTAIKRBTS`: Figs. 4670–4671 (l.1016805–1016960), l.1017703–1017744, l.1018640ff.
 * - Rich-limit floors (`CoEng_ratLamHomMin_Crv`, `KFLBTSBG`): LAMBTS l.1017482–1017515, 1017849–1017855,
 *   1017980–1017983, 1018733–1018735; LAMKO l.1422539–1422542, 1422615–1422619; BGBVG l.219753–219764.
 */
class Med17LambdaTargetResolver(
    private val allowSwitches: Boolean,
) : LambdaTargetResolver {

    override fun resolve(state: CalibrationState, hack5120: Boolean): LambdaTargetFile {
        val warnings = mutableListOf<String>()
        for (w in state.withheldDefinitions) {
            val upper = w.name.uppercase(Locale.ROOT)
            if (upper.contains("KFLBTS") || upper.contains("KLTAIKRBTS") || upper.contains("LAMHOMMIN")) {
                warnings += "${w.name}: ${w.reason}"
            }
        }

        val switchesPermitted = allowSwitches &&
            state.hasMed17Switches &&
            state.platformPair.definition != CalibrationPlatform.STOCK &&
            state.platformPair.binary != CalibrationPlatform.STOCK

        val targets = targetTables(state.tables, switchesPermitted)
        warnings += targets.warnings

        val threshold = resolveThreshold(state.tables, warnings)
        val richCurve = resolveRichLimitCurve(state.tables)
        val richMap = resolveRichLimitMap(state.tables)

        return LambdaTargetFile(
            mode = targets.mode,
            tables = targets.tables,
            threshold = threshold,
            richLimitCurve = richCurve,
            richLimitMap = richMap,
            warnings = warnings.distinct(),
            missingCount = targets.missingCount,
        )
    }

    internal data class TargetTables(
        val mode: LambdaTargetMode,
        val tables: Map<LambdaTargetKey, LambdaTargetTable>,
        val warnings: List<String>,
        val missingCount: Int,
    )

    /**
     * The lambda-target tables of [allTables], by DS1 switch and fuel where [switchesPermitted] and the definition has
     * any, else by stock operating state. The Lambda Target page and Simulate both look them up here.
     */
    internal fun targetTables(
        allTables: List<Pair<TableDefinition, Map3d>>,
        switchesPermitted: Boolean,
    ): TargetTables {
        if (switchesPermitted) {
            val ds1 = resolveDs1Switches(allTables)
            if (ds1.candidatesFound) {
                return TargetTables(LambdaTargetMode.MED17_DS1, ds1.tables, ds1.warnings, ds1.missingCount)
            }
        }
        val stock = resolveStockStates(allTables)
        return TargetTables(LambdaTargetMode.MED17_STOCK, stock.tables, stock.warnings, stock.missingCount)
    }

    private data class Ds1Resolution(
        val tables: Map<LambdaTargetKey, LambdaTargetTable>,
        val warnings: List<String>,
        val missingCount: Int,
        val candidatesFound: Boolean,
    ) {
        companion object {
            val EMPTY = Ds1Resolution(emptyMap(), emptyList(), 0, false)
        }
    }

    private data class StockResolution(
        val tables: Map<LambdaTargetKey, LambdaTargetTable>,
        val warnings: List<String>,
        val missingCount: Int,
    )

    private fun resolveDs1Switches(
        allTables: List<Pair<TableDefinition, Map3d>>,
    ): Ds1Resolution {
        val rawMatches = mutableListOf<Pair<LambdaTargetKey.Med17Switch, Pair<TableDefinition, Map3d>>>()
        for (pair in allTables) {
            val (def, _) = pair
            if (isExcludedTable(def)) continue
            val slot = parseDs1Slot(def) ?: continue
            if (isAfrDefinition(def)) continue
            rawMatches += slot to pair
        }
        if (rawMatches.isEmpty()) return Ds1Resolution.EMPTY

        val warnings = mutableListOf<String>()
        val tables = linkedMapOf<LambdaTargetKey, LambdaTargetTable>()
        var missing = 0

        // Detect distinct slots sharing the same Z address (aliased slots are ambiguous).
        val aliasedSlots = rawMatches
            .groupBy { it.second.first.zAxis.address }
            .values
            .filter { group -> group.map { it.first }.distinct().size > 1 }
            .flatMap { group -> group.map { it.first } }
            .toSet()

        val bySlot = rawMatches.groupBy({ it.first }, { it.second })

        for (sw in 0 until SWITCH_COUNT) {
            for (fuel in Ds1Fuel.entries) {
                val key = LambdaTargetKey.Med17Switch(fuel, sw)
                val entries = bySlot[key].orEmpty()
                if (entries.isEmpty()) {
                    missing++
                    continue
                }
                if (key in aliasedSlots) {
                    missing++
                    warnings += "Map switch $sw ${fuel.label}: KFLBTS shares its bytes with another slot"
                    continue
                }
                // Deduplicate same-address aliases for the same slot.
                val distinctByAddr = entries.distinctBy { it.first.zAxis.address }
                if (distinctByAddr.size > 1) {
                    missing++
                    warnings += "Map switch $sw ${fuel.label}: KFLBTS appears at multiple addresses"
                    continue
                }
                val (def, map) = distinctByAddr.single()
                val rpmInRows = detectMed17Orientation(map)
                if (rpmInRows == null || !hasFiniteCells(map)) {
                    missing++
                    warnings += "Map switch $sw ${fuel.label}: ${def.tableName} is not a valid lambda table"
                    continue
                }
                tables[key] = LambdaTargetTable(
                    key = key,
                    definition = def,
                    map = map,
                    rpmInRows = rpmInRows,
                    title = "Lambda target · ${fuel.label} $sw",
                )
            }
        }
        if (missing > 0 && tables.isNotEmpty()) {
            warnings += "$missing of ${SWITCH_COUNT * Ds1Fuel.entries.size} DS1 lambda-target slots missing or unusable"
        }
        return Ds1Resolution(tables, warnings, missing, candidatesFound = true)
    }

    private fun resolveStockStates(
        allTables: List<Pair<TableDefinition, Map3d>>,
    ): StockResolution {
        val rawMatches = mutableListOf<Pair<LambdaTargetKey.Med17Stock, Pair<TableDefinition, Map3d>>>()
        for (pair in allTables) {
            val (def, _) = pair
            if (isExcludedTable(def)) continue
            if (parseDs1Slot(def) != null) continue
            val stateKey = parseStockState(def) ?: continue
            if (isAfrDefinition(def)) continue
            rawMatches += stateKey to pair
        }

        val warnings = mutableListOf<String>()
        val tables = linkedMapOf<LambdaTargetKey, LambdaTargetTable>()
        var missing = 0

        val aliasedStates = rawMatches
            .groupBy { it.second.first.zAxis.address }
            .values
            .filter { group -> group.map { it.first }.distinct().size > 1 }
            .flatMap { group -> group.map { it.first } }
            .toSet()

        val byState = rawMatches.groupBy({ it.first }, { it.second })

        for (stateKey in STOCK_STATE_ORDER) {
            val entries = byState[stateKey].orEmpty()
            if (entries.isEmpty()) {
                missing++
                continue
            }
            if (stateKey in aliasedStates) {
                missing++
                warnings += "${stockStateTitle(stateKey)} shares its bytes with another lambda state"
                continue
            }
            val distinctByAddr = entries.distinctBy { it.first.zAxis.address }
            if (distinctByAddr.size > 1) {
                missing++
                warnings += "${stockStateTitle(stateKey)} appears at multiple addresses"
                continue
            }
            val (def, map) = distinctByAddr.single()
            val rpmInRows = detectMed17Orientation(map)
            if (rpmInRows == null || !hasFiniteCells(map)) {
                missing++
                warnings += "${def.tableName} is not a valid lambda table"
                continue
            }
            val symbol = extractStockSymbol(def) ?: stockStateTitle(stateKey)
            tables[stateKey] = LambdaTargetTable(
                key = stateKey,
                definition = def,
                map = map,
                rpmInRows = rpmInRows,
                title = "$symbol · ${stockStateTitle(stateKey)}",
            )
        }

        if (tables.isNotEmpty() && missing > 0) {
            warnings += "$missing of ${STOCK_STATE_ORDER.size} stock lambda-target states missing"
        }
        return StockResolution(tables, warnings, missing)
    }

    private fun resolveThreshold(
        allTables: List<Pair<TableDefinition, Map3d>>,
        warnings: MutableList<String>,
    ): LambdaThresholdCurve? {
        val candidates = allTables.filter { (def, _) ->
            !isExcludedTable(def) && matchesExactSymbol(def, THRESHOLD_SYMBOL)
        }.distinctBy { it.first.zAxis.address }
        if (candidates.isEmpty()) return null
        if (candidates.size > 1) {
            warnings += "$THRESHOLD_SYMBOL appears at multiple addresses"
            return null
        }
        val (def, map) = candidates.single()
        val (rpm, temps) = extract1dCurve(map) ?: run {
            warnings += "$THRESHOLD_SYMBOL has unusable axes"
            return null
        }
        val unit = def.zAxis.unit.trim().lowercase(Locale.ROOT)
        val isCelsius = CELSIUS_UNIT_REGEX.matches(unit)
        if (!isCelsius) {
            warnings += if (unit.isEmpty()) {
                "$THRESHOLD_SYMBOL unit is missing (not Celsius)"
            } else {
                "$THRESHOLD_SYMBOL unit '${def.zAxis.unit}' is not Celsius"
            }
            return null
        }
        return LambdaThresholdCurve(definition = def, map = map, rpm = rpm, tempC = temps)
    }

    private fun resolveRichLimitCurve(
        allTables: List<Pair<TableDefinition, Map3d>>,
    ): LambdaRichLimitCurve? {
        val candidates = allTables.filter { (def, _) ->
            !isExcludedTable(def) && !isAfrDefinition(def) && matchesExactSymbol(def, HOM_MIN_SYMBOL)
        }.distinctBy { it.first.zAxis.address }
        if (candidates.size != 1) return null
        val (def, map) = candidates.single()
        val (coolant, values) = extract1dCurve(map) ?: return null
        if (coolant.isEmpty() || values.isEmpty()) return null
        val hottestIdx = coolant.indices.maxBy { coolant[it] }
        val floor = values[hottestIdx]
        if (!floor.isFinite()) return null
        return LambdaRichLimitCurve(definition = def, map = map, minLambdaAtHotCoolant = floor)
    }

    private fun resolveRichLimitMap(
        allTables: List<Pair<TableDefinition, Map3d>>,
    ): LambdaRichLimitMap? {
        val candidates = allTables.filter { (def, _) ->
            !isExcludedTable(def) && !isAfrDefinition(def) && matchesExactSymbol(def, KFLBTSBG_SYMBOL)
        }.distinctBy { it.first.zAxis.address }
        if (candidates.size != 1) return null
        val (def, map) = candidates.single()
        val rpmInRows = detectMed17Orientation(map) ?: return null
        if (!hasFiniteCells(map)) return null
        return LambdaRichLimitMap(definition = def, map = map, rpmInRows = rpmInRows)
    }

    private fun parseDs1Slot(def: TableDefinition): LambdaTargetKey.Med17Switch? {
        val descMatch = DS1_DESC_REGEX.find(def.tableDescription)
        if (descMatch != null) {
            val fuel = Ds1Fuel.entries.first { it.label.equals(descMatch.groupValues[1], ignoreCase = true) }
            val sw = descMatch.groupValues[2].toInt()
            return LambdaTargetKey.Med17Switch(fuel, sw)
        }
        val titleMatch = DS1_TITLE_REGEX.find(def.tableName)
        if (titleMatch != null) {
            val fuel = Ds1Fuel.entries.first { it.label.equals(titleMatch.groupValues[1], ignoreCase = true) }
            val sw = titleMatch.groupValues[2].toInt()
            return LambdaTargetKey.Med17Switch(fuel, sw)
        }
        return null
    }

    private fun parseStockState(def: TableDefinition): LambdaTargetKey.Med17Stock? {
        val sym = extractStockSymbol(def) ?: return null
        return STOCK_SYMBOL_TO_STATE[sym]
    }

    private fun extractStockSymbol(def: TableDefinition): String? {
        val descFirst = def.tableDescription.trim().substringBefore(' ').uppercase(Locale.ROOT)
        if (descFirst in STOCK_SYMBOL_TO_STATE) return descFirst
        val titleTokens = def.tableName.trim().split(WHITESPACE).map { it.uppercase(Locale.ROOT) }
        return titleTokens.firstOrNull { it in STOCK_SYMBOL_TO_STATE }
    }

    private fun matchesExactSymbol(def: TableDefinition, symbol: String): Boolean {
        val target = symbol.uppercase(Locale.ROOT)
        val descFirst = def.tableDescription.trim().substringBefore(' ').uppercase(Locale.ROOT)
        if (descFirst == target) return true
        val titleTokens = def.tableName.trim().split(WHITESPACE).map { it.uppercase(Locale.ROOT) }
        return target in titleTokens
    }

    private fun isExcludedTable(def: TableDefinition): Boolean {
        val title = def.tableName.trim().lowercase(Locale.ROOT)
        val desc = def.tableDescription.trim().lowercase(Locale.ROOT)
        if (desc == "x axis" || desc == "y axis") return true
        if (title.startsWith("axis:") || title.endsWith(" axis") ||
            title.contains(" x nmot") || title.contains(" y nmot") ||
            title.contains(" x rl_w") || title.contains(" y rl_w") ||
            title.contains(" x tmot")
        ) return true
        if (title.startsWith("cw") || title.contains("codeword") || title.contains("code word") ||
            title.contains(" addr")
        ) return true
        return false
    }

    private fun isAfrDefinition(def: TableDefinition): Boolean {
        if (AFR_REGEX.containsMatchIn("${def.tableName} ${def.tableDescription} ${def.zAxis.unit}")) return true
        return AFR_EQUATION_REGEX.containsMatchIn(def.zAxis.equation)
    }

    private fun hasFiniteCells(map: Map3d): Boolean =
        map.zAxis.any { row -> row.any { it.isFinite() } }

    private fun detectMed17Orientation(map: Map3d): Boolean? {
        if (map.zAxis.size < 2 || (map.zAxis.firstOrNull()?.size ?: 0) < 2) return null
        if (map.yAxis.size != map.zAxis.size || map.xAxis.size != map.zAxis[0].size) return null
        if (map.xAxis.any { !it.isFinite() } || map.yAxis.any { !it.isFinite() }) return null
        val xMax = map.xAxis.max()
        val yMax = map.yAxis.max()
        if (maxOf(xMax, yMax) < 1000.0) return null
        return yMax >= xMax
    }

    private fun extract1dCurve(map: Map3d): Pair<List<Double>, List<Double>>? {
        val rows = map.zAxis.size
        val cols = map.zAxis.firstOrNull()?.size ?: 0
        if (rows == 0 || cols == 0) return null
        val (axis, vals) = when {
            rows == 1 && map.xAxis.size == cols -> map.xAxis.toList() to map.zAxis[0].toList()
            cols == 1 && map.yAxis.size == rows -> map.yAxis.toList() to List(rows) { r -> map.zAxis[r][0] }
            else -> return null
        }
        if (axis.isEmpty() || axis.any { !it.isFinite() } || vals.any { !it.isFinite() }) return null
        return axis to vals
    }

    companion object {
        const val SWITCH_COUNT = 10
        const val THRESHOLD_SYMBOL = "KLTAIKRBTS"
        const val HOM_MIN_SYMBOL = "CoEng_ratLamHomMin_Crv"
        const val KFLBTSBG_SYMBOL = "KFLBTSBG"

        private val WHITESPACE = Regex("""\s+""")
        private val AFR_REGEX = Regex("""(?<![a-z])afr(?![a-z])""", RegexOption.IGNORE_CASE)
        private val AFR_EQUATION_REGEX = Regex("""14\.7|14\.64|14\.68|(?<![a-z])afr(?![a-z])""", RegexOption.IGNORE_CASE)
        private val CELSIUS_UNIT_REGEX = Regex("""^(?:(?:°|deg\.?|grad)\s*)?c(?:elsius)?$""")
        private val DS1_DESC_REGEX = Regex(
            """^\s*KFLBTS\s+(Gasoline|Ethanol)\s+([0-9])(?![0-9])""",
            RegexOption.IGNORE_CASE,
        )
        private val DS1_TITLE_REGEX = Regex(
            """\bKFLBTS\b.*\b(Gasoline|Ethanol)\s+([0-9])(?![0-9])""",
            RegexOption.IGNORE_CASE,
        )

        private val STOCK_STATE_ORDER = listOf(
            LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.FIRST),
            LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.FIRST),
            LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.SECOND),
            LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.SECOND),
        )

        private val STOCK_SYMBOL_TO_STATE: Map<String, LambdaTargetKey.Med17Stock> = mapOf(
            "KFLBTS" to LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.FIRST),
            "KFLBTSLBKO" to LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.FIRST),
            "KFLBTSL" to LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.FIRST),
            "KFLBTSSP" to LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.SECOND),
            "KFLBTSVS" to LambdaTargetKey.Med17Stock(FlapPosition.CLOSED, ValveLift.SECOND),
            "KFLBTSLBSP" to LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.SECOND),
            "KFLBTSLBVS" to LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.SECOND),
            "KFLBTSLVS" to LambdaTargetKey.Med17Stock(FlapPosition.OPEN, ValveLift.SECOND),
        )

        fun stockStateTitle(key: LambdaTargetKey.Med17Stock): String = when (key.flap to key.valveLift) {
            FlapPosition.CLOSED to ValveLift.FIRST -> "Base"
            FlapPosition.OPEN to ValveLift.FIRST -> "Flap open"
            FlapPosition.CLOSED to ValveLift.SECOND -> "Valve lift"
            else -> "Flap open · Valve lift"
        }
    }
}
