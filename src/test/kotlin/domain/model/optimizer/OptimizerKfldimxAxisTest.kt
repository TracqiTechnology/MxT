package domain.model.optimizer

import data.contract.Me7LogFileContract
import data.parser.me7log.Me7LogParser
import domain.math.map.Map3d
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * KFLDIMX's x axis is plsolr_w, the relative boost setpoint (Funktionsrahmen ME7,
 * LDR block diagram: plsolr_w -> KFLDIMX (SNM16LDUW,SPL08LDUW)).
 */
class OptimizerKfldimxAxisTest {

    // 8D0907551M KFLDIMX axes (hPa, rpm), as xxd of 0x12B26 / 0x12AE2 with the XDF equations give them.
    private val x = arrayOf(250.0, 300.0, 350.0, 400.0, 550.0, 700.0, 850.0, 1000.0)
    private val y = arrayOf(2750.0, 3000.0, 3500.0)
    private val kfldimx = Map3d(x, y, Array(y.size) { Array(x.size) { 20.0 } })
    private val kfldrl = Map3d(arrayOf(0.0, 95.0), y, Array(y.size) { Array(2) { 0.0 } })

    // The parser reads the process-wide header names, which a profile applied by an
    // earlier test may have changed: read these logs with the names they are written with.
    private lateinit var headers: List<String>

    @BeforeTest
    fun useLogColumnNames() {
        headers = Me7LogFileContract.Header.entries.map { it.header }
        for (header in Me7LogFileContract.Header.entries) {
            COLUMNS[header.name]?.let { header.header = it }
        }
    }

    @AfterTest
    fun restoreColumnNames() {
        Me7LogFileContract.Header.entries.zip(headers).forEach { (header, name) -> header.header = name }
    }

    @Test
    fun `KFLDIMX is binned by the logged plsolr_w where the log has it`(@TempDir dir: File) {
        // The setpoint is still ramping: pssol_w - pus_w says 262 hPa, the ECU's own
        // plsolr_w says 312 hPa. Actual boost is 257 hPa.
        val log = File(dir, "log.csv")
        log.writeText(
            buildString {
                // ME7Logger's three header rows: names, units, aliases. TIME is only in the last.
                appendLine("TimeStamp, nmot      , wdkba     , ldtvm     , pus_w     , pvdks_w   , pssol_w   , rlsol_w   , rl_w      , plsolr_w  ")
                appendLine("  sec.ms , 1/min     , %         , %         , mbar      , mbar      , mbar      , %         , %         , mbar      ")
                appendLine("\"TIME\",\"EngineSpeed\",\"ThrottlePlateAngle\",\"WastegateDutyCycle\",\"BaroPressure\",\"BoostPressure\",\"BoostDesired\",\"LoadDesired\",\"Load\",\"RelBoostDesired\"")
                repeat(12) { appendLine("${it * 0.05},3000,90.0,10.1563,837.734,1095.0,1100.0,110.0,108.0,312.4") }
            }
        )

        val delta = suggest(Me7LogParser().parseLogFile(Me7LogParser.LogType.OPTIMIZER, log))

        assertEquals(0, delta.sampleCounts[1][0], "3000 rpm / 250 hPa has no row")
        assertEquals(12, delta.sampleCounts[1][1], "3000 rpm / 300 hPa (plsolr_w 312.4)")
        assertEquals(10.1563, delta.suggested.zAxis[1][1], 1e-9, "3000 rpm / 300 hPa")
    }

    @Test
    fun `KFLDIMX rows of a log without plsolr_w are binned by pssol_w minus pus_w`(@TempDir dir: File) {
        // Both logs in one directory: the one with plsolr_w must not shift the other's rows.
        File(dir, "a.csv").writeText(
            buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,pssol_w,rlsol_w,rl_w")
                // 20180722 t 280.770: setpoint 320.7 hPa (300 column), actual 271.5 hPa (250 column).
                repeat(12) { appendLine("${it * 0.05},2760,90.0,21.0938,838.984,1110.47,1159.69,110.0,108.0") }
            }
        )
        File(dir, "b.csv").writeText(
            buildString {
                // ME7Logger's three header rows: names, units, aliases. TIME is only in the last.
                appendLine("TimeStamp, nmot      , wdkba     , ldtvm     , pus_w     , pvdks_w   , pssol_w   , rlsol_w   , rl_w      , plsolr_w  ")
                appendLine("  sec.ms , 1/min     , %         , %         , mbar      , mbar      , mbar      , %         , %         , mbar      ")
                appendLine("\"TIME\",\"EngineSpeed\",\"ThrottlePlateAngle\",\"WastegateDutyCycle\",\"BaroPressure\",\"BoostPressure\",\"BoostDesired\",\"LoadDesired\",\"Load\",\"RelBoostDesired\"")
                repeat(12) { appendLine("${it * 0.05},3500,90.0,59.0,837.734,1690.0,1700.0,150.0,148.0,862.3") }
            }
        )

        val delta = suggest(Me7LogParser().parseLogDirectory(Me7LogParser.LogType.OPTIMIZER, dir) { _, _ -> })

        assertEquals(0, delta.sampleCounts[0][0], "2750 rpm / 250 hPa has no row")
        assertEquals(12, delta.sampleCounts[0][1], "2750 rpm / 300 hPa")
        assertEquals(21.0938, delta.suggested.zAxis[0][1], 1e-9, "2750 rpm / 300 hPa")
        assertEquals(12, delta.sampleCounts[2][6], "3500 rpm / 850 hPa")
        assertEquals(59.0, delta.suggested.zAxis[2][6], 1e-9, "3500 rpm / 850 hPa")
    }

    private fun suggest(values: Map<Me7LogFileContract.Header, List<Double>>): MapDelta =
        OptimizerCalculator.analyze(
            values = values,
            kfldrlMap = kfldrl,
            kfldimxMap = kfldimx,
            kfpbrkMap = null,
            kfldimxOverheadPercent = 0.0
        ).suggestedMaps.kfldimx!!

    private companion object {
        val COLUMNS = mapOf(
            "TIME_STAMP_COLUMN_HEADER" to "TIME",
            "RPM_COLUMN_HEADER" to "nmot",
            "THROTTLE_PLATE_ANGLE_HEADER" to "wdkba",
            "WASTEGATE_DUTY_CYCLE_HEADER" to "ldtvm",
            "BAROMETRIC_PRESSURE_HEADER" to "pus_w",
            "ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER" to "pvdks_w",
            "REQUESTED_PRESSURE_HEADER" to "pssol_w",
            "REQUESTED_LOAD_HEADER" to "rlsol_w",
            "ENGINE_LOAD_HEADER" to "rl_w",
            "ACTUAL_LOAD_HEADER" to "ACTUAL rl",
            "RELATIVE_REQUESTED_PRESSURE_HEADER" to "plsolr_w"
        )
    }
}
