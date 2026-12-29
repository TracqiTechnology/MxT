package domain.model.injector

import domain.math.CellEdits
import domain.math.map.Map3d
import domain.math.with

/** The open file's voltage breakpoints, with an optional 14 V fill and per-cell overrides. */
data class TvubCurve(
    val original: Map3d,
    val at14V: Double? = null,
    val edits: CellEdits? = null,
) {
    private val columnVector = original.zAxis.size > 1 && original.zAxis.first().size == 1
    private val voltages = if (columnVector) original.yAxis else original.xAxis

    val originalAt14V: Double?
        get() {
            if (!hasVoltageAxis) return null
            // A curve imported with only one axis still needs a single breakpoint on the other axis for lookup.
            val map = Map3d(
                original.xAxis.ifEmpty { arrayOf(0.0) },
                original.yAxis.ifEmpty { arrayOf(0.0) },
                original.zAxis,
            )
            return if (columnVector) map.lookup(map.xAxis.first(), TVUB_REFERENCE_VOLTAGE)
                else map.lookup(TVUB_REFERENCE_VOLTAGE, map.yAxis.first())
        }

    val hasVoltageAxis: Boolean
        get() = voltages.isNotEmpty() && voltages.all { it.isFinite() && it > 0.0 } &&
            voltages.asList().zipWithNext().all { (left, right) -> left < right } &&
            TVUB_REFERENCE_VOLTAGE in voltages.first()..voltages.last() &&
            if (columnVector) original.zAxis.size == voltages.size
            else original.zAxis.size == 1 && original.zAxis[0].size == voltages.size

    val calculated: Map3d?
        get() {
            val anchor = at14V ?: return original
            if (!hasVoltageAxis || !anchor.isFinite() || anchor < 0.0) return null
            val fill = voltages.map { deadTimeAtVoltage(anchor, it) }
            val cells = if (columnVector) Array(fill.size) { arrayOf(fill[it]) } else arrayOf(fill.toTypedArray())
            return Map3d(original.xAxis, original.yAxis, cells)
        }

    val proposed: Map3d? get() = calculated?.with(edits)

    fun fill(value: Double?): TvubCurve = copy(at14V = value, edits = null)

    fun edit(updated: Map3d): TvubCurve {
        val base = calculated ?: return this
        if (base.zAxis.size != updated.zAxis.size || base.zAxis.indices.any {
                base.zAxis[it].size != updated.zAxis[it].size
            }) return this
        val values = Map3d(base.xAxis, base.yAxis, updated.zAxis)
        return copy(edits = CellEdits.between(base, values))
    }
}

internal const val TVUB_REFERENCE_VOLTAGE = 14.0

internal fun deadTimeAtVoltage(at14V: Double, voltage: Double): Double = at14V * TVUB_REFERENCE_VOLTAGE / voltage
