package domain.model.simulator.plant

import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import data.contract.Me7LogFileContract.Header
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An engine whose held boost is far from a line over duty, written out here: the wastegate settles boost on
 * [HELD] (mbar over ambient, at 20 °C) within a third of a second, at any speed.
 */
class WastegateCurveTest {

    private fun held(duty: Double): Double = interpolateGrid(DUTY, HELD, duty)

    /** A pull at one duty in air of [iat] °C, which makes boost by the square root of the temperature ratio. */
    private fun pull(duty: Double, iat: Double = 20.0): LoggedWotPull {
        val rows = mutableListOf<EngineLogSample>()
        var boost = 100.0
        var step = 0
        while (true) {
            val t = step * 0.001
            val rpm = 2200.0 + 450.0 * t
            if (rpm > 6600.0) break
            if (step % 50 == 0) {
                rows += EngineLogSample(
                    timeSec = t, rpm = rpm, throttlePct = 100.0, pedalPct = 100.0, baroMbar = 1000.0, iatC = iat, coolantC = 90.0,
                    requestedLoadPct = 200.0, actualLoadPct = (930.0 + boost) * 0.1, requestedMapMbar = 2600.0,
                    actualMapMbar = 1000.0 + boost, wgdcPct = duty, timingDeg = 12.0, gear = 3, sourceFile = "$duty-$iat.csv"
                )
            }
            val gate = held(duty) * sqrt(293.15 / (273.15 + iat))
            boost += min(700.0 * (rpm / 4000.0).pow(2), (gate - boost) / 0.35) * 0.001
            step++
        }
        return LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, rows.last().timeSec, "$duty-$iat.csv")
    }

    private val pulls by lazy { DUTY.map { pull(it) } }
    private val turbo by lazy { assertNotNull(TurboDynamics.fit(pulls)) }

    /** The same engine logged at four duties only. */
    private val fourDuties = listOf(20.0, 40.0, 60.0, 80.0)

    @Test
    fun `the wastegate holds the boost the logs measured at each duty, and no line does`() {
        for (duty in DUTY) assertEquals(held(duty), turbo.gateBoostMbar(5000.0, duty, 20.0), 15.0, "$duty %")
        val line = turbo.withoutCurve()
        assertTrue(DUTY.maxOf { abs(held(it) - line.gateBoostMbar(5000.0, it, 20.0)) } > 100.0)

        val row = turbo.wastegate.single { it.rpm == 5000.0 }
        assertEquals(0.0 to 95.0, row.lowestDutyPct to row.highestDutyPct)
        assertTrue(row.samples.all { it >= 3 })
        // Half way between two logged duties.
        assertEquals((held(50.0) + held(60.0)) / 2, turbo.gateBoostMbar(5000.0, 55.0, 20.0), 20.0)
    }

    @Test
    fun `outside the logged duties the line goes on from the curve's end without a step, and never down`() {
        val partly = assertNotNull(TurboDynamics.fit(fourDuties.map { pull(it) }))
        assertEquals(partly.gateBoostMbar(5000.0, 80.0), partly.gateBoostMbar(5000.0, 80.01), 1.0)
        assertEquals(partly.gateBoostMbar(5000.0, 20.0), partly.gateBoostMbar(5000.0, 19.99), 1.0)
        assertTrue(partly.gateBoostMbar(5000.0, 95.0) > partly.gateBoostMbar(5000.0, 80.0))
        for (rpm in 2000..7000 step 250) {
            val boosts = (0..100).map { partly.gateBoostMbar(rpm.toDouble(), it.toDouble()) }
            assertTrue(boosts.zipWithNext().all { (less, more) -> more >= less - 1e-9 }, "$rpm rpm: $boosts")
        }
    }

    /** A log taken in 45 °C air holds less at the same duty; replayed at 45 °C it gets that back. */
    @Test
    fun `a pull replayed at its own temperature gets back the boost it logged`() {
        val warm = fourDuties.map { pull(it, iat = 45.0) }
        val fitted = assertNotNull(TurboDynamics.fit(warm))
        for ((i, duty) in fourDuties.withIndex()) {
            val logged = warm[i].samples.first { it.rpm >= 5000.0 }.relativeBoostMbar
            assertEquals(logged, fitted.gateBoostMbar(5000.0, duty, 45.0), 15.0, "$duty %")
        }
        // The curve itself is at 20 °C.
        assertEquals(held(80.0), fitted.wastegate.single { it.rpm == 5000.0 }.at(80.0), 15.0)
    }

    /**
     * KFLDRL linearized from the engine's pulls turns the controller's demand into the duty that makes that share of the
     * boost range, which is what KFLDIMX's pre-control counts on. Passed straight through, the demand is taken for duty
     * and the controller has to take the difference back out. With the simulator's wastegate forced back to a line the
     * same KFLDRL reads as worse.
     */
    @Test
    fun `a linearized KFLDRL lowers the boost error on the measured curve, not on a line`() {
        val stock = Stock551m.snapshot
        val rpmAxis = arrayOf(3000.0, 4000.0, 5000.0, 6000.0)
        val dutyAxis = arrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 95.0)
        val passThrough = Map3d(dutyAxis, rpmAxis, Array(rpmAxis.size) { dutyAxis.copyOf() })
        val rows = pulls.flatMap { it.samples }
        val imx = assertNotNull(stock.kfldimx).let { if (EcuCalibrationSnapshot.isRpmOnXAxis(it)) Map3d.transpose(it) else it }
        val proposal = BoostControlProposal.propose(
            mapOf(
                Header.RPM_COLUMN_HEADER to rows.map { it.rpm },
                Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { it.throttlePct },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to rows.map { it.wgdcPct },
                Header.BAROMETRIC_PRESSURE_HEADER to rows.map { it.baroMbar },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { it.actualMapMbar },
                Header.INTAKE_TEMPERATURE_HEADER to rows.map { it.iatC }
            ),
            passThrough, imx, BoostControlProposal.Options(mode = BoostControlMode.BOSCH_LINEARIZED_PID)
        )
        assertTrue(proposal.proposesKfldrl)

        fun error(dynamics: TurboDynamics, kfldrl: Map3d, load: Double): Double {
            val plant = Stock551m.plant.copy(turbo = TurboPlantModel(dynamics, 1000.0, 20.0, Double.NaN, startBoostMbar = 100.0))
            val conditions = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
                .copy(iatC = 20.0, baroMbar = 1000.0, targetLoadOverridePct = load)
            val calibration = stock.copy(kfldrl = kfldrl, kfldimx = proposal.kfldimx)
            return ClosedLoopEngineSimulator.simulatePull(plant, calibration, conditions).metrics.meanAbsBoostErrorMbar
        }

        // Requests on the steep part of the curve, where a line over duty is furthest out.
        val loads = listOf(130.0, 145.0)
        fun gain(dynamics: TurboDynamics) = loads.map { error(dynamics, passThrough, it) - error(dynamics, proposal.kfldrl, it) }
        val measured = gain(turbo)
        val line = gain(turbo.withoutCurve())
        assertTrue(measured.all { it > 5.0 }, "on the measured curve linearizing takes $measured off the error, on a line $line")
        assertTrue(line.all { it <= 0.0 }, "on the measured curve linearizing takes $measured off the error, on a line $line")
    }

    /** 62 and 63 % are one column of Boost Control's table; the curve keeps the duty that was logged. */
    @Test
    fun `a duty between two of the table's steps is measured where it was`() {
        val rows = WastegateCurve.measure(listOf(pull(42.0), pull(63.0)))
        val row = rows.single { it.rpm == 5000.0 }
        assertEquals(42.0 to 63.0, row.lowestDutyPct to row.highestDutyPct)
        assertEquals(held(63.0), row.at(63.0), 15.0)
    }

    /** An engine logged mostly past 7000 rpm: the curve keeps to the speeds it has rows for, and those above say nothing. */
    @Test
    fun `speeds past the curve's last row leave the others as they are`() {
        val revved = fourDuties.map { duty ->
            pull(duty).let { p -> p.copy(samples = p.samples.map { it.copy(rpm = it.rpm + 2800.0) }) }
        }
        val rows = WastegateCurve.measure(revved)
        assertTrue(rows.isNotEmpty() && rows.all { it.rpm in 6000.0..7000.0 }, "${rows.map { it.rpm }}")
        assertEquals(held(80.0), rows.first { it.rpm == 7000.0 }.at(80.0), 15.0)
    }

    /** Spool that ends at 7050 rpm leaves held rows only past the curve's last speed, which belong to that row. */
    @Test
    fun `a turbo that spools up past 7000 rpm is measured on the last row`() {
        fun late(duty: Double, holds: Double) = (0..80).map { i ->
            val boost = 100.0 + (holds - 100.0) * min(i, 50) / 50.0
            EngineLogSample(
                timeSec = i * 0.05, rpm = 5800.0 + 25.0 * i, throttlePct = 100.0, pedalPct = 100.0, baroMbar = 1000.0, iatC = 20.0,
                actualMapMbar = 1000.0 + boost, wgdcPct = duty, gear = 3, sourceFile = "late-$duty.csv"
            )
        }.let { LoggedWotPull(it, 3, it.first().rpm, it.last().rpm, it.last().timeSec, "late-$duty.csv") }
        val late = listOf(late(40.0, 800.0), late(60.0, 1000.0))

        val row = assertNotNull(TurboDynamics.fit(late)).wastegate.single()
        assertEquals(7000.0, row.rpm)
        // The last row of the climb is slow enough to count as held, a little under the plateau.
        assertEquals(800.0, row.at(40.0), 2.0)
        assertEquals(1000.0, row.at(60.0), 2.0)
    }

    /** 1200 mbar at 20 % and 800 at 80 % says nothing about duty, so there is no curve to follow. */
    @Test
    fun `a speed where more duty held less boost has no row`() {
        val odd = listOf(pull(80.0).let { it.copy(samples = it.samples.map { s -> s.copy(wgdcPct = 20.0) }) }, pull(20.0).let { it.copy(samples = it.samples.map { s -> s.copy(wgdcPct = 80.0) }) })
        assertTrue(WastegateCurve.measure(odd).isEmpty())
    }

    private companion object {
        val DUTY = doubleArrayOf(0.0, 10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 95.0)
        val HELD = doubleArrayOf(300.0, 400.0, 500.0, 620.0, 780.0, 1000.0, 1280.0, 1420.0, 1480.0, 1500.0)
    }
}
