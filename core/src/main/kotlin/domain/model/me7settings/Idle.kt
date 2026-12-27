package domain.model.me7settings

import domain.math.map.Map3d

/** What the tuner typed into the idle table, by curve and column, and how far both rows are raised. */
data class IdleEdits(
    val typed: Map<String, Map<Int, Double>> = emptyMap(),
    val raise: Double = 0.0,
)

/** One idle curve as the file holds it. */
class IdleCurve(val name: String, val temperatures: List<Double>, val values: List<Double>)

/**
 * NLLM (out of gear) and NFSM (in gear), the idle targets in use unless diagnostics select NLL2M_* and NFS2M_*
 * (me7-raw.txt:122276-122296). Their temperature axis is read by other maps too and is never written.
 */
object Idle {
    fun curves(snapshot: SettingsSnapshot): List<IdleCurve> = snapshot.page.names.mapNotNull { name ->
        val map = snapshot.tables[name]?.second ?: return@mapNotNull null
        val values = map.zAxis.flatten()
        IdleCurve(name, (if (map.zAxis.size == 1) map.xAxis else map.yAxis).toList(), values)
    }

    /** The values the edits give: a typed cell wins over the raise, even when it is the file's value. */
    fun plan(snapshot: SettingsSnapshot, edits: IdleEdits): Map<String, Map3d> =
        curves(snapshot).associate { curve ->
            val map = snapshot.tables.getValue(curve.name).second
            var index = 0
            curve.name to Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { row ->
                Array(map.zAxis[row].size) {
                    val column = index++
                    edits.typed[curve.name]?.get(column) ?: (curve.values[column] + edits.raise)
                }
            })
        }
}
