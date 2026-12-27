package domain.model.med17.rows

import domain.math.LinearInterpolation

/** The kinds of map a DS1 file mixes from its gasoline and its ethanol table, each by its own blend factor. */
enum class BlendKind { FUEL, IGNITION, LOAD }

/**
 * A file's curve from ethanol content to blend factor, both in percent, the content rising. Read straight between
 * breakpoints and held at the end values outside them, as the ECU reads its own curves; for DS1's that is assumed.
 */
data class BlendCurve(val ethanolPct: List<Double>, val blendPct: List<Double>) {
    init {
        require(isCurve(ethanolPct, blendPct)) { "A blend curve needs two or more breakpoints with rising ethanol content" }
    }

    fun blendAt(ethanol: Double): Double =
        LinearInterpolation.interpolate(ethanolPct.toTypedArray(), blendPct.toTypedArray(), arrayOf(ethanol))[0]

    companion object {
        /** The curve, or null where the breakpoints cannot be read as one. */
        fun of(ethanolPct: List<Double>, blendPct: List<Double>): BlendCurve? =
            if (isCurve(ethanolPct, blendPct)) BlendCurve(ethanolPct, blendPct) else null

        private fun isCurve(ethanolPct: List<Double>, blendPct: List<Double>): Boolean =
            ethanolPct.size > 1 && ethanolPct.size == blendPct.size &&
                (ethanolPct + blendPct).all { it.isFinite() } &&
                ethanolPct.zipWithNext().all { (a, b) -> a <= b } && ethanolPct.first() < ethanolPct.last()
    }
}
