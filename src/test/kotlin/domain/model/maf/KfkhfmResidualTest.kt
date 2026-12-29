package domain.model.maf

import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopSample
import org.junit.jupiter.api.Test
import kotlin.math.roundToInt
import kotlin.test.assertEquals

class KfkhfmResidualTest {

    private val load = arrayOf(30.0, 60.0)
    private val rpm = arrayOf(2000.0, 4000.0)

    /** Rows rpm, columns load. */
    private fun map(vararg rows: List<Double>) = Map3d(load, rpm, rows.map { it.toTypedArray() }.toTypedArray())

    private val file = map(listOf(1.00, 1.02), listOf(0.98, 1.00))

    private fun curve(low: Double, high: Double) = Map3d(arrayOf(0.0), arrayOf(1.0, 3.0), arrayOf(arrayOf(low), arrayOf(high)))

    // The new MLHFM is a tenth above the old one at every voltage.
    private val before = curve(100.0, 300.0)
    private val after = curve(110.0, 330.0)

    private fun rows(count: Int, rpm: Double, load: Double, factor: Double) =
        List(count) { ClosedLoopSample(2.0, rpm, load, factor) }

    private fun propose(file: Map3d, recorded: Map3d, samples: List<ClosedLoopSample>) =
        KfkhfmResidual.propose(file, recorded, samples, before, after, 0.0, 5) { (it * 1000).roundToInt() / 1000.0 }

    private fun assertMap(expected: Map3d, actual: Map3d) = expected.zAxis.indices.forEach { r ->
        expected.zAxis[r].indices.forEach { c -> assertEquals(expected.zAxis[r][c], actual.zAxis[r][c], 1e-9, "[$r][$c]") }
    }

    @Test
    fun `a cell moves by what the trims still show once the new MLHFM is applied`() {
        val samples = rows(5, rpm = 2100.0, load = 35.0, factor = 1.21) + // 1.21 / 1.1 = 1.1 left
            rows(4, rpm = 3900.0, load = 58.0, factor = 1.32) + // one row short
            rows(5, rpm = 4100.0, load = 31.0, factor = 0.99) // 0.99 / 1.1 = 0.9 left

        assertMap(map(listOf(1.10, 1.02), listOf(0.882, 1.00)), propose(file, file, samples))
    }

    @Test
    fun `a cell already written takes the recorded value again, so a second write adds nothing`() {
        val written = map(listOf(1.10, 1.02), listOf(0.98, 1.05))

        val again = propose(written, file, rows(5, rpm = 2100.0, load = 35.0, factor = 1.21))

        // The moved cell comes from the recorded 1.00; the cell without rows keeps what the file holds now.
        assertMap(written, again)
    }

    @Test
    fun `a map with rpm on its columns is binned the same way`() {
        val turned = Map3d(rpm, load, arrayOf(arrayOf(1.00, 0.98), arrayOf(1.02, 1.00)))

        val result = propose(turned, turned, rows(5, rpm = 4100.0, load = 31.0, factor = 0.99))

        assertEquals(0.882, result.zAxis[0][1], 1e-9)
        assertEquals(1.00, result.zAxis[0][0], 1e-9)
        assertEquals(1.02, result.zAxis[1][0], 1e-9)
    }
}
