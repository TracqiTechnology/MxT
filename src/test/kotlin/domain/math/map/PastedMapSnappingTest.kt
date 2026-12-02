package domain.math.map

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PastedMapSnappingTest {

    // 404E load axis words 853 and 11093 times 0.0234375, and a z value with no two-decimal form.
    private val reference = Map3d(
        arrayOf(19.9921875, 259.9921875),
        arrayOf(6500.0, 7000.0),
        arrayOf(arrayOf(10.5, 11.0078125), arrayOf(12.0078125, 13.0))
    )

    @Test
    fun `a breakpoint that is the reference one rounded to two decimals is the reference one`() {
        val pasted = Map3d(arrayOf(19.99, 475.0), arrayOf(6500.0, 7000.0), arrayOf(arrayOf(10.5, 11.01), arrayOf(12.0, 13.0)))
        val snapped = pasted.snappedTo(reference)
        assertContentEquals(arrayOf(19.9921875, 475.0), snapped.xAxis)
        assertContentEquals(arrayOf(6500.0, 7000.0), snapped.yAxis)
    }

    @Test
    fun `a value that is the reference value at the same breakpoints rounded to two decimals is the reference value`() {
        val pasted = Map3d(arrayOf(19.99, 259.99), arrayOf(6500.0, 7000.0), arrayOf(arrayOf(10.5, 11.01), arrayOf(12.0, 13.0)))
        assertEquals(11.0078125, pasted.snappedTo(reference).zAxis[0][1])
    }

    @Test
    fun `a value on a moved breakpoint is compared with the reference value at that breakpoint`() {
        // New row 0 sits at 7000: its reference is the reference's row 1, not its row 0.
        val pasted = Map3d(arrayOf(19.99, 259.99), arrayOf(7000.0, 9000.0), arrayOf(arrayOf(12.01, 13.0), arrayOf(12.01, 13.0)))
        val snapped = pasted.snappedTo(reference)
        assertContentEquals(arrayOf(12.0078125, 13.0), snapped.zAxis[0])
        // 9000 has no reference row: its values stay as pasted.
        assertContentEquals(arrayOf(12.01, 13.0), snapped.zAxis[1])
    }

    @Test
    fun `a number that is not a rounded copy stays as pasted`() {
        val pasted = Map3d(arrayOf(20.0, 260.0), arrayOf(6500.0, 7001.0), arrayOf(arrayOf(10.6, 11.0), arrayOf(12.0, 13.0)))
        val snapped = pasted.snappedTo(reference)
        assertContentEquals(arrayOf(20.0, 260.0), snapped.xAxis)
        assertContentEquals(arrayOf(6500.0, 7001.0), snapped.yAxis)
        assertEquals(10.6, snapped.zAxis[0][0])
        assertEquals(11.0, snapped.zAxis[0][1])
    }
}
