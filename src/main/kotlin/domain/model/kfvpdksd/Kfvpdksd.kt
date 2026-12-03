package domain.model.kfvpdksd

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.Index
import domain.math.map.Map3d
import java.text.DecimalFormat
import java.util.Collections

data class Kfvpdksd(val kfvpdksd: Array<Array<Double>>) {

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Kfvpdksd) return false
        return kfvpdksd.contentDeepEquals(other.kfvpdksd)
    }

    override fun hashCode(): Int = kfvpdksd.contentDeepHashCode()

    companion object {
        /**
         * The two pressure ratios this table is filled with, as the counts the ECU stores (2/65536 per count);
         * a definition may show them as a ratio or in percent, so a caller converts them with its z equation.
         *
         * [THROTTLED_COUNTS] = 0.949982 is the largest count below PSPVDKUG (31130 = 0.950012): below the base
         * boost ratio KFVPDKSD must not exceed PSPVDKUG (FR %LDRPLS). [OPEN_COUNTS] = 1.00018 leaves the
         * throttle open.
         */
        const val THROTTLED_COUNTS = 31129
        const val OPEN_COUNTS = 32774

        /** Why [definition] cannot hold a KFVPDKSD, or null when it can. */
        fun layoutProblem(definition: TableDefinition): String? {
            val z = definition.zAxis
            if (z.sizeBits == 16 && !z.isSigned && !z.isFloat) return null
            val stored = when {
                z.isFloat -> "floating point values"
                z.isSigned -> "signed ${z.sizeBits}-bit values"
                else -> "${z.sizeBits}-bit values"
            }
            return "'${definition.tableName}' is not a KFVPDKSD layout: it stores $stored, " +
                "KFVPDKSD stores unsigned 16-bit pressure ratios. No suggestion is calculated and nothing is written."
        }

        /** Boost (pvdks - pus) of every full-throttle sample, binned to the nearest [rpmAxis] breakpoint. */
        private fun wotBoost(
            log: Map<Me7LogFileContract.Header, List<Double>>,
            rpmAxis: Array<Double>
        ): List<MutableList<Double>> {
            val boostValues = List(rpmAxis.size) { mutableListOf<Double>() }

            val timestamps = log[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!
            val throttleAngle = log[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!
            val rpm = log[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
            val barometricPressure = log[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!
            val absolutePressure = log[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!

            for (i in timestamps.indices) {
                if (throttleAngle[i] > 80) {
                    val index = Index.getInsertIndex(rpmAxis.toList(), rpm[i])
                    boostValues[index].add(absolutePressure[i] - barometricPressure[i])
                }
            }
            return boostValues
        }

        /** The rows of [rpmAxis] for which [log] holds no full-throttle sample. */
        fun rowsWithoutWotSamples(log: Map<Me7LogFileContract.Header, List<Double>>, rpmAxis: Array<Double>): List<Int> =
            wotBoost(log, rpmAxis).withIndex().filter { it.value.isEmpty() }.map { it.index }

        /**
         * Why no ratio axis can be derived from [maxPressure], or null when one can: the axis is rescaled to end
         * at the highest achieved ratio, which has to lie above its first breakpoint.
         */
        fun ratioAxisProblem(maxPressure: Array<Double>, ratioAxis: Array<Double>): String? {
            val highest = (1000 + (maxPressure.maxOrNull() ?: 0.0)) / 1000
            if (highest > ratioAxis.first()) return null
            return "No suggestion: these logs hold no WOT sample " +
                "(${Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.header} above 80) with a pressure ratio above " +
                "${DecimalFormat("#.##").format(ratioAxis.first())}, the first ratio breakpoint of KFVPDKSD."
        }

        /**
         * [suggestion] with each of [rows] holding the [current] row instead, resampled onto [ratioAxis] by the
         * rule a map sharing that axis gets ([SharedAxisBatch], as KFVPDKSE does).
         */
        fun keepCurrentRows(
            definition: TableDefinition,
            current: Map3d,
            ratioAxis: Array<Double>,
            suggestion: Kfvpdksd,
            rows: List<Int>
        ): Kfvpdksd {
            // Offer the current values to the batch as one more sharer of the new axis (any other z storage).
            val asSharer = definition.copy(zAxis = definition.zAxis.copy(address = 0)) to current
            val resampled = SharedAxisBatch
                .build(definition to Map3d(ratioAxis, current.yAxis, current.zAxis), listOf(asSharer))
                .getOrNull(1)?.second ?: current // an unmoved axis needs no resample
            return Kfvpdksd(Array(suggestion.kfvpdksd.size) {
                if (it in rows) resampled.zAxis[it] else suggestion.kfvpdksd[it]
            })
        }

        fun parsePressure(log: Map<Me7LogFileContract.Header, List<Double>>, rpmAxis: Array<Double>): Array<Double> {
            val boostValues = wotBoost(log, rpmAxis)

            return Array(rpmAxis.size) { i ->
                Collections.sort(boostValues[i])
                boostValues[i].reverse()

                val numElements = if (boostValues[i].isNotEmpty()) maxOf(1, (boostValues[i].size * 0.05).toInt()) else 0

                if (numElements > 0) {
                    var sum = 0.0
                    for (j in 0 until numElements) {
                        sum += boostValues[i][j]
                    }
                    sum / numElements
                } else {
                    0.0
                }
            }
        }

        private const val RATIO_PER_COUNT = 2.0 / 65536

        /**
         * [throttled] and [open] are [THROTTLED_COUNTS] and [OPEN_COUNTS] in the unit of the definition that
         * will be written; without one they are plain pressure ratios.
         */
        fun generate(
            maxPressure: Array<Double>,
            rpmAxis: Array<Double>,
            pressureRatioAxis: Array<Double>,
            throttled: Double = THROTTLED_COUNTS * RATIO_PER_COUNT,
            open: Double = OPEN_COUNTS * RATIO_PER_COUNT
        ): Kfvpdksd {
            val pressureRatio = Array(maxPressure.size) { i ->
                val ratio = (maxPressure[i] + 1000) / 1000
                if (ratio.isNaN()) 0.0 else ratio
            }

            val kfvpdksd = Array(rpmAxis.size) { rpmIndex ->
                Array(pressureRatioAxis.size) { prIndex ->
                    when {
                        prIndex == 0 -> throttled
                        pressureRatioAxis[prIndex] > pressureRatio[rpmIndex] -> open
                        else -> throttled
                    }
                }
            }

            return Kfvpdksd(kfvpdksd)
        }
    }
}
