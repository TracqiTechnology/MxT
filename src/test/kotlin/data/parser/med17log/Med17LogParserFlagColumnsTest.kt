package data.parser.med17log

import data.contract.Med17LogFileContract.Header as H
import data.parser.med17log.Med17LogParser.LogType
import domain.model.fueltrim.FuelTrimAnalyzer
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Med17LogParserFlagColumnsTest {
    @TempDir
    lateinit var dir: File

    private fun csv(name: String, contents: String): File =
        dir.resolve("$name.csv").apply { writeText(contents.trimIndent() + "\n") }

    @Test
    fun `contract flags are checked per file including remapped columns and dropped rows`() {
        // Enumerate the contract's bit names so this test also compiles with the fix reverted.
        for (flag in H.entries.filter { it.defaultHeader.startsWith("B_") || it == H.VALVE_LIFT_STATE_HEADER }) {
            val good = csv("masked", """
                Time(s),nmot_w,rl_w,frm_w,CustomBit
                0.0,2500,60,1.04,0
                1.0,2600,60,1.04,16
            """)
            val bad = csv("whole", """
                Time(s),nmot_w,rl_w,frm_w,CustomBit
                0.0,2700,60,1.04,4
                1.0,2800,60,1.04,0
                2.0,,60,1.04,12
            """)
            val parser = Med17LogParser(mapOf(flag to "CustomBit"))
            val goodRows = parser.parseLogFile(LogType.FUEL_TRIM, good)
            val badRows = parser.parseLogFile(LogType.FUEL_TRIM, bad)
            val pooled = parser.parseLogFiles(LogType.FUEL_TRIM, listOf(good, bad)) { _, _ -> }
            assertEquals(listOf(2700.0, 2800.0), badRows.getValue(H.RPM_COLUMN_HEADER), flag.name)
            assertEquals(listOf(2500.0, 2600.0, 2700.0, 2800.0), pooled.getValue(H.RPM_COLUMN_HEADER), flag.name)
            val outputs = if (flag == H.VALVE_LIFT_STATE_HEADER) listOf(flag, H.ROW_VALVE_LIFT_STATE_HEADER) else listOf(flag)
            for (output in outputs) {
                assertEquals(listOf(0.0, 16.0), goodRows.getValue(output), output.name)
                assertEquals(listOf(Double.NaN, Double.NaN), badRows.getValue(output), output.name)
                assertEquals(listOf(0.0, 16.0, Double.NaN, Double.NaN), pooled.getValue(output), output.name)
            }
        }
    }

    @Test
    fun `PFI split preserves the masked fuel cut and valve lift from the good file only`() {
        val good = csv("masked", """
            Time(s),nmot_w,InjSys_facPrtnPfiTar,B_sa,Ign_bVlvLExNxtIAs
            0.0,2500,0.4,0,0
            1.0,2600,0.5,16,16
        """)
        val bad = csv("whole", """
            Time(s),nmot_w,InjSys_facPrtnPfiTar,B_sa,Ign_bVlvLExNxtIAs
            0.0,2700,0.4,4,4
            1.0,2800,0.5,12,12
        """)
        val rows = Med17LogParser().parseLogFiles(LogType.PFI_SPLIT, listOf(good, bad)) { _, _ -> }
        assertEquals(listOf(2500.0, 2600.0, 2700.0, 2800.0), rows.getValue(H.RPM_COLUMN_HEADER))
        val expected = listOf(0.0, 16.0, Double.NaN, Double.NaN)
        assertEquals(expected, rows.getValue(H.FUEL_CUT_HEADER))
        assertEquals(expected, rows.getValue(H.VALVE_LIFT_STATE_HEADER))
        assertEquals(expected, rows.getValue(H.ROW_VALVE_LIFT_STATE_HEADER))
    }

    private val issue695 = """
        ; MxT Logger Export
        Time(s),nmot_w,rl_w,frm_w,B_lr,B_sa
        sec.ms,rpm,%,-,flag,flag
        TIME,Speed,Load,Trim,Control,Cut
        NaN,2500,60,1.04,12,12
        0.0,2500,60,1.04,4,4
        1.0,2500,60,1.04,0,0
    """.trimIndent()

    @Test
    fun `issue 695 samples the leading NaN time row after units and aliases`() {
        assertIssue695(csv("with-preamble", issue695))
    }

    @Test
    fun `issue 695 samples the leading NaN time row with no units or aliases`() {
        val lines = issue695.lines()
        assertIssue695(csv("no-preamble", (lines.take(2) + lines.drop(4)).joinToString("\n")))
    }

    @Test
    fun `a later NaN time rejects its row but still counts its flags`() {
        val lines = issue695.lines()
        assertIssue695(csv("later-nan", (lines.take(4) + listOf(lines[5], lines[4], lines[6])).joinToString("\n")))
    }

    private fun assertIssue695(file: File) {
        val parser = Med17LogParser()
        val rows = parser.parseLogFile(LogType.FUEL_TRIM, file)
        assertEquals(listOf(0.0, 1.0), rows.getValue(H.TIME_STAMP_COLUMN_HEADER))
        val diagnostics = requireNotNull(parser.lastDiagnostics)
        assertEquals(3, diagnostics.attemptedRows)
        assertEquals(2, diagnostics.acceptedRows)
        assertEquals(1, diagnostics.rejectedRows)
        assertEquals(listOf(Double.NaN, Double.NaN), rows.getValue(H.LAMBDA_CONTROL_ACTIVE_HEADER))
        assertEquals(listOf(Double.NaN, Double.NaN), rows.getValue(H.FUEL_CUT_HEADER))
        assertTrue(FuelTrimAnalyzer.missingChannels(rows).containsAll(listOf("B_lr", "B_sa")))
    }

    @Test
    fun `a third text timestamp after names fails closed in a Logger export`() {
        for (time in listOf("unreadable", "TIME")) {
            val file = csv("third-text", """
                ; MxT Logger Export
                Time(s),nmot_w,rl_w,frm_w
                sec.ms,rpm,%,-
                TIME,Speed,Load,Trim
                $time,2500,60,1.04
                0.0,2500,60,1.04
            """)
            val error = assertFailsWith<IllegalArgumentException> {
                Med17LogParser().parseLogFile(LogType.FUEL_TRIM, file)
            }
            assertTrue(error.message.orEmpty().startsWith("Malformed rows"))
        }
    }
}
