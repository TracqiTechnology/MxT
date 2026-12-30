package data.parser.med17log

import data.contract.Me7LogFileContract
import data.contract.LogHeaderConfig
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import ecu.registry.EcuModules
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*
import support.PrivateTestData

/**
 * Tests for [Med17LogAdapter] — verifies signal mapping from MED17 to ME7 format.
 */
class Med17LogAdapterTest {

    private val parser = Med17LogParser()

    private fun logFile(name: String): File {
        val url = javaClass.classLoader.getResource("logs/$name")
            ?: PrivateTestData.missing("logs/$name")
        return File(url.toURI())
    }

    private fun parsedOptimizerData(): Map<Med17LogFileContract.Header, List<Double>> {
        return parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))
    }

    private fun parsedLdrpidData(): Map<Med17LogFileContract.Header, List<Double>> {
        return parser.parseLogFile(Med17LogParser.LogType.LDRPID, logFile("2025-01-21_16.24.32_log(1).csv"))
    }

    // ── T4: Optimizer mapping ───────────────────────────────────────

    @Test
    fun `toMe7OptimizerFormat populates required ME7 headers`() {
        val med17Data = parsedOptimizerData()
        val me7Data = Med17LogAdapter.toMe7OptimizerFormat(med17Data)

        val requiredHeaders = listOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER,
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER,
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER,
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER,
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER,
        )

        for (header in requiredHeaders) {
            val list = me7Data[header]
            assertNotNull(list, "ME7 header ${header.name} should be present")
            assertTrue(list.isNotEmpty(), "ME7 header ${header.name} should have data")
        }
    }

    @Test
    fun `toMe7OptimizerFormat preserves signal values through mapping`() {
        val med17Data = parsedOptimizerData()
        val me7Data = Med17LogAdapter.toMe7OptimizerFormat(med17Data)

        // RPM: MED17 nmot_w → ME7 RPM — values should be identical
        val med17Rpms = med17Data[Med17LogFileContract.Header.RPM_COLUMN_HEADER]!!
        val me7Rpms = me7Data[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
        assertEquals(med17Rpms.size, me7Rpms.size, "RPM list sizes should match")
        assertEquals(med17Rpms[0], me7Rpms[0], 0.001, "First RPM value should pass through unchanged")

        // Engine load: MED17 rl_w → ME7 ENGINE_LOAD
        val med17Load = med17Data[Med17LogFileContract.Header.ENGINE_LOAD_HEADER]!!
        val me7Load = me7Data[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]!!
        assertEquals(med17Load[0], me7Load[0], 0.001, "Engine load should pass through unchanged")

        // Boost pressure: MED17 psrg_w → ME7 ABSOLUTE_BOOST_PRESSURE_ACTUAL
        val med17Boost = med17Data[Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!
        val me7Boost = me7Data[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!
        assertEquals(med17Boost[0], me7Boost[0], 0.001, "Boost pressure should pass through unchanged")
    }

    @Test
    fun `toMe7OptimizerFormat maps rl_w to both ENGINE_LOAD and ACTUAL_LOAD`() {
        val med17Data = parsedOptimizerData()
        val me7Data = Med17LogAdapter.toMe7OptimizerFormat(med17Data)

        val engineLoad = me7Data[Me7LogFileContract.Header.ENGINE_LOAD_HEADER]!!
        val actualLoad = me7Data[Me7LogFileContract.Header.ACTUAL_LOAD_HEADER]!!

        assertEquals(engineLoad.size, actualLoad.size, "Both load lists should have same size")
        assertEquals(engineLoad[0], actualLoad[0], 0.001, "rl_w should be mapped to both ENGINE_LOAD and ACTUAL_LOAD")
    }

    @Test
    fun `toMe7OptimizerFormat leaves MAF signals empty`() {
        val med17Data = parsedOptimizerData()
        val me7Data = Med17LogAdapter.toMe7OptimizerFormat(med17Data)

        // MED17 has no MAF sensor — these should be empty lists
        val mafVoltage = me7Data[Me7LogFileContract.Header.MAF_VOLTAGE_HEADER]!!
        val mafGrams = me7Data[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER]!!

        assertTrue(mafVoltage.isEmpty(), "MAF voltage should be empty for MED17 (speed-density)")
        assertTrue(mafGrams.isEmpty(), "MAF g/s should be empty for MED17 (speed-density)")
    }

    @Test
    fun `toMe7OptimizerFormat produces correct row count`() {
        val med17Data = parsedOptimizerData()
        val me7Data = Med17LogAdapter.toMe7OptimizerFormat(med17Data)

        assertEquals(949, me7Data[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.size)
    }

    // ── T5: LDRPID mapping ──────────────────────────────────────────

    @Test
    fun `toMe7LdrpidFormat populates required headers`() {
        val med17Data = parsedLdrpidData()
        val me7Data = Med17LogAdapter.toMe7LdrpidFormat(med17Data)

        val requiredHeaders = listOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER,
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER,
        )

        for (header in requiredHeaders) {
            val list = me7Data[header]
            assertNotNull(list, "ME7 LDRPID header ${header.name} should be present")
            assertTrue(list.isNotEmpty(), "ME7 LDRPID header ${header.name} should have data")
        }
    }

    @Test
    fun `toMe7LdrpidFormat preserves values`() {
        val med17Data = parsedLdrpidData()
        val me7Data = Med17LogAdapter.toMe7LdrpidFormat(med17Data)

        val med17Rpms = med17Data[Med17LogFileContract.Header.RPM_COLUMN_HEADER]!!
        val me7Rpms = me7Data[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!
        assertEquals(med17Rpms[0], me7Rpms[0], 0.001, "RPM should pass through unchanged")
        assertEquals(949, me7Rpms.size, "Should have 949 LDRPID rows")
    }

    @Test
    fun `an incomplete DS1 log is refused alone, naming what it lacks, and skipped beside a usable one`(@TempDir dir: File) {
        val incomplete = File(dir, "no_requested_load.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Load rel(rl_w) (%),Pres pre throt(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Pres atmo(pu_w) (hPa),WGDC(tvldste_w) (%)
                0.0,3500,99.0,160.0,2100.0,2150.0,1000.0,65.0
                0.1,4000,99.0,175.0,2200.0,2250.0,1000.0,70.0
                """.trimIndent() + "\n"
            )
        }
        val usable = File(dir, "usable.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Load rel(rl_w) (%),Load tgt(rlsol_w) (%),Pres intake manifold abs(psrg_w) (hPa),Pres tgt before throt(pvds_w) (hPa),Pres atmo(pu_w) (hPa),WGDC(tvldste_w) (%)
                0.0,3600,99.0,180.0,185.0,2210.5,2240.0,1005.0,62.0
                0.1,4200,99.0,192.0,195.0,2315.25,2330.0,1005.0,66.0
                """.trimIndent() + "\n"
            )
        }
        val adapter = EcuModules.forPlatform(EcuPlatform.MED17).logs
        fun parse(vararg files: File) = adapter.parseOptimizerLogs(files.toList(), "the logs", 80.0, headers = LogHeaderConfig.DEFAULT)

        val alone = parse(incomplete)
        val refusal = assertNotNull(alone.fatalError)
        assertTrue(refusal.startsWith("No usable log data in the logs:"), refusal)
        assertTrue(incomplete.name in refusal && "rlsol_w" in refusal, refusal)
        assertTrue(alone.me7FormatValues.isEmpty())

        val mixed = parse(incomplete, usable)
        assertNull(mixed.fatalError)
        val warning = assertNotNull(mixed.warning)
        assertTrue(warning.startsWith("Skipped 1 incomplete log(s):"), warning)
        assertTrue(incomplete.name in warning && "rlsol_w" in warning, warning)
        assertEquals(
            listOf(2210.5, 2315.25),
            mixed.me7FormatValues[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER],
        )
        assertEquals(listOf(usable.name to 2), mixed.logSummaries.map { it.fileName to it.wotSampleCount })
    }
}
