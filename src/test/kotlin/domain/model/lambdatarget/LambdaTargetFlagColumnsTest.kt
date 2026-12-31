package domain.model.lambdatarget

import data.adapter.ParserLogSessionRepository
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import domain.port.DefaultDispatcherProvider
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #678: Lambda Target (ME7) only reads RPM, throttle, and wideband lambda from open-loop logs,
 * so a whole-byte B_lr column must not drop its wideband dots, while MAF open loop still leaves
 * out that same whole-byte file with the lacking-B_lr reason and a file missing the B_lr column
 * keeps producing no dots.
 */
class LambdaTargetFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private val fullHeader = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,mshfm_w,lamsbg_w,ti_b1,lamsoni_w"
    private val headerWithoutBlr = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,rl_w,mshfm_w,lamsbg_w,ti_b1,lamsoni_w"

    private fun me7File(name: String, header: String, rows: String): File =
        File(dir, name).apply {
            writeText(
                "Logfile created by ME7-Logger v1.20\n" +
                    "$header\n" +
                    rows.trimIndent() + "\n"
            )
        }

    // Verify-Guard: pins that Lambda Target keeps the same ME7 wideband dots whether B_lr is 0/1 or whole byte
    @Test
    fun `same ME7 drive with zero-one or whole-byte B_lr gives the same Lambda Target dots`() {
        // Row 0: 3200 rpm, throttle 95% (>= 80% WOT), wideband 0.84 -> dot (3200.0, 0.84).
        // Row 1: 3600 rpm, throttle 96% (>= 80% WOT), wideband 0.82 -> dot (3600.0, 0.82).
        // Row 2: 2800 rpm, throttle 30% (< 80% WOT),  wideband 1.00 -> excluded.
        // Hand count: 2 dots [(3200.0, 0.84), (3600.0, 0.82)] for both the 0/1 and whole-byte B_lr files.
        val binaryBlr = me7File(
            "drive_01.csv",
            fullHeader,
            """
            0.00,3200,1.00,1.00,3.2,95,0,150,120,0.85,8.0,0.84
            0.10,3600,1.00,1.00,3.5,96,0,160,135,0.83,8.5,0.82
            0.20,2800,1.00,1.00,2.2,30,1,55,45,1.00,3.0,1.00
            """
        )
        val wholeByteBlr = me7File(
            "drive_whole.csv",
            fullHeader,
            """
            0.00,3200,1.00,1.00,3.2,95,4,150,120,0.85,8.0,0.84
            0.10,3600,1.00,1.00,3.5,96,12,160,135,0.83,8.5,0.82
            0.20,2800,1.00,1.00,2.2,30,0,55,45,1.00,3.0,1.00
            """
        )

        val binaryDots = LambdaTargetLogs.readFullThrottleDots(
            platform = EcuPlatform.ME7,
            files = listOf(binaryBlr),
            me7Headers = Me7LogFileContract.DEFAULT_HEADERS,
            med17Headers = emptyMap(),
        )
        val wholeDots = LambdaTargetLogs.readFullThrottleDots(
            platform = EcuPlatform.ME7,
            files = listOf(wholeByteBlr),
            me7Headers = Me7LogFileContract.DEFAULT_HEADERS,
            med17Headers = emptyMap(),
        )

        val expected = listOf(3200.0 to 0.84, 3600.0 to 0.82)
        assertEquals(expected, binaryDots.map { it.rpm to it.lambda })
        assertEquals(expected, wholeDots.map { it.rpm to it.lambda })
        assertEquals(binaryDots, wholeDots)
    }

    @Test
    fun `MAF open loop leaves the whole-byte B_lr file out with the lacks B_lr page reason`() {
        // Same ME7 drive with whole-byte B_lr (4 and 12): MAF open loop must leave it out with the
        // exact lacking-B_lr reason the page emits when B_lr is absent from the header.
        val wholeByteBlr = me7File(
            "drive_whole.csv",
            fullHeader,
            """
            0.00,3200,1.00,1.00,3.2,95,4,150,120,0.85,8.0,0.84
            0.10,3600,1.00,1.00,3.5,96,12,160,135,0.83,8.5,0.82
            0.20,2800,1.00,1.00,2.2,30,0,55,45,1.00,3.0,1.00
            """
        )

        val repo = ParserLogSessionRepository(DefaultDispatcherProvider)
        try {
            val outcome = runBlocking { repo.loadOpenLoopFiles(listOf(wholeByteBlr)) }
            assertEquals(emptyList(), outcome.logs)
            assertEquals(
                listOf(
                    "No usable log data in drive_whole.csv: it lacks B_lr. Column names are set in Setup → Log Headers."
                ),
                outcome.problems,
            )
        } finally {
            repo.close()
        }
    }

    // Verify-Guard: pins that Lambda Target still produces no dots when an ME7 file lacks the B_lr column
    @Test
    fun `Lambda Target still returns no dots for a ME7 file without the B_lr column`() {
        val missingBlr = me7File(
            "drive_no_blr.csv",
            headerWithoutBlr,
            """
            0.00,3200,1.00,1.00,3.2,95,150,120,0.85,8.0,0.84
            0.10,3600,1.00,1.00,3.5,96,160,135,0.83,8.5,0.82
            """
        )

        val dots = LambdaTargetLogs.readFullThrottleDots(
            platform = EcuPlatform.ME7,
            files = listOf(missingBlr),
            me7Headers = Me7LogFileContract.DEFAULT_HEADERS,
            med17Headers = emptyMap(),
        )

        assertEquals(emptyList(), dots)
    }
}
