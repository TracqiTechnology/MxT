package domain.model.fueltrim

import java.util.Locale

/**
 * Why a fuel trim cell ended up as it did, in the terms the analyzer actually computes.
 *
 * Only the outcomes [FuelTrimAnalyzer] decides appear here. It no longer rejects a cell for scatter
 * (outliers lose weight instead, bug #6), and it does not keep how many log rows reached a cell before
 * the learning-condition filters dropped them, so there is no "too scattered" and no "the log never got
 * here": a cell with no usable sample says exactly that.
 */
sealed interface CellReason {
    /** The cell is corrected: [samples] log rows gave it weight, their robust mean trim is [meanTrimPercent]. */
    data class Corrected(val samples: Int, val meanTrimPercent: Double) : CellReason

    /** The mean trim is inside ±[thresholdPercent] (the configured threshold), so nothing changes. */
    data class Within(val thresholdPercent: Double) : CellReason

    /** [samples] rows reached the cell but their robust weight, [effectiveWeight], is under the minimum. */
    data class TooFew(val samples: Int, val effectiveWeight: Double) : CellReason

    /** No row that passed the filters gave the cell any weight. */
    data object NoSamples : CellReason

    /** The sentence the inspector shows. */
    val text: String
        get() = when (this) {
            is Corrected -> "Corrected from $samples ${if (samples == 1) "sample" else "samples"} " +
                "averaging ${signedOneDecimal(meanTrimPercent)} % trim."
            is Within -> "Trims here were within ±${plain(thresholdPercent)} %, so the cell stays."
            is TooFew -> "Too few consistent samples here to trust a correction " +
                "($samples ${if (samples == 1) "sample" else "samples"}, " +
                "effective ${String.format(Locale.ROOT, "%.2f", effectiveWeight)})"
            NoSamples -> "No usable samples reached this cell, so it stays."
        }

    companion object {
        /**
         * The reason for [cell], from its structured fields (never from the analyzer's reject text).
         * [settings] supplies the threshold the "within" sentence names.
         */
        fun of(cell: FuelTrimCellDiagnostic, settings: FuelTrimSettings): CellReason = when {
            cell.sampleCount == 0 -> NoSamples
            cell.rejected -> TooFew(cell.sampleCount, cell.effectiveSampleWeight)
            cell.correctionApplied == 0.0 -> Within(settings.trimThresholdPercent)
            else -> Corrected(cell.sampleCount, cell.meanTrimPercent)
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
