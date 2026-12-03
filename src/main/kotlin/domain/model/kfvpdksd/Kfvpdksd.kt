package domain.model.kfvpdksd

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.Index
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

        fun parsePressure(log: Map<Me7LogFileContract.Header, List<Double>>, rpmAxis: Array<Double>): Array<Double> {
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
