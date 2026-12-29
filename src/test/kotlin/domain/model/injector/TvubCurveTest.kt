package domain.model.injector

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TvubCurveTest {
    @Test
    fun `the file voltage axis gets the 14 V fill until a new anchor replaces typed cells`() {
        val file = Map3d(
            arrayOf(8.0, 12.0, 16.0),
            arrayOf(0.0),
            arrayOf(arrayOf(1.9, 1.0, 0.5)),
        )
        val initial = TvubCurve(file)
        assertEquals(0.75, initial.originalAt14V)
        assertEquals(file, initial.proposed)

        val filled = initial.fill(0.70)
        val proposed = assertNotNull(filled.proposed)
        assertEquals(listOf(8.0, 12.0, 16.0), proposed.xAxis.toList())
        assertEquals(1.225, proposed.zAxis[0][0], 1e-12)
        assertEquals(0.6125, proposed.zAxis[0][2], 1e-12)

        val edited = filled.edit(Map3d(proposed).also { it.zAxis[0][0] = 1.31 })
        assertTrue(assertNotNull(edited.edits).isTyped(0, 0))
        assertEquals(1.31, edited.proposed?.zAxis?.get(0)?.get(0))

        val refilled = edited.fill(0.80)
        assertEquals(null, refilled.edits)
        assertEquals(1.4, assertNotNull(refilled.proposed).zAxis[0][0], 1e-12)
    }

    @Test
    fun `a 14 V fill requires a rising voltage axis that includes 14 V`() {
        for (axis in listOf(arrayOf(8.0, 16.0, 12.0), arrayOf(8.0, 14.0, 14.0), arrayOf(15.0, 16.0, 18.0))) {
            val map = Map3d(axis, arrayOf(0.0), arrayOf(arrayOf(1.2, 0.85, 0.7)))
            val curve = TvubCurve(map)
            assertNull(curve.originalAt14V)
            assertNull(curve.fill(0.7).proposed)
            val edited = curve.edit(Map3d(map).also { it.zAxis[0][1] = 0.9 })
            assertEquals(0.9, edited.proposed?.zAxis?.get(0)?.get(1))
        }
    }
}
