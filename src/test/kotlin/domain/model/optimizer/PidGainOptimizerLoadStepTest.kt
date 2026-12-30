package domain.model.optimizer

import data.model.EcuPlatform
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PidGainOptimizerLoadStepTest {

    private val rpmAxis = arrayOf(2500.0, 3500.0, 4500.0, 5500.0)
    private val q1Map = Map3d(rpmAxis, arrayOf(0.0), arrayOf(arrayOf(4.0, 4.0, 4.0, 4.0)))
    private val kfldrl = Map3d(
        arrayOf(0.0, 50.0, 100.0),
        rpmAxis,
        Array(rpmAxis.size) { arrayOf(0.0, 50.0, 100.0) }
    )
    private val kfldimx = Map3d(
        arrayOf(200.0, 600.0, 1000.0),
        rpmAxis,
        Array(rpmAxis.size) { arrayOf(40.0, 70.0, 95.0) }
    )

    private fun entry(
        time: Double,
        rpm: Double,
        reqMap: Double,
        actMap: Double,
        wgdc: Double = 55.0,
    ) = OptimizerCalculator.WotLogEntry(
        rpm = rpm,
        requestedLoad = 160.0,
        actualLoad = 155.0,
        requestedMap = reqMap,
        actualMap = actMap,
        barometricPressure = 1000.0,
        wgdc = wgdc,
        throttleAngle = 98.0,
        timestampSec = time,
    )

    @Test
    fun `detects load step when pull starts on target and boost lags a rising request`() {
        // Row 0 on target (lde = 20 <= 30), rows 1-4 request climbs 200 hPa/row while boost lags 160-240 hPa
        // inside the 3500 rpm bin (>= minSamplesPerCell = 3), rows 5-9 settle with post-step overshoot so 1-D LDRQ1DY moves.
        val pull = listOf(
            entry(0.00, 2900.0, 1200.0, 1180.0),
            entry(0.05, 3200.0, 1400.0, 1240.0),
            entry(0.10, 3350.0, 1600.0, 1400.0),
            entry(0.15, 3500.0, 1800.0, 1560.0),
            entry(0.20, 3650.0, 2000.0, 1780.0),
            entry(0.25, 3800.0, 2000.0, 2120.0),
            entry(0.30, 3950.0, 2000.0, 2140.0),
            entry(0.35, 4100.0, 2000.0, 2060.0),
            entry(0.40, 4300.0, 2000.0, 2005.0),
            entry(0.45, 4500.0, 2000.0, 2000.0),
        )
        val result = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = null,
                kfldrq1 = q1Map,
                kfldrq2 = null,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                platform = EcuPlatform.ME7,
                toleranceMbar = 30.0,
            )
        )

        assertEquals(1, result.loadStepCount, "rising request after on-target row 0 must count as a load step")
        val suggested = assertNotNull(result.suggestedKfldrq1)
        assertTrue(
            suggested.zAxis[0].indices.any { suggested.zAxis[0][it] != q1Map.zAxis[0][it] },
            "detected load step must drive 1-D LDRQ1DY optimization: ${suggested.zAxis[0].toList()}"
        )
    }

    @Test
    fun `ignores boost sag when request stays flat after on-target row 0`() {
        val pull = listOf(
            entry(0.00, 2500.0, 1800.0, 1785.0),
            entry(0.05, 2800.0, 1800.0, 1600.0),
            entry(0.10, 3100.0, 1800.0, 1580.0),
            entry(0.15, 3400.0, 1800.0, 1610.0),
            entry(0.20, 3700.0, 1800.0, 1795.0),
            entry(0.25, 4000.0, 1800.0, 1800.0),
        )
        val result = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = null,
                kfldrq1 = q1Map,
                kfldrq2 = null,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                platform = EcuPlatform.ME7,
                toleranceMbar = 30.0,
            )
        )

        assertEquals(0, result.loadStepCount, "flat request sag must not be counted as a load step")
    }

    @Test
    fun `ignores boost shortfall when request is falling after on-target row 0`() {
        val pull = listOf(
            entry(0.00, 2500.0, 2000.0, 1985.0),
            entry(0.05, 2800.0, 1900.0, 1700.0),
            entry(0.10, 3100.0, 1800.0, 1600.0),
            entry(0.15, 3400.0, 1700.0, 1520.0),
            entry(0.20, 3700.0, 1700.0, 1695.0),
            entry(0.25, 4000.0, 1700.0, 1700.0),
        )
        val result = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = null,
                kfldrq1 = q1Map,
                kfldrq2 = null,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                platform = EcuPlatform.ME7,
                toleranceMbar = 30.0,
            )
        )

        assertEquals(0, result.loadStepCount, "falling request must not be counted as a load step")
    }

    @Test
    fun `ignores late sag after request already turned down earlier in the pull`() {
        // Row 0->1 request rises on target, row 2 request turns down, row 3 request rises again and sags.
        // Because request fell before firstError, this late sag must not feed 1-D I gain.
        val pull = listOf(
            entry(0.00, 2500.0, 1500.0, 1490.0),
            entry(0.05, 2800.0, 1700.0, 1685.0),
            entry(0.10, 3100.0, 1600.0, 1590.0),
            entry(0.15, 3400.0, 1800.0, 1600.0),
            entry(0.20, 3700.0, 1900.0, 1690.0),
            entry(0.25, 4000.0, 1900.0, 1895.0),
            entry(0.30, 4300.0, 1900.0, 1900.0),
        )
        val result = assertNotNull(
            PidGainOptimizer.optimize(
                pulls = listOf(pull),
                kfldrq0 = null,
                kfldrq1 = q1Map,
                kfldrq2 = null,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                platform = EcuPlatform.ME7,
                toleranceMbar = 30.0,
            )
        )

        assertEquals(0, result.loadStepCount, "late sag after request turned down must not count as a load step")
    }
}
