package domain.model.ldrpid

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #173: which other definitions read KFLDIMX's load axis storage at another scale. Hand-built definitions. */
class KfldimxAxisScaleTest {

    private fun axis(
        address: Int, count: Int, bits: Int = 16, equation: String = "X", lsbFirst: Boolean = true,
        rows: Int = 0, cols: Int = 0, virtual: Boolean = false
    ) = AxisDefinition(
        id = "a", type = 0, address = address, indexCount = count, sizeBits = bits, rowCount = rows, columnCount = cols,
        unit = "hPa", equation = equation, varId = "X", axisValues = emptyList(),
        majorStrideBits = if (virtual) -32 else 0, lsbFirst = lsbFirst
    )

    private val kfldimxDef = TableDefinition(
        "KFLDIMX", "", axis(0x12B26, 8, equation = "0.039063 * X"), axis(0x12AE2, 16), axis(0x1D65C, 0, rows = 16, cols = 8)
    )
    private val kfldimx = kfldimxDef to Map3d(
        Array(8) { 125.0 + it * 10 }, Array(16) { 800.0 + it }, Array(16) { Array(8) { 0.0 } }
    )

    private fun table(name: String, z: AxisDefinition, values: List<Double>) = TableDefinition(
        name, "", axis(0, 8, virtual = true), axis(0, 1, virtual = true), z
    ) to Map3d(arrayOf(), arrayOf(), arrayOf(values.toTypedArray()))

    private fun z(address: Int = 0x12B26, bits: Int = 16, lsbFirst: Boolean = true) =
        axis(address, 0, bits = bits, lsbFirst = lsbFirst, rows = 1, cols = 8, equation = "0.078126 * X")

    // Words 3200.. read at 0.039063 are 125.0..; at 0.078126 the same words read twice as large.
    private val doubled = kfldimx.second.xAxis.map { it * 2 }

    @Test
    fun `a table over the same words at another scale is a reader`() {
        val found = kfldimxAxisConflicts(listOf(kfldimx, table("SPL08LDUW", z(), doubled)), kfldimx)
        assertEquals(listOf("SPL08LDUW"), found.map { it.other.tableName })
        assertEquals(doubled, found.single().otherReading)
        assertEquals(kfldimx.second.xAxis.toList(), found.single().ownReading)
        assertEquals(0x12B26, found.single().address)
    }

    @Test
    fun `KFLDIMX itself and a definition that reads the same series are no reader`() {
        val same = table("COPY", z(), kfldimx.second.xAxis.toList())
        assertTrue(kfldimxAxisConflicts(listOf(kfldimx, same), kfldimx).isEmpty())
    }

    @Test
    fun `other storage, another element size or another byte order is no reader`() {
        val others = listOf(
            table("ELSEWHERE", z(address = 0x12B28), doubled),
            table("EIGHT_BIT", z(bits = 8), doubled),
            table("BIG_ENDIAN", z(lsbFirst = false), doubled),
            table("TOO_SHORT", z(), doubled.take(4))
        )
        assertTrue(kfldimxAxisConflicts(listOf(kfldimx) + others, kfldimx).isEmpty())
    }

    @Test
    fun `the notice names the definition and both readings, and the confirmation the scale written`() {
        val conflict = kfldimxAxisConflicts(listOf(kfldimx, table("SPL08LDUW", z(), doubled)), kfldimx).single()
        assertEquals(
            "KFLDIMX's own axis reads 0x12B26 as 125–195 hPa; 'SPL08LDUW' reads it as 250–390 hPa. " +
                "MxT can't tell from the definitions which the ECU uses.",
            conflict.notice
        )
        assertTrue("breakpoints on KFLDIMX's own axis scale (125–195 hPa)" in conflict.writeWarning(writesOther = false))
        assertTrue("breakpoints on 'SPL08LDUW' scale (250–390 hPa)" in conflict.writeWarning(writesOther = true))
    }
}
