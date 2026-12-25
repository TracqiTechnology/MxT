package domain.model.fkkvs

import domain.math.map.Map3d
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FkkvsSkippedLogTest {

    private fun baseFkkvs() = Map3d(
        xAxis = arrayOf(1.0, 2.0),
        yAxis = arrayOf(800.0, 2000.0),
        zAxis = arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0))
    )

    @Test
    fun `multi-file load reports files lacking required columns while keeping usable samples`(@TempDir dir: File) {
        val good = File(dir, "good.csv").apply {
            writeText(
                "TimeStamp,nmot,ti_b1,fr_w,fra_w,B_lr,lamsbg_w,tmot\n" +
                    "s,rpm,ms,-,-,-,-,C\n" +
                    (0 until 6).joinToString("") { "${it * 0.1},2000,2.0,1.08,1.00,1,1.00,90\n" }
            )
        }
        val bad = File(dir, "missing_cols.csv").apply {
            writeText(
                "TimeStamp,nmot,wdkba\n" +
                    "s,rpm,%\n" +
                    "0.0,2000,50.0\n"
            )
        }

        val loaded = FkkvsAnalyzer.loadMe7FilesWithReport(listOf(good, bad))
        assertEquals(6, loaded.samples.size)
        assertEquals(listOf("Skipped missing_cols.csv: lacks ti_b1, fr_w."), loaded.skippedWarnings)
        assertEquals(loaded.skippedWarnings, FkkvsAnalyzer.findSkippedFileWarnings(listOf(good, bad)))

        val result = FkkvsAnalyzer.analyze(
            samples = loaded.samples,
            baseFkkvs = baseFkkvs(),
            minSamplesPerCell = 5,
            trimThresholdPercent = 1.5,
            dampingFactor = 1.0,
            skippedWarnings = loaded.skippedWarnings
        )
        assertEquals(6, result.usedSamples)
        assertEquals(1, result.modifiedCells)
        assertTrue(
            result.warnings.any { it == "Skipped missing_cols.csv: lacks ti_b1, fr_w." },
            "Expected skipped-file warning in ${result.warnings}"
        )
    }

    @Test
    fun `file with all required columns produces no skipped warning`(@TempDir dir: File) {
        val good = File(dir, "ok.csv").apply {
            writeText(
                "TimeStamp,nmot_w,te_w,frm_w\n" +
                    "0.0,2000,2.0,1.00\n"
            )
        }
        val loaded = FkkvsAnalyzer.loadMe7FilesWithReport(listOf(good))
        assertEquals(1, loaded.samples.size)
        assertTrue(loaded.skippedWarnings.isEmpty())
    }
}
