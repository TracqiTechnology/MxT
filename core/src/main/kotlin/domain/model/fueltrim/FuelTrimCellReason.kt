package domain.model.fueltrim

import java.util.Locale

/**
 * Why a fuel trim cell ended up as it did, in the terms the analyzer actually computes.
 *
 * Only the outcomes [FuelTrimAnalyzer] decides appear here. Outliers lose weight instead of
 * rejecting a cell (bug #6), so there is no "too noisy" bucket. Pre-filter cell visit tracking
 * (#252) distinguishes cells the log never reached ([NeverReached]) from cells whose visits were
 * all dropped by learning-condition filters ([FilteredOut]).
 */
sealed interface CellReason {
    /** The cell is corrected: [samples] log rows gave it weight, their robust mean trim is [meanTrimPercent]. */
    data class Corrected(val samples: Int, val meanTrimPercent: Double) : CellReason

    /** The mean trim is inside ±[thresholdPercent] (the configured threshold), so nothing changes. */
    data class Within(val thresholdPercent: Double) : CellReason

    /** [samples] rows reached the cell but their robust weight, [effectiveWeight], is under the minimum. */
    data class TooFew(val samples: Int, val effectiveWeight: Double) : CellReason

    /** No row in the log ever visited this cell's bilinear neighborhood. */
    data object NeverReached : CellReason

    /** [rawSamples] rows visited this cell before filtering, and every one was dropped by [filteredBy]. */
    data class FilteredOut(val rawSamples: Int, val filteredBy: Map<String, Int>) : CellReason

    /** The sentence the inspector shows. */
    val text: String
        get() = when (this) {
            is Corrected -> "Corrected from $samples ${if (samples == 1) "sample" else "samples"} " +
                "averaging ${signedOneDecimal(meanTrimPercent)} % trim."
            is Within -> "Trims here were within ±${plain(thresholdPercent)} %, so the cell stays."
            is TooFew -> "Too few consistent samples here to trust a correction " +
                "($samples ${if (samples == 1) "sample" else "samples"}, " +
                "effective ${String.format(Locale.ROOT, "%.2f", effectiveWeight)})"
            NeverReached -> "The log never got here"
            is FilteredOut -> formatFilteredOut(rawSamples, filteredBy)
        }

    companion object {
        /**
         * The reason for [cell], from its structured fields (never from the analyzer's reject text).
         * [settings] supplies the threshold the "within" sentence names.
         */
        fun of(cell: FuelTrimCellDiagnostic, settings: FuelTrimSettings): CellReason = when {
            cell.sampleCount == 0 && cell.rawSampleCount == 0 -> NeverReached
            cell.sampleCount == 0 -> FilteredOut(cell.rawSampleCount, cell.filteredBy)
            cell.rejected -> TooFew(cell.sampleCount, cell.effectiveSampleWeight)
            cell.correctionApplied == 0.0 -> Within(settings.trimThresholdPercent)
            else -> Corrected(cell.sampleCount, cell.meanTrimPercent)
        }

        private fun formatFilteredOut(rawSamples: Int, filteredBy: Map<String, Int>): String {
            val nonZero = filteredBy.entries.filter { it.value > 0 }
            return when {
                nonZero.size == 1 -> {
                    val reason = nonZero.single().key
                    if (rawSamples == 1) "1 sample here, $reason"
                    else "$rawSamples samples here, all $reason"
                }
                nonZero.size > 1 -> {
                    val ordered = nonZero.sortedByDescending { it.value }
                    val detail = ordered.joinToString(", ") { "${it.value} ${it.key}" }
                    "$rawSamples samples here, all filtered ($detail)"
                }
                else -> if (rawSamples == 1) "1 sample here, filtered" else "$rawSamples samples here, all filtered"
            }
        }

        /** "−6.1" / "+6.1": one decimal, an explicit sign, a true minus. */
        fun signedOneDecimal(value: Double): String {
            val text = String.format(Locale.ROOT, "%+.1f", value)
            return if (text.startsWith("-")) "−" + text.substring(1) else text
        }

        /** 3.0 → "3", 2.5 → "2.5". */
        fun plain(value: Double): String =
            if (value == Math.rint(value)) value.toLong().toString() else value.toString()
    }
}
