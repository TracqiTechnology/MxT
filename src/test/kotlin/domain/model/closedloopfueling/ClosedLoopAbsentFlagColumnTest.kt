package domain.model.closedloopfueling

import data.contract.Me7LogFileContract.Header as H
import data.parser.me7log.Me7LogParser
import domain.math.map.Map3d
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #696: a file that lacks an optional flag column switches that filter off for its own rows only. */
class ClosedLoopAbsentFlagColumnTest {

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

    @Test
    fun `a file without the flag column leaves the pooled MAF filter on for the file that logs it`() {
        val base = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w"
        for (flag in listOf(H.CANISTER_PURGE_ACTIVE_HEADER, H.FULL_LOAD_ENRICHMENT_HEADER, H.CATALYST_HEATING_HEADER)) {
            val label = flag.defaultHeader
            val good = csv(
                "good.csv", "$base,$label",
                """
                0.0,2100,1.02,1.00,2.0,25,1,55,0
                0.5,2200,1.02,1.00,2.0,25,1,55,16
                1.0,2300,1.02,1.00,2.0,25,1,55,0
                """,
            )
            val without = csv(
                "without.csv", base,
                """
                0.0,2500,1.02,1.00,2.0,25,1,55
                0.5,2600,1.02,1.00,2.0,25,1,55
                1.0,2700,1.02,1.00,2.0,25,1,55
                """,
            )
            for (files in listOf(listOf(good, without), listOf(without, good))) {
                val logMap = Me7LogParser().parseLogFiles(Me7LogParser.LogType.CLOSED_LOOP, files) { _, _ -> }
                val manager = ClosedLoopFuelingCorrectionManager(minThrottleAngle = 5.0, minRpm = 1000.0, maxDerivative = 10.0)
                manager.correct(logMap, mlhfm)
                val result = manager.closedLoopMlhfmCorrection!!
                val report = result.sampleFilterReports.single { it.channel == label }
                assertTrue(report.applied, label)
                // The derivative skips the first row of each file. Only 2200 rpm is flagged.
                assertEquals(1, report.removed, label)
                assertEquals(listOf(2300.0, 2600.0, 2700.0), result.samples.map { it.rpm }.sorted(), label)
            }
        }
    }
}
