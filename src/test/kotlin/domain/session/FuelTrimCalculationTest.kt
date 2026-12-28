package domain.session

import di.fakeTableDef
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull

class FuelTrimCalculationTest {
    @Test
    fun `a draft stretches the logged fuel factor along load and holds its last RPM row`() {
        val definition = fakeTableDef("rk_w", rows = 2, cols = 3)
        val base = Map3d(
            arrayOf(20.0, 40.0, 60.0),
            arrayOf(1500.0, 3500.0),
            arrayOf(arrayOf(100.0, 120.0, 140.0), arrayOf(110.0, 130.0, 150.0)),
        )
        val draft = Map3d(arrayOf(20.0, 50.0, 80.0), arrayOf(1500.0, 4500.0), base.zAxis)

        val carried = assertNotNull(carryFuelTrimOntoDraftAxes(definition, base, draft))
        assertContentEquals(draft.xAxis, carried.xAxis)
        assertContentEquals(draft.yAxis, carried.yAxis)
        assertContentEquals(arrayOf(100.0, 130.0, 160.0), carried.zAxis[0])
        assertContentEquals(arrayOf(110.0, 140.0, 170.0), carried.zAxis[1])
    }
}
