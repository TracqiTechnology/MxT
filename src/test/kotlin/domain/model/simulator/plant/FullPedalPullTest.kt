package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The ECU closes the throttle under a floored pedal when boost runs past the request: 24 % plate from 4000 to 5000 rpm here. */
class FullPedalPullTest {

    private val cut = TestTurbo().pull(60.0, file = "cut.csv") { if (it.rpm in 4000.0..5000.0) it.copy(throttlePct = 24.0) else it }

    @Test
    fun `a pull goes on while the ECU closes the throttle under a floored pedal`() {
        val pull = PlantLogLoader.segmentWotPulls(cut.samples).single()
        assertEquals(cut.samples.size, pull.samples.size)
        assertTrue(pull.samples.any { !it.throttleOpen })
        // Without a pedal in the log the plate has to stand in for it: two pulls, 2200 to 4000 and 5000 to 6600 rpm.
        assertEquals(2, PlantLogLoader.segmentWotPulls(cut.samples.map { it.copy(pedalPct = Double.NaN) }).size)
        // An open plate under half a pedal is not full throttle.
        assertEquals(0, PlantLogLoader.segmentWotPulls(cut.samples.map { it.copy(pedalPct = 50.0) }).size)
    }

    /** With the plate shut the engine takes in 60 % of the load that pressure gives through an open one. */
    @Test
    fun `load is learned from the rows with the throttle open`() {
        val rows = cut.samples.map { if (it.throttleOpen) it else it.copy(actualLoadPct = it.actualLoadPct * 0.6) }
        val cal = EcuCalibrationSnapshot(label = "b", platform = EcuPlatform.ME7)
        val open = EnginePlantCalibrator.calibrate(TestTurbo().pull(60.0).samples, cal).airflow
        val fitted = EnginePlantCalibrator.calibrate(rows, cal).airflow
        fun load(plant: AirflowPlantModel, rpm: Double) = plant.trueLoadPct(rpm, 2400.0, 1000.0, 25.0, 90.0, cal)
        for (rpm in listOf(3500.0, 4500.0, 5500.0)) assertEquals(load(open, rpm), load(fitted, rpm), 4.0, "$rpm rpm")
    }

    /** ps_w is 94 % of pvdks_w with the plate open, so a request of 2000 hPa is met at 2000 / 0.94 = 2127.7 hPa before it. */
    @Test
    fun `the pressure an open throttle costs comes from the log`(@TempDir dir: File) {
        val rows = cut.samples.map { it.copy(manifoldMbar = it.actualMapMbar * if (it.throttleOpen) 0.94 else 0.7) }
        val read = PlantLogLoader.loadFiles(listOf(TestTurbo.me7Csv(File(dir, "cut.csv"), rows)), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
        val airflow = EnginePlantCalibrator.calibrate(read, EcuCalibrationSnapshot(label = "b", platform = EcuPlatform.ME7)).airflow
        assertEquals(0.94, airflow.openThrottlePressureRatio, 1e-3)
        assertEquals(2127.7, airflow.breathedPressure(2600.0, 2000.0), 2.0)
        assertEquals(1900.0, airflow.breathedPressure(1900.0, 2000.0), 1e-9)
        val without = EnginePlantCalibrator.calibrate(cut.samples, EcuCalibrationSnapshot(label = "b", platform = EcuPlatform.ME7)).airflow
        assertEquals(0.955, without.openThrottlePressureRatio, 1e-9)
    }

    @Test
    fun `the mean retard is what the logged timing is short of the maps`(@TempDir dir: File) {
        val rows = cut.samples.map { it.copy(maxKnockRetardDeg = 3.0) }
        val read = PlantLogLoader.loadFiles(listOf(TestTurbo.me7Csv(File(dir, "k.csv"), rows)), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
        assertEquals(3.0, read.first().maxKnockRetardDeg)
        assertEquals(1.5, read.first().meanKnockRetardDeg, "3 and 0° over two cylinders")
        assertTrue(read.all { it.manifoldMbar.isNaN() })
    }
}
