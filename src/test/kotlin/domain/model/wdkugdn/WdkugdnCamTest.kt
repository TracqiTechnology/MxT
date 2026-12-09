package domain.model.wdkugdn

import data.contract.Me7LogFileContract
import data.parser.me7log.WdkugdnLogParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WdkugdnCamTest {
    private val axis = listOf(240.0, 520.0, 760.0, 1000.0, 1520.0, 2000.0, 2520.0, 3000.0, 3520.0, 4000.0, 5000.0, 6000.0)

    private fun rows(vararg samples: Triple<Double, Double, Double>) =
        WdkugdnLogParser.Log("log.csv", samples.map { (rpm, throttle, cam) -> WdkugdnLogParser.Sample(rpm, throttle, cam) })

    private fun bin(vararg logs: WdkugdnLogParser.Log) = WdkugdnCam.bin(axis, logs.toList(), "wnwsrm_w")

    @Test
    fun `bins end at the midpoints and the outer bins reach half the neighbouring gap`() {
        assertEquals(0, WdkugdnCam.binOf(axis, 100.0))   // 240 - (520 - 240) / 2
        assertNull(WdkugdnCam.binOf(axis, 99.9))
        assertEquals(0, WdkugdnCam.binOf(axis, 379.9))
        assertEquals(1, WdkugdnCam.binOf(axis, 380.0))   // (240 + 520) / 2
        assertEquals(9, WdkugdnCam.binOf(axis, 4499.9))  // (4000 + 5000) / 2
        assertEquals(10, WdkugdnCam.binOf(axis, 4500.0))
        assertEquals(11, WdkugdnCam.binOf(axis, 6500.0)) // 6000 + (6000 - 5000) / 2
        assertNull(WdkugdnCam.binOf(axis, 6500.1))
    }

    @Test
    fun `a breakpoint's angle is the mean of its WOT samples across all logs, and part throttle is ignored`() {
        val a = rows(Triple(4000.0, 95.0, 10.0), Triple(4010.0, 95.0, 10.0), Triple(1000.0, 30.0, 40.0))
        val b = rows(Triple(3990.0, 95.0, 30.0), Triple(4000.0, 95.0, 30.0), Triple(5000.0, 95.0, 20.0), Triple(6000.0, 80.0, 20.0))
        val result = bin(a, b)
        assertEquals(20.0, result.angles[9]!!, 1e-9, "mean of 10, 10, 30, 30")
        assertEquals(20.0, result.angles[10]!!, 1e-9)
        assertEquals(20.0, result.angles[11]!!, 1e-9, "wdkba 80 counts")
        assertNull(result.angles[3], "the part-throttle sample at 1000 rpm is not a sample")
        assertEquals((0..8).toList(), result.uncovered)
        assertEquals("wnwsrm_w", result.column)
        assertEquals(2, result.logCount)
    }

    @Test
    fun `wdkba just under 80 is not full throttle`() {
        assertEquals(12, bin(rows(Triple(4000.0, 79.9, 10.0))).uncovered.size)
    }

    @Test
    fun `the angles are averaged, not the outputs (unequal sample counts weigh by sample)`() {
        val result = bin(rows(Triple(4000.0, 90.0, 10.0), Triple(4000.0, 90.0, 10.0), Triple(4000.0, 90.0, 40.0)))
        assertEquals(20.0, result.angles[9]!!, 1e-9)
    }

    // ── the parser: every column through Setup -> Log Headers ──

    private fun log(vararg columns: String, rows: List<List<String>>): File {
        val file = File.createTempFile("wdkugdn-log", ".csv").also { it.deleteOnExit() }
        val header = listOf("TimeStamp", "nmot", "wdkba") + columns
        file.writeText(
            "###\nLogfile created by ME7-Logger\n\n" + header.joinToString(", ") + "\n" +
                (listOf("sec.ms", "1/min", "%") + columns.map { "°KW" }).joinToString(", ") + "\n" +
                rows.joinToString("\n") { it.joinToString(", ") } + "\n"
        )
        return file
    }

    @Test
    fun `the configured cam column is read, the default is wnwsrm_w and another column is ignored`() {
        assertEquals("wnwsrm_w", Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader)
        assertEquals("Intake Cam Angle", Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.title)
        val parsed = WdkugdnLogParser.parse(listOf(log("wnwi_w", "wnwsrm_w", rows = listOf(listOf("0.0", "4000", "95", "40", "20")))))
        assertNull(parsed.refusal)
        val sample = parsed.logs.single().samples.single()
        assertEquals(20.0, sample.cam, "wnwsrm_w, not wnwi_w")
        assertEquals(4000.0, sample.rpm)
        assertEquals(95.0, sample.throttle)
    }

    @Test
    fun `the cam column, nmot and wdkba are found by the names Setup holds`() {
        val cam = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER
        val rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER
        val throttle = Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER
        val before = Triple(cam.header, rpm.header, throttle.header)
        try {
            cam.header = "wnwi_w"
            rpm.header = "nmot_w"
            throttle.header = "wdkba_w"
            val file = File.createTempFile("wdkugdn-log", ".csv").also { it.deleteOnExit() }
            file.writeText("TimeStamp, nmot_w, wdkba_w, wnwi_w, wnwsrm_w\nsec.ms, 1/min, %, °KW, °KW\n0.0, 5000, 90, 10, 40\n")
            val parsed = WdkugdnLogParser.parse(listOf(file))
            assertNull(parsed.refusal)
            val sample = parsed.logs.single().samples.single()
            assertEquals(listOf(5000.0, 90.0, 10.0), listOf(sample.rpm, sample.throttle, sample.cam))
        } finally {
            cam.header = before.first
            rpm.header = before.second
            throttle.header = before.third
        }
    }

    @Test
    fun `a log without the configured cam column is refused, naming the file, the column and where it is set`() {
        val ok = log("wnwsrm_w", rows = listOf(listOf("0.0", "4000", "95", "20")))
        val without = log("wnwi_w", rows = listOf(listOf("0.0", "4000", "95", "10")))
        val parsed = WdkugdnLogParser.parse(listOf(ok, without))
        assertEquals(listOf(ok.name), parsed.logs.map { it.name }, "the file that has the column is still read")
        assertEquals(mapOf(without.name to listOf(Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER)), parsed.lacking)
        val reason = parsed.refusal!!
        assertTrue(without.name in reason && "wnwsrm_w" in reason && "Setup → Log Headers" in reason, reason)
        assertTrue(ok.name !in reason, reason)
    }

    @Test
    fun `a file without nmot or wdkba is refused and names them`() {
        val file = File.createTempFile("wdkugdn-log", ".csv").also { it.deleteOnExit() }
        file.writeText("TimeStamp, nmot, wnwsrm_w\nsec.ms, 1/min, °KW\n0.0, 4000, 20\n")
        val parsed = WdkugdnLogParser.parse(listOf(file))
        assertEquals(0, parsed.logs.size)
        assertEquals(listOf(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER), parsed.lacking[file.name])
        assertTrue("wdkba" in parsed.refusal!!, parsed.refusal)
        val empty = File.createTempFile("wdkugdn-log", ".csv").also { it.deleteOnExit() }
        empty.writeText("not a log\n")
        assertEquals(3, WdkugdnLogParser.parse(listOf(empty)).lacking[empty.name]!!.size)
    }
}
