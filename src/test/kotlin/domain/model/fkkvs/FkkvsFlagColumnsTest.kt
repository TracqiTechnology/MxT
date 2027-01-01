package domain.model.fkkvs

import data.contract.LogHeaderConfig
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #678: FkkvsAnalyzer.loadMe7Files judges B_lr per file before rows are dropped,
 * reads any single nonzero value as true, and leaves whole-byte B_lr as null.
 */
class FkkvsFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private fun me7File(name: String, rows: String): File =
        File(dir, name).apply {
            writeText("TimeStamp,nmot,ti_b1,fr_w,B_lr\n" + rows.trimIndent() + "\n")
        }

    @Test
    fun `whole byte B_lr sets closedLoopActive to null even when the second nonzero is on a dropped row`() {
        // Row 0: valid (B_lr=4). Row 1: valid (B_lr=0). Row 2: ti_b1 blank (dropped), B_lr=12 (second nonzero).
        // Hand count: 2 samples returned, both with closedLoopActive = null.
        val wholeByte = me7File(
            "whole.csv",
            """
            sec.ms,rpm,ms,-,flag
            TIME,EngineSpeed,InjectionTime,STFT,64
            0.00,2000,3.0,1.02,4
            0.10,2100,3.1,1.03,0
            0.20,2200,,1.04,12
            """
        )

        val samples = FkkvsAnalyzer.loadMe7Files(listOf(wholeByte), LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2000.0, 2100.0), samples.map { it.rpm })
        assertEquals(listOf(null, null), samples.map { it.closedLoopActive })
    }

    @Test
    fun `blank timestamp row keeps usable sample and contributes whole byte evidence`() {
        // Preamble rows (units + alias with 64) must not pollute B_lr, while a data row with blank
        // timestamp and valid RPM/ti/stft must still be accepted AND contribute its B_lr=12 evidence.
        // Hand count: 3 samples (2000, 2100, 2200 rpm), all with closedLoopActive = null.
        val blankTime = me7File(
            "blank_time_whole.csv",
            """
            sec.ms,rpm,ms,-,flag
            TIME,EngineSpeed,InjectionTime,STFT,64
            0.00,2000,3.0,1.02,4
            ,2100,3.1,1.03,12
            0.20,2200,3.2,1.04,0
            """
        )

        val samples = FkkvsAnalyzer.loadMe7Files(listOf(blankTime), LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2000.0, 2100.0, 2200.0), samples.map { it.rpm })
        assertEquals(listOf(null, null, null), samples.map { it.closedLoopActive })
    }

    @Test
    fun `zero and a single nonzero value below or above half reads as false and true`() {
        // File A uses 0 and 16 -> false, true. File B uses 0 and 0.25 (< 0.5) -> false, true.
        // Hand count: 4 samples with closedLoopActive = [false, true, false, true].
        val highMask = me7File(
            "mask16.csv",
            """
            0.00,2000,3.0,1.02,0
            0.10,2100,3.1,1.03,16
            """
        )
        val smallScaled = me7File(
            "scaled_quarter.csv",
            """
            0.00,2200,3.2,1.02,0
            0.10,2300,3.3,1.03,0.25
            """
        )

        val samples = FkkvsAnalyzer.loadMe7Files(listOf(highMask, smallScaled), LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2000.0, 2100.0, 2200.0, 2300.0), samples.map { it.rpm })
        assertEquals(listOf(false, true, false, true), samples.map { it.closedLoopActive })
    }

    @Test
    fun `pooled whole byte file does not spoil the other file's B_lr`() {
        // whole.csv has B_lr = 2 and 6 -> 2 samples with null.
        // good.csv has B_lr = 0 and 16 -> 2 samples with false, true.
        // Hand count: 4 samples, [null, null, false, true].
        val whole = me7File(
            "whole.csv",
            """
            0.00,2000,3.0,1.02,2
            0.10,2100,3.1,1.03,6
            """
        )
        val good = me7File(
            "good.csv",
            """
            0.00,2500,3.2,1.01,0
            0.10,2600,3.3,1.02,16
            """
        )

        val samples = FkkvsAnalyzer.loadMe7Files(listOf(whole, good), LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2000.0, 2100.0, 2500.0, 2600.0), samples.map { it.rpm })
        assertEquals(listOf(null, null, false, true), samples.map { it.closedLoopActive })
    }

    // Verify-Guard: pins that standard 0 and 1 B_lr keeps mapping to false and true
    @Test
    fun `standard zero and one B_lr maps to false and true`() {
        val log = me7File(
            "binary.csv",
            """
            0.00,2000,3.0,1.02,0
            0.10,2100,3.1,1.03,1
            """
        )

        val samples = FkkvsAnalyzer.loadMe7Files(listOf(log), LogHeaderConfig.DEFAULT)

        assertEquals(listOf(false, true), samples.map { it.closedLoopActive })
    }
}
