package domain.model.fkkvs

import data.contract.LogHeaderConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class FkkvsSkippedLogTest {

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
