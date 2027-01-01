package domain.model.fkkvs

import data.contract.LogHeaderConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class FkkvsSkippedLogTest {

    private val renamed = LogHeaderConfig.fromMaps(mapOf(
        "RPM_COLUMN_HEADER" to "EngineSpeed",
        "FUEL_INJECTOR_ON_TIME_HEADER" to "Pulse",
        "STFT_COLUMN_HEADER" to "Correction",
        "LTFT_COLUMN_HEADER" to "Learned",
        "LAMBDA_CONTROL_ACTIVE_HEADER" to "Control",
        "REQUESTED_LAMBDA_HEADER" to "Target",
    ))

    @Test
    fun `Setup columns win over conflicting FKKVS defaults`(@TempDir dir: File) {
        val csv = log(dir, "conflict.csv",
            "TIME,nmot,ti_b1,fr_w,fra_w,B_lr,lamsbg_w,tmot,EngineSpeed,Pulse,Correction,Learned,Control,Target\n" +
                "0.25,800,9,0.90,0.80,0,1.10,89,2400,2,1.05,1.02,1,1\n",
        )
        val rows = FkkvsAnalyzer.loadMe7Files(listOf(csv), renamed)
        assertEquals(listOf(FkkvsSample(2400.0, 2.0, 1.05, 1.02, true, 1.0, 89.0)), rows)
    }

    @Test
    fun `unreadable Setup cells fall back to FKKVS defaults in their original order`(@TempDir dir: File) {
        val csv = log(dir, "fallback.csv",
            "TIME,nmot,nmot_w,ti_b1,te_w,ti_b2,fr_w,frm_w,EngineSpeed,Pulse,Correction\n" +
                "0.25,2400,800,2,9,8,1.05,0.90,invalid,,NaN\n",
        )
        val rows = FkkvsAnalyzer.loadMe7Files(listOf(csv), renamed)
        assertEquals(listOf(FkkvsSample(2400.0, 2.0, 1.05)), rows)
        assertEquals(emptyList(), FkkvsAnalyzer.findSkippedFileWarnings(listOf(csv), renamed))
    }

    private fun log(dir: File, name: String, text: String) = File(dir, name).apply { writeText(text) }

    @Test
    fun `a log without a required column is named with what it lacks`(@TempDir dir: File) {
        val good = log(dir, "good.csv", "TimeStamp,nmot,ti_b1,fr_w\ns,rpm,ms,-\n0.0,2000,2.0,1.08\n")
        val bad = log(dir, "missing_cols.csv", "TimeStamp,nmot,wdkba\ns,rpm,%\n0.0,2000,50.0\n")

        assertEquals(
            listOf("Skipped missing_cols.csv: lacks ti_b1, fr_w."),
            FkkvsAnalyzer.findSkippedFileWarnings(listOf(good, bad), LogHeaderConfig.DEFAULT),
        )
        assertEquals(1, FkkvsAnalyzer.loadMe7Files(listOf(good, bad), LogHeaderConfig.DEFAULT).size)
    }

    @Test
    fun `the alternate column names and a quoted semicolon header count as present`(@TempDir dir: File) {
        val alternate = log(dir, "alternate.csv", "TIME;\"nmot_w\";\"te_w\";\"frm_w\"\n0.0;2000;2.0;1.00\n")

        assertEquals(emptyList(), FkkvsAnalyzer.findSkippedFileWarnings(listOf(alternate), LogHeaderConfig.DEFAULT))
    }
}
