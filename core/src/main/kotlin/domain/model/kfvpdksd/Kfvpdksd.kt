package domain.model.kfvpdksd

import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import data.parser.xdf.AxisDefinition
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.Index
import domain.math.map.Map3d
import kotlin.math.abs
import kotlin.math.roundToLong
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
        /** The ECU stores KFVPDKSD and PSPVDKUG at 2/65536 per count (DAMOS /SPW 77). */
        const val RATIO_PER_COUNT = 2.0 / 65536

        /** The count 1.0 is stored as: the open end of KFVPDKSD (FR %LDRPLS: the transition runs from PSPVDKUG "auf 1"). */
        const val OPEN_COUNTS = 32768

        /**
         * The largest count strictly below the FR's PSPVDKUG of 0.95 (0.95 x 32768 = 31129.6), used when the
         * definitions do not name PSPVDKUG.
         */
        const val FR_THROTTLED_COUNTS = 31129

        /** How far a definition's per-count factor may be from the ECU's: 0.000031 is 1.6 % from 2/65536. */
        private const val FACTOR_TOLERANCE = 0.02

        /**
         * What a count of [axis] is in units of the ECU's 2/65536 ratio: 1.0 where the definition shows the ratio,
         * 100.0 where it shows percent, or null where the conversion is not understood. Understood means linear
         * through 0 (a count is a fixed step) and within [FACTOR_TOLERANCE] of one of those two steps; the
         * definition's factor is rounded (S4 2017: 0.000031), so it only recognises the unit and never converts
         * a ratio to counts.
         */
        private fun unitOf(axis: AxisDefinition): Double? {
            val (at0, at1, at2) = runCatching {
                Triple(BinWriter.decodeRaw(axis, 0), BinWriter.decodeRaw(axis, 1), BinWriter.decodeRaw(axis, 2))
            }.getOrNull() ?: return null
            if (!(abs(at0) <= 1e-12 && abs(at2 - 2 * at1) <= 1e-12 && at1 > 0)) return null
            return listOf(1.0, 100.0).firstOrNull { abs(at1 / (RATIO_PER_COUNT * it) - 1) <= FACTOR_TOLERANCE }
        }

        private fun countOf(axis: AxisDefinition): Double =
            BinWriter.decodeRaw(axis, 1) - BinWriter.decodeRaw(axis, 0)

        /** Why [definition] cannot hold a KFVPDKSD, or null when it can. */
        fun layoutProblem(definition: TableDefinition): String? {
            val z = definition.zAxis
            if (z.sizeBits != 16 || z.isSigned || z.isFloat) {
                val stored = when {
                    z.isFloat -> "floating point values"
                    z.isSigned -> "signed ${z.sizeBits}-bit values"
                    else -> "${z.sizeBits}-bit values"
                }
                return "'${definition.tableName}' is not a KFVPDKSD layout: it stores $stored, " +
                    "KFVPDKSD stores unsigned 16-bit pressure ratios. No suggestion is calculated and nothing is written."
            }
            if (unitOf(z) != null) return null
            return "'${definition.tableName}' is not a KFVPDKSD layout: one count is ${countText(z)} here, " +
                "KFVPDKSD stores 2/65536 (a ratio) or 200/65536 (percent) per count. " +
                "No suggestion is calculated and nothing is written."
        }

        private fun countText(axis: AxisDefinition): String {
            val perCount = runCatching { countOf(axis) }.getOrNull()?.takeIf { it.isFinite() }
                ?: return "not a fixed step"
            return DecimalFormat("0.######", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(perCount)
        }

        /** What the loaded definitions say about PSPVDKUG, the ratio KFVPDKSD must not exceed below the base boost ratio. */
        sealed interface Pspvdkug {
            /** No definition is titled PSPVDKUG. */
            data object Missing : Pspvdkug

            /** The stored word of PSPVDKUG in the BIN. */
            data class Found(val counts: Int) : Pspvdkug

            /** PSPVDKUG is defined, but cannot be read as the ECU stores it. */
            data class Unreadable(val reason: String) : Pspvdkug
        }

        /** PSPVDKUG as the BIN holds it, read from the definition titled exactly `PSPVDKUG` in [mapList]. */
        fun readPspvdkug(mapList: List<Pair<TableDefinition, Map3d>>): Pspvdkug {
            val (definition, map) = mapList.firstOrNull { it.first.tableName == "PSPVDKUG" } ?: return Pspvdkug.Missing
            val z = definition.zAxis
            val value = map.zAxis.singleOrNull()?.singleOrNull()
            val problem = when {
                z.sizeBits != 16 || z.isSigned || z.isFloat -> "it is not an unsigned 16-bit value"
                unitOf(z) == null -> "one count is ${countText(z)} there, the ECU stores 2/65536 (a ratio) or 200/65536 (percent)"
                value == null -> "it is not a single value"
                else -> null
            }
            if (problem != null) {
                return Pspvdkug.Unreadable(
                    "PSPVDKUG cannot be read: $problem. No suggestion is calculated and nothing is written."
                )
            }
            val rawRatio = value!! / countOf(z)
            if (!rawRatio.isFinite()) {
                return Pspvdkug.Unreadable("PSPVDKUG cannot be read: its value ($value) is not finite. No suggestion is calculated and nothing is written.")
            }
            val counts = rawRatio.roundToLong()
            if (counts < 1 || counts > 65535) {
                return Pspvdkug.Unreadable("PSPVDKUG cannot be read: its value ($value) is not a stored count. No suggestion is calculated and nothing is written.")
            }
            if (counts >= OPEN_COUNTS) {
                return Pspvdkug.Unreadable(
                    "PSPVDKUG cannot be read: its value ($value) is 1.0 or above; below the base boost ratio " +
                        "KFVPDKSD transitions from PSPVDKUG < 1.0 up to 1.0. No suggestion is calculated and nothing is written."
                )
            }
            return Pspvdkug.Found(counts.toInt())
        }

        /**
         * Parses a user-entered `PSPVDKUG` pressure ratio when the loaded definitions do not name `PSPVDKUG` (#293).
         * Blank input returns [Pspvdkug.Missing] (falling back to the FR's 0.95 / [FR_THROTTLED_COUNTS]);
         * any value outside `0 < v < 1.0` or non-numeric input returns [Pspvdkug.Unreadable].
         */
        fun parseManualPspvdkug(text: String): Pspvdkug {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return Pspvdkug.Missing
            val v = trimmed.replace(',', '.').toDoubleOrNull()
            if (v == null || !v.isFinite()) {
                return Pspvdkug.Unreadable(
                    "Entered PSPVDKUG '$trimmed' is not a valid pressure ratio between 0.0 and 1.0."
                )
            }
            val counts = (v / RATIO_PER_COUNT).roundToLong()
            if (counts < 2 || counts >= OPEN_COUNTS) {
                return Pspvdkug.Unreadable(
                    "Entered PSPVDKUG ($trimmed) must be strictly between 0.0 and 1.0 (below $OPEN_COUNTS counts)."
                )
            }
            return Pspvdkug.Found(counts.toInt())
        }

        /** The stored count of the throttled cells: one below [pspvdkug] (FR: never above it), 0.95 when it is unknown. */
        fun throttledCounts(pspvdkug: Pspvdkug): Int = when (pspvdkug) {
            is Pspvdkug.Found -> pspvdkug.counts - 1
            else -> FR_THROTTLED_COUNTS
        }

        /** Safety report checking whether KFVPDKSD logs were recorded at base-spring (0% WGDC) or active boost. */
        data class WgdcSafetyReport(
            val hasWgdcChannel: Boolean,
            val totalWotSamples: Int,
            val lowWgdcWotSamples: Int,
            val maxWgdcAtWot: Double,
            val avgWgdcAtWot: Double
        ) {
            val isActiveBoostLog: Boolean
                get() = hasWgdcChannel && totalWotSamples > 0 && avgWgdcAtWot > 10.0

            val warningMessage: String?
                get() = if (isActiveBoostLog) {
                    "Active WGDC detected at WOT (avg ${String.format(java.util.Locale.ROOT, "%.0f", avgWgdcAtWot)}%, " +
                        "max ${String.format(java.util.Locale.ROOT, "%.0f", maxWgdcAtWot)}%). " +
                        "Per Bosch FR LDRPLS, KFVPDKSD/KFVPDKSE must be calibrated from 0% WGDC (base wastegate spring / N75 unplugged) pulls — " +
                        "using boosted pulls shifts the throttling boundary upward and causes torque intervention / surge."
                } else null
        }

        /** Inspect whether WOT rows in [log] carry active wastegate duty cycle (ldtvm). */
        fun analyzeWgdcSafety(
            log: Map<Me7LogFileContract.Header, List<Double>>,
            lowWgdcThreshold: Double = 5.0
        ): WgdcSafetyReport {
            val throttle = log[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
            val baro = log[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
            val wgdc = log[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
            val n = minOf(throttle.size, baro.size)
            val hasWgdc = wgdc.size >= n && wgdc.any { it.isFinite() }
            if (!hasWgdc) {
                return WgdcSafetyReport(false, 0, 0, 0.0, 0.0)
            }
            var total = 0
            var low = 0
            var sum = 0.0
            var maxVal = 0.0
            for (i in 0 until n) {
                if (throttle[i] > 80.0 && baro[i] > 0.0 && wgdc[i].isFinite()) {
                    val w = wgdc[i]
                    total++
                    if (w <= lowWgdcThreshold) low++
                    sum += w
                    if (w > maxVal) maxVal = w
                }
            }
            return WgdcSafetyReport(
                hasWgdcChannel = true,
                totalWotSamples = total,
                lowWgdcWotSamples = low,
                maxWgdcAtWot = maxVal,
                avgWgdcAtWot = if (total > 0) sum / total else 0.0
            )
        }

        /** The WOT samples of [log] in bins of the nearest [rpmAxis] breakpoint. */
        private class Sample(val boost: Double, val ratio: Double)

        private fun wotSamples(
            log: Map<Me7LogFileContract.Header, List<Double>>,
            rpmAxis: Array<Double>,
            maxWgdcPercent: Double? = null
        ): List<MutableList<Sample>> {
            val bins = List(rpmAxis.size) { mutableListOf<Sample>() }
            if (rpmAxis.isEmpty()) return bins

            val timestamps = log[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!
            val throttleAngle = log[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER]!!
            val rpm = log[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
            val barometricPressure = log[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]!!
            val absolutePressure = log[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!
            val wgdc = log[Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER]

            val baro5120Scale = if (domain.model.me7.Hack5120Mode.detectHintFromBaro(barometricPressure) != null) 2.0 else 1.0
            for (i in timestamps.indices) {
                // A pus_w of 0 or less is a broken row: it has no ratio.
                if (throttleAngle[i] > 80 && barometricPressure[i] > 0) {
                    if (maxWgdcPercent != null && wgdc != null && i < wgdc.size && wgdc[i].isFinite() && wgdc[i] > maxWgdcPercent) {
                        continue
                    }
                    val index = Index.getInsertIndex(rpmAxis.toList(), rpm[i])
                    bins[index].add(
                        Sample(
                            (absolutePressure[i] - barometricPressure[i]) * baro5120Scale,
                            absolutePressure[i] / barometricPressure[i]
                        )
                    )
                }
            }
            return bins
        }

        /** The rows of [rpmAxis] for which [log] holds no full-throttle sample. */
        fun rowsWithoutWotSamples(
            log: Map<Me7LogFileContract.Header, List<Double>>,
            rpmAxis: Array<Double>,
            maxWgdcPercent: Double? = null
        ): List<Int> = wotSamples(log, rpmAxis, maxWgdcPercent).withIndex().filter { it.value.isEmpty() }.map { it.index }

        /**
         * Why no ratio axis can be derived from [achievedRatio], or null when one can: the axis is rescaled to end
         * at the highest achieved ratio, which has to lie above its first breakpoint and within [maxStorableRatio] (#294).
         */
        fun ratioAxisProblem(
            achievedRatio: Array<Double>,
            ratioAxis: Array<Double>,
            throttleColumn: String = Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader,
            maxStorableRatio: Double? = null,
            tableName: String = "KFVPDKSD",
        ): String? {
            if (ratioAxis.isEmpty()) return "No suggestion: $tableName ratio axis is empty."
            val highest = achievedRatio.maxOrNull() ?: 0.0
            if (highest <= ratioAxis.first()) {
                return "No suggestion: these logs hold no WOT sample " +
                    "($throttleColumn above 80) with a pressure ratio above " +
                    "${DecimalFormat("#.##", java.text.DecimalFormatSymbols(java.util.Locale.ROOT)).format(ratioAxis.first())}, the first ratio breakpoint of $tableName."
            }
            if (maxStorableRatio != null && maxStorableRatio.isFinite() && highest > maxStorableRatio) {
                val fmt = DecimalFormat("0.####", java.text.DecimalFormatSymbols(java.util.Locale.ROOT))
                return "No suggestion: highest achieved pressure ratio ${fmt.format(highest)} exceeds '$tableName' ratio axis maximum storable value of ${fmt.format(maxStorableRatio)}."
            }
            return null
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

        /** The mean of the largest max(1, floor(5 %)) of [values] (0 for none). */
        private fun topFiveMean(values: List<Double>): Double {
            if (values.isEmpty()) return 0.0
            val top = values.sortedDescending().take(maxOf(1, (values.size * 0.05).toInt()))
            return top.sum() / top.size
        }

        /**
         * Selects the axis holding engine speed (RPM) for the boost chart. ME7 KFVPDKSD puts RPM on Y,
         * while MED9 KFVPDKLD puts `nmot` on X and `wdkba` (%) on Y (verified against Bosch DAMOS).
         */
        fun rpmAxisOf(definition: TableDefinition, map: Map3d): Array<Double> {
            fun isRpmUnit(unit: String?): Boolean {
                val u = unit?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
                return "rpm" in u || "u/min" in u || "1/min" in u || "upm" in u
            }
            val xIsRpm = isRpmUnit(definition.xAxis?.unit)
            val yIsRpm = isRpmUnit(definition.yAxis?.unit)
            if (xIsRpm != yIsRpm) return if (xIsRpm) map.xAxis else map.yAxis

            val yMax = map.yAxis.filter { it.isFinite() }.maxOrNull() ?: Double.NEGATIVE_INFINITY
            val xMax = map.xAxis.filter { it.isFinite() }.maxOrNull() ?: Double.NEGATIVE_INFINITY
            return when {
                yMax >= 500.0 -> map.yAxis
                xMax >= 500.0 -> map.xAxis
                else -> map.yAxis
            }
        }

        /**
         * Boost (pvdks - pus, mbar) per [rpmAxis] row: the mean of the largest 5 % of its WOT samples, NaN for a row
         * without any. For the chart.
         */
        fun parsePressure(
            log: Map<Me7LogFileContract.Header, List<Double>>,
            rpmAxis: Array<Double>,
            maxWgdcPercent: Double? = null
        ): Array<Double> {
            val bins = wotSamples(log, rpmAxis, maxWgdcPercent)
            return Array(rpmAxis.size) { i -> if (bins[i].isEmpty()) Double.NaN else topFiveMean(bins[i].map { it.boost }) }
        }

        /**
         * The pressure ratio achieved per [rpmAxis] row, pvdks / pus: the mean of the largest 5 % of its WOT samples
         * by ratio.
         *
         * The ECU reads KFVPDKSD over vpssplg_w = pssol / plgru (DAMOS C22mb31g.dam: KFVPDKSD /SPY axis 3129
         * SVP12LDUW, whose source 146 is vpssplg_w "Druckverhaeltnis Saugrohrsolldruck zu Grundladedruck"; FR
         * ABK LDRPLS 2.50, Source-Y of KFVPDKSD/E). The logs carry pus_w, not plgru, so the achieved ratio is
         * taken as pvdks / pus, which is the same where plgru is about the ambient pressure (it is in the public
         * logs). Dividing by the real ambient, not 1000 mbar, is what the ratio needs (#162).
         */
        fun parseRatio(
            log: Map<Me7LogFileContract.Header, List<Double>>,
            rpmAxis: Array<Double>,
            maxWgdcPercent: Double? = null
        ): Array<Double> {
            val bins = wotSamples(log, rpmAxis, maxWgdcPercent)
            return Array(rpmAxis.size) { i -> topFiveMean(bins[i].map { it.ratio }) }
        }

        /**
         * [throttled] and [open] are the fill counts in the unit of the definition that will be written
         * (see [throttledCounts], [OPEN_COUNTS]); without one they are plain pressure ratios.
         * When [smoothTransitionCells] > 0, linearly ramps from [throttled] to [open] across that many cells
         * at the boost-onset transition (eliminating hard-step throttle oscillation).
         */
        fun generate(
            achievedRatio: Array<Double>,
            rpmAxis: Array<Double>,
            pressureRatioAxis: Array<Double>,
            throttled: Double = FR_THROTTLED_COUNTS * RATIO_PER_COUNT,
            open: Double = OPEN_COUNTS * RATIO_PER_COUNT,
            smoothTransitionCells: Int = 0
        ): Kfvpdksd {
            val pressureRatio = Array(achievedRatio.size) { i ->
                if (achievedRatio[i].isNaN()) 0.0 else achievedRatio[i]
            }

            val kfvpdksd = Array(rpmAxis.size) { rpmIndex ->
                val firstOpenIdx = (1 until pressureRatioAxis.size)
                    .firstOrNull { pressureRatioAxis[it] > pressureRatio[rpmIndex] }
                Array(pressureRatioAxis.size) { prIndex ->
                    when {
                        prIndex == 0 -> throttled
                        firstOpenIdx == null -> throttled
                        prIndex < firstOpenIdx -> throttled
                        smoothTransitionCells > 0 && prIndex < firstOpenIdx + smoothTransitionCells -> {
                            val step = (prIndex - firstOpenIdx + 1).toDouble() / (smoothTransitionCells + 1).toDouble()
                            throttled + step * (open - throttled)
                        }
                        else -> open
                    }
                }
            }

            return Kfvpdksd(kfvpdksd)
        }
    }
}
