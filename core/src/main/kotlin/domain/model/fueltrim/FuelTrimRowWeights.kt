package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.FuelWeights
import domain.model.med17.rows.Med17LogRow
import domain.model.med17.rows.Med17RowWeights
import domain.model.med17.switches.Med17FuelBank

/** A row that passed the same operating-condition filters as the trim tables. */
data class FuelTrimAcceptedRow(val index: Int, val rpm: Double, val load: Double, val factor: Double)

/** Blend and switch are properties of a row. A row with no switch signal remains usable. */
data class FuelTrimRowWeights(val mapSwitch: Int?, val fuel: FuelWeights) {
    fun onSwitches(switches: Set<Int>): Boolean = mapSwitch == null || mapSwitch in switches

    fun forFuel(bank: Med17FuelBank?): Double = when (bank) {
        Med17FuelBank.GASOLINE -> fuel.gasoline
        Med17FuelBank.ETHANOL -> fuel.ethanol
        null -> 1.0
    }

    companion object {
        fun from(logs: Map<Header, List<Double>>, curve: BlendCurve?): List<FuelTrimRowWeights> =
            Med17LogRow.rows(logs).map { row ->
                FuelTrimRowWeights(
                    Med17RowWeights.mapSwitch(row),
                    Med17RowWeights.fuelWeights(BlendKind.FUEL, row, curve),
                )
            }
    }
}

/** The shared-table fuel and, when there is evidence for both, the fuel needing a further correction. */
data class FuelTrimSharedFuels(val majority: Med17FuelBank?, val minority: Med17FuelBank?) {
    companion object {
        fun from(
            accepted: List<FuelTrimAcceptedRow>,
            weights: List<FuelTrimRowWeights>,
            minimumSamples: Int,
        ): FuelTrimSharedFuels {
            var gas = 0.0
            var ethanol = 0.0
            for (row in accepted) {
                val fuel = weights[row.index].fuel
                if (fuel.source == FuelWeights.Source.UNKNOWN) continue
                gas += fuel.gasoline
                ethanol += fuel.ethanol
            }
            if (gas == 0.0 && ethanol == 0.0) return FuelTrimSharedFuels(null, null)
            return if (gas >= ethanol) {
                FuelTrimSharedFuels(Med17FuelBank.GASOLINE, Med17FuelBank.ETHANOL.takeIf { ethanol + WEIGHT_TOLERANCE >= minimumSamples })
            } else {
                FuelTrimSharedFuels(Med17FuelBank.ETHANOL, Med17FuelBank.GASOLINE.takeIf { gas + WEIGHT_TOLERANCE >= minimumSamples })
            }
        }
    }
}

data class FuelTrimResidual(val multiplier: Double?, val enoughSamples: Boolean)

/** The blend-weighted mean of the trim factor still needed once the table's change is applied. */
fun fuelTrimResidualFactor(
    accepted: List<FuelTrimAcceptedRow>,
    weights: List<FuelTrimRowWeights>,
    bank: Med17FuelBank,
    switches: Set<Int>,
    settings: FuelTrimSettings,
    tableFactor: (FuelTrimAcceptedRow) -> Double,
): FuelTrimResidual {
    var sum = 0.0
    var totalWeight = 0.0
    var knownWeight = 0.0
    for (row in accepted) {
        val weight = weights[row.index]
        if (!weight.onSwitches(switches)) continue
        val share = weight.forFuel(bank)
        if (share <= 0.0) continue
        sum += share * row.factor / tableFactor(row)
        totalWeight += share
        if (weight.fuel.source != FuelWeights.Source.UNKNOWN) knownWeight += share
    }
    if (knownWeight + WEIGHT_TOLERANCE < settings.minimumSamples) return FuelTrimResidual(null, false)
    val factor = sum / totalWeight
    val correction = factor.takeUnless { kotlin.math.abs((it - 1.0) * 100.0) <= settings.trimThresholdPercent + WEIGHT_TOLERANCE }
    return FuelTrimResidual(correction, true)
}

private const val WEIGHT_TOLERANCE = 1e-9
