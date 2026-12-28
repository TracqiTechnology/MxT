package data.logs

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogDetectorTest {
    @TempDir
    lateinit var dir: File

    private fun logs(path: String) = File(path).listFiles { f -> f.name.endsWith(".csv") }!!.sortedBy { it.name }

    @Test
    fun `every public ME7 log is ME7Logger CSV from 8D0907551M SW 0002`() {
        val files = logs("example/me7/logs/me7")
        assertEquals(12, files.size)
        for (f in files) {
            val facts = LogDetector.inspect(f)
            assertEquals(LogKind.ME7LOGGER_CSV, facts.kind, f.name)
            assertEquals("8D0907551M", facts.partNumber, f.name)
            assertEquals("0002", facts.swVersion, f.name)
            assertTrue(facts.rows > 10, f.name)
        }
    }

    @Test
    fun `the start and the row count come from the file`() {
        val f = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        val facts = LogDetector.inspect(f)
        assertEquals("2018-07-22T13:10:35.979", facts.startedAt)
        // Raw count: lines after the names row whose first field is a number.
        val lines = f.readLines(Charsets.ISO_8859_1)
        val names = lines.indexOfFirst { it.startsWith("TimeStamp") }
        val dataRows = lines.drop(names + 1).count { it.substringBefore(',').trim().toDoubleOrNull() != null }
        assertEquals(dataRows, facts.rows)
        assertTrue(facts.signals.first() == "TimeStamp" && "nmot" in facts.signals)
    }

    @Test
    fun `MED9 logs are ME7Logger CSV from another ECU`() {
        for (f in logs("example/med9/logs")) {
            val facts = LogDetector.inspect(f)
            assertEquals(LogKind.ME7LOGGER_CSV, facts.kind, f.name)
            assertEquals("1K0907115S", facts.partNumber, f.name)
            assertEquals("0001", facts.swVersion, f.name)
        }
    }

    @Test
    fun `a Zeitronix export is a wideband log with no ECU id`() {
        val facts = LogDetector.inspect(File("example/me7/logs/ziet/zeitronix.csv"))
        assertEquals(LogKind.WIDEBAND_CSV, facts.kind)
        assertNull(facts.partNumber)
        assertTrue(facts.rows > 100)
        assertNotNull(facts.durationSeconds)
        assertEquals(
            listOf("Time", "Zt-2 AFR", "Zt-2 RPM", "Zt-2 Boost", "Zt-2 EGT", "Zt-2 TPS", "Zt-2 User1"),
            facts.signals
        )
    }

    @Test
    fun `unquoted and reordered Zeitronix exports report real signal names and header lines`() {
        val f = File(dir, "zeit_unquoted_reordered.csv")
        f.writeText(
            "Filename:C:\\logs\\pull.zdl\r\n" +
                "Date Exported:3/18/2023 2:45:00 PM\r\n\r\n" +
                "Time,Zt-2 Boost,Zt-2 TPS,Zt-2 RPM,Zt-2 AFR\r\n" +
                "09:59:59.500,15.2,97,4200,11.8\r\n" +
                "10:00:00.500,18.4,97,4600,11.5\r\n"
        )
        val facts = LogDetector.inspect(f)
        assertEquals(LogKind.WIDEBAND_CSV, facts.kind)
        assertEquals(
            listOf("Time", "Zt-2 Boost", "Zt-2 TPS", "Zt-2 RPM", "Zt-2 AFR"),
            facts.signals,
            "unquoted header row must be used for signals, never Filename:"
        )
        assertEquals(2, facts.headerLines.size)
        assertEquals(2, facts.rows)
        assertEquals(1.0, facts.durationSeconds!!, 1e-6)
    }

    @Test
    fun `Zeitronix export with UTF-8 BOM, non-first Time column, and midnight rollover reports duration`() {
        val f = File(dir, "zeit_midnight_bom.csv")
        f.writeText(
            "\uFEFF\"Zt-2 AFR\",\"Time\",\"Zt-2 RPM\",\"Zt-2 Boost\",\"Zt-2 TPS\"\n" +
                "11.8,\"23:59:59.250\",5200,18.0,98\n" +
                "11.6,\"00:00:01.250\",5600,19.1,98\n"
        )
        val facts = LogDetector.inspect(f)
        assertEquals(LogKind.WIDEBAND_CSV, facts.kind)
        assertEquals(listOf("Zt-2 AFR", "Time", "Zt-2 RPM", "Zt-2 Boost", "Zt-2 TPS"), facts.signals)
        assertEquals(2, facts.rows)
        assertEquals(2.0, facts.durationSeconds!!, 1e-6)
    }

    @Test
    fun `raw binary Zeitronix zdl file is rejected as binary`() {
        val zdl = File(dir, "zeit.zdl").apply { writeBytes(byteArrayOf(0x5A, 0x44, 0x4C, 0x00, 0x01, 0x02)) }
        val facts = LogDetector.inspect(zdl)
        assertEquals(LogKind.UNKNOWN, facts.kind)
        assertTrue(facts.reason!!.contains("binary", ignoreCase = true))
    }

    @Test
    fun `an MxT export is recognised and carries the recording's start`() {
        val f = File(dir, "export.csv")
        f.writeText(
            "; MxT Logger Export\n; Log started at: 2023-05-17 09:41:07\n; Variables: 2\n; Samples: 2\n;\n" +
                "TimeStamp, nmot_w\n  sec.ms , 1/min\n\"TIME\",\"EngineSpeed\"\n0, 2400\n0.050, 2450\n"
        )
        val facts = LogDetector.inspect(f)
        assertEquals(LogKind.MXT_LOGGER_CSV, facts.kind)
        assertEquals("2023-05-17T09:41:07", facts.startedAt)
        assertEquals(2, facts.rows)
        assertEquals(0.05, facts.durationSeconds!!, 1e-9)
        assertNull(facts.partNumber)
        assertNull(facts.vin)
    }

    @Test
    fun `a DS1 log's VIN and last flash are fields two and five of its first line`() {
        val f = File(dir, "2025-01-21_16.24.32_log.csv")
        f.writeText(
            "DS1 firmware:1.0,TESTVIN0000000001,VAG MED17_1_62 test,Modified,Last flash:/sd/flash_file.bin\n" +
                "Time(s),time(-),nmot(rpm)\n1.5,10,2000\n2.0,11,2100\n"
        )
        val facts = LogDetector.inspect(f)
        assertEquals(LogKind.DS1_CSV, facts.kind)
        assertEquals("TESTVIN0000000001", facts.vin)
        assertEquals("/sd/flash_file.bin", facts.lastFlash)
        assertEquals("2025-01-21T16:24:32", facts.startedAt)
        assertEquals(2, facts.rows)
        assertEquals(0.5, facts.durationSeconds!!, 1e-9)
    }

    @Test
    fun `DS1 duration is in seconds when Time(s) contains milliseconds`() {
        val log = File(dir, "millisecond-clock.csv")
        log.writeText(buildString {
            appendLine("DS1 firmware:1.0,V,E,Modified,Last flash:/a.bin")
            appendLine("Time(s),Engine speed(nmot_w) (1/min)")
            repeat(600) { appendLine("${1000 + it * 10},3000") }
        })

        val facts = LogDetector.inspect(log)
        assertEquals(LogKind.DS1_CSV, facts.kind)
        assertEquals(600, facts.rows)
        assertEquals(5.99, assertNotNull(facts.durationSeconds), 1e-9)
    }

    @Test
    @RequiresPrivateTestData
    fun `the real DS1 millisecond log displays the span between its first and last time cells`() {
        val source = PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")
        val copy = source.copyTo(File(dir, source.name))
        val lines = copy.readLines(Charsets.ISO_8859_1)
        val header = lines.indexOfFirst { it.trim().removePrefix("\"").startsWith("Time(s)") }
        assertTrue(header >= 0, "Time(s) header is present")
        val delimiter = if (lines[header].count { it == ';' } > lines[header].count { it == ',' }) ';' else ','
        val cells = lines.drop(header + 1).mapNotNull {
            val value = it.substringBefore(delimiter).trim().trim('"')
            (if (delimiter == ';') value.replace(',', '.') else value).toDoubleOrNull()
        }
        assertTrue(cells.size > 10, "milliseconds are present")
        val expected = (cells.last() - cells.first()) / 1000.0
        val actual = assertNotNull(LogDetector.inspect(copy).durationSeconds)
        assertTrue(kotlin.math.abs(expected - actual) < 1e-6, "duration agrees with the independently read endpoints")
    }

    @Test
    fun `a DS1 name without a date gives no start`() {
        val f = File(dir, "log.csv")
        f.writeText("DS1 firmware:1.0,V,E,Modified,Last flash:/a.bin\nTime(s),x(-)\n1,2\n")
        assertNull(LogDetector.inspect(f).startedAt)
    }

    @Test
    fun `things that are not logs are unknown with a reason`() {
        val bin = File(dir, "a.bin").apply { writeBytes(ByteArray(1024) { (it % 7).toByte() }) }
        val xdf = File(dir, "a.xdf").apply { writeText("<XDFFORMAT version=\"1.60\">\n<XDFHEADER/>\n</XDFFORMAT>\n") }
        val empty = File(dir, "empty.csv").apply { writeText("") }
        val bannerOnly = File(dir, "banner.csv").apply {
            writeText("###\nLogfile created by ME7-Logger v1.20\n\nECU identified with following data:\nPartNumber  = 8D0907551M\n")
        }
        for (f in listOf(bin, xdf, empty, bannerOnly)) {
            val facts = LogDetector.inspect(f)
            assertEquals(LogKind.UNKNOWN, facts.kind, f.name)
            assertFalse(facts.reason.isNullOrBlank(), f.name)
        }
        assertTrue(LogDetector.inspect(bannerOnly).reason!!.contains("no signal names row"))
        assertTrue(LogDetector.inspect(empty).reason!!.contains("empty"))
    }

    @Test
    fun `the 8D0907551M BIN is not a log`() {
        assertEquals(LogKind.UNKNOWN, LogDetector.inspect(File("example/me7/bin/8D0907551M-0002.bin")).kind)
    }

    @Test
    fun `Excel-re-saved ME7Logger CSV with trailing commas parses clean partNumber and startedAt`() {
        val pad = ",".repeat(18)
        val f = File(dir, "excel_resaved_me7.csv")
        f.writeText(
            "$pad\r\n" +
                "###################################################################################$pad\r\n" +
                "Logfile created by ME7-Logger v1.20 (c) mki, 12/2010-07/2013$pad\r\n" +
                "Used EcuDefinition file: my_8D0907551M-5120.ecu$pad\r\n" +
                "ECU identified with following data:$pad\r\n" +
                "HWNumber    = 0261207143       (requested was 0261207143)$pad\r\n" +
                "SWNumber    = 1037360857       (requested was 1037360857)$pad\r\n" +
                "PartNumber  = 8D0907551M       (requested was 8D0907551M)$pad\r\n" +
                "SWVersion   = 0002             (requested was 0002)$pad\r\n" +
                "Log started at:  30.08.2020 14:03:31.270$pad\r\n" +
                "$pad\r\n" +
                "TimeStamp, nmot, wdkba\r\n" +
                "  sec.ms , rpm , DK\r\n" +
                "0.050, 2400, 12.0\r\n" +
                "0.100, 2450, 14.0\r\n"
        )
        val facts = LogDetector.inspect(f)
        assertEquals(LogKind.ME7LOGGER_CSV, facts.kind)
        assertEquals("8D0907551M", facts.partNumber)
        assertEquals("0002", facts.swVersion)
        assertEquals("0261207143", facts.hwNumber)
        assertEquals("1037360857", facts.swNumber)
        assertEquals("2020-08-30T14:03:31.27", facts.startedAt)
        assertEquals(2, facts.rows)
        assertEquals(0.05, facts.durationSeconds!!, 1e-9)
        assertTrue(facts.headerLines.none { it.endsWith(",") }, "Excel comma padding must be stripped from headerLines")
    }

    @Test
    fun `UTF-8 BOM prefixed DS1 and MxT exports are recognised cleanly`() {
        val ds1 = File(dir, "2025-01-21_16.24.32_log.csv")
        ds1.writeText(
            "\uFEFFDS1 firmware:1.0,TESTVIN0000000001,VAG MED17_1_62 test,Modified,Last flash:/sd/flash.bin\n" +
                "Time(s),nmot_w(rpm)\n1.0,2000\n2.0,3000\n"
        )
        val ds1Facts = LogDetector.inspect(ds1)
        assertEquals(LogKind.DS1_CSV, ds1Facts.kind)
        assertEquals("TESTVIN0000000001", ds1Facts.vin)
        assertEquals(2, ds1Facts.rows)

        val mxt = File(dir, "mxt_bom.csv")
        mxt.writeText(
            "\uFEFF; MxT Logger Export\n; Log started at: 2023-05-17 09:41:07\nTimeStamp,nmot_w\n0.0,2000\n0.5,2500\n"
        )
        val mxtFacts = LogDetector.inspect(mxt)
        assertEquals(LogKind.MXT_LOGGER_CSV, mxtFacts.kind)
        assertEquals("2023-05-17T09:41:07", mxtFacts.startedAt)
    }
}
