package domain.model.simulator.plant

import data.model.EcuPlatform
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** End-to-end replay over logged RPM and switching fnwue against real 8D0907551M-0002.bin KFZW and KFZW2 bytes. */
class SimulatorSwitchedCamReplayTest {

    @Test
    fun `replayPullOverLoggedRpm blends real 551M KFZW and KFZW2 over switching fnwue and improves error vs KFZW alone`() {
        val withKfzw2 = Stock551m.snapshot
        val withoutDefs = Stock551m.definitions.filterNot { it.tableName.trim().equals("KFZW2", ignoreCase = true) }
        val withoutKfzw2 = EcuCalibrationSnapshot.fromBin(Stock551m.bin, withoutDefs, EcuPlatform.ME7, label = "no KFZW2")

        // Steady 120.75 % load (exact column 8 of 0x100FF: 161 * 0.75 = 120.75 %) and 39.75 C IAT (column 6 of KFZWWLNM = 0.0 deg).
        // Raw signed bytes in 8D0907551M-0002.bin * 0.75 deg at load 120.75 %:
        //   2000 rpm: KFZW = 10 * 0.75 = 7.50,  KFZW2 = 11 * 0.75 = 8.25  -> fnwue 0.0 => 7.50
        //   2520 rpm: KFZW = 12 * 0.75 = 9.00,  KFZW2 = 16 * 0.75 = 12.00 -> fnwue 0.0 => 9.00
        //   3000 rpm: KFZW = 13 * 0.75 = 9.75,  KFZW2 = 17 * 0.75 = 12.75 -> fnwue 0.5 => 11.25
        //   4000 rpm: KFZW = 16 * 0.75 = 12.00, KFZW2 = 17 * 0.75 = 12.75 -> fnwue 1.0 => 12.75
        //   5000 rpm: KFZW = 15 * 0.75 = 11.25, KFZW2 = 17 * 0.75 = 12.75 -> fnwue 1.0 => 12.75
        val trajectory = listOf(
            Triple(2000.0, 0.0, 7.50),
            Triple(2520.0, 0.0, 9.00),
            Triple(3000.0, 0.5, 11.25),
            Triple(4000.0, 1.0, 12.75),
            Triple(5000.0, 1.0, 12.75)
        )
        val trainSamples = (0 until 60).map { i ->
            val rpm = 2000.0 + i * 60.0
            EngineLogSample(
                timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, pedalPct = 100.0,
                baroMbar = 1013.0, iatC = 39.75, coolantC = 90.0,
                requestedLoadPct = 120.75, actualLoadPct = 120.75,
                requestedMapMbar = 1650.0, actualMapMbar = 1650.0,
                wgdcPct = 40.0, gear = 3, camFactor = 0.0, sourceFile = "fit.csv"
            )
        }
        val plant = EnginePlantCalibrator.calibrate(trainSamples, withKfzw2)

        val replaySamples = trajectory.mapIndexed { idx, (rpm, fnwue, expectedDeg) ->
            EngineLogSample(
                timeSec = idx * 0.005, rpm = rpm, throttlePct = 100.0, pedalPct = 100.0,
                baroMbar = 1013.0, iatC = 39.75, coolantC = 90.0,
                requestedLoadPct = 120.75, actualLoadPct = 120.75,
                requestedMapMbar = 1650.0, actualMapMbar = 1650.0,
                wgdcPct = 40.0, timingDeg = expectedDeg, gear = 3,
                camFactor = fnwue, sourceFile = "switch_pull.csv"
            )
        }
        val loggedPull = LoggedWotPull(
            samples = replaySamples, gear = 3,
            startRpm = 2000.0, peakRpm = 5000.0, durationSec = 0.02, sourceFile = "switch_pull.csv"
        )

        val simWith = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(plant, withKfzw2, loggedPull, withKfzw2).steps
        val simWithout = ClosedLoopEngineSimulator.replayPullOverLoggedRpm(plant, withoutKfzw2, loggedPull, withoutKfzw2).steps

        val maeWith = trajectory.indices.map { i -> abs(simWith[i].timingDeg - trajectory[i].third) }.average()
        val maeWithout = trajectory.indices.map { i -> abs(simWithout[i].timingDeg - trajectory[i].third) }.average()

        for (i in trajectory.indices) {
            assertEquals(trajectory[i].third, simWith[i].timingDeg, 0.25, "step $i at ${trajectory[i].first} rpm")
        }
        assertTrue(
            maeWith + 0.5 < maeWithout,
            "expected replay MAE with KFZW2 ($maeWith) to beat without KFZW2 ($maeWithout)"
        )
    }
}
