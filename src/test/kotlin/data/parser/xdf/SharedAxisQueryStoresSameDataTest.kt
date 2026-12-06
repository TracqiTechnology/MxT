package data.parser.xdf

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit test of the predicate BinWriter and the write confirmation share: [SharedAxisQuery.storesSameData]. Hand-built
 * definitions; each expectation follows from the rule, not from MxT's output: two definitions store the same data for
 * a write of an axis when their z is at one address with the same rows x columns, element width and (above one byte)
 * byte order, and both read the written axis's storage on the same dimension. The other axis may differ.
 *
 * No real screen reaches the "different geometry" cases on the 2019 KP: there every KFZW / KFZW 16 / KFZW2 / KFZW2 16
 * definition has z 16 x 12, 8-bit, at 0x11c72 or 0x11d32 and rpm 0x100c2 (16, 8-bit); only the load axis differs
 * (0x100ff 8-bit or 0x10032 16-bit), which is the other dimension. The end-to-end refusal text is in
 * data.writer.BinWriterSameDataTest.
 */
class SharedAxisQueryStoresSameDataTest {

    private fun axis(id: String, address: Int, count: Int, sizeBits: Int = 8, rows: Int = 1, cols: Int = count, lsbFirst: Boolean = true) =
        AxisDefinition(
            id = id, type = 0, address = address, indexCount = count, sizeBits = sizeBits, rowCount = rows,
            columnCount = cols, unit = "", equation = "X", varId = "X", axisValues = emptyList(), lsbFirst = lsbFirst
        )

    private val rpm = axis("y", 0x1000, 16)
    private val load = axis("x", 0x2000, 12)

    private fun z(at: Int = 0x3000, rows: Int = 16, cols: Int = 12, sizeBits: Int = 8, lsbFirst: Boolean = true) =
        axis("z", at, 0, sizeBits, rows, cols, lsbFirst)

    private fun table(name: String, x: AxisDefinition? = load, y: AxisDefinition? = rpm, z: AxisDefinition = z()) =
        TableDefinition(name, "", x, y, z)

    private val written = table("A")

    @Test
    fun `the same z and the written axis on the same dimension is the same data`() {
        assertTrue(SharedAxisQuery.storesSameData(written, table("B"), rpm))
    }

    @Test
    fun `the other axis may differ in address, width and count`() {
        val wide = axis("x", 0x2100, 12, sizeBits = 16)
        assertTrue(SharedAxisQuery.storesSameData(written, table("B", x = wide), rpm))
    }

    @Test
    fun `z at another address is not the same data`() {
        assertFalse(SharedAxisQuery.storesSameData(written, table("B", z = z(at = 0x3100)), rpm))
    }

    @Test
    fun `the same z read as other rows and columns is not the same data`() {
        assertFalse(SharedAxisQuery.storesSameData(written, table("B", z = z(rows = 12, cols = 16)), rpm))
    }

    @Test
    fun `z of another element width is not the same data`() {
        assertFalse(SharedAxisQuery.storesSameData(written, table("B", z = z(sizeBits = 16)), rpm))
    }

    @Test
    fun `16-bit z in the other byte order is not the same data, in the same one it is`() {
        val a = table("A", z = z(sizeBits = 16, lsbFirst = true))
        assertFalse(SharedAxisQuery.storesSameData(a, table("B", z = z(sizeBits = 16, lsbFirst = false)), rpm))
        assertTrue(SharedAxisQuery.storesSameData(a, table("B", z = z(sizeBits = 16, lsbFirst = true)), rpm))
    }

    @Test
    fun `a byte-order flag on one-byte z elements does not matter`() {
        assertTrue(SharedAxisQuery.storesSameData(written, table("B", z = z(lsbFirst = false)), rpm))
    }

    @Test
    fun `a definition that reads the written axis on the other dimension is not the same data`() {
        // B's x axis is the rpm storage; A reads it on y.
        assertFalse(SharedAxisQuery.storesSameData(written, table("B", x = rpm, y = load), rpm))
    }

    @Test
    fun `a batch entry that does not read the written axis is not the same data`() {
        val elsewhere = axis("y", 0x1800, 16)
        assertFalse(SharedAxisQuery.storesSameData(table("A", y = elsewhere), table("B"), rpm))
    }
}
