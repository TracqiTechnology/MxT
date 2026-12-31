package data.parser.me7log

import data.contract.Me7LogFileContract.Header as H
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #678: ME7LogParser judges B_lr and B_sa per file before rows are dropped.
 * A file with a whole-byte B_lr is left out with [H.LAMBDA_CONTROL_ACTIVE_HEADER]
 * in [Me7LogParser.filesWithoutColumns]; a single nonzero value (e.g. 16) stays valid.
 */
class Me7LogParserFlagColumnsTest {

    @TempDir
    lateinit var dir: File

    private fun me7File(name: String, header: String, rows: String): File =
        File(dir, name).apply {
            writeText(
                "Logfile created by ME7-Logger v1.20\n" +
                    "Log started at: 01.01.2026 12:00:00.000\n" +
                    "$header\n" +
                    rows.trimIndent() + "\n"
            )
        }

    // Closed-loop columns: TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w
    private val clHeader = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w"

    // Open-loop columns add: mshfm_w,lamsbg_w,ti_b1
    private val olHeader = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w,mshfm_w,lamsbg_w,ti_b1"

    @Test
    fun `contract flags are checked per file including remapped columns and dropped rows`() {
        // Enumerate the contract's Bosch bit names so the test also compiles with the fix reverted.
        for (flag in H.entries.filter { it.defaultHeader.startsWith("B_") }) {
            val required = flag == H.LAMBDA_CONTROL_ACTIVE_HEADER
            for ((type, extraHeader, extraCells) in listOf(
                Triple(Me7LogParser.LogType.CLOSED_LOOP, "", ""),
                Triple(Me7LogParser.LogType.OPEN_LOOP, ",mshfm_w,lamsbg_w,ti_b1", ",120,0.85,8.0"),
            )) {
                val header = "TIME,nmot,fr_w,fra_w,uhfm_w,wdkba," +
                    (if (required) "CustomBit,rl_w" else "B_lr,rl_w,CustomBit") + extraHeader
                fun row(time: String, rpm: String, value: Int): String =
                    "$time,$rpm,1.02,1.00,2.5,25," +
                        (if (required) "$value,55" else "1,55,$value") + extraCells

                val good = me7File("masked.csv", header, listOf(row("0.0", "2500", 0), row("1.0", "2600", 16)).joinToString("\n"))
                val bad = me7File("whole-byte.csv", header, listOf(
                    row("0.0", "2700", 4), row("1.0", "2800", 0), row("2.0", "", 12),
                ).joinToString("\n"))

                val parser = Me7LogParser(mapOf(flag to "CustomBit"))
                val label = "$type ${flag.defaultHeader}"
                val goodRows = parser.parseLogFile(type, good)
                assertEquals(listOf(0.0, 16.0), goodRows.getValue(flag), label)
                val badRows = parser.parseLogFile(type, bad)
                assertTrue(badRows.getValue(flag).isEmpty(), label)
                assertEquals(if (required) emptyList() else listOf(2700.0, 2800.0), badRows.getValue(H.RPM_COLUMN_HEADER), label)

                val pooled = parser.parseLogFiles(type, listOf(good, bad)) { _, _ -> }
                assertEquals(
                    if (required) listOf(2500.0, 2600.0) else listOf(2500.0, 2600.0, 2700.0, 2800.0),
                    pooled.getValue(H.RPM_COLUMN_HEADER), label,
                )
                assertEquals(
                    if (required) listOf(0.0, 16.0) else listOf(0.0, 16.0, Double.NaN, Double.NaN),
                    pooled.getValue(flag), label,
                )
            }
        }
    }

    @Test
    fun `a blank optional flag cell keeps its row and a usable flag`() {
        for (flag in H.entries.filter { it.defaultHeader.startsWith("B_") && it != H.LAMBDA_CONTROL_ACTIVE_HEADER }) {
            val file = me7File(
                "blank.csv", "$olHeader,${flag.defaultHeader}",
                """
                0.0,2500,1.02,1.00,2.5,25,1,55,120,0.85,8.0,0
                1.0,2600,1.02,1.00,2.5,25,1,55,120,0.85,8.0,
                2.0,2700,1.02,1.00,2.5,25,1,55,120,0.85,8.0,16
                """,
            )
            for (type in listOf(Me7LogParser.LogType.CLOSED_LOOP, Me7LogParser.LogType.OPEN_LOOP)) {
                val parsed = Me7LogParser().parseLogFile(type, file)
                val label = "$type ${flag.defaultHeader}"
                assertEquals(listOf(2500.0, 2600.0, 2700.0), parsed.getValue(H.RPM_COLUMN_HEADER), label)
                assertEquals(listOf(0.0, Double.NaN, 16.0), parsed.getValue(flag), label)
            }
        }
    }

    @Test
    fun `closed loop leaves out a whole byte B_lr file including when the second nonzero is on a dropped row`() {
        // Row 0: B_lr=4 (accepted). Row 1: B_lr=0 (accepted). Row 2: nmot blank (dropped), B_lr=12 (second nonzero).
        // Hand count: file has whole-byte B_lr (4 and 12) -> 0 rows kept, filesWithoutColumns names it with B_lr.
        val wholeByte = me7File(
            "cl_whole.csv",
            clHeader,
            """
            sec.ms,rpm,-,-,V,%,flag,%
            TimeStamp,EngineSpeed,STFT,LTFT,MAF,TPS,32,Load
            0.00,2500,1.02,1.00,2.5,25,4,50
            0.10,2600,1.03,1.00,2.5,25,0,50
            0.20,,1.02,1.00,2.5,25,12,50
            """
        )

        val parser = Me7LogParser()
        val parsed = parser.parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, wholeByte)

        assertEquals(0, parsed.getValue(H.TIME_STAMP_COLUMN_HEADER).size)
        assertEquals(0, parsed.getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER).size)
        assertEquals(mapOf("cl_whole.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), parser.filesWithoutColumns)
        assertEquals(
            "Skipped cl_whole.csv: lacks B_lr. Column names are set in Setup → Log Headers.",
            Me7LogParser.skippedFilesNote(parser.filesWithoutColumns),
        )
    }

    @Test
    fun `open loop leaves out a whole byte B_lr file with the lacking B_lr reason`() {
        // Row 0: B_lr=4, Row 1: B_lr=12 -> two distinct nonzero values -> whole byte -> 0 rows kept.
        val wholeByte = me7File(
            "ol_whole.csv",
            olHeader,
            """
            0.00,3000,1.00,1.00,3.2,95,4,150,120,0.85,8.0
            0.10,3200,1.00,1.00,3.3,95,12,155,125,0.85,8.2
            """
        )

        val parser = Me7LogParser()
        val parsed = parser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, wholeByte)

        assertEquals(0, parsed.getValue(H.TIME_STAMP_COLUMN_HEADER).size)
        assertEquals(mapOf("ol_whole.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), parser.filesWithoutColumns)
        assertEquals(
            "Skipped ol_whole.csv: lacks B_lr. Column names are set in Setup → Log Headers.",
            Me7LogParser.skippedFilesNote(parser.filesWithoutColumns),
        )
    }

    @Test
    fun `closed and open loop detect whole byte B_lr when second nonzero is on a row with blank timestamp`() {
        // Preamble rows carry 32 in the alias line (must be ignored).
        // Row 0: B_lr=4. Row 1: blank timestamp (dropped), B_lr=12 (second nonzero). Row 2: B_lr=0.
        // Hand count: both closed loop and open loop leave out the file (0 rows, lacks B_lr).
        val cl = me7File(
            "cl_blank_ts.csv",
            clHeader,
            """
            sec.ms,rpm,-,-,V,%,flag,%
            TimeStamp,EngineSpeed,STFT,LTFT,MAF,TPS,32,Load
            0.00,2500,1.02,1.00,2.5,25,4,50
            ,2600,1.03,1.00,2.5,25,12,50
            0.20,2700,1.02,1.00,2.5,25,0,50
            """
        )
        val ol = me7File(
            "ol_blank_ts.csv",
            olHeader,
            """
            sec.ms,rpm,-,-,V,%,flag,%,g/s,-,ms
            TimeStamp,EngineSpeed,STFT,LTFT,MAF,TPS,32,Load,MassFlow,Lambda,Ti
            0.00,3000,1.00,1.00,3.2,95,4,150,120,0.85,8.0
            ,3200,1.00,1.00,3.3,95,12,155,125,0.85,8.2
            0.20,3400,1.00,1.00,3.4,95,0,160,130,0.85,8.4
            """
        )

        val clParser = Me7LogParser()
        val clParsed = clParser.parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, cl)
        assertEquals(0, clParsed.getValue(H.TIME_STAMP_COLUMN_HEADER).size)
        assertEquals(mapOf("cl_blank_ts.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), clParser.filesWithoutColumns)

        val olParser = Me7LogParser()
        val olParsed = olParser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, ol)
        assertEquals(0, olParsed.getValue(H.TIME_STAMP_COLUMN_HEADER).size)
        assertEquals(mapOf("ol_blank_ts.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), olParser.filesWithoutColumns)
    }

    @Test
    fun `closed and open loop keep rows with blank optional B_sa when B_sa is a whole byte`() {
        // Valid required cells across 3 rows with B_sa = 4, blank, 12.
        // Because B_sa is optional and whole byte (unknown), all 3 rows must survive just as when B_sa is absent.
        val cl = me7File(
            "cl_bsa_blank.csv",
            "$clHeader,B_sa",
            """
            0.00,2500,1.02,1.00,2.5,25,1,50,4
            0.10,2600,1.03,1.00,2.5,25,1,50,
            0.20,2700,1.02,1.00,2.5,25,1,50,12
            """
        )
        val ol = me7File(
            "ol_bsa_blank.csv",
            "$olHeader,B_sa",
            """
            0.00,3000,1.00,1.00,3.2,95,0,150,120,0.85,8.0,4
            0.10,3200,1.00,1.00,3.3,95,0,155,125,0.85,8.2,
            0.20,3400,1.00,1.00,3.4,95,0,160,130,0.85,8.4,12
            """
        )

        val clParsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, cl)
        assertEquals(listOf(2500.0, 2600.0, 2700.0), clParsed.getValue(H.RPM_COLUMN_HEADER))
        assertEquals(emptyList(), clParsed.getValue(H.FUEL_CUT_ACTIVE_HEADER))

        val olParsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, ol)
        assertEquals(listOf(3000.0, 3200.0, 3400.0), olParsed.getValue(H.RPM_COLUMN_HEADER))
        assertEquals(emptyList(), olParsed.getValue(H.FUEL_CUT_ACTIVE_HEADER))
    }

    @Test
    fun `pooled closed loop keeps the good file rows and names only the whole byte B_lr file`() {
        // good.csv has 2 valid rows (B_lr = 0 and 16); bad.csv has 2 rows with B_lr = 2 and 6 (whole byte).
        // Hand count: 2 rows kept (all from good.csv, timestamps 0.00 and 0.10), skippedFilesNote names bad.csv.
        val good = me7File(
            "good.csv",
            clHeader,
            """
            0.00,2500,1.02,1.00,2.5,25,16,50
            0.10,2600,1.03,1.00,2.5,25,0,50
            """
        )
        val bad = me7File(
            "bad.csv",
            clHeader,
            """
            0.00,3000,1.05,1.00,3.0,30,2,60
            0.10,3100,1.05,1.00,3.0,30,6,60
            """
        )

        val parser = Me7LogParser()
        val parsed = parser.parseLogFiles(Me7LogParser.LogType.CLOSED_LOOP, listOf(bad, good)) { _, _ -> }

        assertEquals(listOf(0.0, 0.1), parsed.getValue(H.TIME_STAMP_COLUMN_HEADER))
        assertEquals(listOf(2500.0, 2600.0), parsed.getValue(H.RPM_COLUMN_HEADER))
        assertEquals(listOf(16.0, 0.0), parsed.getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertEquals(mapOf("bad.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), parser.filesWithoutColumns)
        assertEquals(
            "Skipped bad.csv: lacks B_lr. Column names are set in Setup → Log Headers.",
            Me7LogParser.skippedFilesNote(parser.filesWithoutColumns),
        )
    }

    @Test
    fun `pooled open loop keeps the good file rows and leaves out the whole byte B_lr file`() {
        // good.csv has 2 rows (B_lr 0 and 16); bad.csv has 2 rows (B_lr 4 and 12).
        // Hand count: 2 rows kept from good.csv, bad.csv recorded in filesWithoutColumns.
        val good = me7File(
            "good_ol.csv",
            olHeader,
            """
            0.00,3500,1.00,1.00,3.5,95,0,160,140,0.85,9.0
            0.10,3700,1.00,1.00,3.6,95,16,165,145,0.85,9.2
            """
        )
        val bad = me7File(
            "bad_ol.csv",
            olHeader,
            """
            0.00,4000,1.00,1.00,3.8,95,4,170,150,0.85,9.5
            0.10,4200,1.00,1.00,3.9,95,12,175,155,0.85,9.7
            """
        )

        val parser = Me7LogParser()
        val parsed = parser.parseLogFiles(Me7LogParser.LogType.OPEN_LOOP, listOf(good, bad)) { _, _ -> }

        assertEquals(listOf(3500.0, 3700.0), parsed.getValue(H.RPM_COLUMN_HEADER))
        assertEquals(listOf(0.0, 16.0), parsed.getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertEquals(mapOf("bad_ol.csv" to listOf(H.LAMBDA_CONTROL_ACTIVE_HEADER)), parser.filesWithoutColumns)
    }

    // Verify-Guard: pins that a valid 0/16 B_lr log keeps all rows as logged in closed and open loop
    @Test
    fun `closed and open loop keep all rows for zero and a single nonzero B_lr value`() {
        // Hand count: 2 data rows in closed loop, 2 data rows in open loop; raw values 0 and 16 preserved.
        val cl = me7File(
            "cl_16.csv",
            clHeader,
            """
            sec.ms,rpm,-,-,V,%,flag,%
            TimeStamp,EngineSpeed,STFT,LTFT,MAF,TPS,64,Load
            0.00,2500,1.02,1.00,2.5,25,0,50
            0.10,2600,1.03,1.00,2.5,25,16,50
            """
        )
        val ol = me7File(
            "ol_16.csv",
            olHeader,
            """
            0.00,3500,1.00,1.00,3.5,95,0,160,140,0.85,9.0
            0.10,3700,1.00,1.00,3.6,95,16,165,145,0.85,9.2
            """
        )

        val clParser = Me7LogParser()
        val clParsed = clParser.parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, cl)
        assertEquals(listOf(0.0, 16.0), clParsed.getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertNull(Me7LogParser.skippedFilesNote(clParser.filesWithoutColumns))

        val olParser = Me7LogParser()
        val olParsed = olParser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, ol)
        assertEquals(listOf(0.0, 16.0), olParsed.getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertNull(Me7LogParser.skippedFilesNote(olParser.filesWithoutColumns))
    }

    // Verify-Guard: pins that standard 0 and 1 B_lr logs keep all rows in closed and open loop
    @Test
    fun `closed and open loop keep all rows for standard zero and one B_lr`() {
        // Hand count: 2 rows each, values 0 and 1 unchanged, no skipped files.
        val cl = me7File(
            "cl_01.csv",
            clHeader,
            """
            0.00,2500,1.02,1.00,2.5,25,0,50
            0.10,2600,1.03,1.00,2.5,25,1,50
            """
        )
        val ol = me7File(
            "ol_01.csv",
            olHeader,
            """
            0.00,3500,1.00,1.00,3.5,95,0,160,140,0.85,9.0
            0.10,3700,1.00,1.00,3.6,95,1,165,145,0.85,9.2
            """
        )

        val clParser = Me7LogParser()
        assertEquals(listOf(0.0, 1.0), clParser.parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, cl).getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertEquals(emptyMap(), clParser.filesWithoutColumns)

        val olParser = Me7LogParser()
        assertEquals(listOf(0.0, 1.0), olParser.parseLogFile(Me7LogParser.LogType.OPEN_LOOP, ol).getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertEquals(emptyMap(), olParser.filesWithoutColumns)
    }
}
