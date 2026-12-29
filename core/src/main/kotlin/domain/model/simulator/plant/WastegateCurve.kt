package domain.model.simulator.plant

import data.contract.Me7LogFileContract.Header
import domain.math.Index
import domain.math.map.Map3d
import domain.model.ldrpid.LdrpidCalculator
import domain.model.ldrpid.LdrpidTansCorrection
import kotlin.math.abs

/**
 * The boost (mbar over ambient, at 20 °C) the wastegate held at one engine speed, over the duties the logs ran there.
 * More duty never holds less.
 */
class WastegateRow internal constructor(
    val rpm: Double,
    /** The logged duties (%), rising. */
    val dutyPct: DoubleArray,
    val boostMbar: DoubleArray,
    /** How many logged rows each duty was measured on. */
    val samples: IntArray,
    /** The mean intake temperature (°C) of the air those rows were logged in. */
    val iatC: Double
) {
    val lowestDutyPct: Double get() = dutyPct.first()
    val highestDutyPct: Double get() = dutyPct.last()

    /** The held boost at [duty] (%), which the caller keeps within the logged duties. */
    fun at(duty: Double): Double = interpolateGrid(dutyPct, boostMbar, duty)
}

/** The wastegate's duty-to-boost curve per engine speed, measured the way Boost Control measures it. */
object WastegateCurve {

    internal const val RPM_STEP = 500.0
    private val RPMS = Array(12) { 1500.0 + RPM_STEP * it }
    /** KFLDRL's duty steps as Bosch files have them, which is what Boost Control counts as one duty and the next. */
    private val DUTIES = arrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 95.0)
    private const val PSI_PER_MBAR = 0.0145038
    /** Boost moving faster than this is the turbo spooling or letting go, not what the wastegate holds. */
    private const val HELD_MBAR_PER_SEC = 200.0
    private const val HELD_WINDOW_SEC = 0.2
    /** A row with less than this share of the pull's peak boost is still spooling, however slowly. */
    private const val SPOOLED_SHARE = 0.7
    private const val MIN_ROWS_PER_DUTY = 3
    /** What Boost Control counts as full throttle. */
    private const val FULL_THROTTLE_DEG = 80.0

    /**
     * The curve [pulls] measured. A speed has a row where they logged two duties or more there and more duty held more
     * boost; where neighbouring duties say otherwise they share their mean.
     */
    fun measure(pulls: List<LoggedWotPull>): List<WastegateRow> {
        // Only the speeds there are rows for.
        val speeds = RPMS.first() - RPM_STEP / 2..RPMS.last() + RPM_STEP / 2
        val held = pulls.flatMap(::held).filter { it.rpm in speeds }
        if (held.isEmpty()) return emptyList()
        // Without any logged temperature the samples' stand-in is what a replay of them is given back.
        val anyLogged = held.any { it.iatLogged }
        // A speed up to half a step past an end row belongs to it. Boost Control is told so: with too little of a log between them it
        // would take an axis of its own, and its cells would not be the ones counted below.
        val values = mapOf(
            Header.RPM_COLUMN_HEADER to held.map { it.rpm.coerceIn(RPMS.first(), RPMS.last()) },
            Header.THROTTLE_PLATE_ANGLE_HEADER to held.map { it.throttlePct },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to held.map { it.wgdcPct },
            Header.BAROMETRIC_PRESSURE_HEADER to held.map { it.baroMbar },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to held.map { it.actualMapMbar },
            Header.INTAKE_TEMPERATURE_HEADER to held.map { if (it.iatLogged || !anyLogged) it.iatC else Double.NaN }
        )
        val empty = Map3d(DUTIES, RPMS, Array(RPMS.size) { Array(DUTIES.size) { 0.0 } })
        val (table, counts) = LdrpidCalculator.calculateNonLinearTableWithCounts(LdrpidTansCorrection.apply(values).values, empty)
        // The rows that table counts, to say at which duty and in what air each of its cells was measured.
        val cells = held.filter {
            it.throttlePct >= FULL_THROTTLE_DEG && it.actualMapMbar > it.baroMbar && (it.iatLogged || !anyLogged)
        }.groupBy { Index.getInsertIndex(RPMS.toList(), it.rpm) to Index.getInsertIndex(DUTIES.toList(), it.wgdcPct) }
        return table.yAxis.indices.mapNotNull { row ->
            val logged = table.xAxis.indices.filter { counts[row][it] >= MIN_ROWS_PER_DUTY }
            val samples = IntArray(logged.size) { counts[row][logged[it]] }
            val boost = rising(DoubleArray(logged.size) { table.zAxis[row][logged[it]] / PSI_PER_MBAR }, samples)
            if (logged.size < 2 || boost.last() <= boost.first()) return@mapNotNull null
            val rows = logged.map { cells.getValue(row to it) }
            val duty = DoubleArray(logged.size) { i -> rows[i].map { it.wgdcPct }.average() }
            WastegateRow(table.yAxis[row], duty, boost, samples, rows.flatten().map { it.iatC }.average())
        }
    }

    /** The closest values to [boost], weighted by [samples], that never fall. */
    private fun rising(boost: DoubleArray, samples: IntArray): DoubleArray {
        class Level(var sum: Double, var weight: Int, var size: Int) {
            val mean: Double get() = sum / weight
        }
        val levels = mutableListOf<Level>()
        for (i in boost.indices) {
            val level = Level(boost[i] * samples[i], samples[i], 1)
            while (levels.isNotEmpty() && levels.last().mean >= level.mean) {
                val below = levels.removeLast()
                level.sum += below.sum
                level.weight += below.weight
                level.size += below.size
            }
            levels += level
        }
        return levels.flatMap { level -> List(level.size) { level.mean } }.toDoubleArray()
    }

    /** The rows of [pull] on which boost has stopped climbing. */
    private fun held(pull: LoggedWotPull): List<EngineLogSample> {
        val rows = pull.samples.filter {
            it.rpm.isFinite() && it.wgdcPct.isFinite() && it.actualMapMbar.isFinite() && it.baroMbar.isFinite() && it.timeSec.isFinite()
        }
        val peak = rows.maxOfOrNull { it.relativeBoostMbar } ?: 0.0
        var from = 0
        var to = 0
        return rows.filter { row ->
            while (rows[from].timeSec < row.timeSec - HELD_WINDOW_SEC - 1e-9) from++
            while (to + 1 < rows.size && rows[to + 1].timeSec <= row.timeSec + HELD_WINDOW_SEC + 1e-9) to++
            val span = rows[to].timeSec - rows[from].timeSec
            span > 0.0 && abs(rows[to].actualMapMbar - rows[from].actualMapMbar) / span <= HELD_MBAR_PER_SEC &&
                row.relativeBoostMbar >= SPOOLED_SHARE * peak
        }
    }
}
