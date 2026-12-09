package domain.model.kfvpdksd

import data.contract.Me7LogFileContract.Header
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KfvpdksdRatioBrokenRowTest {

    /** #162: the ratio is pvdks / pus, so a WOT row with a pus_w of 0 (a broken log row) has no ratio. */
    @Test
    fun `a WOT row with a pus_w of 0 does not reach the achieved ratio`() {
        val log = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 1.0, 2.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(100.0, 100.0, 100.0),
            Header.RPM_COLUMN_HEADER to listOf(3000.0, 3000.0, 3000.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(0.0, 1000.0, 1000.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(2000.0, 1500.0, 1800.0),
        )
        val ratio = Kfvpdksd.parseRatio(log, arrayOf(2000.0, 3000.0, 4000.0))
        assertTrue(ratio.all { it.isFinite() }, "no Infinity or NaN: ${ratio.toList()}")
        // Two usable samples at 3000 rpm, 1.5 and 1.8; the largest max(1, floor(5 %)) = 1 of them is 1.8.
        assertEquals(1.8, ratio[1], 1e-9)
    }
}
