package domain.model.med17.torque

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

object Med17TorqueMaps {
    private val normalizationLabels = listOf("MDNORM", "MoF_trqNorm_C", "MoX_trqNorm_C").map(::symbol)
    private val legacyNormalizationTitle = Regex("""\bmax\s+indexed\s+eng\s+tq\s+for\s+tq\s+normalization\b""", RegexOption.IGNORE_CASE)
    private val pedal = symbol("""(?:AccPed_trqEng\w*_MAP|AccPed_tqEngDO_MAP)""")
    private val limits = symbol("""(?:KLMDMXNMOTVS|KLMDMXNMOT|KFMDMAXNMOTVSS|KFMDMAXNMOTVS|KFMDMAXNMOTS|KFMDRLMXNMOT)(?:\[\d+\])?""")
    private val axisSuffix = Regex("""\s+[xy]\s+""", RegexOption.IGNORE_CASE)
    private val monitorPedal = symbol("""MoF_trqEngAPP_[012]_MAP""")

    fun normalization(tables: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> {
        val scalars = tables.filter { (definition, map) ->
            definition.zAxis.rowCount <= 1 && definition.zAxis.columnCount <= 1 &&
                map.zAxis.singleOrNull()?.singleOrNull()?.let { it.isFinite() && it > 0.0 } == true
        }
        val named = normalizationLabels.mapNotNull { label -> scalars.firstOrNull { it.first.matches(label) } }
        val namedAddresses = named.mapTo(HashSet()) { it.first.zAxis.address }
        val legacy = scalars.filter { it.first.zAxis.address !in namedAddresses && it.first.isLegacyNormalization() }
        val primary = find(named, "MDNORM") ?: legacy.firstOrNull()
        return (listOfNotNull(primary) + named + legacy).distinctBy { it.first.zAxis.address }
    }

    fun primaryNormalization(copies: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>? =
        find(copies, "MDNORM") ?: copies.firstOrNull { it.first.isLegacyNormalization() }

    fun driverPedals(tables: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        tables.filter { it.first.matches(pedal) && it.first.isGrid() }
            .distinctBy { it.first.zAxis.address }

    fun torqueLimits(tables: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        tables.filter { (definition, _) ->
            definition.matches(limits) && !axisSuffix.containsMatchIn(definition.tableName) &&
                !definition.tableName.startsWith("Axis:", ignoreCase = true)
        }.distinctBy { it.first.zAxis.address }

    fun monitorPedals(tables: List<Pair<TableDefinition, Map3d>>): List<Pair<TableDefinition, Map3d>> =
        tables.filter { it.first.matches(monitorPedal) && it.first.isGrid() }.distinctBy { it.first.zAxis.address }

    fun hasSymbol(definition: TableDefinition, symbol: String): Boolean = definition.matches(symbol(Regex.escape(symbol)))

    fun find(tables: List<Pair<TableDefinition, Map3d>>, label: String): Pair<TableDefinition, Map3d>? =
        tables.firstOrNull { hasSymbol(it.first, label) }

    fun findGrid(tables: List<Pair<TableDefinition, Map3d>>, label: String): Pair<TableDefinition, Map3d>? =
        tables.firstOrNull { it.first.isGrid() && hasSymbol(it.first, label) }

    fun TableDefinition.isGrid(): Boolean = zAxis.rowCount > 1 && zAxis.columnCount > 1

    private fun symbol(pattern: String) = Regex("""(?<![\w])(?:$pattern)(?![\w])""", RegexOption.IGNORE_CASE)

    private fun TableDefinition.matches(label: Regex): Boolean =
        label.containsMatchIn(tableName) || label.containsMatchIn(tableDescription)

    private fun TableDefinition.isLegacyNormalization(): Boolean =
        legacyNormalizationTitle.containsMatchIn(tableName) && normalizationLabels.none { matches(it) }
}
