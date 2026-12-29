package domain.model.lambdatarget

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.boostrequest.Ds1Fuel
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.ValveLift
import domain.port.CalibrationState

/** Active layout of the Lambda Target step, derived from the loaded definition and binary. */
enum class LambdaTargetMode {
    ME7_LAMFA,
    MED17_DS1,
    MED17_STOCK,
}

/** Stable key identifying each writable lambda-target table. */
sealed interface LambdaTargetKey {
    data object Me7Lamfa : LambdaTargetKey

    data class Med17Switch(val fuel: Ds1Fuel, val mapSwitch: Int) : LambdaTargetKey

    data class Med17Stock(val flap: FlapPosition, val valveLift: ValveLift) : LambdaTargetKey
}

/**
 * One writable lambda-target table in its native [TableDefinition] / [Map3d] orientation.
 *
 * When [rpmInRows] is true, `map.yAxis` is engine speed (rpm) and `map.xAxis` is the secondary
 * axis (requested torque % on ME7, relative load % on MED17). When false, the axes are swapped.
 */
data class LambdaTargetTable(
    val key: LambdaTargetKey,
    val definition: TableDefinition,
    val map: Map3d,
    val rpmInRows: Boolean,
    val title: String,
    /** True when ME7 requested-torque axis is stored as a fraction (last breakpoint <= 2.0). */
    val fractionalRequestAxis: Boolean = false,
) {
    val rowCount: Int get() = map.zAxis.size
    val colCount: Int get() = map.zAxis.firstOrNull()?.size ?: 0

    val rpmAxis: Array<Double> get() = if (rpmInRows) map.yAxis else map.xAxis
    val secondaryAxis: Array<Double> get() = if (rpmInRows) map.xAxis else map.yAxis

    fun rpmAt(row: Int, col: Int): Double = if (rpmInRows) map.yAxis[row] else map.xAxis[col]

    /** Raw secondary-axis breakpoint at ([row], [col]). */
    fun secondaryAt(row: Int, col: Int): Double = if (rpmInRows) map.xAxis[col] else map.yAxis[row]

    /** Secondary-axis value in percent for ramp math (scales fractional ME7 request axes × 100). */
    fun secondaryPctAt(row: Int, col: Int): Double {
        val raw = secondaryAt(row, col)
        return if (fractionalRequestAxis) raw * 100.0 else raw
    }

    fun rowColFor(rpmIndex: Int, secondaryIndex: Int): Pair<Int, Int> =
        if (rpmInRows) rpmIndex to secondaryIndex else secondaryIndex to rpmIndex
}

/** Read-only ME7 LDRXN load curve used to derive boost onset for LAMFA. */
data class LambdaLoadCurve(
    val definition: TableDefinition,
    val map: Map3d,
    val rpm: List<Double>,
    val loadPct: List<Double>,
) {
    val peakLoadPct: Double get() = loadPct.maxOrNull() ?: 0.0

    /**
     * Running maximum of the piecewise-linear LDRXN curve from the lowest breakpoint through
     * [queryRpm], holding the peak across any falling tail.
     */
    fun runningMaxAt(queryRpm: Double): Double {
        if (rpm.isEmpty() || loadPct.isEmpty()) return 0.0
        var best = evaluateAt(queryRpm)
        for (i in rpm.indices) {
            if (rpm[i] <= queryRpm && loadPct[i] > best) {
                best = loadPct[i]
            }
        }
        return best
    }

    /** Linear interpolation of LDRXN at [queryRpm], clamped at the curve ends. */
    fun evaluateAt(queryRpm: Double): Double {
        if (rpm.isEmpty() || loadPct.isEmpty()) return 0.0
        if (rpm.size == 1 || queryRpm <= rpm.first()) return loadPct.first()
        if (queryRpm >= rpm.last()) return loadPct.last()
        for (i in 0 until rpm.lastIndex) {
            val r0 = rpm[i]
            val r1 = rpm[i + 1]
            if (queryRpm in r0..r1) {
                val span = r1 - r0
                if (span <= 0.0) return loadPct[i]
                val t = (queryRpm - r0) / span
                return loadPct[i] + t * (loadPct[i + 1] - loadPct[i])
            }
        }
        return loadPct.last()
    }
}

/** Writable MED17 exhaust-temperature activation curve (`KLTAIKRBTS`, °C over rpm). */
data class LambdaThresholdCurve(
    val definition: TableDefinition,
    val map: Map3d,
    val rpm: List<Double>,
    val tempC: List<Double>,
) {
    val minC: Double get() = tempC.minOrNull() ?: 0.0
    val maxC: Double get() = tempC.maxOrNull() ?: 0.0

    val exceedsDefault: Boolean
        get() = tempC.any { it.isFinite() && it > CalibrationDefaults.MED17_LAMBDA_EXHAUST_C }

    /** Returns a copy of [map] with every point set to [valueC], keeping native orientation and axes. */
    fun withConstant(valueC: Double): Map3d {
        val z = Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { valueC } }
        return Map3d(map.xAxis, map.yAxis, z)
    }
}

/** Read-only MED17 rich-lambda floor curve (`CoEng_ratLamHomMin_Crv`) evaluated at hottest coolant. */
data class LambdaRichLimitCurve(
    val definition: TableDefinition,
    val map: Map3d,
    val minLambdaAtHotCoolant: Double,
)

/** Read-only MED17 rich-lambda floor map (`KFLBTSBG`), sampled per cell on its own load/rpm axes. */
data class LambdaRichLimitMap(
    val definition: TableDefinition,
    val map: Map3d,
    val rpmInRows: Boolean,
) {
    /** Bilinear lookup of the floor at ([loadPct], [rpm]) on this map's native axes. */
    fun floorAt(loadPct: Double, rpm: Double): Double =
        if (rpmInRows) map.lookup(loadPct, rpm) else map.lookup(rpm, loadPct)
}

/** Resolved Lambda Target inputs and writable tables for the currently loaded calibration state. */
data class LambdaTargetFile(
    val mode: LambdaTargetMode,
    val tables: Map<LambdaTargetKey, LambdaTargetTable>,
    val loadCurve: LambdaLoadCurve? = null,
    val loadCurveIssue: String? = null,
    val threshold: LambdaThresholdCurve? = null,
    val richLimitCurve: LambdaRichLimitCurve? = null,
    val richLimitMap: LambdaRichLimitMap? = null,
    val warnings: List<String> = emptyList(),
    val missingCount: Int = 0,
) {
    /** True when the step has at least one relevant writable map or threshold curve. */
    val hasAnyWritable: Boolean get() = tables.isNotEmpty() || threshold != null

    /** Writable definitions owned by the Lambda Target step (tables + threshold, even when hidden). */
    val ownedDefinitions: List<TableDefinition>
        get() = buildList {
            tables.values.forEach { add(it.definition) }
            threshold?.let { add(it.definition) }
        }
}

/** ECU-family resolver providing [LambdaTargetFile] from [CalibrationState]. */
fun interface LambdaTargetResolver {
    fun resolve(state: CalibrationState, hack5120: Boolean): LambdaTargetFile
}
