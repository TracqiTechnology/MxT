package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import domain.math.Index

/** Requested and logged boost of the full-throttle rows, per rpm breakpoint. */
object BoostTracking {

    /** Means over the rows of one breakpoint; null where no row has the figure. */
    data class Row(
        val rpm: Double,
        /** Over ambient. */
        val requested: Double?,
        /** Over ambient, on the rows that have a request. */
        val logged: Double?,
        val ambient: Double?,
        /** Units of the row's pressure per physical mbar. */
        val pressureUnit: Double = 1.0,
    ) {
        /** Logged minus requested: negative is short of the request. */
        val error: Double? get() = if (requested == null || logged == null) null else logged - requested
    }

    fun perRpm(
        values: Map<Header, List<Double>>,
        rpmAxis: Array<Double>,
        minThrottleAngle: Double = 80.0
    ): List<Row> {
        val rpm = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val throttle = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val actual = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val requested = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val ambient = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        if (rpmAxis.isEmpty()) return emptyList()

        val sums = Array(rpmAxis.size) { DoubleArray(3) }
        val counts = IntArray(rpmAxis.size)
        val rows = listOf(rpm, throttle, actual, requested, ambient).minOf { it.size }
        val axis = rpmAxis.toList()
        val pressureUnit = BoostControlProposal.pressureUnitOf(values)
        for (row in 0 until rows) {
            if (!(throttle[row] >= minThrottleAngle)) continue
            if (!rpm[row].isFinite() || !actual[row].isFinite() || !ambient[row].isFinite()) continue
            if (!requested[row].isFinite() || requested[row] <= 0.0) continue
            val at = Index.getInsertIndex(axis, rpm[row])
            sums[at][0] += requested[row] - ambient[row]
            sums[at][1] += actual[row] - ambient[row]
            sums[at][2] += ambient[row]
            counts[at]++
        }
        return rpmAxis.indices.map { at ->
            val count = counts[at]
            fun mean(column: Int) = if (count == 0) null else sums[at][column] / count
            Row(rpmAxis[at], mean(0), mean(1), mean(2), pressureUnit)
        }
    }
}
