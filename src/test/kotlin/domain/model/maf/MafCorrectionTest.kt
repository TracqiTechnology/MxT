package domain.model.maf

import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrection
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MafCorrectionTest {

    private val volts = arrayOf(1.0, 2.0, 3.0, 4.0)

    private fun curve(vararg values: Double) =
        Map3d(arrayOf(0.0), volts, Array(values.size) { arrayOf(values[it]) })

    private val input = curve(10.0, 20.0, 40.0, 80.0)

    // Closed loop has more than five samples at 1 V and 2 V, two at 3 V and none at 4 V.
    private val closed = ClosedLoopFuelingCorrection(
        input, curve(10.4, 21.2, 42.4, 81.6), curve(10.4, 21.2, 42.4, 81.6), emptyMap(),
        correctionsAfrMap = mapOf(1.0 to List(6) { 0.04 }, 2.0 to List(6) { 0.06 }, 3.0 to List(2) { 0.06 }),
        meanAfrMap = emptyMap(), modeAfrMap = emptyMap(),
        correctedAfrMap = mapOf(1.0 to 0.04, 2.0 to 0.06, 3.0 to 0.06, 4.0 to 0.02),
    )

    // Open loop measured at 2 V and 3 V only.
    private val open = OpenLoopMlhfmCorrection(
        input, curve(10.0, 22.0, 43.2, 83.2), curve(10.0, 22.0, 43.2, 83.2), emptyMap(),
        meanAfrMap = mapOf(1.0 to Double.NaN, 2.0 to 0.10, 3.0 to 0.08, 4.0 to Double.NaN),
        modeAfrMap = emptyMap(),
        correctedAfrMap = mapOf(1.0 to 0.0, 2.0 to 0.10, 3.0 to 0.08, 4.0 to 0.04),
    )

    private fun MafCorrection.values() = correctedMlhfm.zAxis.map { it[0] }

    private fun assertValues(expected: List<Double>, correction: MafCorrection) =
        expected.zip(correction.values()).forEach { (want, got) -> assertEquals(want, got, 1e-9) }

    @Test
    fun `a voltage both cover takes the average, one covered takes that one`() {
        val both = MafCorrection.combine(input, closed, open)!!

        // 1 V closed alone +4 %, 2 V (6 + 10) / 2 = +8 %, 3 V open alone +8 %,
        // 4 V neither: the average of what their gap filling carries there, (2 + 4) / 2 = +3 %.
        assertValues(listOf(10.4, 21.6, 43.2, 82.4), both)
        assertEquals(5.0, both.closedPercent!!, 1e-9)
        assertEquals(9.0, both.openPercent!!, 1e-9)
    }

    @Test
    fun `closed loop alone gives its own curve, without a wideband`() {
        val alone = MafCorrection.combine(input, closed, null)!!

        assertValues(listOf(10.4, 21.2, 42.4, 81.6), alone)
        assertNull(alone.openPercent)
    }

    @Test
    fun `open loop alone gives its own curve`() {
        assertValues(listOf(10.0, 22.0, 43.2, 83.2), MafCorrection.combine(input, null, open)!!)
    }

    @Test
    fun `the offset the curve carries is not scaled`() {
        val offset = MafCorrection.combine(input, closed, null, closedMlofsKgH = 5.0)!!

        // (10 - 5) * 1.04 + 5
        assertEquals(10.2, offset.correctedMlhfm.zAxis[0][0], 1e-9)
    }

    @Test
    fun `without either source there is no correction`() {
        assertNull(MafCorrection.combine(input, null, null))
    }
}
