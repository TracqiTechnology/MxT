package domain.model.ldrpid

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FixedDutySweepTest {
    private val axis = Array(20) { it * 5.0 }
    private val measured = intArrayOf(3, 3, 3)
    private val noOlder = IntArray(axis.size)

    @Test
    fun `with no logs only zero duty is offered and without a baseline logged duties still allow up to ten percent higher`() {
        val empty = FixedDutySweep.of(emptyMap(), noOlder, axis)
        assertEquals(-1, empty.reach)
        assertEquals(-1, empty.highestLogged)
        assertEquals(50, empty.goal)
        assertEquals(listOf(0, 0, 0), listOf(empty.lo, empty.hi, empty.next))
        assertFalse(empty.complete)

        val state = FixedDutySweep.of(mapOf(10 to measured), noOlder, axis)
        assertEquals(-1, state.reach)
        assertEquals(10, state.highestLogged)
        assertEquals(50, state.goal)
        assertEquals(listOf(0, 20, 0), listOf(state.lo, state.hi, state.next))
        assertFalse(state.complete)
    }

    @Test
    fun `a measured five percent run closes the gap to a later measured run`() {
        val baselineAndLater = mapOf(0 to measured, 15 to measured)
        val gap = FixedDutySweep.of(baselineAndLater + (5 to intArrayOf(3, 2, 3)), noOlder, axis, chosen = 5)
        assertEquals(0, gap.reach)
        assertEquals(5, gap.next)
        val closed = FixedDutySweep.of(baselineAndLater + (5 to measured), noOlder, axis)
        assertEquals(listOf(0, 5, 15), closed.runs)
        assertEquals(15, closed.reach)
        assertEquals(25, closed.next)
    }

    @Test
    fun `the older zero duty column supplies a baseline and above zero columns set the goal`() {
        val older = IntArray(axis.size).also { it[0] = 3; it[12] = 3 }
        val nativeAxis = arrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0)
        val baseline = FixedDutySweep.of(emptyMap(), older, axis, preferredDutyAxis = nativeAxis)
        assertEquals(0, baseline.reach)
        assertEquals(50, baseline.goal)
        assertFalse(baseline.complete)
        val atFive = FixedDutySweep.of(mapOf(5 to measured), older, axis, preferredDutyAxis = nativeAxis)
        assertEquals(60, atFive.highestLogged)
        assertEquals(listOf(0, 70, 10), listOf(atFive.lo, atFive.hi, atFive.next))
    }

    @Test
    fun `the goal bridges to older data without a gap larger than ten percent`() {
        val older = IntArray(axis.size).also { it[4] = 3 }
        val baseline = FixedDutySweep.of(mapOf(0 to measured), older, axis)
        assertEquals(10, baseline.goal)
        assertEquals(10, baseline.next)
        val complete = FixedDutySweep.of(mapOf(0 to measured, 10 to measured), older, axis)
        assertTrue(complete.complete)
        val goalCapped = FixedDutySweep.of(mapOf(0 to measured), IntArray(axis.size).also { it[14] = 3 }, axis)
        assertEquals(50, goalCapped.goal)
    }
}
