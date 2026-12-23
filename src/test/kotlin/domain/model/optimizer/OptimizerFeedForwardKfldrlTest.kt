package domain.model.optimizer

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OptimizerFeedForwardKfldrlTest {

    private fun dutyAxis() = arrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 95.0)
    private fun rpmAxis() = arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0)
    private fun pressureAxis() = arrayOf(1750.0, 2050.0, 2200.0, 2350.0, 2550.0, 2700.0, 2900.0, 3200.0)

    /** Uniform KFLDIMX (NefMoto topic 12352 repurposed feed-forward pre-control: identical across RPM). */
    private fun uniformKfldimx(): Map3d {
        val row = arrayOf(10.0, 36.2, 44.68, 54.31, 58.82, 67.85, 76.89, 90.51)
        return Map3d(pressureAxis(), rpmAxis(), Array(rpmAxis().size) { row.copyOf() })
    }

    /** Stock-style RPM-varying KFLDIMX (Bosch FR linearized PID). */
    private fun rpmVaryingKfldimx(): Map3d {
        val z = arrayOf(
            arrayOf(0.0, 5.0, 15.0, 25.0, 40.0, 60.0, 80.0, 95.0),
            arrayOf(0.0, 0.0, 5.0, 14.0, 31.0, 47.0, 63.5, 78.0),
            arrayOf(0.0, 0.0, 0.0, 15.5, 31.0, 46.5, 62.8, 75.0),
            arrayOf(0.0, 0.0, 5.5, 22.5, 39.0, 56.0, 73.0, 85.0),
            arrayOf(0.0, 5.8, 12.4, 32.0, 52.0, 72.0, 88.0, 92.0)
        )
        return Map3d(pressureAxis(), rpmAxis(), z)
    }

    private fun zeroKfldrl(): Map3d =
        Map3d(dutyAxis(), rpmAxis(), Array(rpmAxis().size) { Array(dutyAxis().size) { 0.0 } })

    private fun baselineKfldrl(): Map3d =
        Map3d(dutyAxis(), rpmAxis(), Array(rpmAxis().size) { Array(dutyAxis().size) { c -> if (c == 0) 0.0 else dutyAxis()[c] } })

    private fun buildLogMap(entries: List<OptimizerCalculator.WotLogEntry>): Map<Me7LogFileContract.Header, List<Double>> =
        mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to entries.map { it.rpm },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to entries.map { it.requestedLoad },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to entries.map { it.actualLoad },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to entries.map { it.requestedMap },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to entries.map { it.actualMap },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to entries.map { it.barometricPressure },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to entries.map { it.wgdc },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to entries.map { it.throttleAngle },
            Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER to entries.map { it.relativeRequestedMbar }
        )

    @Test
    fun `detectBoostControlMode identifies uniform KFLDIMX as Feed-Forward and RPM-varying as Bosch PID`() {
        assertEquals(
            OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL,
            OptimizerCalculator.detectBoostControlMode(uniformKfldimx(), baselineKfldrl())
        )
        assertEquals(
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
            OptimizerCalculator.detectBoostControlMode(rpmVaryingKfldimx(), baselineKfldrl())
        )
        // All-zero KFLDIMX is not a valid boost->duty coordinate map
        val flatZero = Map3d(pressureAxis(), rpmAxis(), Array(rpmAxis().size) { Array(pressureAxis().size) { 0.0 } })
        assertEquals(
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
            OptimizerCalculator.detectBoostControlMode(flatZero, baselineKfldrl())
        )
        assertEquals(
            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID,
            OptimizerCalculator.detectBoostControlMode(null, baselineKfldrl())
        )
    }

    @Test
    fun `auto mode on uniform KFLDIMX tunes KFLDRL via KFLDIMX mapping and preserves KFLDIMX`() {
        // At 5000 RPM (row 3), plsolr_w = 2350 hPa -> KFLDIMX = 54.31% -> KFLDRL duty col 50% (index 5), NOT raw PSI (~34 PSI -> col 30%)!
        val entries = List(15) {
            OptimizerCalculator.WotLogEntry(
                rpm = 5000.0,
                requestedLoad = 260.0,
                actualLoad = 258.0,
                requestedMap = 3350.0,
                actualMap = 3345.0,
                barometricPressure = 1000.0,
                wgdc = 42.5,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2350.0
            )
        }

        val result = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = baselineKfldrl(),
            kfldimxMap = uniformKfldimx(),
            kfpbrkMap = null
        )

        assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, result.detectedBoostControlMode)
        assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, result.boostControlMode)
        assertNull(result.kfldrlRefusal, "Feed-Forward mode must not refuse KFLDRL")
        assertNotNull(result.suggestedMaps.kfldrl, "Feed-Forward mode must suggest KFLDRL")
        assertNull(result.suggestedMaps.kfldimx, "Feed-Forward mode must keep uniform KFLDIMX intact")
        assertEquals(OptimizerCalculator.KFLDIMX_FEED_FORWARD_NOTE, result.kfldimxNote)

        val suggestedZ = result.suggestedKfldrl!!.zAxis
        // Row 3 (5000 RPM), col 5 (50% ldtvr_w) receives the observed 42.5% steady-state WGDC
        assertEquals(42.5, suggestedZ[3][5], 0.05)
        // Column 3 (30% ldtvr_w — where raw 34 PSI used to land wrongly!) must remain untouched at 30.0%
        assertEquals(30.0, suggestedZ[3][3], 1e-6)
        assertEquals(0, result.suggestedMaps.kfldrl!!.sampleCounts[3][3])
        assertEquals(15, result.suggestedMaps.kfldrl!!.sampleCounts[3][5])
    }

    /**
     * The turbo held its requested boost of 2550 hPa at 4000 rpm with 42 % duty. KFLDIMX turns that request into 58.82 %, the 60 %
     * column. The table had 60 % there and 50 % at 50 %: with only the 60 % column lowered, the duty would go from 50 to
     * 42 % as the controller asks for more. No log reached the 50 % column; it follows. 40 % is below 42 % and stays.
     */
    @Test
    fun `a cell the logs lower takes the unmeasured cells to its left along, so the duty never falls as more is asked for`() {
        val entries = List(20) {
            OptimizerCalculator.WotLogEntry(
                rpm = 4000.0, requestedLoad = 180.0, actualLoad = 180.0, requestedMap = 3550.0, actualMap = 3550.0,
                barometricPressure = 1000.0, wgdc = 42.0, throttleAngle = 95.0, loggedRelativeRequest = 2550.0
            )
        }
        val row = OptimizerCalculator.suggestKfldrlFeedForwardDelta(entries, baselineKfldrl(), uniformKfldimx()).suggested.zAxis[2].toList()
        assertEquals(listOf(0.0, 10.0, 20.0, 30.0, 40.0, 42.0, 42.0, 70.0, 80.0, 95.0), row)
    }

    @Test
    fun `zeroed KFLDRL with boost shortfall steps WGDC up safely without wiping uniform KFLDIMX to zero`() {
        // Mirrors R323: KFLDRL all zeros, uniform KFLDIMX, 0% WGDC logged, ~350 mbar shortfall at 5000 RPM
        val entries = List(15) {
            OptimizerCalculator.WotLogEntry(
                rpm = 5000.0,
                requestedLoad = 320.0,
                actualLoad = 310.0,
                requestedMap = 3950.0,
                actualMap = 3600.0,
                barometricPressure = 1000.0,
                wgdc = 0.0,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2950.0 // KFLDIMX(2950) ~= 79.2% -> col 8 (80%)
            )
        }

        val result = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = zeroKfldrl(),
            kfldimxMap = uniformKfldimx(),
            kfpbrkMap = null
        )

        assertNull(result.kfldrlRefusal)
        assertNotNull(result.suggestedKfldrl)
        assertNull(result.suggestedKfldimx, "Must NOT overwrite KFLDIMX with 0%")
        // 350 mbar * 0.04 %/mbar = +14.0% safe incremental step at (5000 RPM, col 80%)
        assertEquals(14.0, result.suggestedKfldrl!!.zAxis[3][8], 0.1)
        // Rightward monotonicity propagates 14.0% to col 9 (95%)
        assertEquals(14.0, result.suggestedKfldrl!!.zAxis[3][9], 0.1)
        // Column 0 stays anchored at 0%
        assertEquals(0.0, result.suggestedKfldrl!!.zAxis[3][0], 1e-6)
    }

    @Test
    fun `bosch PID mode guards against wiping KFLDIMX to zero when WGDC stayed at zero`() {
        val entries = List(15) {
            OptimizerCalculator.WotLogEntry(
                rpm = 5000.0,
                requestedLoad = 300.0,
                actualLoad = 300.0,
                requestedMap = 3600.0,
                actualMap = 3600.0,
                barometricPressure = 1000.0,
                wgdc = 0.0,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2600.0
            )
        }

        val result = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = zeroKfldrl(),
            kfldimxMap = rpmVaryingKfldimx(),
            kfpbrkMap = null,
            boostControlMode = OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
        )

        assertEquals(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID, result.boostControlMode)
        assertNull(result.suggestedKfldimx, "0% WGDC must not zero out KFLDIMX")
        assertEquals(OptimizerCalculator.KFLDIMX_ZERO_WGDC_NOTE, result.kfldimxNote)
    }

    @Test
    fun `explicit Feed-Forward override enables KFLDRL optimization even on RPM-varying KFLDIMX`() {
        // At 4000 RPM (row 2), plsolr_w = 2700 hPa -> rpmVaryingKfldimx = 46.5% -> col 5 (50%)
        // Overboost by 200 mbar at 60% WGDC -> 60 - 200*0.04 = 52%
        val entries = List(12) {
            OptimizerCalculator.WotLogEntry(
                rpm = 4000.0,
                requestedLoad = 220.0,
                actualLoad = 235.0,
                requestedMap = 3700.0,
                actualMap = 3900.0,
                barometricPressure = 1000.0,
                wgdc = 60.0,
                throttleAngle = 100.0,
                loggedRelativeRequest = 2700.0
            )
        }

        val autoRes = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = baselineKfldrl(),
            kfldimxMap = rpmVaryingKfldimx(),
            kfpbrkMap = null,
            boostControlMode = OptimizerCalculator.BoostControlMode.AUTO
        )
        assertEquals(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID, autoRes.boostControlMode)
        assertNotNull(autoRes.kfldrlRefusal)

        val ffRes = OptimizerCalculator.analyze(
            values = buildLogMap(entries),
            kfldrlMap = baselineKfldrl(),
            kfldimxMap = rpmVaryingKfldimx(),
            kfpbrkMap = null,
            boostControlMode = OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
        )
        assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, ffRes.boostControlMode)
        assertNull(ffRes.kfldrlRefusal)
        assertNotNull(ffRes.suggestedKfldrl)
        assertEquals(52.0, ffRes.suggestedKfldrl!!.zAxis[2][5], 0.1)
        assertTrue(ffRes.suggestedMaps.kfldrl!!.cellsModified >= 1)
    }
}
