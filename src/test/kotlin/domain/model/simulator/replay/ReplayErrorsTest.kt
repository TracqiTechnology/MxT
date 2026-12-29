package domain.model.simulator.replay

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PlantBacktestValidator
import domain.model.simulator.plant.RawObservations
import domain.model.simulator.plant.RevisionPulls
import domain.model.simulator.plant.TestTurbo
import ecu.shared.Me7StyleSimulatorAdapter
import org.junit.jupiter.api.Test
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplayErrorsTest {

    private fun row(rpm: Double, time: Double = 0.0) = EngineLogSample(timeSec = time, rpm = rpm, throttlePct = 100.0)

    private fun pull(rows: List<EngineLogSample>) = LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, rows.last().timeSec, "p")

    @Test
    fun `the error is the RMS over the rows after spool that have both values`() {
        val rows = listOf(3000.0, 3500.0, 3600.0, 3700.0, 3800.0, 3900.0, 4000.0).map { row(it) }
        // Row 0 is below 3500 rpm and row 3 has no log value: 3, 4, 3, 4 and 0 are left, sqrt(50 / 5).
        val predicted = doubleArrayOf(500.0, 3.0, 4.0, 9.0, -3.0, -4.0, 0.0)
        val logged = doubleArrayOf(0.0, 0.0, 0.0, Double.NaN, 0.0, 0.0, 0.0)
        assertEquals(sqrt(10.0), ReplayErrors.rmse(rows, { predicted[it] }, { logged[it] })!!, 1e-9)
    }

    @Test
    fun `four pairs are no figure`() {
        val rows = (0..3).map { row(4000.0 + it) }
        assertNull(ReplayErrors.rmse(rows, { 1.0 }, { 0.0 }))
    }

    @Test
    fun `each signal is the median of the pulls that have it`() {
        val median = ReplayReport.median(listOf(mapOf("a" to 1.0, "b" to 7.0), mapOf("a" to 9.0), mapOf("a" to 4.0, "b" to 8.0)))
        assertEquals(mapOf("a" to 4.0, "b" to 7.5), median)
    }

    private val rpms = arrayOf(2000.0, 4000.0, 6000.0)
    private fun flat(second: Array<Double>, value: Double) = Map3d(second, rpms, Array(second.size) { arrayOf(value, value, value) })

    /**
     * A BIN whose boost request is the pressure ratio ceiling, 2.0 over 1000 mbar, and whose controller has an I part
     * alone: KFLDRQ1 = 2, so each 50 ms cycle adds 2 points at 100 mbar under the request.
     */
    private val integralOnly = EcuCalibrationSnapshot(
        label = "I only", platform = EcuPlatform.ME7, displacementLiters = 2.7, cylinders = 6,
        ldrxn = Map3d(rpms, arrayOf(0.0), arrayOf(arrayOf(400.0, 400.0, 400.0))),
        kfldhbn = flat(arrayOf(0.0, 80.0), 2.0),
        kfldimx = flat(arrayOf(0.0, 2000.0), 90.0),
        kfldrq0 = flat(arrayOf(0.0, 500.0), 0.0),
        kfldrq1 = flat(arrayOf(0.0, 500.0), 2.0),
        kfldrq2 = flat(arrayOf(0.0, 500.0), 0.0)
    )

    private val times = listOf(0.0, 0.05, 0.15, 0.17, 0.30, 0.50, 0.55, 0.70, 0.80, 1.00)

    /** The duty of that controller by hand: 2 points for every 50 ms that has gone by. */
    private val tracePull = pull(times.mapIndexed { i, t ->
        EngineLogSample(
            timeSec = t, rpm = 3600.0 + 100 * i, throttlePct = 100.0, baroMbar = 1000.0, iatC = 25.0, actualMapMbar = 1900.0,
            wgdcPct = 2.0 * floor(t / 0.05 + 1e-6),
            observed = RawObservations(prePressureMbar = 1900.0, boostRequestMbar = 2000.0)
        )
    })

    @Test
    fun `the ECU half steps its controller on the log's own time`() {
        val rows = EcuReplay.run(tracePull, integralOnly, integralOnly, { Double.NaN })
        assertEquals(times.map { 2.0 * floor(it / 0.05 + 1e-6) }, rows.map { Math.round(it.wgdcPct * 1000) / 1000.0 })
        val errors = EcuReplay.errors(tracePull, rows)
        assertEquals(0.0, errors.getValue(EcuSignal.WASTEGATE_DUTY.key), 1e-6)
        assertEquals(0.0, errors.getValue(EcuSignal.BOOST_REQUEST.key), 1e-6)
    }

    @Test
    fun `the ECU half's controller takes the logged coolant temperature`() {
        // KFLDIOPU and KFLDIWL take the limit from 90 % to 10 % on a warm engine only.
        val calibration = integralOnly.copy(
            kfldiopu = flat(arrayOf(500.0, 1100.0), 10.0),
            kfldiwl = Map3d(arrayOf(0.0, 10.0), arrayOf(0.0, 90.0), arrayOf(arrayOf(-90.0, -90.0), arrayOf(-90.0, -90.0)))
        )
        fun duty(coolant: Double) = EcuReplay.run(
            pull(tracePull.samples.map { it.copy(coolantC = coolant) }), calibration, calibration, { Double.NaN }
        ).map { Math.round(it.wgdcPct * 1000) / 1000.0 }

        val integrated = times.map { 2.0 * floor(it / 0.05 + 1e-6) }
        assertEquals(integrated, duty(40.0))
        assertEquals(integrated.map { minOf(it, 10.0) }, duty(90.0))
    }

    @Test
    fun `the ECU half's controller takes the logged battery voltage`() {
        // KFLDIBS takes the limit from 90 % to nothing at 12 V.
        val calibration = integralOnly.copy(
            platform = EcuPlatform.MED17,
            kfldibs = Map3d(arrayOf(12000.0, 14000.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(-90.0, 0.0), arrayOf(-90.0, 0.0)))
        )
        fun lastDuty(volts: Double) = EcuReplay.run(
            pull(tracePull.samples.map { it.copy(batteryVolts = volts) }), calibration, calibration, { Double.NaN }
        ).last().wgdcPct

        assertTrue(lastDuty(14.0) > lastDuty(12.0) + 5.0, "${lastDuty(14.0)} ${lastDuty(12.0)}")
    }

    @Test
    fun `a controller cycle that is wrong raises the ECU half's duty error`() {
        val wrong = Me7StyleSimulatorAdapter(boostControllerCycleMs = 20.0)
        val rows = EcuReplay.run(tracePull, integralOnly, integralOnly, { Double.NaN }, wrong)
        assertTrue(EcuReplay.errors(tracePull, rows).getValue(EcuSignal.WASTEGATE_DUTY.key) > 10.0)
    }

    @Test
    fun `the ECU half reads none of what the ECU put out`() {
        val changed = pull(tracePull.samples.map {
            it.copy(wgdcPct = 77.0, requestedLoadPct = 33.0, requestedMapMbar = 1234.0, observed = it.observed.copy(boostRequestMbar = 999.0))
        })
        assertEquals(
            EcuReplay.run(tracePull, integralOnly, integralOnly, { Double.NaN }),
            EcuReplay.run(changed, integralOnly, integralOnly, { Double.NaN })
        )
    }

    private val car = TestTurbo()
    private fun tune(label: String) = EcuCalibrationSnapshot(label = label, platform = EcuPlatform.ME7, displacementLiters = 2.7, cylinders = 6)
    private val plant = EnginePlantCalibrator.calibrate(listOf(30.0, 45.0, 60.0, 75.0).flatMap { car.pull(it).samples }, tune("base"))

    @Test
    fun `the engine half follows the duty from its seed and reads no sensor after it`() {
        val logged = car.pull(50.0)
        val blind = logged.copy(samples = logged.samples.mapIndexed { i, s -> if (i == 0) s else s.copy(actualMapMbar = 1.0, actualLoadPct = 1.0) })
        val rows = EngineReplay.run(logged, plant, tune("t"), tune("base"))
        assertTrue(rows.first().boostMbar.isNaN(), "the seed row is not scored")
        assertEquals(rows, EngineReplay.run(blind, plant, tune("t"), tune("base")))
    }

    @Test
    fun `without a logged duty the engine half has no boost or load to score`() {
        val logged = car.pull(50.0).let { p -> p.copy(samples = p.samples.map { it.copy(wgdcPct = Double.NaN) }) }
        val errors = EngineReplay.errors(logged, EngineReplay.run(logged, plant, tune("t"), tune("base")))
        assertNull(errors[EngineSignal.BOOST.key])
        assertNull(errors[EngineSignal.LOAD.key])
    }

    /** Another turbo in the drives the engine model learns from moves the engine half and leaves the ECU half where it was. */
    @Test
    fun `the fitted turbo plays no part in the ECU half`() {
        val test = RevisionPulls(2, listOf(car.pull(50.0)))
        fun held(earlier: TestTurbo) = PlantBacktestValidator.heldOut(
            listOf(test, RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { earlier.pull(it) })), 1
        ) { integralOnly }.single()
        val same = held(car)
        val bigger = held(car.copy(spring = 900.0, gain = 4.0))
        assertEquals(same.ecuErrors, bigger.ecuErrors)
        assertNotEquals(same.engineErrors.getValue(EngineSignal.BOOST.key), bigger.engineErrors.getValue(EngineSignal.BOOST.key))
    }
}
