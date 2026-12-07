package data.logs

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
        assertEquals(11, files.size)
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
}
