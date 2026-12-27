package domain.math

import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CellEditsTest {

    private fun map(loads: List<Double>, speeds: List<Double>, vararg rows: List<Double>) =
        Map3d(loads.toTypedArray(), speeds.toTypedArray(), rows.map { it.toTypedArray() }.toTypedArray())

    private fun Map3d.rows() = zAxis.map { it.toList() }

    private val loads = listOf(50.0, 100.0, 150.0)
    private val speeds = listOf(2000.0, 4000.0)
    private val calculated = map(loads, speeds, listOf(20.1, 15.0, 10.0), listOf(22.0, 17.0, 12.0))

    /** 9 is typed over 15, 6 less, at 100 % and 2000 rpm. */
    private val typed = map(loads, speeds, listOf(20.1, 9.0, 10.0), listOf(22.0, 17.0, 12.0))
    private val edits = assertNotNull(CellEdits.between(calculated, typed))

    @Test
    fun `on the same breakpoints the map is exactly what was typed`() {
        val third = map(loads, speeds, listOf(0.3, 15.0, 10.0), listOf(22.0, 17.0, 12.0)) // 0.3 - 20.1 + 20.1 is not 0.3
        assertEquals(third.rows(), assertNotNull(CellEdits.between(calculated, third)).on(calculated).rows())
        assertEquals(typed.rows(), edits.on(calculated).rows())
    }

    @Test
    fun `on other breakpoints an edit stays at its load and rpm and runs out towards the next ones`() {
        val moved = map(listOf(50.0, 125.0, 200.0), listOf(2000.0, 3000.0), listOf(1.0, 1.0, 1.0), listOf(1.0, 1.0, 1.0))
        // 125 % is half way from 100 to 150: half of -6. 3000 rpm is half way to the row that was left alone: half of that.
        assertEquals(listOf(listOf(1.0, -2.0, 1.0), listOf(1.0, -0.5, 1.0)), edits.on(moved).rows())
    }

    @Test
    fun `past the ends an edit is held`() {
        val last = assertNotNull(CellEdits.between(calculated, map(loads, speeds, listOf(20.1, 15.0, 8.0), listOf(22.0, 17.0, 12.0))))
        val stretched = map(listOf(50.0, 100.0, 300.0), speeds, listOf(5.0, 5.0, 5.0), listOf(5.0, 5.0, 5.0))
        assertEquals(listOf(listOf(5.0, 5.0, 3.0), listOf(5.0, 5.0, 5.0)), last.on(stretched).rows())
    }

    @Test
    fun `the calculation itself is no edit`() {
        assertNull(CellEdits.between(calculated, Map3d(calculated)))
        assertEquals(calculated.rows(), calculated.with(null).rows())
    }
    @Test
    fun `count and coordinates describe only the hand edits on the original breakpoints`() {
        val edited = map(loads, speeds, listOf(20.1, 9.0, 10.0), listOf(27.0, 17.0, 0.0))
        val changes = assertNotNull(CellEdits.between(calculated, edited))
        assertEquals(3, changes.count)
        assertTrue(changes.isTyped(0, 1))
        assertTrue(changes.isTyped(1, 0))
        assertTrue(changes.isTyped(1, 2))
        assertFalse(changes.isTyped(0, 0))
        assertFalse(changes.isTyped(0, 2))
        assertFalse(changes.isTyped(1, 1))
        assertFalse(changes.isTyped(2, 0))
        assertFalse(changes.isTyped(0, -1))
    }

}
