package domain.model.maf

import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.math.ceil
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class MafLimitsTest {

    /** KFMLDMX by throttle angle (rows) and rpm (columns), stored in steps of 1 kg/h. */
    private val limit = Map3d(
        arrayOf(1000.0, 3000.0, 5000.0), arrayOf(20.0, 100.0),
        arrayOf(arrayOf(100.0, 200.0, 300.0), arrayOf(200.0, 500.0, 700.0)),
    )

    private fun lifted(vararg rows: MafLoggedRow) = MafLimits.kfmldmx(limit, rows.toList(), 0.10) { ceil(it) }

    private fun assertRows(map: Map3d, first: List<Double>, second: List<Double>) {
        assertContentEquals(first.toTypedArray(), map.zAxis[0])
        assertContentEquals(second.toTypedArray(), map.zAxis[1])
    }

    @Test
    fun `a cell the airflow comes within a tenth of is lifted to leave the tenth above it`() {
        // 460 is past 0.9 × 500; 460 / 0.9 = 511.1. 600 stays short of 0.9 × 700.
        val map = lifted(MafLoggedRow(100.0, 3000.0, 460.0), MafLoggedRow(100.0, 5000.0, 600.0))

        assertRows(map, listOf(100.0, 200.0, 300.0), listOf(200.0, 512.0, 700.0))
    }

    @Test
    fun `a row between breakpoints lifts only the cells around it that it comes near`() {
        // 60 % at 2000 rpm reads the cells 100, 200, 200 and 500; 95 is near 100 alone: 95 / 0.9 = 105.6.
        val map = lifted(MafLoggedRow(60.0, 2000.0, 95.0))

        assertRows(map, listOf(106.0, 200.0, 300.0), listOf(200.0, 500.0, 700.0))
    }

    @Test
    fun `a log below every limit changes nothing, and nothing is ever lowered`() {
        val map = lifted(MafLoggedRow(100.0, 3000.0, 100.0), MafLoggedRow(20.0, 1000.0, 5.0))

        assertRows(map, listOf(100.0, 200.0, 300.0), listOf(200.0, 500.0, 700.0))
    }

    @Test
    fun `MLMAX follows the highest airflow logged and never falls`() {
        val rows = listOf(MafLoggedRow(100.0, 5000.0, 640.0), MafLoggedRow(100.0, 6000.0, 790.3))

        assertEquals(791.0, MafLimits.mlmax(750.0, rows) { ceil(it) })
        assertEquals(800.0, MafLimits.mlmax(800.0, rows) { ceil(it) })
        assertEquals(750.0, MafLimits.mlmax(750.0, emptyList()) { ceil(it) })
    }

    @Test
    fun `the airflow compared is the curve's reading less the offset the curve still carries`() {
        val curve = Map3d(arrayOf(0.0), arrayOf(1.0, 3.0), arrayOf(arrayOf(220.0), arrayOf(620.0)))

        assertEquals(220.0, mafAirflow(curve, 2.0, 200.0), 1e-9)
        assertEquals(0.0, mafAirflow(curve, 1.0, 300.0), 1e-9)
    }
}
