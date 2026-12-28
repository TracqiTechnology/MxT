package domain.model.platform

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import kotlin.test.Test
import kotlin.test.assertEquals

/** One definition's switch tables against a file: it fits, it does not, or the tables are too few to say. */
class Ds1FitTest {

    private fun table(index: Int, columns: Int = 3): TableDefinition {
        val offset = 16 + index * 32
        fun axis(id: String, address: Int, count: Int, rows: Int = 1, columns: Int = 1) =
            AxisDefinition(id, 0, address, count, 8, rows, columns, "", "X", "X", emptyList())
        return TableDefinition(
            "Limit Gasoline $index", "", axis("x", offset, 3), null, axis("z", offset + 8, 2 * columns, 2, columns),
        )
    }

    /** Twelve tables' room. The first [plausible] hold a rising axis and a map; the rest are erased. */
    private fun bytes(plausible: Int) = ByteArray(16 + 12 * 32) { 0xFF.toByte() }.apply {
        repeat(plausible) { index ->
            val offset = 16 + index * 32
            fill(0, offset, offset + 32)
            this[offset] = 10
            this[offset + 1] = 20
            this[offset + 2] = 30
        }
    }

    private fun fit(tables: Int, plausible: Int) =
        CalibrationPlatformService.ds1Fit(bytes(plausible), List(tables) { table(it) })

    @Test
    fun `twelve tables that read as maps fit`() = assertEquals(Ds1Fit.FITS, fit(tables = 12, plausible = 12))

    @Test
    fun `four tables that read as maps are too few to say`() =
        assertEquals(Ds1Fit.CANNOT_JUDGE, fit(tables = 4, plausible = 4))

    @Test
    fun `four tables on erased bytes do not fit`() = assertEquals(Ds1Fit.DOES_NOT_FIT, fit(tables = 4, plausible = 0))

    /** 7 of 12 is under the pass ratio of 0.80, and 5 of 12 under the fail ratio of 0.50. */
    @Test
    fun `seven of twelve is neither`() = assertEquals(Ds1Fit.CANNOT_JUDGE, fit(tables = 12, plausible = 7))

    @Test
    fun `tables the file is too short for do not fit`() =
        assertEquals(Ds1Fit.DOES_NOT_FIT, CalibrationPlatformService.ds1Fit(ByteArray(8), List(4) { table(it) }))

    /** A 2 by 1 table is under the four cells a probe needs. */
    @Test
    fun `tables too small to probe say nothing`() = assertEquals(
        Ds1Fit.CANNOT_JUDGE,
        CalibrationPlatformService.ds1Fit(bytes(0), List(4) { table(it, columns = 1) }),
    )
}
