package domain.model.med17.rows

import kotlin.math.roundToInt

/** How much a row counts for the gasoline and for the ethanol table of one kind of map. */
data class FuelWeights(
    val gasoline: Double,
    val ethanol: Double,
    val source: Source,
    val mixedWithoutCurve: Boolean = false,
) {
    enum class Source { LOGGED_BLEND, FILE_CURVE, PURE_FUEL, UNKNOWN }
}

fun mixedFuelWithoutCurveWarning(kind: BlendKind): String =
    "${kind.name.lowercase().replaceFirstChar { it.uppercase() }} blend curve is not in this definition: mixed rows count for both fuels"

/** A camshaft at rest (factor 0) or at its desired position (factor 1). */
enum class CamPosition { REFERENCE, TARGET }

/** The charge-motion flap: factor 0 open, 1 closed. */
enum class FlapPosition { OPEN, CLOSED }

/**
 * The exhaust valve lift, by which of the two sets of maps %ZWGRU reads: [FIRST] the default set (Out, Basc, KFZW2,
 * KFZWOUT) while Ign_bVlvLExNxtIAs is set, [SECOND] the other set (Out2, Bas2, KFZW210, KFZWOUT10) while it is clear.
 */
enum class ValveLift { FIRST, SECOND }

/** One of the sixteen base ignition maps of a stock file. */
data class StockBaseMap(
    val intakeCam: CamPosition,
    val exhaustCam: CamPosition,
    val flap: FlapPosition,
    val valveLift: ValveLift
) {
    companion object {
        val ALL: List<StockBaseMap> = ValveLift.entries.flatMap { lift ->
            FlapPosition.entries.flatMap { flap ->
                CamPosition.entries.flatMap { exhaust ->
                    CamPosition.entries.map { intake -> StockBaseMap(intake, exhaust, flap, lift) }
                }
            }
        }
    }
}

data class StockMapShare(val map: StockBaseMap, val share: Double)

/** Which tables a logged row speaks for, and how much. */
object Med17RowWeights {

    /** The map switch the row ran on, null where the log does not say. */
    fun mapSwitch(row: Med17LogRow): Int? = row.mapSwitch.takeIf { it.isFinite() && it >= 0.0 }?.roundToInt()

    /**
     * The row's weight for the gasoline and the ethanol table of [kind]: by the logged blend factor, else by the
     * file's own [curve] at the logged ethanol content. Without either, pure fuels count for their own table
     * and other rows count in full for both.
     */
    fun fuelWeights(kind: BlendKind, row: Med17LogRow, curve: BlendCurve?): FuelWeights {
        val logged = when (kind) {
            BlendKind.FUEL -> row.fuelBlendPct
            BlendKind.IGNITION -> row.ignitionBlendPct
            BlendKind.LOAD -> row.loadBlendPct
        }
        if (logged in PERCENT) return split(logged, FuelWeights.Source.LOGGED_BLEND)
        if (curve != null && row.ethanolPct in PERCENT) {
            val read = curve.blendAt(row.ethanolPct)
            if (read in PERCENT) return split(read, FuelWeights.Source.FILE_CURVE)
        }
        val content = row.ethanolPct
        if (content == 0.0 || content == 100.0) return split(content, FuelWeights.Source.PURE_FUEL)
        return FuelWeights(1.0, 1.0, FuelWeights.Source.UNKNOWN, mixedWithoutCurve = content in PERCENT)
    }

    private fun split(blendPct: Double, source: FuelWeights.Source) =
        FuelWeights(1.0 - blendPct / 100.0, blendPct / 100.0, source)

    /**
     * The share of each stock base ignition map in the row. The ECU reads straight between the two maps of each
     * factor: fwnwe and fwnwa, 0 the reference and 1 the desired cam position (Funktionsrahmen MED17.1.62 text
     * export, lines 1304375-1304395 and 1304758-1304808), and flb, 0 the open and 1 the closed flap (lines
     * 153815-153816 and 1302420-1302432). The second-lift maps come in only while Ign_bVlvLExNxtIAs is clear, and a
     * set bit leaves the default maps (Funktionsrahmen MED17.1.62, Abbildung 7057 on page 8188 and Abbildung 7050 on
     * page 8180; the wiring is not in the text export). A factor the log cannot give leaves both of its ends in full.
     */
    fun stockShares(row: Med17LogRow): List<StockMapShare> {
        val intake = ends(row.intakeCamFactor)
        val exhaust = ends(row.exhaustCamFactor)
        val flap = ends(row.flapFactor)
        val state = row.valveLiftState
        val lift = ends(if (!state.isFinite() || state < 0.0) Double.NaN else if (state == 0.0) 1.0 else 0.0)
        return StockBaseMap.ALL.map {
            StockMapShare(
                it,
                intake[it.intakeCam.ordinal] * exhaust[it.exhaustCam.ordinal] *
                    flap[it.flap.ordinal] * lift[it.valveLift.ordinal]
            )
        }
    }

    /** The weights of a factor's two ends. */
    private fun ends(factor: Double): DoubleArray =
        if (factor in 0.0..1.0) doubleArrayOf(1.0 - factor, factor) else doubleArrayOf(1.0, 1.0)

    private val PERCENT = 0.0..100.0
}
