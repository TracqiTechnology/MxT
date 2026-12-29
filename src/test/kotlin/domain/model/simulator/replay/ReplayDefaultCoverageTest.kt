package domain.model.simulator.replay

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.coverage.SimulatorInput
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PlantBacktestValidator
import domain.model.simulator.plant.RevisionPulls
import domain.model.simulator.plant.TestTurbo
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReplayDefaultCoverageTest {
    private fun flat(value: Double) = Map3d(arrayOf(2000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(value, value)))

    private val loadMaps = EcuCalibrationSnapshot(
        label = "load maps", platform = EcuPlatform.ME7, displacementLiters = 2.7, cylinders = 6,
        ldrxn = flat(190.0), kftarx = flat(1.0), kfurl = flat(0.1), kfprg = flat(70.0),
        kfpbrk = flat(1.0), kffwtbr = flat(1.0), fwftbrta = flat(1.0), kfldrq1 = flat(2.0)
    )
    private val car = TestTurbo()
    private val timing = Map3d(
        arrayOf(0.0, 250.0), arrayOf(1000.0, 7000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0))
    )

    @Test
    fun `only defaults behind scores from the held-out BIN mark the ECU badge`() {
        val withDefaults = loadMaps.copy(label = "missing maps", kftarx = null, kfldrq1 = null)
        val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) })
        val plant = EnginePlantCalibrator.calibrate(earlier.pulls.flatMap { it.samples }, loadMaps)
        val comparison = ClosedLoopEngineSimulator.compareBins(plant, loadMaps, withDefaults)
        assertTrue(SimulatedFigure.LOAD in comparison.candidateCoverage.defaultedFigures())

        fun scored(revision: Int, pull: LoggedWotPull, bin: EcuCalibrationSnapshot) =
            PlantBacktestValidator.heldOut(listOf(RevisionPulls(revision, listOf(pull)), earlier), 1) {
                if (it == revision) bin else withDefaults
            }

        val load = scored(2, car.pull(50.0) { row ->
            row.copy(wgdcPct = Double.NaN, observed = row.observed.copy(requestedLoadPct = 188.0))
        }, loadMaps)
        val loadReport = ReplayReport.of(load, null)
        assertEquals(setOf(EcuSignal.REQUESTED_LOAD.key), loadReport.ecu.keys)
        assertEquals(emptySet(), loadReport.ecuSignalsUsingDefaults)

        val duty = scored(3, car.pull(50.0), withDefaults)
        val dutyReport = ReplayReport.of(duty, null)
        assertEquals(setOf(EcuSignal.WASTEGATE_DUTY.key), dutyReport.ecu.keys)
        assertEquals(setOf(EcuSignal.WASTEGATE_DUTY), dutyReport.ecuSignalsUsingDefaults)
        assertEquals(setOf(EcuSignal.WASTEGATE_DUTY), ReplayReport.of(load + duty, null).ecuSignalsUsingDefaults)
    }

    @Test
    fun `cam angle from the training logs does not stand in for a missing angle in the scored pull`() {
        val camLoad = loadMaps.copy(kfurl = Map3d(
            arrayOf(2000.0, 6500.0), arrayOf(0.0, 30.0),
            arrayOf(arrayOf(0.10, 0.10), arrayOf(0.11, 0.11))
        ))
        val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) { row -> row.copy(camAngleDeg = 20.0) } })
        fun report(angle: Double): ReplayReport {
            val pull = car.pull(50.0) { row ->
                row.copy(
                    camAngleDeg = angle, wgdcPct = Double.NaN,
                    observed = row.observed.copy(requestedLoadPct = 188.0, manifoldRequestMbar = 2200.0)
                )
            }
            val scored = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { camLoad }
            return ReplayReport.of(scored, null)
        }
        val unlogged = report(Double.NaN)
        assertEquals(setOf(EcuSignal.REQUESTED_LOAD.key, EcuSignal.MANIFOLD_REQUEST.key), unlogged.ecu.keys)
        // The load ceiling is read without the cam angle; KFURL, and with it the manifold request, is not.
        assertEquals(setOf(EcuSignal.MANIFOLD_REQUEST), unlogged.ecuSignalsUsingDefaults)
        assertEquals(emptySet(), report(20.0).ecuSignalsUsingDefaults)
    }

    /** The ECU report of one pull, predicted from [earlier] pulls with [bin]. */
    private fun report(bin: EcuCalibrationSnapshot, row: (EngineLogSample) -> EngineLogSample): ReplayReport {
        val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) { s -> s.copy(targetLambda = 0.82) } })
        val pull = car.pull(50.0) { row(it.copy(wgdcPct = Double.NaN)) }
        return ReplayReport.of(PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { bin }, null)
    }

    private val requests = setOf(EcuSignal.REQUESTED_LOAD, EcuSignal.MANIFOLD_REQUEST, EcuSignal.BOOST_REQUEST)

    private fun requested(row: EngineLogSample) = row.copy(
        observed = row.observed.copy(requestedLoadPct = 188.0, manifoldRequestMbar = 2200.0, boostRequestMbar = 2300.0)
    )

    @Test
    fun `a default of the boost controller does not mark the requests, and one of the load ceiling marks all of them`() {
        val complete = report(loadMaps, ::requested)
        assertEquals(requests.map { it.key }.toSet(), complete.ecu.keys)
        assertEquals(emptySet(), complete.ecuSignalsUsingDefaults)
        assertEquals(requests, report(loadMaps.copy(kftarx = null), ::requested).ecuSignalsUsingDefaults)
    }

    @Test
    fun `a missing dead time does not mark the lambda target`() {
        val scored = report(loadMaps) { it.copy(targetLambda = 0.82) }
        assertEquals(setOf(EcuSignal.LAMBDA_TARGET.key), scored.ecu.keys)
        assertEquals(emptySet(), scored.ecuSignalsUsingDefaults)
    }

    @Test
    fun `spark is marked only for a default the family's ignition path reads`() {
        fun spark(row: EngineLogSample) = row.copy(timingDeg = 9.0, knockLogged = true)
        fun marked(bin: EcuCalibrationSnapshot): Set<EcuSignal> {
            val scored = report(bin, ::spark)
            assertEquals(setOf(EcuSignal.SPARK.key), scored.ecu.keys)
            return scored.ecuSignalsUsingDefaults
        }
        val me7 = loadMaps.copy(kfzw = timing, kfzwwlnm = timing, kfzwwlrl = timing, fzwwlrln = timing)

        // KFZWOP never feeds the angle before knock, and ME7's replay does not read it.
        assertEquals(emptySet(), marked(me7))
        // ME7's angle has the warm-up maps in it.
        assertEquals(setOf(EcuSignal.SPARK), marked(me7.copy(kfzwwlrl = null)))
        // The shared and MED17 ignition paths are KFZW alone.
        for (platform in listOf(EcuPlatform.MOTRONIC, EcuPlatform.MED9, EcuPlatform.MED17)) {
            val kfzwOnly = loadMaps.copy(platform = platform, kfzw = timing)
            assertEquals(emptySet(), marked(kfzwOnly), platform.name)
        }
    }

    @Test
    fun `KFURL does not mark a MED17 request worked out from the logged fupsrls`() {
        val med17 = EcuCalibrationSnapshot(
            label = "med17", platform = EcuPlatform.MED17, displacementLiters = 2.5, cylinders = 5, ldrxn = flat(190.0)
        )
        fun boostRequest(row: EngineLogSample) = row.copy(observed = row.observed.copy(boostRequestMbar = 2300.0))

        val logged = report(med17) { boostRequest(it.copy(fupsrls = 0.09, pbrintsMbar = 100.0)) }
        assertEquals(setOf(EcuSignal.BOOST_REQUEST.key), logged.ecu.keys)
        assertEquals(emptySet(), logged.ecuSignalsUsingDefaults)
        // Without it the request rests on KFURL and KFPRG, which this BIN does not have either.
        assertEquals(setOf(EcuSignal.BOOST_REQUEST), report(med17, ::boostRequest).ecuSignalsUsingDefaults)
    }

    @Test
    fun `a DS1 target hides the pressure defaults only on the rows with fupsrls`() {
        val med17 = EcuCalibrationSnapshot(
            label = "med17 ds1", platform = EcuPlatform.MED17, displacementLiters = 2.5, cylinders = 5, ldrxn = flat(190.0),
            ds1BoostTarget = flat(2300.0)
        )
        fun marked(fupsrls: (EngineLogSample) -> Double): Set<EcuSignal> {
            val scored = report(med17) {
                it.copy(fupsrls = fupsrls(it), observed = it.observed.copy(boostRequestMbar = 2300.0))
            }
            assertEquals(setOf(EcuSignal.BOOST_REQUEST.key), scored.ecu.keys)
            return scored.ecuSignalsUsingDefaults
        }

        // With fupsrls_w the DS1 target is the request, so neither KFURL nor the missing pbrints_w is behind it.
        assertEquals(emptySet(), marked { 0.09 })
        // Without it the ECU half converts with KFURL, KFPRG and KFPBRK, which this BIN does not have.
        assertEquals(setOf(EcuSignal.BOOST_REQUEST), marked { Double.NaN })
        assertEquals(setOf(EcuSignal.BOOST_REQUEST), marked { if (it.rpm < 5000.0) 0.09 else Double.NaN })
        // Rows under 3500 rpm are not scored.
        assertEquals(emptySet(), marked { if (it.rpm < 3400.0) Double.NaN else 0.09 })
    }

    private val camLoadMaps = loadMaps.copy(kfurl = Map3d(
        arrayOf(2000.0, 6500.0), arrayOf(0.0, 30.0),
        arrayOf(arrayOf(0.10, 0.10), arrayOf(0.11, 0.11))
    ))

    @Test
    fun `a cam angle logged on some rows does not stand in for the scored rows without one`() {
        fun marked(angle: (row: Int, EngineLogSample) -> Double): Set<EcuSignal> {
            var row = 0
            val scored = report(camLoadMaps) {
                it.copy(
                    camAngleDeg = angle(row++, it),
                    observed = it.observed.copy(requestedLoadPct = 188.0, manifoldRequestMbar = 2200.0)
                )
            }
            assertEquals(setOf(EcuSignal.REQUESTED_LOAD.key, EcuSignal.MANIFOLD_REQUEST.key), scored.ecu.keys)
            return scored.ecuSignalsUsingDefaults
        }

        assertEquals(setOf(EcuSignal.MANIFOLD_REQUEST), marked { row, _ -> if (row == 0) 20.0 else Double.NaN })
        // Rows under 3500 rpm are not scored.
        assertEquals(emptySet(), marked { _, s -> if (s.rpm < 3400.0) Double.NaN else 20.0 })
    }

    @Test
    fun `a row without a cam angle before the scored ones is behind the duty, whose I-part carries over`() {
        val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) })
        val pull = car.pull(50.0) {
            it.copy(
                camAngleDeg = if (it.rpm < 3400.0) Double.NaN else 20.0,
                observed = it.observed.copy(manifoldRequestMbar = 2200.0)
            )
        }
        val behind = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { camLoadMaps }
            .single().ecuDefaultedInputs

        // Every duty has a default of its own, so the mark alone would not show the cam angle.
        assertTrue(SimulatorInput.CAM_ANGLE in behind.getValue(EcuSignal.WASTEGATE_DUTY))
        assertEquals(emptySet(), behind.getValue(EcuSignal.MANIFOLD_REQUEST))
    }

    @Test
    fun `a coolant temperature no log has marks the duty it was assumed for`() {
        val pair = loadMaps.copy(label = "pair", kfldimx = flat(40.0), kfldiopu = flat(0.0), kfldiwl = flat(0.0))
        fun coolantBehindDuty(logged: Boolean): Boolean {
            val pull = car.pull(50.0) { it.copy(coolantLogged = logged) }
            val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) })
            val scored = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { pair }
            val report = ReplayReport.of(scored, null)
            assertTrue(EcuSignal.WASTEGATE_DUTY in report.ecuSignalsUsingDefaults)
            return scored.single().ecuDefaultedInputs.getValue(EcuSignal.WASTEGATE_DUTY).any { it.name == "COOLANT_TEMPERATURE" }
        }

        assertTrue(coolantBehindDuty(false))
        assertEquals(false, coolantBehindDuty(true))
        assertTrue(EcuSignal.WASTEGATE_DUTY.inputs.map { it.name }.containsAll(listOf("KFLDIWL", "COOLANT_TEMPERATURE")))
    }

    @Test
    fun `missing injector dead time marks the port time score`() {
        val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) { row -> row.copy(targetLambda = 0.82) } })
        val pull = car.pull(50.0) { row ->
            row.copy(
                wgdcPct = Double.NaN, stftFactor = 1.0, batteryVolts = 14.0,
                observed = row.observed.copy(portPulseMs = 9.0)
            )
        }
        fun report(bin: EcuCalibrationSnapshot): ReplayReport {
            val scored = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { bin }
            return ReplayReport.of(scored, null)
        }
        val without = loadMaps.copy(krkte = 0.06)
        val missing = report(without)
        assertEquals(setOf(EcuSignal.PORT_INJECTION.key), missing.ecu.keys)
        assertEquals(setOf(EcuSignal.PORT_INJECTION), missing.ecuSignalsUsingDefaults)
        assertEquals(emptySet(), report(without.copy(tvub = flat(0.8))).ecuSignalsUsingDefaults)
    }
}
