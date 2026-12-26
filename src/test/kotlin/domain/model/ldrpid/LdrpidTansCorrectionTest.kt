package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LdrpidTansCorrectionTest {

    private fun log(tans: List<Double>?, throttle: List<Double>, boost: List<Double>): Map<Header, List<Double>> =
        buildMap {
            put(Header.THROTTLE_PLATE_ANGLE_HEADER, throttle)
            put(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, boost)
            put(Header.BAROMETRIC_PRESSURE_HEADER, List(boost.size) { 1000.0 })
            if (tans != null) put(Header.INTAKE_TEMPERATURE_HEADER, tans)
        }

    private fun LdrpidTansCorrection.Result.boost() = values.getValue(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)

    @Test
    fun `boost over ambient of cold air is brought down and of hot air up`() {
        val result = LdrpidTansCorrection.apply(
            log(tans = listOf(0.0, 20.0, 40.0), throttle = List(3) { 90.0 }, boost = List(3) { 2000.0 })
        )

        assertTrue(result.correctedTo20C)
        assertEquals(1000.0 + 1000.0 / sqrt(293.15 / 273.15), result.boost()[0], 1e-9)
        assertEquals(2000.0, result.boost()[1], 1e-9)
        assertEquals(1000.0 + 1000.0 / sqrt(293.15 / 313.15), result.boost()[2], 1e-9)
    }

    @Test
    fun `a log without tans is pooled as recorded`() {
        val values = log(tans = null, throttle = listOf(90.0), boost = listOf(2000.0))

        val result = LdrpidTansCorrection.apply(values)

        assertFalse(result.correctedTo20C)
        assertEquals(0, result.rowsWithoutTans)
        assertEquals(values, result.values)
    }

    @Test
    fun `once one row has tans the full-throttle rows without it are left out and counted`() {
        val result = LdrpidTansCorrection.apply(
            log(
                tans = listOf(20.0, Double.NaN, Double.NaN),
                throttle = listOf(90.0, 90.0, 30.0),
                boost = listOf(2000.0, 2100.0, 1100.0)
            )
        )

        // The part-throttle row is read by no table, so it is not one of the rows the page reports.
        assertEquals(1, result.rowsWithoutTans)
        val throttle = result.values.getValue(Header.THROTTLE_PLATE_ANGLE_HEADER)
        assertEquals(90.0, throttle[0])
        assertTrue(throttle[1].isNaN())
    }
}
