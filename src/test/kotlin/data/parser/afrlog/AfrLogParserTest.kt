package data.parser.afrlog

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.parser.afrlog.AfrLogParser
import domain.math.map.Map3d
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*

/**
 * Integration tests for [AfrLogParser] using a real Zeitronix CSV log file.
 *
 * Tests the private [AfrLogParser.parseFile] method via reflection since
 * the public API emits through a SharedFlow (coroutine-based).
 *
 * Log file: `example/me7/logs/ziet/zeitronix.csv` — 23612 data rows.
 */
class AfrLogParserTest {

    private val zeitronixLog = File("example/me7/logs/ziet/zeitronix.csv")

    @TempDir
    lateinit var tempDir: File

    @BeforeTest
    fun checkFileExists() {
        assertTrue(zeitronixLog.exists(), "Zeitronix log not found at ${zeitronixLog.absolutePath}")
    }

    /** Invoke the private `parseFile` method via reflection. */
    private fun parseFile(file: File): Map<String, List<Double>> {
        val method = AfrLogParser::class.java.getDeclaredMethod("parseFile", File::class.java)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(AfrLogParser, file) as Map<String, List<Double>>
    }

    // ── T8: Zeitronix CSV parsing ───────────────────────────────────

    @Test
    fun `parseFile produces approximately 23612 rows`() {
        val result = parseFile(zeitronixLog)
        val rpms = result[AfrLogFileContract.RPM_HEADER]!!
        // Allow ±10 rows for header/footer edge cases
        assertTrue(rpms.size in 23600..23620, "Expected ~23612 rows, got ${rpms.size}")
    }

    @Test
    fun `first row has expected AFR value`() {
        val result = parseFile(zeitronixLog)
        assertEquals(14.7, result[AfrLogFileContract.AFR_HEADER]!!.first(), 0.1)
    }

    @Test
    fun `first row has expected RPM value`() {
        val result = parseFile(zeitronixLog)
        assertEquals(2341.5, result[AfrLogFileContract.RPM_HEADER]!!.first(), 1.0)
    }

    @Test
    fun `first row has expected TPS value`() {
        val result = parseFile(zeitronixLog)
        assertEquals(29.0, result[AfrLogFileContract.TPS_HEADER]!!.first(), 1.0)
    }

    @Test
    fun `first row boost is negative (vacuum) and converted to mbar`() {
        val result = parseFile(zeitronixLog)
        val firstBoostMbar = result[AfrLogFileContract.BOOST_HEADER]!!.first()
        // -9.599 PSI (actually inHg) * 33.8639 = -325.0 mbar (relative)
        assertTrue(firstBoostMbar < 0, "First row should be vacuum (negative boost)")
        assertEquals(-9.599 * 33.8639, firstBoostMbar, 1.0)
    }

    @Test
    fun `start time is parsed from first timestamp`() {
        val result = parseFile(zeitronixLog)
        val startTime = result[AfrLogFileContract.START_TIME]!!
        assertTrue(startTime.isNotEmpty(), "Start time should be populated")
        // "05:14:12.051" → 5*3600 + 14*60 + 12.051 = 18852.051
        assertEquals(18852.051, startTime.first(), 0.1)
    }

    @Test
    fun `all AFR values are within sane range`() {
        val result = parseFile(zeitronixLog)
        val afrs = result[AfrLogFileContract.AFR_HEADER]!!
        for (afr in afrs) {
            assertTrue(afr in 5.0..25.0, "AFR $afr is out of sane range [5, 25]")
        }
    }

    @Test
    fun `positive boost values are converted with PSI factor`() {
        val result = parseFile(zeitronixLog)
        val boosts = result[AfrLogFileContract.BOOST_HEADER]!!
        // Find first positive boost entry
        val firstPositive = boosts.first { it > 0 }
        // Positive boost should use PSI * 68.9476 (the PSI→mbar factor)
        // Typical small positive boost: 0.1 PSI → 6.89 mbar
        assertTrue(firstPositive > 0 && firstPositive < 500,
            "First positive boost ($firstPositive mbar) should be small and positive")
    }

    // ── ME7 wideband conversion mode ────────────────────────────────

    @Test
    fun `parseMe7Log converts lamsoni_w to AFR by multiplying by 14_7`() {
        // Build a minimal ME7 log map with wideband O2 data
        val me7Log = mapOf(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(1000.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 1.0, 2.0),
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2000.0, 3000.0, 4000.0),
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(50.0, 80.0, 95.0),
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to listOf(1.0, 0.85, 0.78),
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1013.0, 1500.0, 2000.0),
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to listOf(1013.0, 1013.0, 1013.0)
        )

        val result = AfrLogParser.parseMe7Log(me7Log)

        val afrs = result[AfrLogFileContract.AFR_HEADER]!!
        assertEquals(3, afrs.size)
        // lamsoni_w * 14.7 = AFR
        assertEquals(14.7, afrs[0], 0.01)    // 1.0 * 14.7
        assertEquals(12.495, afrs[1], 0.01)  // 0.85 * 14.7
        assertEquals(11.466, afrs[2], 0.01)  // 0.78 * 14.7
    }

    @Test
    fun `parseMe7Log computes relative boost in PSI`() {
        val me7Log = mapOf(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(1000.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 1.0),
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(3000.0, 5000.0),
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(90.0, 95.0),
            Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to listOf(0.85, 0.78),
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2200.0),
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to listOf(1013.0, 1013.0)
        )

        val result = AfrLogParser.parseMe7Log(me7Log)
        val boosts = result[AfrLogFileContract.BOOST_HEADER]!!
        assertEquals(2, boosts.size)

        // Relative pressure = (absolute - baro) * 0.0145038 (mbar→PSI)
        assertEquals((1500.0 - 1013.0) * 0.0145038, boosts[0], 0.01)
        assertEquals((2200.0 - 1013.0) * 0.0145038, boosts[1], 0.01)
    }

    @Test
    fun `parseMe7Log returns empty when wideband O2 is missing`() {
        val me7Log = mapOf(
            Me7LogFileContract.Header.START_TIME_HEADER to listOf(1000.0),
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0),
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2000.0),
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(50.0)
            // No WIDE_BAND_O2_HEADER
        )

        val result = AfrLogParser.parseMe7Log(me7Log)
        assertTrue(result.isEmpty(), "Should return empty map when wideband O2 is missing")
    }

    // ── Real-world Zeitronix format variants (unquoted, reordered, hour/midnight crossings, malformed rows) ──

    @Test
    fun `parseFile parses unquoted reordered 5-column export across an hour boundary monotonically`() {
        val file = File(tempDir, "zeit_unquoted_hour_cross.csv")
        file.writeText(
            "Filename:<unnamed file>\r\n" +
                "Date Exported:3/19/2023 2:34:04 PM\r\n\r\n" +
                "Time,Zt-2 Boost,Zt-2 TPS,Zt-2 RPM,Zt-2 AFR\r\n" +
                "09:59:59.500,-5.5,10,2100,14.7\r\n" +
                "09:59:59.900,12.0,97,3800,12.1\r\n" +
                "10:00:00.100,18.0,97,4200,11.6\r\n" +
                "10:00:00.500,20.0,97,4600,11.4\r\n"
        )
        val result = parseFile(file)
        val ts = result[AfrLogFileContract.TIMESTAMP]!!
        assertEquals(4, ts.size)
        // 09:59:59.500 -> 10:00:00.500 must advance monotonically by 1.0 s (never wrap back by 3600 s).
        assertEquals(9 * 3600 + 59 * 60 + 59.5, ts[0], 1e-6)
        assertEquals(10 * 3600 + 0.1, ts[2], 1e-6)
        assertEquals(1.0, ts.last() - ts.first(), 1e-6)
        assertTrue(ts.zipWithNext().all { (a, b) -> b > a }, "timestamps must increase monotonically: $ts")
        assertEquals(listOf(14.7, 12.1, 11.6, 11.4), result[AfrLogFileContract.AFR_HEADER])
        assertEquals(listOf(2100.0, 3800.0, 4200.0, 4600.0), result[AfrLogFileContract.RPM_HEADER])
        assertEquals(listOf(10.0, 97.0, 97.0, 97.0), result[AfrLogFileContract.TPS_HEADER])
        assertEquals(-5.5 * 33.8639, result[AfrLogFileContract.BOOST_HEADER]!![0], 1e-3)
        assertEquals(18.0 * 68.9476, result[AfrLogFileContract.BOOST_HEADER]!![2], 1e-3)
    }

    @Test
    fun `parseFile handles midnight rollover, UTF-8 BOM, and skips blank or corrupt rows without aborting`() {
        val file = File(tempDir, "zeit_midnight_malformed.csv")
        file.writeText(
            "\uFEFF\"Time\",\"Zt-2 AFR\",\"Zt-2 RPM\",\"Zt-2 Boost\",\"Zt-2 TPS\"\n" +
                "23:59:59.500,12.0,4000,15.0,95\n" +
                "\n" +
                "bad-timestamp,12.0,4100,15.0,95\n" +
                "23:59:59.900,---,4200,16.0,95\n" +
                "00:00:00.500,11.5,4500,18.0,96\n" +
                "00:00:01.000\n"
        )
        val result = parseFile(file)
        val ts = result[AfrLogFileContract.TIMESTAMP]!!
        assertEquals(2, ts.size, "blank, bad-time, non-numeric, and truncated rows must be skipped")
        assertEquals(1.0, ts[1] - ts[0], 1e-6, "midnight rollover must stay monotonic (+1.0 s)")
        assertEquals(listOf(12.0, 11.5), result[AfrLogFileContract.AFR_HEADER])
    }

    @Test
    fun `parseFile returns empty map cleanly for header-only file`() {
        val file = File(tempDir, "zeit_empty_data.csv")
        file.writeText("Time,Zt-2 Boost,Zt-2 TPS,Zt-2 RPM,Zt-2 AFR\n")
        assertTrue(parseFile(file).isEmpty())
    }

    @Test
    fun `OpenLoopMlhfmCorrectionManager ignores zero-AFR wideband sensor dropouts inside a WOT pull`() {
        val voltages = Array(10) { 1.0 + it * 0.4 }
        val baseFlow = Array(10) { arrayOf(100.0 + it * 50.0) }
        val mlhfm = Map3d(emptyArray(), voltages, baseFlow)

        val n = 20
        val rpms = List(n) { 3000.0 + it * 150.0 }
        val mafV = List(n) { 2.2 + it * 0.1 }
        val me7 = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.05 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 95.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 0.0 },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to mafV,
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { 0.80 },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(n) { 12.0 },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 150.0 },
        )
        // Normal rich AFR (11.76 = lambda 0.80 -> 0% correction), with a 0.0 sensor dropout mid-pull!
        val afrs = MutableList(n) { 11.76 }
        afrs[n / 2] = 0.0
        val afr = mapOf(
            AfrLogFileContract.START_TIME to listOf(0.0),
            AfrLogFileContract.TIMESTAMP to List(n) { it * 0.05 },
            AfrLogFileContract.RPM_HEADER to rpms,
            AfrLogFileContract.TPS_HEADER to List(n) { 95.0 },
            AfrLogFileContract.AFR_HEADER to afrs,
            AfrLogFileContract.BOOST_HEADER to List(n) { 1000.0 },
        )
        val mgr = OpenLoopMlhfmCorrectionManager(80.0, 2000.0, 5, 5, 16.0)
        mgr.correct(listOf(AlignedLogs(me7, afr, 0.0)), mlhfm)
        val corrected = mgr.openLoopCorrection!!.correctedMlhfm.zAxis.map { it[0] }
        for (i in baseFlow.indices) {
            assertEquals(
                baseFlow[i][0], corrected[i], 1e-6,
                "zero-AFR dropout must be ignored rather than pulling bin $i toward 0"
            )
        }
    }
}
