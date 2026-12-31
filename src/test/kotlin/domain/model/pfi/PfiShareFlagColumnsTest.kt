package domain.model.pfi

import data.parser.med17log.Med17LogParser
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull

/**
 * #678: PFI Share judges B_sa per file via Med17LogParser before rows are dropped,
 * cuts rows at any single nonzero B_sa value, and falls back to injection times when B_sa is a whole byte.
 */
class PfiShareFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private val pfiHeader = "Time(s),nmot_w,InjSys_facPrtnPfiTar,wdkba,B_sa,ti_l,te_l"

    private fun ds1File(name: String, rows: String): File =
        File(dir, name).apply {
            writeText("DS1 firmware:test,MED17\n$pfiHeader\n" + rows.trimIndent() + "\n")
        }

    @Test
    fun `whole byte B_sa keeps real injection rows and still cuts zero injection time rows`() {
        // Row 0 (3000 rpm, pfi=0.40, B_sa=4, ti=4.0, te=3.0): whole-byte B_sa -> ignored, real injection -> KEPT (40%)
        // Row 1 (3500 rpm, pfi=0.90, B_sa=4, ti=0.02, te=0.01): both times <= 0.05 ms -> CUT by injection times
        // Row 2 (nmot_w blank -> dropped by parser, B_sa=12): second nonzero value marks B_sa whole byte
        // Hand count: only the 3000 rpm bucket survives with 40.0%.
        val file = ds1File(
            "pfi_whole.csv",
            """
            0.0,3000,0.40,95,4,4.0,3.0
            0.1,3500,0.90,95,4,0.02,0.01
            0.2,,0.50,95,12,4.0,3.0
            """
        )

        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, file)
        val result = PfiShareCalculator.refineFromLog(parsed)

        assertNotNull(result.loggedRpmAxis)
        assertContentEquals(doubleArrayOf(3000.0), result.loggedRpmAxis)
        assertContentEquals(doubleArrayOf(40.0), result.loggedPfiPercent)
    }

    @Test
    fun `zero and a single nonzero B_sa value cuts the nonzero rows including values below half`() {
        // File A uses 0 and 16: 3000 rpm (B_sa=0, pfi=0.40) kept; 3500 rpm (B_sa=16, pfi=0.90) cut.
        // File B uses 0 and 0.25 (< 0.5): 4000 rpm (B_sa=0, pfi=0.60) kept; 4500 rpm (B_sa=0.25, pfi=0.95) cut.
        // Hand count: File A keeps [3000 -> 40%]; File B keeps [4000 -> 60%].
        val mask16 = ds1File(
            "pfi_16.csv",
            """
            0.0,3000,0.40,95,0,4.0,3.0
            0.1,3500,0.90,95,16,4.0,3.0
            """
        )
        val scaledQuarter = ds1File(
            "pfi_quarter.csv",
            """
            0.0,4000,0.60,95,0,4.0,3.0
            0.1,4500,0.95,95,0.25,4.0,3.0
            """
        )

        val res16 = PfiShareCalculator.refineFromLog(Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, mask16))
        assertContentEquals(doubleArrayOf(3000.0), res16.loggedRpmAxis)
        assertContentEquals(doubleArrayOf(40.0), res16.loggedPfiPercent)

        val resQuarter = PfiShareCalculator.refineFromLog(Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, scaledQuarter))
        assertContentEquals(doubleArrayOf(4000.0), resQuarter.loggedRpmAxis)
        assertContentEquals(doubleArrayOf(60.0), resQuarter.loggedPfiPercent)
    }

    @Test
    fun `pooled PFI logs cut only the good file fuel cut rows and keep the whole byte file rows`() {
        // Good file: 3000 rpm (B_sa=0, pfi=0.30) KEPT; 3500 rpm (B_sa=16, pfi=0.90) CUT.
        // Whole-byte file: 4000 rpm (B_sa=4, pfi=0.50) KEPT; 4500 rpm (B_sa=12, pfi=0.70) KEPT (real injection times).
        // Hand count: surviving buckets are [3000 -> 30%, 4000 -> 50%, 4500 -> 70%]; 3500 is absent.
        val good = ds1File(
            "pfi_good.csv",
            """
            0.0,3000,0.30,95,0,4.0,3.0
            0.1,3500,0.90,95,16,4.0,3.0
            """
        )
        val whole = ds1File(
            "pfi_whole_pool.csv",
            """
            0.0,4000,0.50,95,4,4.0,3.0
            0.1,4500,0.70,95,12,4.0,3.0
            """
        )

        val merged = Med17LogParser().parseLogFiles(Med17LogParser.LogType.PFI_SPLIT, listOf(good, whole)) { _, _ -> }
        val result = PfiShareCalculator.refineFromLog(merged)

        assertContentEquals(doubleArrayOf(3000.0, 4000.0, 4500.0), result.loggedRpmAxis)
        assertContentEquals(doubleArrayOf(30.0, 50.0, 70.0), result.loggedPfiPercent)
    }

    // Verify-Guard: pins standard 0 and 1 B_sa fuel-cut filtering in PFI Share
    @Test
    fun `standard zero and one B_sa cuts the one row and keeps the zero row`() {
        val file = ds1File(
            "pfi_01.csv",
            """
            0.0,3000,0.40,95,0,4.0,3.0
            0.1,3500,0.90,95,1,4.0,3.0
            """
        )

        val parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, file)
        val result = PfiShareCalculator.refineFromLog(parsed)

        assertContentEquals(doubleArrayOf(3000.0), result.loggedRpmAxis)
        assertContentEquals(doubleArrayOf(40.0), result.loggedPfiPercent)
    }
}
