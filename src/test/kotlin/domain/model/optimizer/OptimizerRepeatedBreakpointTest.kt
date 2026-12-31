package domain.model.optimizer

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Staged MED17 tunes end an axis by repeating its last breakpoint. The ECU interpolates up to the first of the equal
 * columns and holds the last one above them (SPL08LDUW, SNM16LDUW), so a value written into only one of them is a
 * value it never reads, or reads on one side alone.
 */
class OptimizerRepeatedBreakpointTest {

    private val rpm = arrayOf(3000.0, 4000.0)

    /** Twelve steady rows at 4000 rpm that ask for and hold [boost] hPa with [duty] % at the wastegate. */
    private fun held(boost: Double, duty: Double) = List(12) {
        OptimizerCalculator.WotLogEntry(
            rpm = 4000.0, requestedLoad = 180.0, actualLoad = 180.0, requestedMap = 1000.0 + boost, actualMap = 1000.0 + boost,
            barometricPressure = 1000.0, wgdc = duty, throttleAngle = 90.0
        )
    }

    private fun map(x: Array<Double>, row: Array<Double>) = Map3d(x, rpm, Array(rpm.size) { row.copyOf() })

    private fun assertRow(want: List<Double>, got: Array<Double>, what: String) {
        assertEquals(want.size, got.size, what)
        for (c in want.indices) assertEquals(want[c], got[c], 1e-9, "$what, column $c of ${got.toList()}")
    }

    @Test
    fun `KFLDIMX takes the logged duty in every column of a repeated pressure`() {
        val imx = map(arrayOf(500.0, 1000.0, 1500.0, 2000.0, 2000.0, 2000.0), arrayOf(10.0, 40.0, 90.0, 100.0, 100.0, 100.0))

        // Rows on both sides of 2000 hPa belong to it: the higher duty, 60 %, plus the 8 % margin.
        val delta = OptimizerCalculator.suggestKfldimxDelta(held(1900.0, 60.0) + held(2100.0, 50.0), null, imx)

        assertRow(listOf(10.0, 40.0, 90.0, 64.8, 64.8, 64.8), delta.suggested.zAxis[1], "KFLDIMX at 4000 rpm")
        assertRow(listOf(10.0, 40.0, 90.0, 100.0, 100.0, 100.0), delta.suggested.zAxis[0], "KFLDIMX at 3000 rpm, where nothing was logged")
        assertEquals(listOf(0, 0, 0, 24, 24, 24), delta.sampleCounts[1].toList())
    }

    @Test
    fun `KFLDIMX keeps each file word when the measured repeated pressure is rejected`() {
        val imx = map(arrayOf(500.0, 1000.0, 2000.0, 2000.0, 2000.0), arrayOf(10.0, 40.0, 67.0, 68.0, 69.0))
        val rejected = held(2000.0, 4.0).map { it.copy(ilimitOffsetPct = 5.0) }
        val delta = OptimizerCalculator.suggestKfldimxDelta(rejected, null, imx)

        assertRow(listOf(10.0, 40.0, 67.0, 68.0, 69.0), delta.suggested.zAxis[1], "KFLDIMX at the last rpm row")
        assertEquals(listOf(0, 0, 0, 0, 0), delta.sampleCounts[1].toList())
        assertEquals(0, delta.cellsWithData)
    }

    @Test
    fun `KFLDRL takes the logged duty in every column of a repeated controller duty`() {
        val drl = map(arrayOf(0.0, 50.0, 100.0, 100.0), arrayOf(0.0, 40.0, 90.0, 90.0))
        val imx = map(arrayOf(500.0, 1500.0), arrayOf(100.0, 100.0)) // always asks KFLDRL for 100 %

        val delta = OptimizerCalculator.suggestKfldrlFeedForwardDelta(held(1200.0, 60.0), drl, imx)

        assertRow(listOf(0.0, 40.0, 60.0, 60.0), delta.suggested.zAxis[1], "KFLDRL at 4000 rpm")
        assertRow(listOf(0.0, 40.0, 90.0, 90.0), delta.suggested.zAxis[0], "KFLDRL at 3000 rpm, where nothing was logged")
    }
}
