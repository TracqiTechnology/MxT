package data.parser.me7log

import data.contract.Me7LogFileContract.Header as H
import data.parser.me7log.Me7LogParser.LogType
import java.io.File
import java.nio.file.Files
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The boost setpoint of an ME7 LDRPID log (Admiral ruling "ME7 LDRPID setpoint"). The Funktionsrahmen: plsol is
 * pssol / vpsspls_w (me7-raw.txt ~:142841) and the LDRPID's deviation is plsol - pvdkds (~:144350). The setpoint is
 * read from plsol_w, else plsol, row for row, NaN when the log has neither; never from pssol_w.
 *
 * Both 551M logs carry plsol in their header row; log_typical_20200922_105012 carries plsol_w as well, the 2018 one
 * does not. The expectations below are read from the CSV text, not from the parser.
 */
class Me7LdrpidSetpointTest {

    private val dir = File("example/me7/logs/me7")
    private val log2018 = File(dir, "log_typical_20180722_131032.csv")
    private val log2020 = File(dir, "log_typical_20200922_105012.csv")

    /** The data rows of [log] that carry every column LDRPID needs, with the named columns as text. */
    private fun rows(log: File, vararg names: String): List<List<String>> {
        val lines = log.readLines(Charsets.ISO_8859_1)
        val start = lines.indexOfFirst { it.trimStart().startsWith("TimeStamp") }
        val header = lines[start].split(",").map { it.trim() }
        val need = listOf("TimeStamp", "nmot", "wdkba", "pus_w", "ldtvm", "pvdks_w", "gangi").map(header::indexOf)
        val wanted = names.map(header::indexOf)
        return lines.drop(start + 1).mapNotNull { line ->
            val f = line.split(",").map { it.trim() }
            if (need.any { it >= f.size || f[it].toDoubleOrNull() == null }) null
            else wanted.map { if (it == -1) "" else f.getOrElse(it) { "" } }
        }
    }

    @Test
    fun `on the 2020 log plsol_w minus plsol is never negative and under one plsol step on every row`() {
        val both = rows(log2020, "plsol_w", "plsol")
        assertTrue(both.size > 15_000, "rows read: ${both.size}")
        // The step is plsol's factor in the logger definition both 551M logs name (my_8D0907551M-5120.ecu, ME7Logger
        // v1.20 distribution, ecus/), line 257:
        //   plsol , {BoostPressureDesired} , 0x380B43, 1, 0x0000, {mbar}, 0, 0, 20, 0, {Soll-Ladedruck}
        // and line 258 gives plsol_w the factor 0.078125 mbar. The definition is not a fixture of this repo.
        val step = 20.0
        assertTrue(both.all { it[1].toDouble() % step == 0.0 }, "plsol is not a multiple of $step hPa")
        val outside = both.indices.filter { i ->
            val d = both[i][0].toDouble() - both[i][1].toDouble()
            d < 0.0 || d >= step
        }
        assertTrue(outside.isEmpty(), "plsol_w - plsol outside [0, $step) on ${outside.size} rows, first at data row ${outside.firstOrNull()}")
        // plsol is plsol_w cut down to the step
        assertTrue(both.all { floor(it[0].toDouble() / step) * step == it[1].toDouble() }, "plsol is not plsol_w floored to the step")
    }

    @Test
    fun `the parser reads plsol_w where the log has it, row for row, and never pssol_w`() {
        val parser = Me7LogParser()
        val values = parser.parseLogFile(LogType.LDRPID, log2020)[H.REQUESTED_PRESSURE_HEADER]!!
        val expected = rows(log2020, "plsol_w").map { it[0].toDouble() }
        assertEquals(expected, values, "the setpoint column is plsol_w row for row")
        val pssol = rows(log2020, "pssol_w").map { it[0].toDouble() }
        assertNotEquals(pssol, values, "pssol_w is a different quantity and must not be read")
        assertEquals(listOf(SetpointSource(log2020.name, "plsol_w", "my_8D0907551M-5120.ecu")), parser.setpointSources)
    }

    @Test
    fun `a log that only has plsol is read from plsol`() {
        val parser = Me7LogParser()
        val values = parser.parseLogFile(LogType.LDRPID, log2018)[H.REQUESTED_PRESSURE_HEADER]!!
        assertEquals(rows(log2018, "plsol").map { it[0].toDouble() }, values)
        assertEquals("plsol", parser.setpointSources.single().column)
    }

    @Test
    fun `a log with neither column has NaN for the setpoint on every row, and the rows are still all read`() {
        val temp = Files.createTempFile("mxt-no-setpoint", ".csv").toFile().apply { deleteOnExit() }
        // DERIVED from the 2018 log: only its header row's plsol cell is renamed, every data row is unchanged.
        temp.writeText(
            log2018.readLines(Charsets.ISO_8859_1).joinToString("\n") { line ->
                if (line.trimStart().startsWith("TimeStamp")) line.replace(Regex("""\bplsol(\s*),"""), "plsolx$1,") else line
            }
        )
        val parser = Me7LogParser()
        val values = parser.parseLogFile(LogType.LDRPID, temp)
        val setpoint = values[H.REQUESTED_PRESSURE_HEADER]!!
        assertEquals(values[H.RPM_COLUMN_HEADER]!!.size, setpoint.size, "row-aligned with the other columns")
        assertTrue(setpoint.isNotEmpty() && setpoint.all { it.isNaN() })
        assertNull(parser.setpointSources.single().column)
        temp.delete()
    }

    @Test
    fun `the header line names the source of each log and the plsol step only when the definition gives it`() {
        val noFolder: (SetpointSource) -> File? = { null }
        assertEquals(
            "Setpoint from plsol_w on 1 of 2 logs, plsol on 1 of 2 logs (byte resolution)",
            SetpointSource.describe(
                listOf(SetpointSource("a.csv", "plsol", "d.ecu"), SetpointSource("b.csv", "plsol_w", "d.ecu")), noFolder
            )
        )
        assertEquals(
            "Setpoint from plsol on 1 of 1 log (byte resolution)",
            SetpointSource.describe(listOf(SetpointSource("a.csv", "plsol", null)), noFolder)
        )
        assertEquals(
            "No setpoint column in these logs",
            SetpointSource.describe(listOf(SetpointSource("a.csv", null, null)), noFolder)
        )
        // a definition beside the log: plsol counts in 10 hPa (ME7_06A906012AE.ecu: plsol ... 10, plsol_w ... 0.0390625)
        val folder = Files.createTempDirectory("mxt-ecu").toFile()
        File("example/me7/ME7_06A906012AE.ecu").copyTo(File(folder, "ME7_06A906012AE.ecu"))
        assertEquals(10.0, SetpointSource.definitionFactor(folder, "ME7_06A906012AE.ecu", "plsol"))
        assertEquals(0.0390625, SetpointSource.definitionFactor(folder, "ME7_06A906012AE.ecu", "plsol_w"))
        assertEquals(
            "Setpoint from plsol on 1 of 1 log (10 hPa steps)",
            SetpointSource.describe(listOf(SetpointSource("a.csv", "plsol", "ME7_06A906012AE.ecu"))) { folder }
        )
        assertNull(SetpointSource.definitionFactor(folder, "missing.ecu", "plsol"))
        folder.deleteRecursively()
    }
}
