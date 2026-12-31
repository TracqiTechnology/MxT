package domain.model.closedloopfueling

import data.contract.Me7LogFileContract
import data.contract.Me7LogFileContract.Header as H
import data.parser.me7log.Me7LogParser
import domain.math.map.Map3d
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #678: Closed-loop MAF correction accepts any single nonzero B_lr as on,
 * and handles per-file whole-byte / absent B_sa via NaN alignment without
 * spoiling good files or dropping rows on NaN neighbours.
 */
class ClosedLoopFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private val mlhfm = Map3d(
        xAxis = emptyArray(),
        yAxis = arrayOf(1.0, 2.0, 3.0),
        zAxis = arrayOf(arrayOf(20.0), arrayOf(60.0), arrayOf(120.0)),
    )

    private fun csv(name: String, header: String, rows: String): File =
        File(dir, name).apply {
            writeText("Logfile created by ME7-Logger v1.20\n$header\n" + rows.trimIndent() + "\n")
        }

    private fun runManager(logMap: Map<H, List<Double>>): ClosedLoopFuelingCorrection {
        val manager = ClosedLoopFuelingCorrectionManager(
            minThrottleAngle = 5.0,
            minRpm = 1000.0,
            maxDerivative = 10.0,
        )
        manager.correct(logMap, mlhfm)
        return manager.closedLoopMlhfmCorrection!!
    }

    @Test
    fun `whole byte optional flags filter only the good file in pooled MAF and none on their own`() {
        val base = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w"
        for (flag in H.entries.filter { it.defaultHeader.startsWith("B_") && it != H.LAMBDA_CONTROL_ACTIVE_HEADER && it != H.FUEL_CUT_ACTIVE_HEADER }) {
            val label = flag.defaultHeader
            val good = csv(
                "good.csv", "$base,$label",
                """
                0.0,2100,1.02,1.00,2.0,25,1,55,0
                0.5,2200,1.02,1.00,2.0,25,1,55,16
                1.0,2300,1.02,1.00,2.0,25,1,55,0
                """,
            )
            val bad = csv(
                "whole.csv", "$base,$label",
                """
                0.0,2500,1.02,1.00,2.0,25,1,55,4
                0.5,2600,1.02,1.00,2.0,25,1,55,12
                1.0,2700,1.02,1.00,2.0,25,1,55,4
                """,
            )
            val parser = Me7LogParser()
            val type = Me7LogParser.LogType.CLOSED_LOOP
            val pooled = runManager(parser.parseLogFiles(type, listOf(good, bad)) { _, _ -> })
            val pooledReport = pooled.sampleFilterReports.single { it.channel == label }
            assertTrue(pooledReport.applied, label)
            assertEquals(1, pooledReport.removed, label)
            // The derivative skips the first row of each file. Only 2200 rpm is flagged.
            assertEquals(listOf(2300.0, 2600.0, 2700.0), pooled.samples.map { it.rpm }, label)

            val single = runManager(parser.parseLogFile(type, bad))
            val singleReport = single.sampleFilterReports.single { it.channel == label }
            assertFalse(singleReport.applied, label)
            assertEquals(0, singleReport.removed, label)
            assertEquals(listOf(2600.0, 2700.0), single.samples.map { it.rpm }, label)
        }
    }

    @Test
    fun `closed loop accepts rows when B_lr uses zero and a single nonzero value other than one`() {
        // 5 rows total; manager starts at idx=1 (derivative uses pairs (idx-1, idx)).
        // idx=1: B_lr=16 (accepted), idx=2: B_lr=0 (open loop, dropped),
        // idx=3: B_lr=16 (accepted), idx=4: B_lr=16 (accepted).
        // Hand count: 3 accepted samples at 2.0 V.
        val file = csv(
            "cl_blr16.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w",
            """
            0.0,2500,1.05,1.00,2.0,25,16,55
            0.5,2500,1.05,1.00,2.0,25,16,55
            1.0,2500,1.05,1.00,2.0,25,0,55
            1.5,2500,1.05,1.00,2.0,25,16,55
            2.0,2500,1.05,1.00,2.0,25,16,55
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, file)
        val result = runManager(parsed)

        assertEquals(3, result.samples.size)
        assertEquals(listOf(2.0, 2.0, 2.0), result.samples.map { it.voltage })
    }

    // Verify-Guard: pins that standard 0 and 1 B_lr keeps accepting the 1 rows
    @Test
    fun `closed loop keeps accepting standard zero and one B_lr rows`() {
        // idx=1: B_lr=1 (accepted), idx=2: B_lr=0 (dropped), idx=3: B_lr=1 (accepted).
        // Hand count: 2 accepted samples.
        val file = csv(
            "cl_blr01.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w",
            """
            0.0,2500,1.05,1.00,2.0,25,1,55
            0.5,2500,1.05,1.00,2.0,25,1,55
            1.0,2500,1.05,1.00,2.0,25,0,55
            1.5,2500,1.05,1.00,2.0,25,1,55
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, file)
        val result = runManager(parsed)

        assertEquals(2, result.samples.size)
    }

    @Test
    fun `pooled B_sa filters only the good file and leaves whole byte and columnless files intact`() {
        // File 1 (no B_sa): 3 rows (idx 0,1,2 -> idx 1 and 2 evaluated, both accepted = 2 samples, rpm 2100).
        // File 2 (good B_sa with 0 and 16): 6 rows (row 0 at t=0.0 is a file-boundary row skipped by derivative):
        //   row 0 (t=0.0, B_sa=0):  file-boundary row (dt < 0 -> derivative = +Inf, skipped)
        //   row 1 (t=0.2, B_sa=16): fuel cut -> removed (1)
        //   row 2 (t=0.5, B_sa=0):  falling edge 16->0 sets lastFuelCutEnd=0.5; 0.5-0.5 < 2.0 -> removed (2)
        //   row 3 (t=1.5, B_sa=0):  1.5-0.5 = 1.0 < 2.0 -> removed (3)
        //   row 4 (t=2.6, B_sa=0):  2.6-0.5 = 2.1 >= 2.0 -> accepted (rpm 2200)
        //   row 5 (t=3.0, B_sa=0):  settled -> accepted (rpm 2200)
        // File 3 (whole-byte B_sa: 4 on rows 0..1, 0 on row 2, 12 on a dropped row with blank nmot):
        //   row 0 (t=0.0, B_sa=4 -> NaN): file-boundary row (skipped by derivative)
        //   row 1 (t=0.5, B_sa=4 -> NaN): nonzero before blanking -> must be ACCEPTED (rpm 2300)
        //   row 2 (t=1.0, B_sa=0 -> NaN): accepted (rpm 2300)
        //   row 3 (t=1.5, nmot blank, B_sa=12): dropped by parser, still marks B_sa as whole byte
        // Hand count:
        //   accepted: 2 (file 1) + 2 (file 2) + 2 (file 3) = 6 accepted samples
        //   fuel-cut report: applied = true, removed = 3 (all from file 2)
        val noBsa = csv(
            "no_bsa.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w",
            """
            0.0,2100,1.02,1.00,2.0,25,1,55
            0.5,2100,1.02,1.00,2.0,25,1,55
            1.0,2100,1.02,1.00,2.0,25,1,55
            """
        )
        val goodBsa = csv(
            "good_bsa.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,B_sa",
            """
            0.0,2200,1.02,1.00,2.0,25,1,55,0
            0.2,2200,1.02,1.00,2.0,25,1,55,16
            0.5,2200,1.02,1.00,2.0,25,1,55,0
            1.5,2200,1.02,1.00,2.0,25,1,55,0
            2.6,2200,1.02,1.00,2.0,25,1,55,0
            3.0,2200,1.02,1.00,2.0,25,1,55,0
            """
        )
        val wholeBsa = csv(
            "whole_bsa.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,B_sa",
            """
            0.0,2300,1.02,1.00,2.0,25,1,55,4
            0.5,2300,1.02,1.00,2.0,25,1,55,4
            1.0,2300,1.02,1.00,2.0,25,1,55,0
            1.5,,1.02,1.00,2.0,25,1,55,12
            """
        )

        val parsed = Me7LogParser().parseLogFiles(
            Me7LogParser.LogType.CLOSED_LOOP,
            listOf(noBsa, goodBsa, wholeBsa),
        ) { _, _ -> }
        val result = runManager(parsed)

        val fuelCutReport = result.sampleFilterReports.first { it.channel == Me7LogFileContract.FUEL_CUT_ACTIVE_LABEL }
        assertTrue(fuelCutReport.applied, "Settled after fuel cut must be applied when one file has usable B_sa")
        assertEquals(3, fuelCutReport.removed)
        assertEquals(6, result.samples.size)
        assertEquals(2, result.samples.count { it.rpm == 2100.0 })
        assertEquals(2, result.samples.count { it.rpm == 2200.0 })
        assertEquals(2, result.samples.count { it.rpm == 2300.0 })
    }

    @Test
    fun `single file with whole byte B_sa reports fuel cut filter not applied and keeps all rows`() {
        // 4 rows: B_sa = 4, 8, 0, 4 -> whole byte -> not applied, idx 1..3 (3 rows) all accepted.
        val wholeBsa = csv(
            "only_whole_bsa.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,B_sa",
            """
            0.0,2500,1.02,1.00,2.0,25,1,55,4
            0.5,2500,1.02,1.00,2.0,25,1,55,8
            1.0,2500,1.02,1.00,2.0,25,1,55,0
            1.5,2500,1.02,1.00,2.0,25,1,55,4
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, wholeBsa)
        val result = runManager(parsed)

        val fuelCutReport = result.sampleFilterReports.first { it.channel == Me7LogFileContract.FUEL_CUT_ACTIVE_LABEL }
        assertFalse(fuelCutReport.applied)
        assertEquals(0, fuelCutReport.removed)
        assertEquals(3, result.samples.size)
    }

    @Test
    fun `whole byte B_sa with a blank cell keeps the middle row in closed loop correction`() {
        // 4 rows with valid required cells and B_sa = 4, blank, 12, 0.
        // idx=1 (2600 rpm, blank B_sa), idx=2 (2700 rpm, B_sa=12), idx=3 (2800 rpm, B_sa=0) must all be accepted.
        val wholeBsa = csv(
            "whole_bsa_blank_cell.csv",
            "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,B_sa",
            """
            0.0,2500,1.02,1.00,2.0,25,1,55,4
            0.5,2600,1.02,1.00,2.0,25,1,55,
            1.0,2700,1.02,1.00,2.0,25,1,55,12
            1.5,2800,1.02,1.00,2.0,25,1,55,0
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, wholeBsa)
        val result = runManager(parsed)

        val fuelCutReport = result.sampleFilterReports.first { it.channel == Me7LogFileContract.FUEL_CUT_ACTIVE_LABEL }
        assertFalse(fuelCutReport.applied)
        assertEquals(listOf(2600.0, 2700.0, 2800.0), result.samples.map { it.rpm })
    }

    @Test
    fun `a NaN B_sa neighbour neither starts nor ends the settle window`() {
        // Hand-built map with monotonic timestamps:
        // idx 0 (t=0.0): NaN
        // idx 1 (t=0.5): 0.0 -> prev is NaN, must NOT start settle window -> ACCEPTED (1)
        // idx 2 (t=1.0): 1.0 -> fuel cut -> REMOVED (1)
        // idx 3 (t=1.5): 0.0 -> falling edge 1->0, lastFuelCutEnd = 1.5 -> REMOVED (2)
        // idx 4 (t=2.0): NaN -> unknown B_sa -> ACCEPTED (2), and must NOT end the settle window
        // idx 5 (t=2.5): 0.0 -> 2.5 - 1.5 = 1.0 < 2.0 -> still in settle window -> REMOVED (3)
        // idx 6 (t=3.6): 0.0 -> 3.6 - 1.5 = 2.1 >= 2.0 -> settled -> ACCEPTED (3)
        val n = 7
        val map = mapOf(
            H.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.5, 1.0, 1.5, 2.0, 2.5, 3.6),
            H.RPM_COLUMN_HEADER to List(n) { 2500.0 },
            H.STFT_COLUMN_HEADER to List(n) { 1.02 },
            H.LTFT_COLUMN_HEADER to List(n) { 1.0 },
            H.MAF_VOLTAGE_HEADER to List(n) { 2.0 },
            H.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 25.0 },
            H.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 1.0 },
            H.ENGINE_LOAD_HEADER to List(n) { 55.0 },
            H.FUEL_CUT_ACTIVE_HEADER to listOf(Double.NaN, 0.0, 1.0, 0.0, Double.NaN, 0.0, 0.0),
        )

        val result = runManager(map)
        val fuelCutReport = result.sampleFilterReports.first { it.channel == Me7LogFileContract.FUEL_CUT_ACTIVE_LABEL }

        assertTrue(fuelCutReport.applied)
        assertEquals(3, fuelCutReport.removed)
        assertEquals(3, result.samples.size)
    }
}
