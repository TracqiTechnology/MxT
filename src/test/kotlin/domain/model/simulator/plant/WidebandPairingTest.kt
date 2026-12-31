package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** An ME7 log and the Zeitronix log of the same drive, whose clock runs three hours behind. */
class WidebandPairingTest {

    /** A pull from 2200 to 6600 rpm in 9.8 s, then 12 s off the pedal. */
    private fun drive(seed: Double = 0.0): List<EngineLogSample> {
        val pull = TestTurbo().pull(50.0, file = "pull.csv").samples.map { it.copy(rpm = it.rpm + 60 * sin(it.timeSec + seed), targetLambda = 0.80) }
        val end = pull.last()
        return pull + (1..240).map { end.copy(timeSec = end.timeSec + it * 0.05, rpm = 6600.0 - 18.0 * it, pedalPct = 0.0, throttlePct = 3.0, actualLoadPct = 20.0, targetLambda = 1.0) }
    }

    /** AFR 12.495 on the pull, which is lambda 0.85, and 14.7 off it. */
    private fun zeitronix(file: File, rows: List<EngineLogSample>, startSecond: Double): File = file.apply {
        writeText(
            "Filename:x.zdl\nDate Exported:1/1/2024\n\n\"Time\",\"Zt-2 AFR\",\"Zt-2 RPM\",\"Zt-2 Boost\",\"Zt-2 EGT\",\"Zt-2 TPS\",\"Zt-2 User1\"\n" +
                rows.joinToString("\n") { r ->
                    val s = startSecond + r.timeSec
                    "%02d:%02d:%06.3f,%.3f,%.1f,10,500,%d,0".format(Locale.ROOT, (s / 3600).toInt(), (s / 60).toInt() % 60, s % 60, if (r.pedalPct > 50) 12.495 else 14.7, r.rpm, r.pedalPct.toInt())
                }
        )
    }

    private fun load(log: File, vararg widebands: File) =
        PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, widebands = widebands.map { assertNotNull(WidebandLog.read(it)) }, headers = LogHeaderConfig.DEFAULT)

    @Test
    fun `a full-throttle pull takes the lambda of the wideband log recorded with it`(@TempDir dir: File) {
        val log = TestTurbo.me7Csv(File(dir, "pull.csv"), drive(), clock = "22.09.2020 14:05:10.000")
        val own = zeitronix(File(dir, "own.csv"), drive(), 11 * 3600 + 5 * 60 + 11.5)
        val other = zeitronix(File(dir, "other.csv"), drive().map { it.copy(rpm = it.rpm * 0.7) }, 11 * 3600 + 5 * 60 + 10.0)

        assertTrue(load(log).none { it.actualLambda.isFinite() }, "the ME7 log has none itself")
        val paired = load(log, other, own)
        val pull = paired.filter { it.isWot && it.timeSec < 9.0 }
        assertTrue(pull.size > 150)
        for (s in pull) assertEquals(0.85, s.actualLambda, 1e-3, "at ${s.timeSec} s")
        assertEquals(1.0, paired.last { it.actualLambda.isFinite() }.actualLambda, 1e-3)
        assertTrue(load(log, other).none { it.actualLambda.isFinite() }, "a log of another drive says nothing")

        // The fuel the engine needs over what it asked for: 0.85 / 0.80 = 1.0625.
        val plant = EnginePlantCalibrator.calibrate(paired, EcuCalibrationSnapshot(label = "b", platform = EcuPlatform.ME7))
        assertEquals(1.0625, plant.fueling.baseTrimFactorAt(5500.0, 180.0), 0.01)
        assertTrue(plant.summary.notes.any { it.startsWith("Full-throttle lambda measured by a wideband on ") }, "${plant.summary.notes}")
    }

    @Test
    fun `a wideband log is no ECU log`(@TempDir dir: File) {
        assertEquals(emptyList(), PlantLogLoader.loadFiles(listOf(zeitronix(File(dir, "z.csv"), drive(), 40000.0)), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT))
    }

    /**
     * The example drive of 30.12.2018, logged by both: ME7Logger started at 10:14:23.299 and the Zeitronix clock runs five hours
     * and 0.25 s behind, where its engine speed is within 14 rpm of nmot_w. AFR in zeitronix.csv at those times: 12.45, 12.40, 12.88, 12.92, 12.50.
     */
    @Test
    fun `a real drive takes its lambda from the wideband log at the same moment`() {
        val log = File("example/me7/logs/me7/log_typical_20181230_101420.csv")
        val zeitronix = File("example/me7/logs/ziet/zeitronix.csv")
        assertTrue(log.isFile && zeitronix.isFile, "the example logs are missing")
        val rows = load(log, zeitronix)
        assertTrue(rows.count { it.isWot } > 700 && rows.filter { it.isWot }.all { it.actualLambda.isFinite() })
        for ((time, afr) in listOf(48.75 to 12.45, 116.0 to 12.40, 171.299 to 12.88, 394.003 to 12.92, 435.203 to 12.50)) {
            assertEquals(afr / 14.7, rows.minBy { abs(it.timeSec - time) }.actualLambda, 0.012, "at $time s")
        }
    }
}
