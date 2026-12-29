package domain.model.me7

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** The maps of ME7's torque monitoring that have to follow the torque model, in the order to write them. */
enum class MonitorMap { KFMI_UM, KFMIZUFIL, KFMIZUOF, KFZW_UM }

/** One monitoring map as the file has it beside what fits the file's KFMIOP and monitor. [note] says what is off, if anything is. */
data class MonitorTable(
    val map: MonitorMap,
    val definition: TableDefinition,
    val current: Map3d,
    val proposed: Map3d,
    val changedCells: Int,
    val note: String?
)

/**
 * ME7 works the engine's torque out a second time, to catch an engine that makes more than the pedal asks for (%UFMIST,
 * %UFMZUL, %UFMVER). That second torque comes from KFMI_UM, a coarser copy of KFMIOP. If it stays above the permitted
 * torque plus KFMDZOF_UM for longer than MVER_T_UM, the monitor switches off the throttle power stage and cuts fuel
 * (me7-raw.txt:244136-244155). KFMIZUFIL and KFMIZUOF (%MDZUL) limit the requested torque beforehand.
 *
 * A rescale puts KFMIOP on another torque scale. KFMI_UM left on the old one reads too much torque, and the monitor can
 * cut the fuel at part throttle.
 */
object TorqueMonitor {

    /** Stock KFMI_UM is up to 0.7 % of torque off stock KFMIOP: it is no closer copy than that. */
    private const val COPY_TOLERANCE = 1.0
    private const val LIMIT_TOLERANCE = 0.5
    private const val TORQUE_MAX = 100.0

    /** Stock KFZW_UM is between 0.75° below the optimal timing and 3° above it; a wider load axis lowers KFZWOP by a count or two more. */
    private const val TIMING_BELOW = 0.75
    private const val TIMING_ABOVE = 4.5
    private const val TIMING_COUNT = 0.75
    /** A definition rounds its axis factors, which moves the timing between breakpoints a little. */
    private const val TIMING_SLACK = 0.05

    /** [kfmiop] has the load on x and the engine speed on y. [maximum] is the most a map's cells can hold. */
    fun check(
        kfmiop: Map3d,
        tables: List<Pair<TableDefinition, Map3d>>,
        maximum: (TableDefinition) -> Double?
    ): List<MonitorTable> {
        val filtered = table(tables, "KFMIZUFIL")
        val offset = table(tables, "KFMIZUOF")
        val limits = limits(filtered, offset, table(tables, "KFMPED_UM"), table(tables, "KFMDZOF_UM"))
        return listOfNotNull(
            table(tables, "KFMI_UM")?.let { copy(kfmiop, it, maximum(it.first) ?: TORQUE_MAX) },
            filtered?.let { filter(kfmiop, it, limits, maximum(it.first) ?: TORQUE_MAX) },
            offset?.let { offset(it, limits) }
        )
    }

    /** The request offset can be checked against the monitor's limit without KFMIOP. */
    fun checkOffset(tables: List<Pair<TableDefinition, Map3d>>): MonitorTable? {
        val offset = table(tables, "KFMIZUOF") ?: return null
        val limits = limits(table(tables, "KFMIZUFIL"), offset, table(tables, "KFMPED_UM"), table(tables, "KFMDZOF_UM"))
        return offset(offset, limits)
    }

    /**
     * KFZW_UM, the monitor's own optimal timing, beside [optimal]: KFZWOP and KFZWOP2, load on x and engine speed on y. Where it
     * is below them the monitor sees less retard than there is, reads too much torque and can cut the fuel.
     */
    fun timing(optimal: List<Map3d>, tables: List<Pair<TableDefinition, Map3d>>): MonitorTable? {
        val table = table(tables, "KFZW_UM") ?: return null
        val now = Speeds(table.second)
        var most = 0.0
        val proposed = now.replaced { speed, i ->
            val best = optimal.maxOfOrNull { it.lookup(now.others[i], now.rpms[speed]) } ?: return null
            val off = now[speed, i] - best
            if (off >= -TIMING_BELOW - TIMING_SLACK && off <= TIMING_ABOVE + TIMING_SLACK) now[speed, i]
            else ceil((best - TIMING_SLACK) / TIMING_COUNT).times(TIMING_COUNT).also { if (abs(off) > abs(most)) most = off }
        }
        return result(MonitorMap.KFZW_UM, table, proposed) {
            "KFZW_UM is up to ${String.format(Locale.ROOT, "%.1f", abs(most))}° ${if (most > 0) "above" else "below"} optimal timing."
        }
    }

    private fun copy(kfmiop: Map3d, table: Pair<TableDefinition, Map3d>, maximum: Double): MonitorTable {
        val now = Speeds(table.second)
        var most = 0.0
        val proposed = now.replaced { speed, i ->
            val torque = kfmiop.lookup(now.others[i], now.rpms[speed]).coerceAtMost(maximum)
            val off = now[speed, i] - torque
            if (abs(off) > abs(most)) most = off
            if (abs(off) > COPY_TOLERANCE) torque else now[speed, i]
        }
        return result(MonitorMap.KFMI_UM, table, proposed) {
            "KFMI_UM reads up to ${percent(abs(most))} ${if (most > 0) "more" else "less"} torque than KFMIOP."
        }
    }

    /** Where the request may exceed the monitor's limit the monitor's own value goes in; a full-pedal row below KFMIOP is raised. */
    private fun filter(kfmiop: Map3d, table: Pair<TableDefinition, Map3d>, limits: Limits?, maximum: Double): MonitorTable {
        val now = Speeds(table.second)
        val raised = Speeds(Me7ProtectionMaps.checkKfmizufil(kfmiop, table.second, encodableMaxPct = maximum).proposedKfmizufil)
        var over = 0
        val proposed = now.replaced { speed, i ->
            when {
                limits == null -> raised[speed, i]
                limits.exceeded(speed, i) -> min(now[speed, i], limits.pedal[speed, i]).also { if (it < now[speed, i]) over++ }
                else -> max(now[speed, i], min(raised[speed, i], limits.pedal[speed, i]))
            }
        }
        return result(MonitorMap.KFMIZUFIL, table, proposed) {
            if (over > 0) "KFMIZUFIL allows more torque than the monitor's KFMPED_UM." else "KFMIZUFIL holds full-pedal torque below KFMIOP." +
                if (limits == null) " The definition has no monitor limit to compare it with." else ""
        }
    }

    private fun offset(table: Pair<TableDefinition, Map3d>, limits: Limits?): MonitorTable {
        val now = Speeds(table.second)
        val proposed = now.replaced { speed, i ->
            if (limits != null && limits.exceededAnywhere) min(now[speed, i], limits.tolerance[speed, i]) else now[speed, i]
        }
        return result(MonitorMap.KFMIZUOF, table, proposed) { "KFMIZUOF allows more torque than the monitor's KFMDZOF_UM." }
    }

    private fun result(map: MonitorMap, table: Pair<TableDefinition, Map3d>, proposed: Map3d, note: () -> String): MonitorTable {
        val current = table.second
        val changed = current.zAxis.indices.sumOf { r -> current.zAxis[r].indices.count { c -> proposed.zAxis[r][c] != current.zAxis[r][c] } }
        return MonitorTable(map, table.first, current, proposed, changed, if (changed > 0) note() else null)
    }

    /** What the torque request may reach by pedal and engine speed, beside what the monitor allows there. */
    private class Limits(val filter: Speeds, val offset: Speeds, val pedal: Speeds, val tolerance: Speeds) {
        fun exceeded(speed: Int, i: Int): Boolean {
            val request = filter[speed, i].let { it + offset.at(speed, it) }
            val monitor = pedal[speed, i].let { it + tolerance.at(speed, it) }
            return min(request, TORQUE_MAX) > min(monitor, TORQUE_MAX) + LIMIT_TOLERANCE
        }

        val exceededAnywhere = filter.rpms.indices.any { s -> filter.others.indices.any { exceeded(s, it) } }
    }

    /**
     * Null when the file's request and monitor maps do not stand on the same breakpoints. They are compared cell by cell:
     * the monitor's pedal axis is a sensor value and not a percentage.
     */
    private fun limits(
        filter: Pair<TableDefinition, Map3d>?, offset: Pair<TableDefinition, Map3d>?,
        pedal: Pair<TableDefinition, Map3d>?, tolerance: Pair<TableDefinition, Map3d>?
    ): Limits? {
        val (f, o, p, t) = listOf(filter, offset, pedal, tolerance).map { Speeds((it ?: return null).second) }
        if (!f.sameSteps(p) || !o.sameSteps(t) || f.rpms.size != o.rpms.size) return null
        if (f.rpms.indices.any { abs(f.rpms[it] - p.rpms[it]) > 1.0 }) return null
        return Limits(f, o, p, t)
    }

    /** A map by engine speed, whichever axis the definition puts it on. */
    internal class Speeds(private val map: Map3d) {
        private val onX = (map.xAxis.maxOrNull() ?: 0.0) > (map.yAxis.maxOrNull() ?: 0.0)
        val rpms: Array<Double> = if (onX) map.xAxis else map.yAxis
        val others: Array<Double> = if (onX) map.yAxis else map.xAxis

        operator fun get(speed: Int, i: Int): Double = if (onX) map.zAxis[i][speed] else map.zAxis[speed][i]

        /** Between the breakpoints of the other axis, held at its ends. */
        fun at(speed: Int, value: Double): Double {
            val next = others.indexOfFirst { it >= value }
            if (next <= 0) return get(speed, if (next == 0) 0 else others.lastIndex)
            val share = (value - others[next - 1]) / (others[next] - others[next - 1])
            return get(speed, next - 1) * (1 - share) + get(speed, next) * share
        }

        inline fun replaced(value: (Int, Int) -> Double): Map3d = Map3d(
            map.xAxis.copyOf(), map.yAxis.copyOf(),
            Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> if (onX) value(c, r) else value(r, c) } }
        )

        fun sameSteps(other: Speeds): Boolean =
            rpms.size == other.rpms.size && others.size == other.others.size && others.size > 1 &&
                others.indices.all { abs(share(others, it) - share(other.others, it)) < 0.03 }

        private fun share(axis: Array<Double>, i: Int) = (axis[i] - axis.first()) / (axis.last() - axis.first())
    }

    /** By the exact name first: one definition also lists KFMI_UM_TRANSPOSE, and others an "Axis: KFMI_UM". */
    internal fun table(tables: List<Pair<TableDefinition, Map3d>>, name: String): Pair<TableDefinition, Map3d>? {
        val grids = tables.filter { (_, m) -> m.xAxis.size > 1 && m.yAxis.size > 1 && m.zAxis.size == m.yAxis.size && m.zAxis.all { it.size == m.xAxis.size } }
        return grids.firstOrNull { it.first.tableName.trim().equals(name, ignoreCase = true) }
            ?: grids.firstOrNull { (d, _) -> listOf("$name ", "[$name]").any { d.tableName.trim().startsWith(it, ignoreCase = true) } }
    }

    private fun percent(value: Double) = String.format(Locale.ROOT, "%.1f %%", value)
}
