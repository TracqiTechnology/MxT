package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #678: Simulate MED17 (PlantLogLoader.loadFiles) judges B_lr and B_lrs independently per file
 * before rows are dropped, falls back from whole-byte B_lr to a good B_lrs, and treats any single
 * nonzero value as true.
 */
class Med17PlantLogFlagSamplesTest {

    @TempDir
    lateinit var directory: File

    private fun ds1Log(name: String, header: String, rows: String): File =
        directory.resolve("$name.csv").apply {
            writeText("DS1 firmware:test,MED17\n$header\n" + rows.trimIndent() + "\n")
        }

    @Test
    fun `whole byte B_lr without B_lrs gives null including when the second nonzero is on a dropped row`() {
        // Row 0: valid (B_lr=4). Row 1: valid (B_lr=0). Row 2: nmot_w blank and beyond 0.35s hold -> dropped, B_lr=12.
        // Hand count: 2 samples (2500, 2600 rpm), closedLoopActive = [null, null].
        val log = ds1Log(
            "whole_blr",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2500,95,120,4
            0.05,2600,95,130,0
            1.00,,95,130,12
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2600.0), samples.map { it.rpm })
        assertEquals(listOf(null, null), samples.map { it.closedLoopActive })
    }

    @Test
    fun `whole byte B_lr is detected when the second nonzero is on a row with blank timestamp`() {
        // Row 0: t=0.00, B_lr=4. Row 1: blank timestamp (dropped), B_lr=12 (second nonzero). Row 2: t=0.10, B_lr=0.
        // Hand count: 2 samples (2500, 2700 rpm), closedLoopActive = [null, null].
        val log = ds1Log(
            "whole_blr_blank_ts",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2500,95,120,4
            ,2600,95,130,12
            0.10,2700,95,130,0
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2700.0), samples.map { it.rpm })
        assertEquals(listOf(null, null), samples.map { it.closedLoopActive })
    }

    @Test
    fun `whole byte B_lr falls back to a good B_lrs in the same file`() {
        // B_lr = 4, 12 (whole byte -> ignored); B_lrs = 0, 16 (good -> false, true).
        // Hand count: 2 samples with closedLoopActive = [false, true].
        val log = ds1Log(
            "whole_blr_good_blrs",
            "Time(s),nmot_w,wdkba,rl_w,B_lr,B_lrs",
            """
            0.00,2500,95,120,4,0
            0.05,2600,95,130,12,16
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2600.0), samples.map { it.rpm })
        assertEquals(listOf(false, true), samples.map { it.closedLoopActive })
    }

    @Test
    fun `whole byte B_lrs without B_lr gives null`() {
        val log = ds1Log(
            "whole_blrs",
            "Time(s),nmot_w,wdkba,rl_w,B_lrs",
            """
            0.00,2500,95,120,2
            0.05,2600,95,130,6
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(null, null), samples.map { it.closedLoopActive })
    }

    @Test
    fun `zero and a single nonzero B_lr below or above half reads as false and true`() {
        // File A: 0 and 16 -> false, true. File B: 0 and 0.25 (< 0.5) -> false, true.
        // Hand count: 4 samples -> [false, true, false, true].
        val mask16 = ds1Log(
            "blr_16",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2500,95,120,0
            0.05,2600,95,130,16
            """
        )
        val quarter = ds1Log(
            "blr_quarter",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2700,95,120,0
            0.05,2800,95,130,0.25
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(mask16, quarter), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2600.0, 2700.0, 2800.0), samples.map { it.rpm })
        assertEquals(listOf(false, true, false, true), samples.map { it.closedLoopActive })
    }

    @Test
    fun `pooled whole byte file does not spoil the other MED17 file's closedLoopActive`() {
        // whole.csv: B_lr 4 and 12 -> [null, null]. good.csv: B_lr 0 and 16 -> [false, true].
        val whole = ds1Log(
            "pool_whole",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2500,95,120,4
            0.05,2600,95,130,12
            """
        )
        val good = ds1Log(
            "pool_good",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2700,95,120,0
            0.05,2800,95,130,16
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(whole, good), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2600.0, 2700.0, 2800.0), samples.map { it.rpm })
        assertEquals(listOf(null, null, false, true), samples.map { it.closedLoopActive })
    }

    // Verify-Guard: pins standard 0 and 1 B_lr in MED17 PlantLogLoader
    @Test
    fun `standard zero and one B_lr maps to false and true in MED17 PlantLogLoader`() {
        val log = ds1Log(
            "binary",
            "Time(s),nmot_w,wdkba,rl_w,B_lr",
            """
            0.00,2500,95,120,0
            0.05,2600,95,130,1
            """
        )

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(false, true), samples.map { it.closedLoopActive })
    }
}
