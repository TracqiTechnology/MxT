package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import domain.math.map.Map3d
import ui.screens.ldrpid.LDRPID_NOTHING_TO_WRITE
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LdrpidFitRangeTest {
    private val dutyAxis = arrayOf(0.0, 20.0, 30.0, 50.0, 70.0, 80.0, 95.0)
    private val rpmAxis = arrayOf(3000.0, 4000.0)
    private val stockDrl = Array(2) { row -> Array(dutyAxis.size) { col -> 10.0 + row * 5.0 + col } }
    private val stockImxX = arrayOf(0.0, 400.0, 800.0, 1200.0, 1600.0, 2000.0)
    private val stockImx = Array(2) { row -> Array(stockImxX.size) { col -> 20.0 + col * 10.0 + row * 5.0 } }
    private val psiPerMbar = 0.0145038

    private fun log(vararg samples: Triple<Double, Double, Double>): Map<Header, List<Double>> = mapOf(
        Header.RPM_COLUMN_HEADER to samples.map { it.first },
        Header.THROTTLE_PLATE_ANGLE_HEADER to List(samples.size) { 95.0 },
        Header.WASTEGATE_DUTY_CYCLE_HEADER to samples.map { it.second },
        Header.BAROMETRIC_PRESSURE_HEADER to List(samples.size) { 1000.0 },
        Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to samples.map { 1000.0 + it.third },
        Header.REQUESTED_PRESSURE_HEADER to samples.map { 1000.0 + it.third },
    )

    @Test
    fun `two logged duties anchor the linear line between them and never extrapolate past the highest duty`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 4000 rpm: 30% -> 800 mbar, 70% -> 1600 mbar (hand-derived straight line: 20 mbar per % duty).
        val data = log(
            Triple(4000.0, 30.0, 800.0),
            Triple(4000.0, 70.0, 1600.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)

        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NO_DATA, result.rowOutcomes[0])
        assertEquals(LdrpidCalculator.RowOutcome.COMPUTED, result.rowOutcomes[1])

        // Non-linear table never exceeds the highest logged duty's boost (1600 mbar = 23.20608 psi).
        val maxBoostPsi = 1600.0 * psiPerMbar
        val minBoostPsi = 800.0 * psiPerMbar
        val nonLinearRow = result.nonLinearOutput.zAxis[1]
        assertTrue(nonLinearRow.all { it <= maxBoostPsi + 1e-9 }, "Extrapolated above highest logged duty: ${nonLinearRow.contentToString()}")
        assertEquals(minBoostPsi, nonLinearRow[0], 1e-9, "0% holds lowest logged boost")
        assertEquals(minBoostPsi, nonLinearRow[1], 1e-9, "20% holds lowest logged boost")
        assertEquals(minBoostPsi, nonLinearRow[2], 1e-9, "30% measured boost")
        assertEquals(1200.0 * psiPerMbar, nonLinearRow[3], 1e-9, "50% interior interpolation")
        assertEquals(maxBoostPsi, nonLinearRow[4], 1e-9, "70% measured boost")
        assertEquals(maxBoostPsi, nonLinearRow[5], 1e-9, "80% holds highest logged boost")
        assertEquals(maxBoostPsi, nonLinearRow[6], 1e-9, "95% holds highest logged boost")

        // Linear table spans [30%..70%], holding ends outside.
        val linearRow = result.linearOutput.zAxis[1]
        assertEquals(minBoostPsi, linearRow[0], 1e-9)
        assertEquals(minBoostPsi, linearRow[2], 1e-9)
        assertEquals(1200.0 * psiPerMbar, linearRow[3], 1e-9)
        assertEquals(maxBoostPsi, linearRow[4], 1e-9)
        assertEquals(maxBoostPsi, linearRow[6], 1e-9)

        // KFLDRL holds 30% below the span, 50% at 50%, 70% above the span (never extrapolates above 70%).
        val drlRow = result.kfldrl.zAxis[1]
        assertEquals(30.0, drlRow[0], 1e-6)
        assertEquals(30.0, drlRow[1], 1e-6)
        assertEquals(30.0, drlRow[2], 1e-6)
        assertEquals(50.0, drlRow[3], 1e-6)
        assertEquals(70.0, drlRow[4], 1e-6)
        assertEquals(70.0, drlRow[5], 1e-6)
        assertEquals(70.0, drlRow[6], 1e-6)

        // KFLDIMX starts at 800 mbar and holds 70% above the logged 1600 mbar ceiling (never extrapolates duty).
        assertEquals(800.0, result.kfldimx.xAxis.first(), 1e-6)
        assertTrue(result.kfldimx.xAxis.last() in 1600.0..1700.0, "Unexpected KFLDIMX top x: ${result.kfldimx.xAxis.last()}")
        assertEquals(30.0, result.kfldimx.zAxis[1].first(), 1e-5)
        assertEquals(70.0, result.kfldimx.zAxis[1].last(), 1e-5)
        assertEquals(50.0, result.kfldimx.lookup(1200.0, 4000.0), 1e-3)
    }

    @Test
    fun `nonlinear three-duty curve linearizes strictly within the logged span`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 30% -> 800 mbar, 50% -> 1000 mbar (lags the straight line's 1200 mbar), 70% -> 1600 mbar.
        val data = log(
            Triple(4000.0, 30.0, 800.0),
            Triple(4000.0, 50.0, 1000.0),
            Triple(4000.0, 70.0, 1600.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)
        val drlRow = result.kfldrl.zAxis[1]

        // At 50% linear duty, linear target is 1200 mbar which sits above the 1000 mbar measured at 50% duty,
        // so KFLDRL must ask for more than 50% duty and less than 70% duty.
        assertEquals(30.0, drlRow[0], 1e-6)
        assertEquals(30.0, drlRow[2], 1e-6)
        assertTrue(drlRow[3] in 55.0..65.0, "Expected KFLDRL[50%] between 55 and 65, got ${drlRow[3]}")
        assertEquals(70.0, drlRow[4], 1e-6)
        assertEquals(70.0, drlRow[6], 1e-6)
    }

    @Test
    fun `one logged duty keeps the file maps and reports nothing to write naming 2 duties`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        val data = log(
            Triple(3000.0, 50.0, 1100.0),
            Triple(4000.0, 50.0, 1200.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)

        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NOT_RISING, result.rowOutcomes[0])
        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NOT_RISING, result.rowOutcomes[1])
        assertContentEquals(stockDrl[0], result.kfldrl.zAxis[0])
        assertContentEquals(stockDrl[1], result.kfldrl.zAxis[1])
        assertContentEquals(stockImx[0], result.kfldimx.zAxis[0])
        assertContentEquals(stockImx[1], result.kfldimx.zAxis[1])

        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = data,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                options = BoostControlProposal.Options(correctTo20C = false),
            )
        )
        assertTrue(proposal.nothingToWrite)
        assertFalse(proposal.proposesKfldrl)
        assertFalse(proposal.proposesKfldimx)
        assertTrue(LDRPID_NOTHING_TO_WRITE.contains("2 duties"), LDRPID_NOTHING_TO_WRITE)
    }

    @Test
    fun `wastegate spring anchors below the lowest logged duty while still never extrapolating above the highest`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 30% -> 800 mbar (11.603 psi), 70% -> 1600 mbar (23.206 psi), spring = 7.0 psi at 0%.
        val data = log(
            Triple(4000.0, 30.0, 800.0),
            Triple(4000.0, 70.0, 1600.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx, wastegateSpringPsi = 7.0)

        assertEquals(7.0, result.nonLinearOutput.zAxis[1][0], 1e-6, "0% anchored at spring pressure")
        assertEquals(1600.0 * psiPerMbar, result.nonLinearOutput.zAxis[1][6], 1e-6, "95% still holds highest logged boost")
        assertEquals(0.0, result.kfldrl.zAxis[1][0], 1e-6, "KFLDRL starts at 0% with spring anchor")
        assertEquals(70.0, result.kfldrl.zAxis[1][6], 1e-6, "KFLDRL still caps at highest logged duty")
    }

    @Test
    fun `KFLDIMX pressure axis is idempotent when storedLoad rounds the low endpoint up`() {
        // 551M stock XDF uses factor 0.039063 (10240 * 0.039063 = 400.00512 > 400.0).
        // Writing KFLDIMX moves nativeMin from 250.0032 to 400.00512; recalculating on the written
        // map with the same logs must produce the exact same 8 stored breakpoints.
        val factor = 0.039063
        val storedLoad: (Double) -> Double = { (it / factor).roundToInt() * factor }
        val stockWords = listOf(6400, 7680, 8960, 10240, 14080, 17920, 21760, 25600)
        val stockX = stockWords.map { it * factor }.toTypedArray()
        val stockZ = Array(2) { row -> Array(8) { col -> 10.0 + col * 10.0 + row * 5.0 } }
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockX, rpmAxis, stockZ)
        val data = log(
            Triple(4000.0, 30.0, 412.1),
            Triple(4000.0, 70.0, 1364.3),
        )

        val first = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx, storedLoad = storedLoad)
        val second = LdrpidCalculator.calculateWithCounts(data, kfldrl, first.kfldimx, storedLoad = storedLoad)

        val firstWords = first.kfldimx.xAxis.map { (it / factor).roundToInt() }
        val secondWords = second.kfldimx.xAxis.map { (it / factor).roundToInt() }
        assertEquals(firstWords, secondWords, "re-running on the written KFLDIMX axis must not drift")
        assertEquals(listOf(10240, 12434, 14629, 16823, 19017, 21211, 23406, 25600), firstWords)
    }
}
