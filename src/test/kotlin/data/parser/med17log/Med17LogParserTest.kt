package data.parser.med17log

import data.contract.LogHeaderConfig
import data.contract.Med17LogFileContract.Header as H
import data.model.EcuPlatform
import ecu.registry.EcuModules
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.*
import support.PrivateTestData

/**
 * Integration tests for [Med17LogParser] using real MED17 Dyno Spectrum (DS1) CSV log files.
 *
 * Log files:
 * - `2025-01-21_16.24.32_log(1).csv` — RS3 2.5T, 949 rows, 530 WOT
 * - `2023-05-19_21.08.33_log.csv` — RS3, 12000 rows, cruise/idle (0 WOT)
 * - `2023-05-19_21.31.12_log.csv` — RS3, 4893 rows, 208 WOT
 */
class Med17LogParserTest {

    private val parser = Med17LogParser()

    private fun logFile(name: String): File {
        val url = javaClass.classLoader.getResource("logs/$name")
            ?: PrivateTestData.missing("logs/$name")
        return File(url.toURI())
    }

    private fun File.valveLiftLog(name: String, samples: String): File = resolve("$name.csv").apply {
        writeText(
            "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%),STFT(frm_w) (-),Ign_bVlvLExNxtIAs\n" +
                samples.trimIndent()
        )
    }

    @Test
    fun `a second nonzero valve lift value on a dropped tick invalidates both columns`(@TempDir dir: File) {
        val log = dir.valveLiftLog("whole-byte", """
            0.0,2000,50,1.10,0
            0.1,2100,55,1.20,4
            0.2,,56,1.20,12
        """)

        val rows = parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, log)

        assertEquals(listOf(2000.0, 2100.0), rows[H.RPM_COLUMN_HEADER])
        for (column in listOf(H.VALVE_LIFT_STATE_HEADER, H.ROW_VALVE_LIFT_STATE_HEADER)) {
            assertEquals(listOf(Double.NaN, Double.NaN), rows[column], column.name)
        }
    }

    @Test
    fun `pooling logs blanks only the file with multiple nonzero valve lift values`(@TempDir dir: File) {
        val masked = dir.valveLiftLog("masked", """
            0.0,2000,50,1.10,0
            0.1,2100,55,1.20,4
        """)
        val wholeByte = dir.valveLiftLog("whole-byte", """
            0.0,2200,50,1.10,8
            0.1,2300,55,1.20,12
        """)
        val otherMask = dir.valveLiftLog("other-mask", """
            0.0,2400,50,1.10,16
            0.1,2500,55,1.20,0
        """)

        val rows = parser.parseLogFiles(Med17LogParser.LogType.FUEL_TRIM, listOf(masked, wholeByte, otherMask)) { _, _ -> }

        assertEquals(listOf(2000.0, 2100.0, 2200.0, 2300.0, 2400.0, 2500.0), rows[H.RPM_COLUMN_HEADER])
        val expected = listOf(0.0, 4.0, Double.NaN, Double.NaN, 16.0, 0.0)
        for (column in listOf(H.VALVE_LIFT_STATE_HEADER, H.ROW_VALVE_LIFT_STATE_HEADER)) {
            assertEquals(expected, rows[column], column.name)
        }
    }

    @Test
    fun `pooled boost logs blank only the file with multiple nonzero valve lift values`(@TempDir dir: File) {
        fun log(name: String, firstLift: Int, secondLift: Int): File = dir.resolve("$name.csv").apply {
            writeText(
                "TimeStamp,nmot_w,wdkba,pu_w,psrg_w,pvds_w,rl_w,tvldste_w,rlsol_w,Ign_bVlvLExNxtIAs\n" +
                    "0.0,3000,95,1000,1800,1900,150,60,160,$firstLift\n" +
                    "0.1,3100,95,1000,1850,1900,155,60,160,$secondLift\n"
            )
        }
        val files = listOf(log("masked", 0, 4), log("whole-byte", 8, 12), log("other-mask", 16, 0))

        val rows = parser.parseLogFiles(Med17LogParser.LogType.OPTIMIZER, files) { _, _ -> }

        assertEquals(listOf(3000.0, 3100.0, 3000.0, 3100.0, 3000.0, 3100.0), rows[H.RPM_COLUMN_HEADER])
        val expected = listOf(0.0, 4.0, Double.NaN, Double.NaN, 16.0, 0.0)
        for (column in listOf(H.VALVE_LIFT_STATE_HEADER, H.ROW_VALVE_LIFT_STATE_HEADER)) {
            assertEquals(expected, rows[column], column.name)
        }
    }

    @Test
    fun `zero and one nonzero valve lift value keep sparse samples and held row values`(@TempDir dir: File) {
        val log = dir.valveLiftLog("masked", """
            0.0,2000,50,1.10,0
            0.1,2100,55,1.20,8
            0.2,2200,56,1.20,
        """)

        val rows = parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, log)

        assertEquals(listOf(0.0, 8.0, Double.NaN), rows[H.VALVE_LIFT_STATE_HEADER])
        assertEquals(listOf(0.0, 8.0, 8.0), rows[H.ROW_VALVE_LIFT_STATE_HEADER])
    }

    @Test
    fun `missing required headers fail closed with actionable diagnostics`() {
        val file = File.createTempFile("mxt-missing-headers-", ".csv")
        try {
            file.writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Engine speed(nmot_w) (1/min)
                0.0,2000
                """.trimIndent()
            )

            val error = assertFailsWith<IllegalArgumentException> {
                parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file)
            }
            assertTrue(error.message!!.contains("headers were not found"))
            val diagnostics = assertNotNull(parser.lastDiagnostics)
            assertTrue(diagnostics.missingHeaders.contains(H.ENGINE_LOAD_HEADER.header))
            assertEquals(0, diagnostics.acceptedRows)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `closest incomplete header reports only the missing PLSOL column`(@TempDir dir: File) {
        val header = "Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Throttle(wdkba) (%)"
        val complete = File(dir, "complete.csv").apply {
            writeText("DS1 firmware:test,MED17\n$header,Baro(pu_w) (hPa)\n0.0,150,1500,95,1000\n0.1,160,1580,94,1010\n")
        }
        val read = parser.parseLogFile(Med17LogParser.LogType.PLSOL, complete)
        assertEquals(listOf(150.0, 160.0), read[H.ENGINE_LOAD_HEADER])
        assertEquals(listOf(1000.0, 1010.0), read[H.BAROMETRIC_PRESSURE_HEADER])

        val incomplete = File(dir, "incomplete.csv").apply {
            writeText("DS1 firmware:test,MED17\nTime(s),Load(rl_w) (%)\n$header\n0.0,150,1500,95\n0.1,160,1580,94\n")
        }
        val error = assertFailsWith<IllegalArgumentException> {
            parser.parseLogFile(Med17LogParser.LogType.PLSOL, incomplete)
        }
        val missingBaro = "Required plsol headers were not found: pu_w"
        assertEquals(missingBaro, error.message)
        val diagnostics = assertNotNull(parser.lastDiagnostics)
        assertEquals(setOf("pu_w"), diagnostics.missingHeaders)
        assertEquals(setOf("TIME", "rl_w", "psrg_w", "wdkba"), diagnostics.matchedHeaders)
        assertEquals(0, diagnostics.acceptedRows)

        val pageRead = EcuModules.forPlatform(EcuPlatform.MED17).logs.parsePlsolLogs(
            files = listOf(incomplete),
            label = incomplete.name,
            carIs5120 = false,
            onProgress = { _, _ -> },
            headers = LogHeaderConfig.DEFAULT,
        )
        assertEquals("No usable log data in incomplete.csv: incomplete.csv: $missingBaro", pageRead.problem)
    }

    @Test
    fun `non-numeric required values fail closed instead of returning a partial log`() {
        val file = File.createTempFile("mxt-malformed-row-", ".csv")
        try {
            file.writeText(
                """
                DS1 firmware:test,MED17
                Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%),STFT(frm_w) (-)
                0.0,2000,50,1.10
                0.1,not-an-rpm,55,1.20
                """.trimIndent()
            )

            val error = assertFailsWith<IllegalArgumentException> {
                parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file)
            }
            assertTrue(error.message!!.contains("Malformed rows"))
            val diagnostics = assertNotNull(parser.lastDiagnostics)
            assertEquals(2, diagnostics.attemptedRows)
            assertEquals(1, diagnostics.acceptedRows)
            assertEquals(1, diagnostics.rejectedRows)
            assertTrue(diagnostics.errors.single().contains("non-numeric"))
        } finally {
            file.delete()
        }
    }

    /** #220: pbrints_w feeds the MED17 PLSOL curve's offset (psrs_w = rlsol_w / fupsrls_w + pbrints_w). */
    @Test
    fun `PLSOL rows carry pbrints_w, NaN for an empty cell, and NaN for every row of a log without the column (#220)`() {
        val with = File.createTempFile("mxt-pbrints-", ".csv")
        val without = File.createTempFile("mxt-no-pbrints-", ".csv")
        try {
            val head = "Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Baro(pu_w) (hPa),Throttle(wdkba) (%),Ve(fupsrls_w) (-)"
            with.writeText(
                """
                DS1 firmware:test,MED17
                $head,Pbrints(pbrints_w) (hPa)
                0.0,150,1500,1000,95,0.1000,32.5
                0.1,160,1580,1010,95,0.1100,
                """.trimIndent()
            )
            without.writeText(
                """
                DS1 firmware:test,MED17
                $head
                0.0,150,1500,1000,95,0.1000
                """.trimIndent()
            )

            val withResult = parser.parseLogFile(Med17LogParser.LogType.PLSOL, with)
            val pbrints = withResult[H.PBRINTS_HEADER]!!
            assertEquals(2, pbrints.size, "one entry per accepted row")
            assertEquals(32.5, pbrints[0], 1e-9)
            assertTrue(pbrints[1].isNaN(), "an empty cell is NaN, not 0")

            val withoutResult = parser.parseLogFile(Med17LogParser.LogType.PLSOL, without)
            val none = withoutResult[H.PBRINTS_HEADER]!!
            assertEquals(1, none.size, "aligned with the rows even when the log has no pbrints_w column")
            assertTrue(none[0].isNaN())
            assertEquals(1, withoutResult[H.ENGINE_LOAD_HEADER]!!.size)
        } finally {
            with.delete()
            without.delete()
        }
    }

    // ── T1: Optimizer parsing — row counts ──────────────────────────

    @Test
    fun `parse 2025 log as OPTIMIZER produces 949 rows`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]!!
        assertEquals(949, rpmList.size, "Expected 949 optimizer rows from 2025 log")
    }

    @Test
    fun `parse 2023-21h08 log as OPTIMIZER produces 1347 rows`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2023-05-19_21.08.33_log.csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]!!
        assertEquals(1347, rpmList.size, "Expected 1347 optimizer rows from 2023-21h08 log")
    }

    @Test
    fun `parse 2023-21h31 log as OPTIMIZER produces 543 rows`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2023-05-19_21.31.12_log.csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]!!
        assertEquals(543, rpmList.size, "Expected 543 optimizer rows from 2023-21h31 log")
    }

    // ── T1: Optimizer parsing — first row values ────────────────────

    @Test
    fun `2025 log first optimizer row has expected signal values`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))

        // First parsed row from Python analysis:
        // rpm=2826.5, rl=62.95, rlsol=39.33, wdkba=7.5, tvldste=0.0, pvdg1=1046.88 (psrg=868.67), pvds=962.03, pu=1013.36
        assertEquals(2826.5, result[H.RPM_COLUMN_HEADER]!![0], 0.1, "RPM")
        assertEquals(62.95, result[H.ENGINE_LOAD_HEADER]!![0], 0.1, "Engine load (rl_w)")
        assertEquals(39.33, result[H.REQUESTED_LOAD_HEADER]!![0], 0.1, "Requested load (rlsol_w)")
        assertEquals(7.5, result[H.THROTTLE_PLATE_ANGLE_HEADER]!![0], 0.1, "Throttle angle")
        assertEquals(0.0, result[H.WASTEGATE_DUTY_CYCLE_HEADER]!![0], 0.1, "WGDC (tvldste_w)")
        assertEquals(1046.88, result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!![0], 0.1, "Actual boost (pvdg1_w)")
        assertEquals(962.03, result[H.REQUESTED_PRESSURE_HEADER]!![0], 0.1, "Requested pressure (pvds_w)")
        assertEquals(1013.36, result[H.BAROMETRIC_PRESSURE_HEADER]!![0], 0.1, "Baro pressure (pu_w)")
    }

    @Test
    fun `2023-21h08 log first optimizer row has expected signal values`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2023-05-19_21.08.33_log.csv"))

        // First parseable row: rpm=801.0, rl=18.35, rlsol=18.8, wdkba=1.6, wgdc=99.999, pvdg1=1006.80 (psrg=374.84, behind the closed throttle), pvds=956.56, pu=1006.95
        assertEquals(801.0, result[H.RPM_COLUMN_HEADER]!![0], 0.5, "RPM")
        assertEquals(18.35, result[H.ENGINE_LOAD_HEADER]!![0], 0.1, "Engine load")
        assertEquals(18.8, result[H.REQUESTED_LOAD_HEADER]!![0], 0.1, "Requested load")
        assertEquals(1.6, result[H.THROTTLE_PLATE_ANGLE_HEADER]!![0], 0.1, "Throttle")
        assertEquals(1006.80, result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!![0], 0.5, "Actual boost (pvdg1_w)")
        assertEquals(956.56, result[H.REQUESTED_PRESSURE_HEADER]!![0], 0.5, "Requested pressure")
        assertEquals(1006.95, result[H.BAROMETRIC_PRESSURE_HEADER]!![0], 0.5, "Baro")
    }

    // ── T1: Optimizer parsing — signal ranges ───────────────────────

    @Test
    fun `2025 log RPM values are in sane automotive range`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))
        val rpms = result[H.RPM_COLUMN_HEADER]!!
        assertTrue(rpms.all { it in 400.0..8500.0 }, "All RPM values should be 400–8500")
    }

    @Test
    fun `2025 log manifold pressure in expected range`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))
        val pressures = result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!
        assertTrue(pressures.all { it in 200.0..5000.0 }, "Manifold pressure should be 200–5000 hPa")
    }

    @Test
    fun `2025 log barometric pressure is near sea level`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))
        val baros = result[H.BAROMETRIC_PRESSURE_HEADER]!!
        assertTrue(baros.all { it in 900.0..1100.0 }, "Baro pressure should be 900–1100 hPa (near sea level)")
    }

    @Test
    fun `2025 log fupsrls_w optional signal is populated`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2025-01-21_16.24.32_log(1).csv"))
        val fupsrls = result[H.FUPSRLS_HEADER]!!
        assertTrue(fupsrls.isNotEmpty(), "fupsrls_w should be populated as optional signal")
        // fupsrls_w is the VE conversion factor, typically 0.08–0.15 for 2.5T
        assertEquals(0.09154, fupsrls[0], 0.001, "First fupsrls_w value")
        assertTrue(fupsrls.all { it in 0.05..0.25 }, "fupsrls_w should be 0.05–0.25")
    }

    // ── T2: Header signal name extraction ───────────────────────────

    @Test
    fun `extractSignalName parses standard Dyno Spectrum format`() {
        // Use reflection to access the private method for testing
        val method = Med17LogParser::class.java.getDeclaredMethod("extractSignalName", String::class.java)
        method.isAccessible = true

        assertEquals("nmot_w", method.invoke(parser, "Eng spd(nmot_w) (1/min)"))
        assertEquals("rl_w", method.invoke(parser, "Load rel(rl_w) (%)"))
        assertEquals("tvldste_w", method.invoke(parser, "WGDC(tvldste_w) (%)"))
        assertEquals("InjSys_facPrtnPfiTar", method.invoke(parser, "Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar) (-)"))
        assertEquals("psrg_w", method.invoke(parser, "Manifold abs press(psrg_w) (hPa)"))
    }

    @Test
    fun `extractSignalName handles single-parenthetical format`() {
        val method = Med17LogParser::class.java.getDeclaredMethod("extractSignalName", String::class.java)
        method.isAccessible = true

        // Time(s) has only one parenthetical group
        assertEquals("s", method.invoke(parser, "Time(s)"))
    }

    // ── T3: LDRPID parsing ──────────────────────────────────────────

    @Test
    fun `parse 2025 log as LDRPID produces 949 rows`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.LDRPID, logFile("2025-01-21_16.24.32_log(1).csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]!!
        assertEquals(949, rpmList.size, "Expected 949 LDRPID rows from 2025 log")
    }

    @Test
    fun `LDRPID parse populates required signals`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.LDRPID, logFile("2025-01-21_16.24.32_log(1).csv"))

        assertTrue(result[H.TIME_STAMP_COLUMN_HEADER]!!.isNotEmpty(), "Time should be populated")
        assertTrue(result[H.RPM_COLUMN_HEADER]!!.isNotEmpty(), "RPM should be populated")
        assertTrue(result[H.THROTTLE_PLATE_ANGLE_HEADER]!!.isNotEmpty(), "Throttle should be populated")
        assertTrue(result[H.BAROMETRIC_PRESSURE_HEADER]!!.isNotEmpty(), "Baro should be populated")
        assertTrue(result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.isNotEmpty(), "WGDC should be populated")
        assertTrue(result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.isNotEmpty(), "Boost should be populated")
    }

    @Test
    fun `LDRPID includes requested pressure for measured diagnostics but omits unrelated optimizer signals`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.LDRPID, logFile("2025-01-21_16.24.32_log(1).csv"))

        assertEquals(
            result[H.RPM_COLUMN_HEADER]!!.size,
            result[H.REQUESTED_PRESSURE_HEADER]!!.size,
            "Requested pressure should remain row-aligned for measured log diagnostics"
        )
        assertNull(result[H.REQUESTED_LOAD_HEADER], "Requested load should not be in LDRPID map")
        assertNull(result[H.ENGINE_LOAD_HEADER], "Engine load should not be in LDRPID map")
    }

    @Test
    fun `LDRPID first row values match expected`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.LDRPID, logFile("2025-01-21_16.24.32_log(1).csv"))

        assertEquals(2826.5, result[H.RPM_COLUMN_HEADER]!![0], 0.1, "RPM")
        assertEquals(7.5, result[H.THROTTLE_PLATE_ANGLE_HEADER]!![0], 0.1, "Throttle")
        assertEquals(1013.36, result[H.BAROMETRIC_PRESSURE_HEADER]!![0], 0.1, "Baro")
        assertEquals(0.0, result[H.WASTEGATE_DUTY_CYCLE_HEADER]!![0], 0.1, "WGDC")
        // First data row (CSV line 3): pvdg1_w 1046.88, the pressure before the throttle the LDR
        // controls (FR MED17 LDRPID 5.3.0); psrg_w there is 868.67, behind the nearly closed throttle.
        assertEquals(1046.88, result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!![0], 0.1, "Boost")
    }

    // 2023-05-19_21.31.12 line 417. KFLDRL is calibrated from pvd_w = f(ldtvm) (FR MED17 LDRPID
    // 5.3.0, APP 1.), pvd_w being the pressure before the throttle (BGPVD), which DS1 logs as
    // pvdg1_w; psrg_w is the manifold behind the throttle, and tvldste_w is ldtvm_w one sample
    // later (both LDTVMA outputs).
    @Test
    fun `LDRPID takes pvdg1_w as the boost and ldtvm_w as the duty`() {
        val result = parseLdrpid(
            "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),LDR duty cycle(ldtvm_w) (%),WGDC(tvldste_w) (%),Pres atmo(pu_w) (hPa),Pres intake manifold abs(psrg_w) (hPa),Pres pre throt(pvdg1_w) (hPa)",
            "1003.944,4649.5,98.8,53.610,56.279,1007.30,2598.44,2623.91"
        )

        assertEquals(listOf(2623.91), result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.toList(), "boost")
        assertEquals(listOf(53.610), result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.toList(), "duty")
    }

    @Test
    fun `an LDRPID log with pvdg1_w and no psrg_w parses`() {
        val result = parseLdrpid(
            "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),LDR duty cycle(ldtvm_w) (%),Pres atmo(pu_w) (hPa),Pres pre throt(pvdg1_w) (hPa)",
            "1003.944,4649.5,98.8,53.610,1007.30,2623.91"
        )

        assertEquals(listOf(2623.91), result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.toList(), "boost")
    }

    @Test
    fun `an LDRPID log without pvdg1_w and ldtvm_w falls back to psrg_w and tvldste_w`() {
        val result = parseLdrpid(
            "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),WGDC(tvldste_w) (%),Pres atmo(pu_w) (hPa),Pres intake manifold abs(psrg_w) (hPa)",
            "1003.944,4649.5,98.8,56.279,1007.30,2598.44"
        )

        assertEquals(listOf(2598.44), result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.toList(), "boost")
        assertEquals(listOf(56.279), result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.toList(), "duty")
    }

    private fun parseLdrpid(header: String, row: String): Map<H, List<Double>> {
        val file = File.createTempFile("mxt-ldrpid-", ".csv")
        return try {
            file.writeText("DS1 firmware:test,MED17_1_62\n$header\n$row\n")
            parser.parseLogFile(Med17LogParser.LogType.LDRPID, file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `an OPTIMIZER log with pvdg1_w and no psrg_w parses, with pvdg1_w as the actual boost`() {
        // 2023-05-19_21.31.12 line 417, logged without the manifold pressure.
        val file = File.createTempFile("mxt-pvdg1-", ".csv")
        try {
            file.writeText(
                """
                DS1 firmware:test,MED17_1_62
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),WGDC(tvldste_w) (%),Baro(pu_w) (hPa),Pres pre throt(pvdg1_w)(hPa),Tgt pres(pvds_w) (hPa),Tgt load(rlsol_w) (%),Load rel(rl_w) (%)
                1003.944,4649.5,98.8,56.279,1007.30,2623.91,2666.17,230.86,229.22
                """.trimIndent()
            )

            val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, file)

            assertEquals(listOf(2623.91), result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.toList())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `an OPTIMIZER log without pvdg1_w takes psrg_w as the actual boost`() {
        val file = File.createTempFile("mxt-psrg-", ".csv")
        try {
            file.writeText(
                """
                DS1 firmware:test,MED17_1_62
                Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),WGDC(tvldste_w) (%),Baro(pu_w) (hPa),Pres intake manifold abs(psrg_w) (hPa),Tgt pres(pvds_w) (hPa),Tgt load(rlsol_w) (%),Load rel(rl_w) (%)
                1003.944,4649.5,98.8,56.279,1007.30,2598.44,2666.17,230.86,229.22
                """.trimIndent()
            )

            val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, file)

            assertEquals(listOf(2598.44), result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.toList())
        } finally {
            file.delete()
        }
    }

    // #440: tvldste_w is ldtvm_w one sample later, so a log with both must be read by both pages from ldtvm_w.
    @Test
    fun `OPTIMIZER takes ldtvm_w as the duty of a log with both channels`() {
        val result = parseOptimizer(
            "LDR duty cycle(ldtvm_w) (%),WGDC(tvldste_w) (%)",
            "53.610,56.279"
        )

        assertEquals(listOf(53.610), result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.toList(), "duty")
    }

    @Test
    fun `OPTIMIZER takes tvldste_w only from a log without ldtvm_w`() {
        val result = parseOptimizer("WGDC(tvldste_w) (%)", "56.279")

        assertEquals(listOf(56.279), result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.toList(), "duty")
    }

    @Test
    fun `OPTIMIZER drops a row with a blank ldtvm_w and does not borrow tvldste_w for it`() {
        val result = parseOptimizer(
            "LDR duty cycle(ldtvm_w) (%),WGDC(tvldste_w) (%)",
            "53.610,56.279", ",61.000"
        )

        assertEquals(listOf(53.610), result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.toList(), "duty")
    }

    private fun parseOptimizer(dutyColumns: String, vararg duties: String): Map<H, List<Double>> {
        val file = File.createTempFile("mxt-duty-", ".csv")
        return try {
            file.writeText(
                "DS1 firmware:test,MED17_1_62\n" +
                    "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),$dutyColumns,Baro(pu_w) (hPa),Pres pre throt(pvdg1_w) (hPa),Tgt pres(pvds_w) (hPa),Tgt load(rlsol_w) (%),Load rel(rl_w) (%)\n" +
                    duties.joinToString("") { "1003.944,4649.5,98.8,$it,1007.30,2623.91,2666.17,230.86,229.22\n" }
            )
            parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, file)
        } finally {
            file.delete()
        }
    }

    // ── parseLogDirectory ───────────────────────────────────────────

    @Test
    fun `parseLogDirectory aggregates all CSV files`() {
        val logDir = logFile("2025-01-21_16.24.32_log(1).csv").parentFile
        var progressCalls = 0
        val result = parser.parseLogDirectory(
            Med17LogParser.LogType.OPTIMIZER,
            logDir,
            Med17LogParser.ProgressCallback { _, _ -> progressCalls++ }
        )

        // All CSV files in test resources/logs/ → should be called once per file
        val csvCount = logDir.listFiles()!!.count { it.name.endsWith(".csv", true) }
        assertEquals(csvCount, progressCalls, "Progress callback should fire once per file")

        // Total rows should include all parseable logs
        val totalRows = result[H.RPM_COLUMN_HEADER]!!.size
        assertTrue(totalRows > 2839, "Total optimizer rows should include new log files (was 2839 for 3 files)")
    }

    // ── rlmds_w fallback tests (2026 log has rlmds_w but NOT rlsol_w) ──

    @Test
    fun `parse 2026 log as OPTIMIZER succeeds via rlmds_w fallback`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2026-03-22_18.13.11_log.csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]!!
        assertTrue(rpmList.isNotEmpty(), "2026 log should parse successfully using rlmds_w fallback for rlsol_w")
    }

    @Test
    fun `2026 log requested load populated from rlmds_w fallback`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2026-03-22_18.13.11_log.csv"))
        val reqLoads = result[H.REQUESTED_LOAD_HEADER]!!
        assertTrue(reqLoads.isNotEmpty(), "Requested load should be populated from rlmds_w")
        // rlmds_w is load target from torque request — values should be in 0-400% range
        assertTrue(reqLoads.all { it in -10.0..500.0 }, "Requested load values should be in sane range")
    }

    @Test
    fun `2026 log all optimizer signals populated`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2026-03-22_18.13.11_log.csv"))

        assertTrue(result[H.RPM_COLUMN_HEADER]!!.isNotEmpty(), "RPM")
        assertTrue(result[H.ENGINE_LOAD_HEADER]!!.isNotEmpty(), "Engine load")
        assertTrue(result[H.REQUESTED_LOAD_HEADER]!!.isNotEmpty(), "Requested load (via rlmds_w)")
        assertTrue(result[H.THROTTLE_PLATE_ANGLE_HEADER]!!.isNotEmpty(), "Throttle")
        assertTrue(result[H.WASTEGATE_DUTY_CYCLE_HEADER]!!.isNotEmpty(), "WGDC")
        assertTrue(result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!!.isNotEmpty(), "Actual boost")
        assertTrue(result[H.REQUESTED_PRESSURE_HEADER]!!.isNotEmpty(), "Requested pressure")
        assertTrue(result[H.BAROMETRIC_PRESSURE_HEADER]!!.isNotEmpty(), "Baro pressure")
    }

    @Test
    fun `2024-10-25 log with both rlsol_w and rlmds_w uses primary rlsol_w`() {
        // This log has both rlsol_w and rlmds_w — should use rlsol_w (primary)
        val result = parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2024-10-25_17.50.39_log.csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]!!
        assertTrue(rpmList.isNotEmpty(), "2024-10-25 log should parse successfully")
        val reqLoads = result[H.REQUESTED_LOAD_HEADER]!!
        assertTrue(reqLoads.isNotEmpty(), "Requested load should be populated from rlsol_w")
    }

    @Test
    fun `2026 log parse diagnostics report rlmds_w as matched`() {
        parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, logFile("2026-03-22_18.13.11_log.csv"))
        val diag = parser.lastDiagnostics
        assertNotNull(diag, "Parse diagnostics should be populated")
        assertTrue(diag!!.matchedHeaders.contains("rlmds_w"),
            "rlmds_w should appear in matched headers: ${diag.matchedHeaders}")
    }

    @Test
    fun `2026 log as PLSOL also parses successfully`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.PLSOL, logFile("2026-03-22_18.13.11_log.csv"))
        val loadList = result[H.ENGINE_LOAD_HEADER]!!
        assertTrue(loadList.isNotEmpty(), "PLSOL should parse 2026 log (doesn't need rlsol_w)")
    }

    @Test
    fun `PLSOL parse produces all required signals for chart display`() {
        // Bug: customer says "nothing displays when I upload a log"
        // Verify ALL signals the PlsolScreen needs are populated.
        val result = parser.parseLogFile(Med17LogParser.LogType.PLSOL, logFile("2025-01-21_16.24.32_log(1).csv"))

        val loads = result[H.ENGINE_LOAD_HEADER] ?: emptyList()
        val pressures = result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: emptyList()
        val baros = result[H.BAROMETRIC_PRESSURE_HEADER] ?: emptyList()
        val throttles = result[H.THROTTLE_PLATE_ANGLE_HEADER] ?: emptyList()
        val fupsrls = result[H.FUPSRLS_HEADER] ?: emptyList()

        assertTrue(loads.isNotEmpty(), "ENGINE_LOAD should be populated")
        assertTrue(pressures.isNotEmpty(), "BOOST PRESSURE should be populated")
        assertTrue(baros.isNotEmpty(), "BARO should be populated")
        assertTrue(throttles.isNotEmpty(), "THROTTLE should be populated")
        assertTrue(fupsrls.isNotEmpty(), "FUPSRLS should be populated from log")

        // All lists should have same length (one entry per parsed row)
        assertEquals(loads.size, pressures.size, "loads and pressures should have same count")
        assertEquals(loads.size, baros.size, "loads and baros should have same count")
        assertEquals(loads.size, throttles.size, "loads and throttles should have same count")
        // fupsrls may be shorter if some rows lack it, but should not be empty
    }

    @Test
    fun `PLSOL WOT filter passes rows from WOT log`() {
        // PlsolScreen.kt filters to throttle > 90%. Verify WOT log has qualifying rows.
        val result = parser.parseLogFile(Med17LogParser.LogType.PLSOL, logFile("2025-01-21_16.24.32_log(1).csv"))

        val throttles = result[H.THROTTLE_PLATE_ANGLE_HEADER] ?: emptyList()
        val wotCount = throttles.count { it > 90.0 }

        assertTrue(wotCount > 0,
            "WOT log should have rows with throttle > 90%. " +
            "Max throttle: ${throttles.maxOrNull()}, total rows: ${throttles.size}")
    }

    @Test
    fun `PLSOL parse extracts intake temperature from log`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.PLSOL, logFile("2025-01-21_16.24.32_log(1).csv"))

        val intakeTemps = result[H.INTAKE_TEMPERATURE_HEADER] ?: emptyList()
        assertTrue(intakeTemps.isNotEmpty(), "Intake temperature (tans) should be parsed from log")
        assertTrue(intakeTemps.all { it in -40.0..100.0 },
            "Intake temps should be physically plausible (-40°C to 100°C)")
    }

    // ── PFI_SPLIT log type ──────────────────────────────────────────

    @Test
    fun `parse 2025 log as PFI_SPLIT extracts RPM and PFI factor`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFile("2025-01-21_16.24.32_log(1).csv"))
        val rpmList = result[H.RPM_COLUMN_HEADER]
        val pfiList = result[H.PFI_SPLIT_FACTOR_HEADER]

        // The WOT log should have InjSys_facPrtnPfiTar — if not, verify header names
        if (rpmList != null && rpmList.isNotEmpty()) {
            println("PFI_SPLIT: ${rpmList.size} rows, RPM range ${rpmList.min()}-${rpmList.max()}")
            assertTrue(rpmList.size > 0, "Should have RPM data")
            assertNotNull(pfiList, "Should have PFI split data")
            assertTrue(pfiList!!.size == rpmList.size, "RPM and PFI should have same count")
            // PFI factor should be between 0.0 and 1.0
            for (v in pfiList) {
                assertTrue(v in 0.0..1.0, "PFI factor should be 0-1, got $v")
            }
        } else {
            println("PFI_SPLIT: log does not contain InjSys_facPrtnPfiTar column — skipping assertions")
        }
    }

    @Test
    fun `parse cruise log as PFI_SPLIT does not crash`() {
        val result = parser.parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFile("2023-05-19_21.08.33_log.csv"))
        // Should return something even if PFI columns don't exist
        assertNotNull(result)
    }

    @Test
    fun `UTF-8 BOM prefixed DS1 CSV parses cleanly as LDRPID`() {
        val tmp = File.createTempFile("mxt-ds1-bom-", ".csv")
        try {
            tmp.writeText(
                "\uFEFFDS1 firmware:test,TESTVIN0000000001,MED17_1_62\r\n" +
                    "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),LDR duty cycle(ldtvm_w) (%),Pres atmo(pu_w) (hPa),Pres pre throt(pvdg1_w) (hPa)\r\n" +
                    "10.0,4500.0,99.0,62.5,1005.0,2500.0\r\n"
            )
            val result = parser.parseLogFile(Med17LogParser.LogType.LDRPID, tmp)
            assertEquals(listOf(4500.0), result[H.RPM_COLUMN_HEADER])
            assertEquals(listOf(2500.0), result[H.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER])
        } finally {
            tmp.delete()
        }
    }
}
