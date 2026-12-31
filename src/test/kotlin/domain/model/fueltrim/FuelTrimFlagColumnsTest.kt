package domain.model.fueltrim

import data.contract.Med17LogFileContract
import data.parser.med17log.Med17LogParser
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #678: MED17 Fuel Trim judges B_lr, B_lrs, and B_sa per file before rows are dropped,
 * reads any single nonzero value as active, chooses B_lr vs B_lrs per source file,
 * and reports unusable flags in missingChannels.
 */
class FuelTrimFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private val rpmBins = doubleArrayOf(2500.0)
    private val loadBins = doubleArrayOf(60.0)

    private fun ds1File(name: String, header: String, rows: String): File =
        File(dir, name).apply {
            writeText("DS1 firmware:test,MED17\n$header\n" + rows.trimIndent() + "\n")
        }

    private fun analyze(files: List<File>): FuelTrimDiagnosticResult {
        val parsed = Med17LogParser().parseLogFiles(Med17LogParser.LogType.FUEL_TRIM, files) { _, _ -> }
        return FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = parsed,
            rpmBins = rpmBins,
            loadBins = loadBins,
            settings = FuelTrimSettings(minimumSamples = 1, trimThresholdPercent = 1.0),
        )
    }

    @Test
    fun `whole byte B_lr without B_lrs leaves closed loop filter unapplied and lists B_lr missing`() {
        // Row 0: B_lr=4 (valid). Row 1: B_lr=0 (valid). Row 2: B_lr=4 (valid).
        // Row 3: frm_w blank (dropped by parser), B_lr=12 (second nonzero -> whole byte).
        // Hand count: 3 accepted rows (none filtered as open loop), closed-loop stat not applied,
        // missingChannels contains B_lr.
        val file = ds1File(
            "whole_blr.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr",
            """
            0.0,2500,60,1.04,4
            1.0,2500,60,1.04,0
            2.0,2500,60,1.04,4
            3.0,2500,60,,12
            """
        )

        val result = analyze(listOf(file))
        val clStat = result.filterStats.first { it.label == "Closed loop" }

        assertFalse(clStat.channelPresent)
        assertNull(clStat.channelUsed)
        assertEquals(0, clStat.samplesRemoved)
        assertEquals(3, result.diagnostics[0][0].sampleCount)
        assertTrue(Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL in result.missingChannels)
    }

    @Test
    fun `whole byte B_lr with good B_lrs falls back to B_lrs and removes open loop rows`() {
        // 4 rows: B_lr = 4, 12, 4, 0 (whole byte -> NaN); B_lrs = 16, 0, 16, 16 (good: 0 and 16).
        // Row 0 (t=0.0, B_lrs=16): file starts in closed loop -> kept (1).
        // Row 1 (t=1.0, B_lrs=0): open loop -> removed by closed-loop filter (1).
        // Row 2 (t=2.0, B_lrs=16): rising edge 0->16 at t=2.0 -> removed by 2s TVLRA settle (1).
        // Row 3 (t=4.5, B_lrs=16): 4.5 - 2.0 = 2.5 >= 2.0 -> settled -> kept (2).
        // Hand count: 2 accepted samples, 1 open-loop removed, 1 settle removed, channelUsed = B_lrs,
        // B_lr NOT in missingChannels because B_lrs covers closed loop.
        val file = ds1File(
            "whole_blr_good_blrs.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr,B_lrs",
            """
            0.0,2500,60,1.04,4,16
            1.0,2500,60,1.04,12,0
            2.0,2500,60,1.04,4,16
            4.5,2500,60,1.04,0,16
            """
        )

        val result = analyze(listOf(file))
        val clStat = result.filterStats.first { it.label == "Closed loop" }
        val settleStat = result.filterStats.first { it.label.startsWith("Lambda control settle") }

        assertTrue(clStat.channelPresent)
        assertEquals(Med17LogFileContract.LAMBDA_CONTROL_CONTINUOUS_LABEL, clStat.channelUsed)
        assertEquals(1, clStat.samplesRemoved)
        assertEquals(1, settleStat.samplesRemoved)
        assertEquals(2, result.diagnostics[0][0].sampleCount)
        assertFalse(Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL in result.missingChannels)
    }

    @Test
    fun `whole byte B_sa produces no fuel cut removals and lists B_sa missing`() {
        // Row 0: B_sa=4, Row 1: B_sa=0, Row 2: rl_w blank (dropped), B_sa=12 (second nonzero -> whole byte).
        // Hand count: 2 accepted rows, fuel-cut filter not applied, 0 removed, B_sa in missingChannels.
        val file = ds1File(
            "whole_bsa.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_sa",
            """
            0.0,2500,60,1.04,4
            0.5,2500,60,1.04,0
            1.0,2500,,1.04,12
            """
        )

        val result = analyze(listOf(file))
        val saStat = result.filterStats.first { it.label == "Fuel cut" }

        assertFalse(saStat.channelPresent)
        assertEquals(0, saStat.samplesRemoved)
        assertEquals(2, result.diagnostics[0][0].sampleCount)
        assertTrue(Med17LogFileContract.FUEL_CUT_LABEL in result.missingChannels)
    }

    @Test
    fun `whole byte B_lr and B_sa are detected when the second nonzero is on a row with blank timestamp`() {
        // Row 0: t=0.0, B_lr=4, B_sa=4 (accepted).
        // Row 1: blank timestamp (dropped by parser), B_lr=12, B_sa=12 (second nonzero marks both whole byte).
        // Row 2: t=1.0, B_lr=0, B_sa=0 (accepted).
        // Hand count: 2 accepted samples, neither closed-loop nor fuel-cut filter applied, both in missingChannels.
        val file = ds1File(
            "blank_ts_whole_flags.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr,B_sa",
            """
            0.0,2500,60,1.04,4,4
            ,2500,60,1.04,12,12
            1.0,2500,60,1.04,0,0
            """
        )

        val result = analyze(listOf(file))
        val clStat = result.filterStats.first { it.label == "Closed loop" }
        val saStat = result.filterStats.first { it.label == "Fuel cut" }

        assertFalse(clStat.channelPresent)
        assertFalse(saStat.channelPresent)
        assertEquals(2, result.diagnostics[0][0].sampleCount)
        assertTrue(Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL in result.missingChannels)
        assertTrue(Med17LogFileContract.FUEL_CUT_LABEL in result.missingChannels)
    }

    @Test
    fun `zero and sixteen on B_lr treats sixteen as closed loop including bank imbalance`() {
        // 4 rows: B_lr = 16, 16, 0, 16 (at t=0, 1, 2, 5 — t=5 is rising edge so settle removes it? Wait:
        // let's put t=0 (16), t=1 (16), t=2 (16), t=3 (0) so rising edge doesn't complicate, and check bank imbalance too).
        // Row 0 (t=0, B_lr=16, b1=1.08, b2=1.00): kept (1)
        // Row 1 (t=1, B_lr=16, b1=1.08, b2=1.00): kept (2)
        // Row 2 (t=2, B_lr=16, b1=1.08, b2=1.00): kept (3)
        // Row 3 (t=3, B_lr=0,  b1=1.00, b2=1.00): open loop -> removed (1)
        // Hand count: 3 accepted samples, 1 open-loop removed, bank imbalance warning emitted (8% > 2%).
        val file = ds1File(
            "blr_16.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr,fr_w_b1,fr_w_b2",
            """
            0.0,2500,60,1.04,16,1.08,1.00
            1.0,2500,60,1.04,16,1.08,1.00
            2.0,2500,60,1.04,16,1.08,1.00
            3.0,2500,60,1.04,0,1.00,1.00
            """
        )

        val result = analyze(listOf(file))
        val clStat = result.filterStats.first { it.label == "Closed loop" }

        assertTrue(clStat.channelPresent)
        assertEquals(Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL, clStat.channelUsed)
        assertEquals(1, clStat.samplesRemoved)
        assertEquals(3, result.diagnostics[0][0].sampleCount)
        assertTrue(result.warnings.any { it.contains("Bank imbalance detected") })
    }

    @Test
    fun `pooled files choose closed loop source per file so file B falls back to B_lrs while file A uses B_lr`() {
        // File A: good B_lr (1, 0, 1 at t=0, 1, 5 -> 1 kept at t=0, 1 open loop at t=1, 1 settle at t=5? No:
        // keep it crisp: File A t=0 B_lr=1, t=1 B_lr=1, t=2 B_lr=0 -> 2 kept, 1 open loop removed).
        // File B: whole-byte B_lr (4, 12, 4) + good B_lrs (16, 0, 0) at t=0, 1, 2 -> 1 kept, 2 open loop removed.
        // Hand count: total 6 rows -> 3 accepted, 3 open-loop removed, channelUsed stays B_lr (file A used it).
        val fileA = ds1File(
            "file_a.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr",
            """
            0.0,2500,60,1.04,1
            1.0,2500,60,1.04,1
            2.0,2500,60,1.04,0
            """
        )
        val fileB = ds1File(
            "file_b.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr,B_lrs",
            """
            0.0,2500,60,1.04,4,16
            1.0,2500,60,1.04,12,0
            2.0,2500,60,1.04,4,0
            """
        )

        val result = analyze(listOf(fileA, fileB))
        val clStat = result.filterStats.first { it.label == "Closed loop" }

        assertTrue(clStat.channelPresent)
        assertEquals(Med17LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL, clStat.channelUsed)
        assertEquals(3, clStat.samplesRemoved)
        assertEquals(3, result.diagnostics[0][0].sampleCount)
    }

    // Verify-Guard: pins standard 0 and 1 B_lr and B_sa behavior in Fuel Trim
    @Test
    fun `standard zero and one B_lr and B_sa keep filtering as before`() {
        // Row 0 (t=0, B_lr=1, B_sa=0): kept (1)
        // Row 1 (t=1, B_lr=0, B_sa=0): open loop removed (1)
        // Row 2 (t=2, B_lr=1, B_sa=1): rising edge B_lr 0->1 -> settle removed (1)
        // Row 3 (t=5, B_lr=1, B_sa=1): fuel cut removed (1)
        // Row 4 (t=6, B_lr=1, B_sa=0): fuel cut settle removed (1)
        // Row 5 (t=9, B_lr=1, B_sa=0): settled -> kept (2)
        // Hand count: 2 accepted samples, 1 open loop, 1 fuel cut, 1 fuel-cut settle.
        val file = ds1File(
            "binary_ft.csv",
            "Time(s),nmot_w,rl_w,frm_w,B_lr,B_sa",
            """
            0.0,2500,60,1.04,1,0
            1.0,2500,60,1.04,0,0
            2.0,2500,60,1.04,1,1
            5.0,2500,60,1.04,1,1
            6.0,2500,60,1.04,1,0
            9.0,2500,60,1.04,1,0
            """
        )

        val result = analyze(listOf(file))
        val clStat = result.filterStats.first { it.label == "Closed loop" }
        val saStat = result.filterStats.first { it.label == "Fuel cut" }
        val saSettleStat = result.filterStats.first { it.label.startsWith("Fuel cut settle") }

        assertEquals(1, clStat.samplesRemoved)
        assertEquals(1, saStat.samplesRemoved)
        assertEquals(1, saSettleStat.samplesRemoved)
        assertEquals(2, result.diagnostics[0][0].sampleCount)
    }
}
