package domain.model.pedal

import data.parser.me7log.PedalSensorLogReader
import domain.math.map.Map3d
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A hand-built 16 x 12 pedal map whose every column asks for the pedal position itself, so each number is by hand. */
class PedalShapeTest {
    private val pedal = arrayOf(0.0, 5.0, 10.0, 15.0, 20.0, 25.0, 30.0, 35.0, 40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 95.0, 100.0)
    private val rpm = arrayOf(500.0, 650.0, 800.0, 1000.0, 1250.0, 1500.0, 1750.0, 2100.0, 2500.0, 3500.0, 4500.0, 6000.0)
    private val file = Map3d(rpm, pedal, Array(pedal.size) { p -> Array(rpm.size) { pedal[p] } })
    private val need: (Double) -> Double? = { 40.0 }
    private val asIs: (Double, Double) -> Double? = { _, _ -> null }

    private fun column(map: Map3d, c: Int) = DoubleArray(pedal.size) { map.zAxis[it][c] }

    @Test
    fun `boost from lowered at one speed puts the line there and keeps both ends and every other column`() {
        val at3500 = rpm.indexOf(3500.0)
        val shaped = shapePedalMap(file, need, { speed, _ -> if (speed == 3500.0) 20.0 else null }, response = 0.0)
        val moved = column(shaped, at3500)
        assertEquals(20.0, PedalShape.crossing(pedal.toDoubleArray(), moved, 40.0))
        assertEquals(0.0, moved.first())
        assertEquals(100.0, moved.last())
        // Below the line the curve is read at twice the pedal: at 10 % what it held at 20 %.
        assertEquals(20.0, moved[2], 1e-9)
        for (p in 1..3) assertTrue(moved[p] > pedal[p], "cell $p is not higher")
        // Above it the rest of the curve, 40 to 100 %, is read over 20 to 100 %: at 40 % what it held at 55 %.
        assertEquals(55.0, moved[pedal.indexOf(40.0)], 1e-9)
        for (c in rpm.indices) if (c != at3500) assertContentEquals(column(file, c), column(shaped, c))
    }

    @Test
    fun `columns below 1250 rpm never move`() {
        val shaped = shapePedalMap(file, need, { _, _ -> 20.0 }, response = 50.0)
        for (c in rpm.indices) {
            if (rpm[c] < 1250.0) assertContentEquals(column(file, c), column(shaped, c), "column ${rpm[c]}")
            else assertTrue(column(shaped, c)[2] > 10.0, "column ${rpm[c]}")
        }
    }

    @Test
    fun `response brings torque below the line in earlier above 0 and later under it, and 0 is the file`() {
        val c = rpm.indexOf(2500.0)
        val early = column(shapePedalMap(file, need, asIs, response = 50.0), c)
        val late = column(shapePedalMap(file, need, asIs, response = -50.0), c)
        // The exponents are 2^-0.5 and 2^0.5: at a quarter of the line, 40 x 0.25^0.70711 and 40 x 0.25^1.41421.
        assertEquals(15.0086, early[2], 1e-3)
        assertEquals(5.6314, late[2], 1e-3)
        for (curve in listOf(early, late)) {
            assertEquals(0.0, curve.first())
            assertEquals(40.0, curve[pedal.indexOf(40.0)], 1e-9)
            assertEquals(70.0, curve[pedal.indexOf(70.0)], 1e-9)
            assertEquals(100.0, curve.last())
        }
        val rest = shapePedalMap(file, need, asIs, response = 0.0)
        for (r in pedal.indices) assertContentEquals(file.zAxis[r], rest.zAxis[r])
    }

    @Test
    fun `a speed that never asks for boost bends its whole curve`() {
        val c = rpm.indexOf(2500.0)
        val bent = column(shapePedalMap(file, { null }, asIs, response = 100.0), c)
        // Power a half over the whole pedal: 100 x sqrt(0.1).
        assertEquals(31.6228, bent[2], 1e-3)
        assertEquals(100.0, bent.last())
    }

    @Test
    fun `full pedal stretches only what is above the line`() {
        val c = rpm.indexOf(2500.0)
        val raised = column(shapePedalMap(file, need, asIs, response = 0.0, fullPedal = 130.0), c)
        assertEquals(130.0, raised.last(), 1e-9)
        // 70 is half-way from the line's 40 to the old top of 100, so half-way from 40 to 130.
        assertEquals(85.0, raised[pedal.indexOf(70.0)], 1e-9)
        for (p in 0..pedal.indexOf(40.0)) assertEquals(pedal[p], raised[p])
        val never = column(shapePedalMap(file, { null }, asIs, response = 0.0, fullPedal = 130.0), c)
        assertEquals(100.0, never.last())
        assertNull(PedalShape.crossing(pedal.toDoubleArray(), never, null))
    }

    @Test
    fun `the reverse map is compared by interpolation on its own 8 engine speeds, only where the pedal map was lowered`() {
        val reverseRpm = arrayOf(500.0, 900.0, 1400.0, 2000.0, 3000.0, 4000.0, 5000.0, 6000.0)
        val reversePedal = arrayOf(0.0, 10.0, 25.0, 45.0, 75.0)
        // Two below the pedal position everywhere.
        val reverse = Map3d(reverseRpm, reversePedal, Array(5) { p -> Array(8) { (reversePedal[p] - 2.0).coerceAtLeast(0.0) } })
        val held = PedalGrid(file)
        // At rest nothing counts, though at 0 % both are 0.
        assertEquals(0, Me7PedalRules.notBelow(held, held, PedalGrid(reverse)))
        // The columns at 3500 and 4500 rpm lowered by 5: interpolated, 4000 rpm stands between them.
        val lowered = PedalGrid(
            Map3d(rpm, pedal, Array(pedal.size) { p -> Array(rpm.size) { c -> if (rpm[c] in 3500.0..4500.0) (pedal[p] - 5.0).coerceAtLeast(0.0) else pedal[p] } })
        )
        // At 3000 rpm the pedal map is half-way between 2500 (unmoved) and 3500: 2.5 lower, so above 2 under at 10, 25, 45, 75.
        // At 4000 rpm it is 5 lower, at 5000 rpm (towards the unmoved 6000) still 3.3. Those three speeds count at those
        // four positions; 0 % stays 0 in both, and 6000 rpm did not move.
        assertEquals(12, Me7PedalRules.notBelow(lowered, held, PedalGrid(reverse)))
    }

    @Test
    fun `KFMIZUFIL counts only where the pedal map was raised past the filter and its offset`() {
        val filter = Map3d(arrayOf(1000.0, 6000.0), arrayOf(0.0, 100.0), arrayOf(arrayOf(2.0, 2.0), arrayOf(102.0, 102.0)))
        val offset = Map3d(arrayOf(1000.0, 6000.0), arrayOf(0.0, 100.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val held = PedalGrid(file)
        assertEquals(0, Me7PedalRules.filterCaps(held, held, filter, offset))
        // Every cell of one column raised by 4: permitted is the pedal position + 3, so all 16 are over it.
        val raised = PedalGrid(held.replaced { r, p -> held.value(r, p) + if (r == 5) 4.0 else 0.0 })
        assertEquals(16, Me7PedalRules.filterCaps(raised, held, filter, offset))
        // Raised by 2 it is under it everywhere.
        val little = PedalGrid(held.replaced { r, p -> held.value(r, p) + if (r == 5) 2.0 else 0.0 })
        assertEquals(0, Me7PedalRules.filterCaps(little, held, filter, offset))
    }

    @Test
    fun `the sensor's scaling is the line through the public log's steady samples`() {
        val samples = PedalSensorLogReader.read(File("example/me7/logs/me7/log_typical_20200825_141742.csv"))
        // Two steady rows of that file: 1.4374 % at 0.878906 V (t = 1493.402) and 60.2517 % at 2.47558 V (t = 476.503).
        val slope = (2.47558 - 0.878906) / (60.2517 - 1.4374)
        val zero = 0.878906 - slope * 1.4374
        val fitted = checkNotNull(PedalSensorScaling.fit(listOf(samples)))
        assertEquals(zero, fitted.voltsAtZero, 0.05)
        assertEquals(zero + 100 * slope, fitted.voltsAtFull, 0.08)
    }

    @Test
    fun `a moving pedal, or one that did not travel, gives no scaling`() {
        val idle = List(400) { PedalSample(3.0, 0.9) }
        assertNull(PedalSensorScaling.fit(listOf(idle)))
        val moving = List(400) { PedalSample(2.0 + it % 90, 0.9 + (it % 90) * 0.027) }
        assertNull(PedalSensorScaling.fit(listOf(moving)))
        val shortTravel = List(60) { PedalSample(10.0, 1.1) } + List(60) { PedalSample(30.0, 1.64) }
        assertNull(PedalSensorScaling.fit(listOf(shortTravel)))
        val enough = List(60) { PedalSample(10.0, 1.1) } + List(60) { PedalSample(60.0, 2.45) }
        val scaling = checkNotNull(PedalSensorScaling.fit(listOf(enough)))
        assertEquals(0.83, scaling.voltsAtZero, 1e-9)
        assertEquals(3.53, scaling.voltsAtFull, 1e-9)
        assertEquals(50.0, scaling.pedalAt(2.18), 1e-9)
    }
}
