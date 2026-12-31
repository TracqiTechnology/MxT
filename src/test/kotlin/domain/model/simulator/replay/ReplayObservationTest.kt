package domain.model.simulator.replay

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.LoggedWotPull
import domain.model.simulator.plant.PlantLogLoader
import domain.model.simulator.plant.TestTurbo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A replay scores what the log says and nothing that stands in for it. */
class ReplayObservationTest {

    private val rpms = arrayOf(2000.0, 4000.0, 6000.0)
    private fun flat(value: Double) = Map3d(rpms, arrayOf(0.0, 500.0), arrayOf(arrayOf(value, value, value), arrayOf(value, value, value)))

    private fun tune(platform: EcuPlatform) = EcuCalibrationSnapshot(
        label = "t", platform = platform, displacementLiters = 2.0, cylinders = 4, kfzw = flat(18.0),
        // A boost request and a controller to chase it with.
        ldrxn = Map3d(rpms, arrayOf(0.0), arrayOf(arrayOf(180.0, 180.0, 180.0))),
        kfldimx = flat(90.0), kfldrq0 = flat(0.0), kfldrq1 = flat(2.0), kfldrq2 = flat(0.0)
    )

    private val car = TestTurbo()
    private val plant = EnginePlantCalibrator.calibrate(
        listOf(30.0, 45.0, 60.0, 75.0).flatMap { car.pull(it).samples }, tune(EcuPlatform.ME7)
    )

    /** An idle row at t = 0, then a pull from 2 s: 3000 to 5800 rpm, [knock] only where [logsKnockAt] says. */
    private fun log(
        dir: File, platform: EcuPlatform, pressureColumn: String, logsKnockAt: (Int) -> Boolean, throttle: (Int) -> Double = { 100.0 }
    ): LoggedWotPull {
        val me7 = platform == EcuPlatform.ME7
        val angle = if (me7) "zwout" else "zwist"
        val knock = if (me7) "dwkrz_0" else "wkrv_1"
        val header = "TimeStamp,nmot_w,wped_w,wdkba,rl_w,$angle,$knock,ldtvm,$pressureColumn"
        fun row(time: Double, rpm: Double, pedal: Double, plate: Double, k: String) =
            String.format(Locale.ROOT, "%.2f,%.0f,%.0f,%.0f,120,11,%s,70,1600", time, rpm, pedal, plate, k)
        val idle = row(0.0, 900.0, 0.0, 5.0, "-3")
        val pullRows = (0 until 15).map {
            row(2.0 + 0.1 * it, 3000.0 + 200 * it, 100.0, throttle(it), if (logsKnockAt(it)) "-3" else "")
        }
        val file = File(dir, "${platform.name}.csv").apply { writeText((listOf(header, idle) + pullRows).joinToString("\n")) }
        return PlantLogLoader.segmentWotPulls(PlantLogLoader.loadFiles(listOf(file), platform, headers = LogHeaderConfig.DEFAULT)).single()
    }

    private fun ecuErrors(pull: LoggedWotPull, platform: EcuPlatform) =
        EcuReplay.errors(pull, EcuReplay.run(pull, tune(platform), tune(platform), { Double.NaN }))

    private fun engineErrors(pull: LoggedWotPull, platform: EcuPlatform) =
        EngineReplay.errors(pull, EngineReplay.run(pull, plant, tune(platform), tune(EcuPlatform.ME7)))

    @Test
    fun `knock that went stale before the pull is scored in neither half`(@TempDir dir: File) {
        for (platform in listOf(EcuPlatform.ME7, EcuPlatform.MED17)) {
            val pull = log(dir, platform, if (platform == EcuPlatform.ME7) "pvdks_w" else "pvdg1_w", logsKnockAt = { false })
            assertNull(ecuErrors(pull, platform)[EcuSignal.SPARK.key], "$platform spark")
            assertNull(engineErrors(pull, platform)[EngineSignal.KNOCK_RETARD.key], "$platform knock")
        }
    }

    /** The angle logged is 11 and 3 are pulled, so the ECU's own 18 is 4 over what it asked for. */
    @Test
    fun `knock logged during a DS1 pull is scored`(@TempDir dir: File) {
        val pull = log(dir, EcuPlatform.MED17, "pvdg1_w", logsKnockAt = { true })
        assertEquals(4.0, ecuErrors(pull, EcuPlatform.MED17).getValue(EcuSignal.SPARK.key), 1e-9)
    }

    /** The pressure after the plate is not the boost before it. An ME7 pull goes on where the plate shuts; a DS1 one ends. */
    @Test
    fun `boost is not scored against the pressure after the throttle`(@TempDir dir: File) {
        for ((platform, column) in listOf(EcuPlatform.ME7 to "ps_w", EcuPlatform.MED17 to "psrg_w")) {
            val shuts = platform == EcuPlatform.ME7
            val pull = log(dir, platform, column, logsKnockAt = { true }, throttle = { if (shuts && it >= 3) 40.0 else 100.0 })
            assertNull(engineErrors(pull, platform)[EngineSignal.BOOST.key], "$platform boost")
            val rows = EcuReplay.run(pull, tune(platform), tune(platform), { Double.NaN })
            assertEquals(emptyList(), rows.map { it.wgdcPct }.filter { it.isFinite() }, "$platform duty")
            assertTrue(rows.all { it.requestedLoadPct.isFinite() }, "$platform requested load needs no pressure")
        }
    }

    @Test
    fun `boost logged before the throttle is scored`(@TempDir dir: File) {
        val pull = log(dir, EcuPlatform.ME7, "pvdks_w", logsKnockAt = { true }, throttle = { if (it >= 3) 40.0 else 100.0 })
        assertNotNull(engineErrors(pull, EcuPlatform.ME7)[EngineSignal.BOOST.key])
        val rows = EcuReplay.run(pull, tune(EcuPlatform.ME7), tune(EcuPlatform.ME7), { Double.NaN })
        assertTrue(rows.all { it.wgdcPct.isFinite() }, "the controller chases the logged pressure")
    }
}
