package data.parser.me7log

import data.contract.Me7LogFileContract.Header as H
import java.io.File
import kotlin.test.*

/**
 * #180: the columns a log lacks are recorded for LDRPID, PLSOL and the Optimizer as they are for Closed and Open
 * Loop, so a screen can say why it read nothing. The lacking columns are what `sed -n 21p` of each public MED9 log
 * shows against the columns each tool reads (the ME7 Funktionsrahmen variable names; see LogLoaderRefusalReplayTest).
 */
class Me7LogRefusalTest {

    private val closedLoopLog = File("example/med9/logs/closed_loop_log.csv")
    private val ldrpidLog = File("example/med9/logs/ldrpid_log.csv")
    private val openLoopLog = File("example/med9/logs/open_loop_log.csv")

    private val originalHeaders = H.entries.associateWith { it.header }

    @BeforeTest
    fun setup() {
        // The MED9 profile's names (ProfileManager.applyProfile); the rest are the defaults MED9 shares.
        H.RPM_COLUMN_HEADER.header = "nmot_w"
        H.FUEL_INJECTOR_ON_TIME_HEADER.header = "ti_w"
    }

    @AfterTest
    fun teardown() {
        originalHeaders.forEach { (header, original) -> header.header = original }
    }

    private fun lacking(type: Me7LogParser.LogType, log: File): Map<String, List<H>> =
        Me7LogParser().also { it.parseLogFile(type, log) }.filesWithoutColumns

    @Test
    fun `Optimizer records pssol_w as lacking in the LDRPID log`() {
        assertEquals(mapOf("ldrpid_log.csv" to listOf(H.REQUESTED_PRESSURE_HEADER)), lacking(Me7LogParser.LogType.OPTIMIZER, ldrpidLog))
    }

    @Test
    fun `LDRPID records ldtvm and pvdks_w as lacking in the closed loop log`() {
        assertEquals(
            mapOf("closed_loop_log.csv" to listOf(H.WASTEGATE_DUTY_CYCLE_HEADER, H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)),
            lacking(Me7LogParser.LogType.LDRPID, closedLoopLog)
        )
    }

    @Test
    fun `PLSOL records pvdks_w as lacking in the closed loop log`() {
        assertEquals(
            mapOf("closed_loop_log.csv" to listOf(H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)),
            lacking(Me7LogParser.LogType.PLSOL, closedLoopLog)
        )
    }

    // Verify-Guard: pins that the column lists accept the same logs as before
    @Test
    fun `logs that have every column are read and record nothing`() {
        for ((type, log) in listOf(
            Me7LogParser.LogType.LDRPID to ldrpidLog,
            Me7LogParser.LogType.PLSOL to ldrpidLog,
            Me7LogParser.LogType.OPTIMIZER to openLoopLog,
        )) {
            val parser = Me7LogParser()
            val values = parser.parseLogFile(type, log)
            assertTrue(values.getValue(H.TIME_STAMP_COLUMN_HEADER).isNotEmpty(), "$type read nothing of ${log.name}")
            assertEquals(emptyMap(), parser.filesWithoutColumns, "$type on ${log.name}")
        }
    }
}
