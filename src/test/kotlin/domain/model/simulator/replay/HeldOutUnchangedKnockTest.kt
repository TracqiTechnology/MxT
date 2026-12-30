package domain.model.simulator.replay

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PlantBacktestValidator
import domain.model.simulator.plant.RevisionPulls
import domain.model.simulator.plant.TestTurbo
import org.junit.jupiter.api.Test
import kotlin.math.sqrt
import kotlin.test.assertEquals

class HeldOutUnchangedKnockTest {

    private val car = TestTurbo()
    private val rpms = arrayOf(2000.0, 4000.0, 6000.0)
    private fun flat(second: Array<Double>, value: Double) = Map3d(second, rpms, Array(second.size) { arrayOf(value, value, value) })

    private val calibration = EcuCalibrationSnapshot(
        label = "I only", platform = EcuPlatform.ME7, displacementLiters = 2.7, cylinders = 6,
        ldrxn = Map3d(rpms, arrayOf(0.0), arrayOf(arrayOf(400.0, 400.0, 400.0))),
        kfldhbn = flat(arrayOf(0.0, 80.0), 2.0),
        kfldimx = flat(arrayOf(0.0, 2000.0), 90.0),
        kfldrq0 = flat(arrayOf(0.0, 500.0), 0.0),
        kfldrq1 = flat(arrayOf(0.0, 500.0), 2.0),
        kfldrq2 = flat(arrayOf(0.0, 500.0), 0.0)
    )

    @Test
    fun `held-out unchanged knock error compares against per-band two-middle median of the revision before`() {
        fun knockPull(band4000Peak: Double, band4500Peak: Double, includeBand5500: Boolean = false): LoggedWotPull {
            val base = car.pull(50.0).samples.take(10)
            // Keep seed row at k=0 (3400 rpm, excluded), then 3 rows in 4000 rpm band, 3 in 4500 rpm band,
            // plus optional 3 rows at 5500 rpm (>500 rpm past 4500 band so out of interpolation reach).
            val bandRpms = buildList {
                add(3400.0)
                addAll(listOf(3850.0, 4000.0, 4150.0))
                addAll(listOf(4350.0, 4500.0, 4650.0))
                if (includeBand5500) addAll(listOf(5400.0, 5500.0, 5600.0))
            }
            val rows = bandRpms.mapIndexed { idx, rpm ->
                val s = base[idx % base.size]
                val kr = when {
                    rpm < 3750.0 -> 9.0
                    rpm < 4250.0 -> if (rpm == 4000.0) band4000Peak else 0.0
                    rpm < 4750.0 -> if (rpm == 4500.0) band4500Peak else 0.0
                    else -> 8.0
                }
                s.copy(
                    timeSec = idx * 0.1,
                    rpm = rpm,
                    throttlePct = 100.0,
                    maxKnockRetardDeg = kr,
                    meanKnockRetardDeg = kr,
                    knockLogged = true
                )
            }
            return LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, rows.last().timeSec, "p")
        }

        // Before revision has 4 pulls -> two-middle medians are (1+3)/2 = 2.0 deg at 4000 rpm and (2+4)/2 = 3.0 deg at 4500 rpm.
        val beforePulls = listOf(
            knockPull(0.0, 0.0),
            knockPull(1.0, 2.0),
            knockPull(3.0, 4.0),
            knockPull(10.0, 10.0)
        )
        // Held-out pull has 3.0 deg peak at 4000 rpm (error 1.0 deg on 3 rows), 5.0 deg peak at 4500 rpm (error 2.0 deg on 3 rows),
        // and 8.0 deg at 5500 rpm (>500 rpm past 4500 rpm so excluded rather than extrapolated).
        // Exact RMSE = sqrt((3 * 1^2 + 3 * 2^2) / 6) = sqrt(2.5).
        val heldOutPull = knockPull(3.0, 5.0, includeBand5500 = true)
        val result = PlantBacktestValidator.heldOut(
            listOf(RevisionPulls(2, listOf(heldOutPull)), RevisionPulls(1, beforePulls)),
            1
        ) { calibration }.single()

        assertEquals(sqrt(2.5), result.unchangedKnockRetardError, 1e-9)
    }
}
