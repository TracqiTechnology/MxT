package domain.model.wdkugdn

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.optimizer.KfurlSelection
import java.util.Locale

/** A definition and the map the app read for it. */
typealias WdkTable = Pair<TableDefinition, Map3d>

/** The maps beside WDKUGDN and KFWDKMSN that the calculation reads, found in the loaded definitions. */
object WdkugdnInputs {
    /** [name] is [base] or [base] followed by a note ("KFPRG (RS4 1C226)" in a KP). Not KLAFTE, KFPRGX ... */
    fun isNamed(name: String, base: String): Boolean {
        if (name.equals(base, ignoreCase = true)) return true
        if (!name.startsWith(base, ignoreCase = true)) return false
        val next = name[base.length]
        return next == ' ' || next == '('
    }

    fun kfprgCandidates(mapList: List<WdkTable>): List<WdkTable> =
        KfurlSelection.distinctIdenticalViews(mapList.filter { isNamed(it.first.tableName, "KFPRG") })

    sealed interface Kumsrl {
        class Found(val definition: TableDefinition, val value: Double) : Kumsrl {
            /** The displacement this constant implies at the ME7's reference density: V = KUMSRL / (1.293e-3 x 0.3) litres. */
            val litres: Double get() = value / (AIR_DENSITY_KG_PER_L * 0.3)
        }

        class Refused(val reason: String) : Kumsrl
    }

    private const val AIR_DENSITY_KG_PER_L = 1.293e-3

    /**
     * KUMSRL as the BIN holds it. The 551M definitions carry a second view of the same byte in litres; that view is not
     * the constant the FR's rl = ms / (KUMSRL x nmot) uses, so any KUMSRL whose unit is litres is left out.
     */
    fun kumsrl(mapList: List<WdkTable>): Kumsrl {
        val all = mapList.filter { isNamed(it.first.tableName, "KUMSRL") }
        val candidates = all.filter { !it.first.zAxis.unit.trim().equals("l", ignoreCase = true) }
        if (candidates.isEmpty()) return Kumsrl.Refused("KUMSRL is not defined" + if (all.isNotEmpty()) " (only a litre view of it is)." else ".")
        if (candidates.size > 1) {
            return Kumsrl.Refused("KUMSRL is defined ${candidates.size} times (${candidates.joinToString(", ") { describe(it.first) }}): MxT will not guess which one.")
        }
        val (def, map) = candidates.single()
        val value = map.zAxis.firstOrNull()?.firstOrNull()
        if (value == null || !value.isFinite() || value <= 0.0) {
            return Kumsrl.Refused("KUMSRL is ${value ?: "empty"}: it must be above zero.")
        }
        return Kumsrl.Found(def, value)
    }

    /** "KFURL: Conversion … - %/hPa (0.000005 * X)": enough to tell two definitions of one table apart. */
    fun describe(def: TableDefinition): String {
        val description = def.tableDescription.replace(Regex("\\s+"), " ").trim()
        return buildString {
            append(def.tableName)
            if (description.isNotEmpty()) append(": ").append(description)
            append(" - ").append(def.zAxis.unit.ifEmpty { "-" })
            append(" (").append(def.zAxis.equation.replace(Regex("\\s+"), " ").trim()).append(')')
        }
    }

    fun litres(value: Double): String = String.format(Locale.ROOT, "%.2f", value)
}
