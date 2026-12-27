package domain.model.ldrpid

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import domain.model.pidgains.OscillationSpec
import domain.model.pidgains.SteadyGainMaps
import java.util.Locale

data class BoostRunMaps(
    val kfldrl: Pair<TableDefinition, Map3d>,
    val cut: CutMap?,
    val kfldrlLowLift: Pair<TableDefinition, Map3d>?,
    val baseBoost: Pair<TableDefinition, Map3d>?,
    val baseBoostFactor: Pair<TableDefinition, Map3d>?,
    val fallbackDuty: Pair<TableDefinition, Map3d>?,
    val cwmdapp: Pair<TableDefinition, Map3d>?,
    val tvldmx: Pair<TableDefinition, Map3d>?,
    val unreadableRunScalars: Set<String> = emptySet(),
    val steadyGains: SteadyGainMaps? = null
) {
    enum class CutKind {
        OVER_REQUEST_BY_RPM_AND_REQUEST,
        OVER_REQUEST_BY_REQUEST,
        OVER_REQUEST_BY_REQUEST_OVER_BASE,
        UNKNOWN_AXIS
    }

    data class CutMap(val symbol: String, val table: Pair<TableDefinition, Map3d>, val kind: CutKind)

    val missingCutName: String get() = if (baseBoost != null || fallbackDuty != null) "KLDLUL" else "KFDLULS"

    companion object {
        fun resolve(
            tables: List<Pair<TableDefinition, Map3d>>,
            kfldrl: Pair<TableDefinition, Map3d>,
            hack5120: Boolean,
            definitions: List<TableDefinition> = tables.map { it.first },
            oscillationSpec: OscillationSpec? = null
        ): BoostRunMaps {
            fun matches(def: TableDefinition, symbol: String): Boolean {
                val name = def.tableName.trim().uppercase(Locale.ROOT)
                val description = def.tableDescription.trim()
                return name == symbol || name.startsWith("${symbol}_") || name.startsWith("$symbol ") ||
                    name.startsWith("[$symbol]") ||
                    description.takeWhile { !it.isWhitespace() }.equals(symbol, ignoreCase = true)
            }

            fun find(symbol: String, scalar: Boolean = false) = tables.firstOrNull { (definition, map) ->
                matches(definition, symbol) &&
                    if (scalar) map.zAxis.singleOrNull()?.singleOrNull() != null
                    else !Me7ProtectionMaps.isAxisOrPointerTable(definition) && map.zAxis.any { it.isNotEmpty() }
            }

            val kldlul = find("KLDLUL")
            val kfdluls = Me7ProtectionMaps.resolve(tables, Me7MapSpec.KFDLULS, hack5120)
                ?: find("KFDLULS")
            val cut = when {
                kldlul != null -> CutMap("KLDLUL", kldlul, CutKind.OVER_REQUEST_BY_REQUEST_OVER_BASE)
                kfdluls != null -> {
                    val (definition, map) = kfdluls
                    val kind = when {
                        map.xAxis.size > 1 && map.yAxis.size > 1 -> CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST
                        map.xAxis.size > 1 && definition.xAxis?.unit.isPressure() ||
                            map.yAxis.size > 1 && definition.yAxis?.unit.isPressure() ->
                            CutKind.OVER_REQUEST_BY_REQUEST
                        else -> CutKind.UNKNOWN_AXIS
                    }
                    CutMap("KFDLULS", kfdluls, kind)
                }
                else -> null
            }

            val cwmdapp = find("CWMDAPP", scalar = true)
            val tvldmx = find("TVLDMX", scalar = true)
            val unreadableRunScalars = buildSet {
                if (cwmdapp == null && definitions.any { matches(it, "CWMDAPP") }) add("CWMDAPP")
                if (tvldmx == null && definitions.any { matches(it, "TVLDMX") }) add("TVLDMX")
            }
            val steadyGains = oscillationSpec?.let { SteadyGainMaps.resolve(tables, hack5120, it) }
            return BoostRunMaps(
                kfldrl, cut, find("KFLDRLAVS"), find("KFDPVDPU"), find("KLFKTAVV"), find("KFTVLDREW"),
                cwmdapp, tvldmx, unreadableRunScalars, steadyGains
            )
        }

        private fun String?.isPressure(): Boolean =
            this?.trim()?.lowercase(Locale.ROOT) in setOf("hpa", "mbar", "bar", "kpa", "psi")
    }
}
