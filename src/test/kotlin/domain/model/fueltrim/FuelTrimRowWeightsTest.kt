package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header as H
import domain.model.med17.switches.Med17FuelBank.ETHANOL
import domain.model.med17.switches.Med17FuelBank.GASOLINE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse

class FuelTrimRowWeightsTest {
    @Test
    fun `the 30 percent fuel blend gives one row 0 point 7 and 0 point 3 on its switch`() {
        val log = mapOf(
            H.RPM_COLUMN_HEADER to listOf(2200.0, 2200.0),
            H.ENGINE_LOAD_HEADER to listOf(50.0, 50.0),
            H.MAP_SWITCH_HEADER to listOf(2.0, 5.0),
            H.FUEL_BLEND_HEADER to listOf(30.0, 100.0),
            H.STFT_MIXED_COLUMN_HEADER to listOf(1.16, 1.40),
        )
        val weights = FuelTrimRowWeights.from(log, null)
        assertFalse(weights.first().onSwitches(setOf(5)))
        fun diagnose(bank: domain.model.med17.switches.Med17FuelBank) =
            FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
                log, doubleArrayOf(2200.0), doubleArrayOf(50.0), FuelTrimSettings(),
                rowWeight = { i -> weights[i].forFuel(bank).takeIf { weights[i].onSwitches(setOf(2)) } ?: 0.0 },
            ).diagnostics.single().single()

        val gas = diagnose(GASOLINE)
        val ethanol = diagnose(ETHANOL)
        assertEquals(0.7, gas.effectiveSampleWeight, 1e-12)
        assertEquals(0.3, ethanol.effectiveSampleWeight, 1e-12)
        assertEquals(16.0, gas.meanTrimPercent, 1e-12)
        assertEquals(16.0, ethanol.meanTrimPercent, 1e-12)
    }

    @Test
    fun `minority constant accounts for both blend weight and the delivered shared table correction`() {
        val weights = FuelTrimRowWeights.from(
            mapOf(
                H.RPM_COLUMN_HEADER to listOf(2000.0, 2300.0, 3500.0, 4000.0),
                H.ROW_MAP_SWITCH_HEADER to listOf(2.0, 2.0, 2.0, 5.0),
                H.ROW_FUEL_BLEND_HEADER to listOf(0.0, 25.0, 50.0, 50.0),
            ),
            null,
        )
        val rows = listOf(
            FuelTrimAcceptedRow(0, 2000.0, 40.0, 1.10),
            FuelTrimAcceptedRow(1, 2300.0, 50.0, 1.21),
            FuelTrimAcceptedRow(2, 3500.0, 80.0, 1.44),
            FuelTrimAcceptedRow(3, 4000.0, 90.0, 1.65),
        )
        assertEquals(FuelTrimSharedFuels(GASOLINE, ETHANOL), FuelTrimSharedFuels.from(rows, weights, minimumSamples = 1))
        val factor = assertNotNull(fuelTrimResidualFactor(rows + rows, weights, ETHANOL, setOf(2), FuelTrimSettings(minimumSamples = 1)) {
            if (it.rpm < 3000.0) 1.10 else 1.20
        }.multiplier)
        // Switch 2's ethanol weights 1/4 and 1/2, with residual factors 1.10 and 1.20.
        assertEquals(7.0 / 6.0, factor, 1e-12)
    }

    @Test
    fun `minority evidence crosses the count and trim limits independently`() {
        val rows = List(8) { FuelTrimAcceptedRow(it, 2000.0, 50.0, 1.08) }
        val weights = FuelTrimRowWeights.from(
            mapOf(
                H.RPM_COLUMN_HEADER to List(8) { 2000.0 },
                H.ROW_MAP_SWITCH_HEADER to List(8) { if (it < 4) 2.0 else 5.0 },
                H.ROW_FUEL_BLEND_HEADER to List(8) { 25.0 },
            ), null,
        )

        assertNull(FuelTrimSharedFuels.from(rows.take(7), weights, 2).minority)
        assertEquals(ETHANOL, FuelTrimSharedFuels.from(rows, weights, 2).minority)
        val threshold = FuelTrimSettings(minimumSamples = 2, trimThresholdPercent = 3.0)
        assertEquals(FuelTrimResidual(null, false), fuelTrimResidualFactor(rows, weights, ETHANOL, setOf(2), threshold) { 1.0 })
        assertEquals(FuelTrimResidual(null, true), fuelTrimResidualFactor(rows, weights, ETHANOL, setOf(2, 5), threshold) { 1.05 })
        val remaining = assertNotNull(fuelTrimResidualFactor(rows, weights, ETHANOL, setOf(2, 5), threshold) { 1.0 }.multiplier)
        assertEquals(1.08, remaining, 1e-12)
    }
}
