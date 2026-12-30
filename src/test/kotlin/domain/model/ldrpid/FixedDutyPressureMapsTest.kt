package domain.model.ldrpid

import domain.math.map.Map3d
import domain.model.ldrpid.BoostRunMaps.CutKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FixedDutyPressureMapsTest {
    @Test
    fun `a 20 percent prediction raises the cut just above 400 hPa without lowering original cells`() {
        val measured = Map3d(arrayOf(0.0, 10.0), arrayOf(3000.0), arrayOf(arrayOf(350.0, 400.0)))
        val original = Map3d(arrayOf(0.0, 400.0), arrayOf(0.0), arrayOf(arrayOf(350.0, 500.0)))
        val sweep = FixedDutySweep.State(10, 50, false, listOf(0, 10), mapOf(0 to 0, 10 to 1), 15, 20, 20)
        val request = listOf(BoostTracking.Row(3000.0, 200.0, null, 1000.0))
        val change = assertNotNull(
            OverboostCut.forRun(20, measured, arrayOf(intArrayOf(3, 3)), request, sweep, original) { it }
        )
        // Boost rises 50 hPa per 10% duty, so 450 actual - 200 requested + 150 margin = 400 hPa.
        assertEquals(listOf(400.0, 500.0), change.table.zAxis.single().toList())
        assertEquals(350.0, change.beforeHpa)
        assertEquals(400.0, change.afterHpa)
        val repeat = assertNotNull(
            OverboostCut.forRun(10, measured, arrayOf(intArrayOf(3, 3)), request, sweep, original, change.table) { it }
        )
        assertEquals(listOf(350.0, 500.0), repeat.table.zAxis.single().toList())
        assertNull(OverboostCut.forRun(0, measured, arrayOf(intArrayOf(3, 3)), request, sweep, original) {
            error("A baseline run never needs a raised cut")
        })
    }

    @Test
    fun `OverboostCut hasPrediction is false when request is absent or every row has fewer than 3 samples`() {
        val measured = Map3d(arrayOf(0.0, 10.0), arrayOf(3000.0), arrayOf(arrayOf(350.0, 400.0)))
        val sweep = FixedDutySweep.State(10, 50, false, listOf(0, 10), mapOf(0 to 0, 10 to 1), 15, 20, 20)
        val request = listOf(BoostTracking.Row(3000.0, 200.0, null, 1000.0))
        val noRequest = listOf(BoostTracking.Row(3000.0, null, null, 1000.0))

        assertTrue(OverboostCut.hasPrediction(20, measured, arrayOf(intArrayOf(3, 3)), request, sweep))
        // Single logged duty (>=3 rows) still gives a flat prediction.
        assertTrue(OverboostCut.hasPrediction(20, measured, arrayOf(intArrayOf(3, 0)), request, sweep))
        assertEquals(mapOf(3000.0 to 350.0), OverboostCut.predictedByRpm(20, measured, arrayOf(intArrayOf(3, 0)), sweep))

        // No logged request -> no prediction.
        assertFalse(OverboostCut.hasPrediction(20, measured, arrayOf(intArrayOf(3, 3)), noRequest, sweep))
        assertFalse(OverboostCut.hasPrediction(20, measured, arrayOf(intArrayOf(3, 3)), emptyList(), sweep))

        // Fewer than 3 rows at every duty -> no prediction.
        assertFalse(OverboostCut.hasPrediction(20, measured, arrayOf(intArrayOf(2, 2)), request, sweep))

        // 0 % run never needs an overboost-cut prediction.
        assertFalse(OverboostCut.hasPrediction(0, measured, arrayOf(intArrayOf(3, 3)), request, sweep))
    }

    @Test
    fun `KFDLULS changes at or below base boost and keeps unmeasured RPM rows`() {
        val original = Map3d(
            arrayOf(1200.0, 1350.0, 1400.0),
            arrayOf(2000.0, 3000.0, 4000.0),
            Array(3) { arrayOf(450.0, 450.0, 450.0) }
        )
        val cut = assertNotNull(OverboostCut.fromBaseBoost(CutKind.OVER_REQUEST_BY_RPM_AND_REQUEST, original, mapOf(3000.0 to 1350.0)))
        assertEquals(
            listOf(listOf(450.0, 450.0, 450.0), listOf(850.0, 850.0, 350.0), listOf(450.0, 450.0, 450.0)),
            cut.zAxis.map { it.toList() }
        )
    }

    @Test
    fun `KFDPVDPU only uses ambient and rpm breakpoints the logs support`() {
        val original = Map3d(
            arrayOf(900.0, 950.0, 1000.0, 1050.0), arrayOf(2000.0, 3000.0),
            Array(2) { arrayOf(100.0, 200.0, 210.0, 220.0) }
        )
        val result = BaseBoostMap.propose(original, null, mapOf(3000.0 to 300.0), 985.0..985.0)
        val calculated = assertNotNull(result.map)
        assertEquals(listOf(100.0, 300.0, 300.0, 220.0), calculated.zAxis[1].toList())
        assertEquals(listOf(100.0, 200.0, 210.0, 220.0), calculated.zAxis[0].toList())
        val factor = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(1.05)))
        val refused = BaseBoostMap.propose(original, factor, mapOf(3000.0 to 300.0), 985.0..985.0)
        assertNull(refused.map)
        assertEquals("KLFKTAVV is not 1 in this file.", refused.refusal)
    }
}
