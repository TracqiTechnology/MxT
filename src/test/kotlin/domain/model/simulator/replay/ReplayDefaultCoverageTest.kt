package domain.model.simulator.replay

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.coverage.SimulatedFigure
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantCalibrator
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
                row.copy(camAngleDeg = angle, wgdcPct = Double.NaN, observed = row.observed.copy(requestedLoadPct = 188.0))
            }
            val scored = PlantBacktestValidator.heldOut(listOf(RevisionPulls(2, listOf(pull)), earlier), 1) { camLoad }
            return ReplayReport.of(scored, null)
        }
        val unlogged = report(Double.NaN)
        assertEquals(setOf(EcuSignal.REQUESTED_LOAD.key), unlogged.ecu.keys)
        assertEquals(setOf(EcuSignal.REQUESTED_LOAD), unlogged.ecuSignalsUsingDefaults)
        assertEquals(emptySet(), report(20.0).ecuSignalsUsingDefaults)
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
