package domain.model.simulator.replay

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.coverage.SimulatedFigure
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
    fun `a coolant temperature or battery voltage no log has marks the duty it was assumed for`() {
        val med17 = EcuCalibrationSnapshot(
            label = "med17 limit", platform = EcuPlatform.MED17, displacementLiters = 2.5, cylinders = 5, ldrxn = flat(190.0),
            kfldimx = flat(40.0), kfldiopu = flat(0.0), kfldiwl = flat(0.0), kfldibs = flat(0.0)
        )
        fun entriesBehindDuty(coolant: Boolean, volts: Double): Set<String> {
            val pull = car.pull(50.0) { it.copy(coolantLogged = coolant, batteryVolts = volts) }
            val earlier = RevisionPulls(1, listOf(30.0, 45.0, 60.0).map { car.pull(it) })
            val scored = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { med17 }
            val report = ReplayReport.of(scored, null)
            assertTrue(EcuSignal.WASTEGATE_DUTY in report.ecuSignalsUsingDefaults)
            return scored.single().ecuDefaultedInputs.map { it.name }
                .filter { it == "COOLANT_TEMPERATURE" || it == "BATTERY_VOLTAGE" }.toSet()
        }

        assertEquals(setOf("COOLANT_TEMPERATURE", "BATTERY_VOLTAGE"), entriesBehindDuty(false, Double.NaN))
        assertEquals(emptySet(), entriesBehindDuty(true, 14.0))
        assertTrue(EcuSignal.WASTEGATE_DUTY.inputs.map { it.name }.containsAll(
            listOf("KFLDIWL", "KFLDIBS", "CWLDIMX", "COOLANT_TEMPERATURE", "BATTERY_VOLTAGE")
        ))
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
