package domain.model.openloopfueling

import data.contract.Me7LogFileContract.Header as H
import data.parser.me7log.Me7LogParser
import domain.model.openloopfueling.align.OpenLoopPullFilter
import domain.model.openloopfueling.align.OpenLoopPulls
import domain.model.openloopfueling.util.Me7LogUtil
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #678: Open-loop MAF pull detection on parsed ME7 logs with whole-byte, single-nonzero (16),
 * and standard 0/1 B_lr columns, plus per-file good + whole-byte loading.
 */
class OpenLoopFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private val olHeader = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,mshfm_w,lamsbg_w,ti_b1"

    private val pullFilter = OpenLoopPullFilter(
        minThrottleAngle = 80.0,
        minRpm = 2500.0,
        minPointsMe7 = 3,
        minPointsAfr = 3,
        maxAfr = 14.0,
    )

    private fun olFile(name: String, rows: String): File =
        File(dir, name).apply {
            writeText("Logfile created by ME7-Logger v1.20\n$olHeader\n" + rows.trimIndent() + "\n")
        }

    @Test
    fun `whole byte B_lr file is left out with lacks B_lr reason and produces no open loop pulls`() {
        // 5 WOT rows with B_lr = 0, 4, 12, 0, 0 -> whole byte -> parser drops the file and names B_lr.
        // Hand count: 0 pulls from this file; noUsableDataReason names the file and B_lr.
        val whole = olFile(
            "ol_whole.csv",
            """
            0.0,3000,1.0,1.0,3.2,95,0,150,120,0.85,8.0
            0.1,3200,1.0,1.0,3.3,95,4,155,125,0.85,8.2
            0.2,3400,1.0,1.0,3.4,95,12,160,130,0.85,8.4
            0.3,3600,1.0,1.0,3.5,95,0,165,135,0.85,8.6
            0.4,3800,1.0,1.0,3.6,95,0,170,140,0.85,8.8
            """
        )

        val parser = Me7LogParser()
        val parsed = parser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, whole)
        val pulls = OpenLoopPulls.inMe7Log(parsed, pullFilter)

        assertEquals(0, pulls.size)
        assertEquals(mapOf("ol_whole.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), parser.filesWithoutColumns)
        assertTrue(
            Me7LogParser.noUsableDataReason("test", parser.filesWithoutColumns).contains("ol_whole.csv lacks B_lr"),
        )
    }

    @Test
    fun `per file open loop reads the good file pull and reports the whole byte file as lacking B_lr`() {
        // Good file: rows 0..1 closed loop (B_lr=16), rows 2..5 open loop WOT (B_lr=0, 4 points >= minPointsMe7=3), row 6 throttle closed -> 1 pull.
        // Whole-byte file: B_lr has 4 and 8 -> left out with lacking B_lr.
        val good = olFile(
            "good_pull.csv",
            """
            0.0,2600,1.0,1.0,2.5,95,16,120,90,0.95,6.0
            0.1,2800,1.0,1.0,2.7,95,16,130,95,0.95,6.5
            0.2,3000,1.0,1.0,3.2,95,0,150,120,0.85,8.0
            0.3,3200,1.0,1.0,3.4,95,0,155,125,0.85,8.2
            0.4,3400,1.0,1.0,3.6,95,0,160,130,0.85,8.4
            0.5,3600,1.0,1.0,3.8,95,0,165,135,0.85,8.6
            0.6,3700,1.0,1.0,2.0,10,16,40,30,1.00,2.5
            """
        )
        val bad = olFile(
            "bad_pull.csv",
            """
            0.0,3000,1.0,1.0,3.2,95,4,150,120,0.85,8.0
            0.1,3200,1.0,1.0,3.4,95,8,155,125,0.85,8.2
            0.2,3400,1.0,1.0,3.6,95,0,160,130,0.85,8.4
            0.3,3600,1.0,1.0,3.8,95,0,165,135,0.85,8.6
            """
        )

        val loadedPulls = mutableListOf<List<Map<H, List<Double>>>>()
        val missingReasons = mutableMapOf<String, List<H>>()
        for (file in listOf(good, bad)) {
            val parser = Me7LogParser()
            val parsed = parser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file)
            if (parsed.getValue(H.TIME_STAMP_COLUMN_HEADER).isEmpty()) {
                missingReasons.putAll(parser.filesWithoutColumns)
            } else {
                loadedPulls += OpenLoopPulls.inMe7Log(parsed, pullFilter)
            }
        }

        assertEquals(1, loadedPulls.size)
        assertEquals(1, loadedPulls[0].size)
        assertEquals(listOf(3000.0, 3200.0, 3400.0, 3600.0), loadedPulls[0][0].getValue(H.RPM_COLUMN_HEADER))
        assertEquals(mapOf("bad_pull.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), missingReasons)
    }

    @Test
    fun `Me7LogUtil treats any nonzero B_lr as on when matching lambda control enabled`() {
        // Rows 0..3 have B_lr=16 (on), throttle=95, rpm>=3000; row 4 throttle=10 ends the segment.
        // Hand count: 1 pull matched when lambdaControlEnabled = 1.0 (any nonzero is on).
        val file = olFile(
            "cl_nonzero16.csv",
            """
            0.0,3000,1.0,1.0,3.2,95,16,150,120,0.85,8.0
            0.1,3200,1.0,1.0,3.4,95,16,155,125,0.85,8.2
            0.2,3400,1.0,1.0,3.6,95,16,160,130,0.85,8.4
            0.3,3600,1.0,1.0,3.8,95,16,165,135,0.85,8.6
            0.4,3700,1.0,1.0,2.0,10,0,40,30,1.00,2.5
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file)
        val matched = Me7LogUtil.findMe7Logs(parsed, 80.0, 1.0, 2500.0, 3)

        assertEquals(1, matched.size)
        assertEquals(listOf(3000.0, 3200.0, 3400.0, 3600.0), matched[0].getValue(H.RPM_COLUMN_HEADER))
    }

    // Verify-Guard: pins that OpenLoopPulls finds the B_lr=0 pull when active rows hold 16
    @Test
    fun `open loop finds the pull where B_lr is zero in a zero and sixteen log`() {
        // Row 0 closed loop (16), rows 1..4 open loop (0), row 5 throttle drops -> 1 pull starting at 3000 rpm.
        val file = olFile(
            "ol_0_16.csv",
            """
            0.0,2800,1.0,1.0,2.8,95,16,130,100,0.95,6.5
            0.1,3000,1.0,1.0,3.2,95,0,150,120,0.85,8.0
            0.2,3200,1.0,1.0,3.4,95,0,155,125,0.85,8.2
            0.3,3400,1.0,1.0,3.6,95,0,160,130,0.85,8.4
            0.4,3600,1.0,1.0,3.8,95,0,165,135,0.85,8.6
            0.5,3700,1.0,1.0,2.0,10,16,40,30,1.00,2.5
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file)
        val pulls = OpenLoopPulls.inMe7Log(parsed, pullFilter)

        assertEquals(1, pulls.size)
        assertEquals(listOf(3000.0, 3200.0, 3400.0, 3600.0), pulls[0].getValue(H.RPM_COLUMN_HEADER))
    }

    // Verify-Guard: pins standard 0 and 1 open-loop pull detection
    @Test
    fun `open loop finds the pull where B_lr is zero in a standard zero and one log`() {
        val file = olFile(
            "ol_0_1.csv",
            """
            0.0,2800,1.0,1.0,2.8,95,1,130,100,0.95,6.5
            0.1,3000,1.0,1.0,3.2,95,0,150,120,0.85,8.0
            0.2,3200,1.0,1.0,3.4,95,0,155,125,0.85,8.2
            0.3,3400,1.0,1.0,3.6,95,0,160,130,0.85,8.4
            0.4,3600,1.0,1.0,3.8,95,0,165,135,0.85,8.6
            0.5,3700,1.0,1.0,2.0,10,1,40,30,1.00,2.5
            """
        )

        val parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, file)
        val pulls = OpenLoopPulls.inMe7Log(parsed, pullFilter)

        assertEquals(1, pulls.size)
        assertEquals(listOf(3000.0, 3200.0, 3400.0, 3600.0), pulls[0].getValue(H.RPM_COLUMN_HEADER))
    }
}
