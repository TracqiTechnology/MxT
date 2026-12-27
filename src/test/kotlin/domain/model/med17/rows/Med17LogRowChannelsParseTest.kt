package domain.model.med17.rows

import data.contract.Med17LogFileContract.Header as H
import data.parser.med17log.Med17LogParser
import data.parser.med17log.Med17LogParser.LogType
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The channels a MED17 row is weighed by, as the DS1 logs and the definitions name them. */
class Med17LogRowChannelsParseTest {

    @TempDir
    lateinit var dir: File

    private val channels = listOf(
        H.MAP_SWITCH_HEADER to "mapswitch",
        H.ETHANOL_CONTENT_HEADER to "ethanolpercent",
        H.FUEL_BLEND_HEADER to "blendfuel",
        H.IGNITION_BLEND_HEADER to "blendignition",
        H.LOAD_BLEND_HEADER to "blendload",
        H.INTAKE_CAM_FACTOR_HEADER to "fwnwe",
        H.EXHAUST_CAM_FACTOR_HEADER to "fwnwa",
        H.FLAP_FACTOR_HEADER to "flb_w",
        H.VALVE_LIFT_STATE_HEADER to "Ign_bVlvLExNxtIAs"
    )

    // One value per channel and row, no two the same, so a crossed column shows.
    private val written = listOf(
        listOf(1.0, 31.0, 41.0, 42.0, 43.0, 0.25, 0.5, 0.75, 0.0),
        listOf(2.0, 61.0, 71.0, 72.0, 73.0, 0.125, 0.375, 0.625, 64.0)
    )

    private val required = listOf(
        "nmot_w" to "3000", "rl_w" to "90", "frm_w" to "1.01", "InjSys_facPrtnPfiTar" to "0.3",
        "wdkba" to "99", "ldtvm_w" to "40", "pu_w" to "1000", "pvdg1_w" to "2000", "pvds_w" to "2100", "rlsol_w" to "95"
    )

    private fun ds1(columns: List<Pair<String, List<String>>>, unitGap: String = " "): File = File(dir, "log.csv").apply {
        writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s)," + columns.joinToString(",") { "Some text(${it.first})$unitGap(-)" })
                repeat(columns.first().second.size) { row ->
                    appendLine("${row * 0.01}," + columns.joinToString(",") { it.second[row] })
                }
            }
        )
    }

    private fun base(rows: Int) = required.map { (name, value) -> name to List(rows) { value } }

    private fun parse(type: LogType, file: File) = Med17LogParser().parseLogFile(type, file)

    private val types = listOf(LogType.FUEL_TRIM, LogType.PFI_SPLIT, LogType.OPTIMIZER)

    @Test
    fun `each row carries its map switch, fuel and stock mix in every log type`() {
        for (gap in listOf("", " ")) {
            val columns = base(2) + channels.mapIndexed { c, (_, signal) -> signal to written.map { "${it[c]}" } }
            for (type in types) {
                val data = parse(type, ds1(columns, gap))
                channels.forEachIndexed { c, (header, signal) ->
                    assertEquals(written.map { it[c] }, data.getValue(header), "$type $signal, unit gap '$gap'")
                }
            }
        }
    }

    @Test
    fun `a log without the channels keeps every row and knows nothing about them`() {
        for (type in types) {
            val data = parse(type, ds1(base(3)))
            assertEquals(3, data.getValue(H.RPM_COLUMN_HEADER).size, "$type rows")
            channels.forEach { (header, signal) ->
                assertTrue(data[header].orEmpty().all { it.isNaN() }, "$type $signal")
            }
        }
    }

    @Test
    fun `a blank or unreadable cell is not known and costs no row`() {
        val columns = base(3) + listOf("blendfuel" to listOf("25", "", "n/a"))
        for (type in types) {
            val data = parse(type, ds1(columns))
            val blend = data.getValue(H.FUEL_BLEND_HEADER)
            assertEquals(3, data.getValue(H.RPM_COLUMN_HEADER).size, "$type rows")
            assertEquals(3, blend.size, "$type blend rows")
            assertEquals(25.0, blend[0])
            assertTrue(blend[1].isNaN() && blend[2].isNaN(), "$type $blend")
        }
    }

    @Test
    fun `the byte flap factor is read where the log has no flb_w`() {
        val data = parse(LogType.FUEL_TRIM, ds1(base(1) + listOf("flb" to listOf("0.5"))))

        assertEquals(listOf(0.5), data.getValue(H.FLAP_FACTOR_HEADER))
    }

    private fun loggerTrims(vararg trims: Pair<String, String>): File =
        ds1(listOf("nmot_w" to listOf("3000"), "rl_w" to listOf("90")) + trims.map { it.first to listOf(it.second) })

    @Test
    fun `percent trims are read as factors`() {
        val data = parse(LogType.FUEL_TRIM, loggerTrims("stft_pct" to "3.0", "ltft_pct" to "-4.0"))

        assertEquals(1.03, data.getValue(H.STFT_COLUMN_HEADER).single(), 1e-9)
        // OBD's long-term trim is the whole adaptation, as longft1_w is.
        assertEquals(0.96, data.getValue(H.LONG_TERM_FT_HEADER).single(), 1e-9)
    }

    @Test
    fun `factor channels win over percent trims`() {
        val data = parse(
            LogType.FUEL_TRIM,
            loggerTrims("frm_w" to "1.01", "fra_w" to "0.98", "stft_pct" to "5.0", "ltft_pct" to "7.0")
        )

        assertEquals(listOf(1.01), data.getValue(H.STFT_MIXED_COLUMN_HEADER))
        assertEquals(listOf(0.98), data.getValue(H.LTFT_COLUMN_HEADER))
        assertTrue(data.getValue(H.STFT_COLUMN_HEADER).isEmpty())
        assertTrue(data.getValue(H.LONG_TERM_FT_HEADER).isEmpty())
    }

    @Test
    fun `rows of pooled files say which file they came from`() {
        val columns = base(2) + listOf("blendfuel" to listOf("10", "20"))
        val first = ds1(columns).copyTo(File(dir, "a.csv"))
        val second = ds1(columns).copyTo(File(dir, "b.csv"))
        for (type in listOf(LogType.PFI_SPLIT, LogType.OPTIMIZER)) {
            val data = Med17LogParser().parseLogFiles(type, listOf(first, second)) { _, _ -> }

            assertEquals(listOf(0.0, 0.0, 1.0, 1.0), data.getValue(H.SOURCE_FILE_INDEX_HEADER), "$type")
        }
    }

    @Test
    fun `pooled fuel trim logs keep each row's fuel and mix`() {
        val flex = ds1(base(2) + channels.mapIndexed { c, (_, signal) -> signal to written.map { "${it[c]}" } })
            .copyTo(File(dir, "flex.csv"))
        val plain = ds1(base(2)).copyTo(File(dir, "plain.csv"))

        val data = Med17LogParser().parseLogFiles(LogType.FUEL_TRIM, listOf(plain, flex)) { _, _ -> }

        channels.forEachIndexed { c, (header, signal) ->
            val column = data[header].orEmpty()
            assertEquals(4, column.size, "$signal rows")
            assertTrue(column[0].isNaN() && column[1].isNaN(), "$signal of the log without it: $column")
            assertEquals(written.map { it[c] }, column.drop(2), signal)
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `a real DS1 log's map switch, ethanol content and blends come through row by row`() {
        // This log samples every channel on every row, so each parsed row is a line of the file.
        val file = PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")
        val lines = file.readLines(Charsets.ISO_8859_1).filter { it.isNotBlank() }
        val names = lines[1].split(',')
        val data = parse(LogType.FUEL_TRIM, file)

        channels.take(5).forEach { (header, signal) ->
            val column = names.indexOfFirst { "($signal)" in it }
            assertTrue(column >= 0, "the log has no $signal")
            val raw = lines.drop(2).map { it.split(',')[column].trim().toDouble() }
            assertEquals(raw, data.getValue(header), signal)
        }
    }
}
