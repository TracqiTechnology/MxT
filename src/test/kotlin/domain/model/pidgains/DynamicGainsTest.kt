package domain.model.pidgains

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DynamicGainsTest {

    @Test
    fun `emax and pGain match the hand check`() {
        val full = mapOf(2500.0 to 1100.0, 3500.0 to 1300.0, 4500.0 to 1350.0)
        val base = mapOf(2500.0 to 400.0, 3500.0 to 450.0, 4500.0 to 500.0)
        // mean full = 1250, mean base = 450, emax = 800, p = 10000 / 800 = 12.5
        val emax = assertNotNull(DynamicGains.emaxHpa(full, base))
        assertEquals(800.0, emax, 1e-9)
        assertEquals(12.5, assertNotNull(DynamicGains.pGain(emax)), 1e-9)
    }

    @Test
    fun `emax uses only rows that have both values`() {
        val full = mapOf(2000.0 to 5000.0, 3000.0 to 1200.0, 4000.0 to 1400.0)
        val base = mapOf(3000.0 to 400.0, 4000.0 to 600.0, 5000.0 to 100.0)
        // Only 3000 and 4000 overlap: full mean = 1300, base mean = 500, emax = 800
        assertEquals(800.0, assertNotNull(DynamicGains.emaxHpa(full, base)), 1e-9)
    }

    @Test
    fun `emax is null when no overlap or base is at or above request`() {
        assertNull(DynamicGains.emaxHpa(mapOf(3000.0 to 1000.0), mapOf(4000.0 to 500.0)))
        assertNull(DynamicGains.emaxHpa(mapOf(3000.0 to 500.0), mapOf(3000.0 to 500.0)))
        assertNull(DynamicGains.emaxHpa(mapOf(3000.0 to 400.0), mapOf(3000.0 to 500.0)))
        assertNull(DynamicGains.pGain(0.0))
        assertNull(DynamicGains.pGain(-100.0))
        assertNull(DynamicGains.pGain(Double.NaN))
    }

    @Test
    fun `lowered never raises a cell and preserves zero cells`() {
        val rpm = arrayOf(1000.0, 2000.0, 3000.0, 4000.0)
        val file = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.0, 8.0, 12.5, 18.0)))
        val lowered = DynamicGains.lowered(file, 12.5)
        assertEquals(listOf(0.0, 8.0, 12.5, 12.5), lowered.zAxis[0].toList())
    }

    @Test
    fun `dGainCap matches S4 4x8 axes by hand`() {
        // Real 8D0907551M KFLDRQ2 shape: 4 deviation breakpoints x 8 rpm rows.
        val lde = arrayOf(50.0, 100.0, 300.0, 600.0)
        val rpm = arrayOf(1500.0, 2000.0, 2499.0, 2500.0, 3000.0, 4000.0, 5000.0, 6000.0)
        // High file values except one cell below 0.6 * 10 = 6.0 (4.5 at 4000 rpm, 300 hPa)
        // and one cell at 0.0 (5000 rpm, 100 hPa).
        val z = Array(rpm.size) { r ->
            Array(lde.size) { c ->
                when {
                    r == 5 && c == 2 -> 4.5
                    r == 6 && c == 1 -> 0.0
                    else -> 9.0
                }
            }
        }
        val file = Map3d(lde, rpm, z)
        // With dynamic P = 10.0 %/100 hPa, max D = 0.6 * 10.0 = 6.0
        val capped = DynamicGains.dGainCap(file, pGainAtRpm = { _, _ -> 10.0 })

        val expected = listOf(
            listOf(0.0, 0.0, 0.0, 0.0), // 1500 rpm < 2500
            listOf(0.0, 0.0, 0.0, 0.0), // 2000 rpm < 2500
            listOf(0.0, 0.0, 0.0, 0.0), // 2499 rpm < 2500
            listOf(0.0, 6.0, 6.0, 0.0), // 2500 rpm: 50 < 100, 100..300 ok, 600 > 500
            listOf(0.0, 6.0, 6.0, 0.0), // 3000 rpm
            listOf(0.0, 6.0, 4.5, 0.0), // 4000 rpm: 4.5 stays 4.5 (never raise)
            listOf(0.0, 0.0, 6.0, 0.0), // 5000 rpm: 0.0 stays 0.0
            listOf(0.0, 6.0, 6.0, 0.0)  // 6000 rpm
        )
        assertEquals(expected, capped.zAxis.map { it.toList() })
    }

    @Test
    fun `dGainCap allows inclusive 100 and 500 hPa bounds and uses rpm-dependent P`() {
        val lde = arrayOf(99.9, 100.0, 500.0, 500.1)
        val rpm = arrayOf(3000.0, 4000.0)
        val file = Map3d(lde, rpm, Array(2) { Array(4) { 10.0 } })
        val capped = DynamicGains.dGainCap(file, pGainAtRpm = { r, _ -> if (r == 3000.0) 10.0 else 5.0 })
        assertEquals(
            listOf(
                listOf(0.0, 6.0, 6.0, 0.0),
                listOf(0.0, 3.0, 3.0, 0.0)
            ),
            capped.zAxis.map { it.toList() }
        )
    }

    @Test
    fun `interpolate1d interpolates linearly and clamps endpoints`() {
        val map = Map3d(arrayOf(2000.0, 4000.0, 6000.0), arrayOf(0.0), arrayOf(arrayOf(4.0, 10.0, 6.0)))
        assertEquals(4.0, DynamicGains.interpolate1d(map, 1000.0), 1e-9)
        assertEquals(7.0, DynamicGains.interpolate1d(map, 3000.0), 1e-9)
        assertEquals(6.0, DynamicGains.interpolate1d(map, 7000.0), 1e-9)
    }
}
