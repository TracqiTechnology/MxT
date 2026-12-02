package data.writer

import data.parser.xdf.AxisDefinition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Bug #15: [BinWriter.encodableRange] feeds the KFMIOP torque refusal and the
 * KFMIRL torque-axis refusal. Expected values are hand-derived:
 *  - 404E torque eq X*0.00152587890625, 16-bit unsigned:
 *    max = 65535 * 100 / 65536 = 99.99847412109375
 *  - 404E load eq X*0.0234375: max = 65535 * 0.0234375 = 1535.9765625
 */
class BinWriterEncodableRangeTest {

    private fun axis(equation: String, sizeBits: Int = 16, isFloat: Boolean = false, type: Int = 0) =
        AxisDefinition(
            id = "z", type = type, address = 0x1000, indexCount = 14,
            sizeBits = sizeBits, rowCount = 16, columnCount = 14, unit = "%",
            equation = equation, varId = "X", axisValues = emptyList()
        ).copy(isFloat = isFloat)

    @Test
    fun torqueEquation16BitUnsigned() {
        val range = BinWriter.encodableRange(axis("X*0.00152587890625"))!!
        assertEquals(0.0, range.start, 1e-12)
        assertEquals(99.99847412109375, range.endInclusive, 1e-12)
    }

    @Test
    fun loadEquation16BitUnsigned() {
        val range = BinWriter.encodableRange(axis("X*0.0234375"))!!
        assertEquals(0.0, range.start, 1e-9)
        assertEquals(1535.9765625, range.endInclusive, 1e-9)
    }

    @Test
    fun floatAxisHasNoRange() {
        assertNull(BinWriter.encodableRange(axis("X*0.1", sizeBits = 32, isFloat = true)))
    }

    @Test
    fun eightBitUnsigned() {
        // ME7-style 8-bit axis, eq X*0.75: max = 255 * 0.75 = 191.25
        val range = BinWriter.encodableRange(axis("X*0.75", sizeBits = 8))!!
        assertEquals(0.0, range.start, 1e-9)
        assertEquals(191.25, range.endInclusive, 1e-9)
    }
}
