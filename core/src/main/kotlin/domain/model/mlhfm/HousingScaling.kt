package domain.model.mlhfm

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.math.abs

/**
 * An MLHFM curve for another MAF housing. The sensor's voltage follows the air's speed past it, so at one voltage
 * the mass flow goes with the area of the bore: the square of the ratio of the diameters.
 *
 * A curve here is a column curve, as [MlhfmCurve.toColumn] returns it.
 */
object HousingScaling {

    fun areaRatio(inFileMm: Double, onCarMm: Double): Double {
        require(inFileMm.isFinite() && inFileMm > 0.0 && onCarMm.isFinite() && onCarMm > 0.0) {
            "A housing diameter is a number above 0"
        }
        val diameters = onCarMm / inFileMm
        return diameters * diameters
    }

    /**
     * [curve] for a housing of [onCarMm], taken from one of [inFileMm]; the voltages are unchanged. [mlofsKgH] is the
     * offset the curve's values carry: only the flow above it is scaled, and values at or below it stay.
     */
    fun scale(curve: Map3d, inFileMm: Double, onCarMm: Double, mlofsKgH: Double): Map3d {
        val ratio = areaRatio(inFileMm, onCarMm)
        val values = Array(curve.zAxis.size) { row ->
            val value = curve.zAxis[row][0]
            arrayOf(if (value <= mlofsKgH) value else (value - mlofsKgH) * ratio + mlofsKgH)
        }
        return Map3d(curve.xAxis.copyOf(), curve.yAxis.copyOf(), values)
    }

    /** Which stored curve this is, wherever the file holding it is: the table, its voltages and its values. */
    fun curveKey(definition: TableDefinition, curve: Map3d): String {
        val text = buildString {
            append(definition.tableName).append('|').append(definition.zAxis.address).append('|')
            curve.yAxis.forEach { append(it.toBits()).append(',') }
            append('|')
            curve.zAxis.forEach { append(it[0].toBits()).append(',') }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
    }

    /** Whether [readBack] is [proposed] as a table with steps of [step] stores it. */
    fun isStoredFormOf(proposed: Map3d, readBack: Map3d, step: Double): Boolean =
        proposed.yAxis.contentEquals(readBack.yAxis) &&
            proposed.zAxis.size == readBack.zAxis.size &&
            proposed.zAxis.indices.all { abs(proposed.zAxis[it][0] - readBack.zAxis[it][0]) <= step + 1e-9 }
}
