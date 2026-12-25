package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BoostTrackingTest {

    @Test
    fun `requested and logged boost are means over ambient of the full-throttle rows at each rpm`() {
        val values = mapOf(
            Header.RPM_COLUMN_HEADER to listOf(2000.0, 2100.0, 2000.0, 3000.0),
            Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(90.0, 90.0, 40.0, 90.0),
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1900.0, 1940.0, 1100.0, 2400.0),
            Header.REQUESTED_PRESSURE_HEADER to listOf(2000.0, 2000.0, 2000.0, 0.0),
            Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0, 1000.0)
        )

        val rows = BoostTracking.perRpm(values, arrayOf(2000.0, 3000.0))

        assertEquals(1000.0, rows[0].requested)
        assertEquals(920.0, rows[0].logged)
        assertEquals(-80.0, rows[0].error)
        // No request: nothing to track.
        assertNull(rows[1].requested)
        assertNull(rows[1].error)
    }
}
