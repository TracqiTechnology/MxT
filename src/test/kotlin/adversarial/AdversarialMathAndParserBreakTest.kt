package adversarial

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.afrlog.AfrLogParser
import data.parser.bin.BinParser
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.XdfParser
import domain.derivative.Derivative
import domain.math.LinearExtrapolation
import domain.math.MonotoneCubicInterpolator
import domain.math.RescaleAxis
import domain.math.RescaleMap
import domain.math.map.Map3d
import domain.model.alphan.AlphaNDiagnostic
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.kfzw.Kfzw
import domain.model.ldrpid.LdrpidCalculator
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.plsol.Plsol
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.niceTickValues
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

/**
 * Adversarial break-it tests covering math, parsers, charts, and binary/XDF edge cases
 * discovered during red-team auditing. Every test targets a real failure mode (crash,
 * infinite loop, NaN/Infinity poisoning, or silent data corruption).
 */
class AdversarialMathAndParserBreakTest {

    @TempDir
    lateinit var tempDir: File

    // ── Bug 3: RescaleAxis abs(max - axis[0]) silent inversion & non-finite targets ──

    @Test
    fun `RescaleAxis refuses negative, zero, sub-min, equal-to-min, and non-finite target max`() {
        val axis = arrayOf(10.0, 50.0, 100.0, 190.0)
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(axis, -200.0) }
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(axis, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(axis, 10.0) }
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(axis, 5.0) }
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(axis, Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(axis, Double.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { RescaleAxis.rescaleAxis(arrayOf(10.0, 10.0), 50.0) }

        val map = Map3d(axis, arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0, 3.0, 4.0), arrayOf(5.0, 6.0, 7.0, 8.0)))
        assertNull(RescaleMap.rescaleMapXAxis(map, -200.0))
        assertNull(RescaleMap.rescaleMapXAxis(map, 0.0))
        assertNull(RescaleMap.rescaleMapXAxis(map, 10.0))
        assertNull(RescaleMap.rescaleMapXAxis(map, Double.NaN))
        assertNull(RescaleMap.rescaleMapXAxis(map, Double.POSITIVE_INFINITY))
    }

    // ── Bug 4: LineChart niceTickValues infinite loop / OOM on ULP-collapsing span ──

    @Test
    @Timeout(value = 3, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `niceTickValues terminates with finite bounded ticks even on huge or ULP-collapsing bounds`() {
        val ulpCollapsed = niceTickValues(1e15, 1e15 + 0.1, 6)
        assertTrue(ulpCollapsed.isNotEmpty() && ulpCollapsed.size <= 100, "Got ${ulpCollapsed.size} ticks")
        assertTrue(ulpCollapsed.all { it.isFinite() })

        val overflowSpan = niceTickValues(-1e308, 1e308, 6)
        assertTrue(overflowSpan.size <= 100)
        assertTrue(overflowSpan.all { it.isFinite() })

        val nanTicks = niceTickValues(Double.NaN, 10.0, 6)
        assertTrue(nanTicks.isEmpty())

        val infTicks = niceTickValues(0.0, Double.POSITIVE_INFINITY, 6)
        assertTrue(infTicks.isEmpty())
    }

    // ── Bug 5: MlhfmFitter invalid polynomial degrees crash or produce NaN ──

    @Test
    fun `MlhfmFitter rejects non-positive and excessive polynomial degrees with IllegalArgumentException`() {
        val mlhfm = Map3d(
            emptyArray(),
            Array(10) { i -> i * 0.5 },
            Array(10) { i -> arrayOf(i * i * 5.0) }
        )
        assertThrows(IllegalArgumentException::class.java) { MlhfmFitter.fitMlhfm(mlhfm, -1) }
        assertThrows(IllegalArgumentException::class.java) { MlhfmFitter.fitMlhfm(mlhfm, 0) }
        assertThrows(IllegalArgumentException::class.java) { MlhfmFitter.fitMlhfm(mlhfm, 100) }
        assertThrows(IllegalArgumentException::class.java) { MlhfmFitter.fitMlhfm(mlhfm, 1000) }

        val valid = MlhfmFitter.fitMlhfm(mlhfm, 3)
        assertTrue(valid.zAxis.all { row -> row.all { it.isFinite() && it >= 0.0 } })
    }

    // ── Bug 6: ClosedLoop 0.0V MLHFM divide-by-zero, Derivative dt==0, OpenLoop targetAfr==0 ──

    @Test
    fun `ClosedLoopFuelingCorrectionManager and Derivative do not poison MLHFM with NaN or Infinity at 0V or duplicate timestamps`() {
        // Duplicate timestamp with equal voltage must not produce NaN
        val dt = Derivative.getDt(listOf(1.0, 1.0, 2.0), listOf(0.5, 0.5, 0.6))
        assertFalse(dt.any { it.isNaN() }, "Derivative.getDt produced NaN: $dt")

        // Real ME7 MLHFM starts at 0.0 V! Samples mapping to index 0 (0.0V) must not divide by zero.
        val voltages = Array(10) { i -> i * 0.5 } // yAxis[0] == 0.0
        val mlhfm = Map3d(emptyArray(), voltages, Array(10) { i -> arrayOf(i * 20.0) })
        val n = 20
        val log = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 2000.0 },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { 1.05 },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { 1.02 },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to List(n) { 0.01 }, // nearest MLHFM breakpoint is 0.0V!
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 25.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 40.0 }
        )

        val manager = ClosedLoopFuelingCorrectionManager(minThrottleAngle = 5.0, minRpm = 800.0, maxDerivative = 50.0)
        manager.correct(log, mlhfm)
        val corr = manager.closedLoopMlhfmCorrection
        assertNotNull(corr)
        corr!!
        assertTrue(
            corr.correctedMlhfm.zAxis.all { row -> row.all { it.isFinite() } },
            "Corrected MLHFM contains non-finite values: ${corr.correctedMlhfm.zAxis.map { it[0] }}"
        )
        assertTrue(
            corr.correctedAfrMap.values.all { it.isFinite() },
            "correctedAfrMap contains non-finite values: ${corr.correctedAfrMap}"
        )
    }

    @Test
    fun `OpenLoopMlhfmCorrectionManager skips zero requested lambda without poisoning MLHFM with Infinity or NaN`() {
        val voltages = Array(10) { i -> 1.0 + i * 0.4 }
        val mlhfm = Map3d(emptyArray(), voltages, Array(10) { i -> arrayOf(100.0 + i * 100.0) })
        val n = 15
        val me7Log = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 + it * 200.0 },
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { 1.0 },
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to List(n) { 2.0 + it * 0.1 },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 150.0 },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 0.0 },
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { if (it == 5) 0.0 else 0.80 },
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(n) { 12.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 150.0 }
        )
        val afrLog = mapOf(
            data.contract.AfrLogFileContract.TIMESTAMP to List(n) { it * 0.1 },
            data.contract.AfrLogFileContract.RPM_HEADER to List(n) { 3000.0 + it * 200.0 },
            data.contract.AfrLogFileContract.TPS_HEADER to List(n) { 100.0 },
            data.contract.AfrLogFileContract.AFR_HEADER to List(n) { 12.0 },
            data.contract.AfrLogFileContract.BOOST_HEADER to List(n) { 1500.0 }
        )
        val manager = OpenLoopMlhfmCorrectionManager(80.0, 2000.0, 5, 5, 16.0)
        manager.correct(listOf(AlignedLogs(me7Log, afrLog, 0.0)), mlhfm)
        val corr = manager.openLoopCorrection
        assertNotNull(corr)
        corr!!
        assertTrue(
            corr.correctedMlhfm.zAxis.all { row -> row.all { it.isFinite() } },
            "Open-loop MLHFM poisoned by zero target lambda: ${corr.correctedMlhfm.zAxis.map { it[0] }}"
        )
    }

    // ── Bug 7: Me7LogParser wideband Data-is-not-square crash, AfrLogParser missing START_TIME, NaN/Inf in CSVs ──

    @Test
    fun `Me7LogParser OPEN_LOOP does not throw Data-is-not-square on malformed wideband row or malformed start time`() {
        val csv = File(tempDir, "open_loop_bad_wbo2.csv")
        csv.writeText(
            """
            Log started at: malformed
            TIME,nmot,fr_w,fra_w,uhfm_w,mshfm_w,wdkba,B_lr,lamsbg_w,ti_b1,rl_w,AFR
            0.0,3000,1.0,1.0,2.5,120.0,100.0,0.0,0.80,10.0,150.0,0.82
            0.1,3500,1.0,1.0,2.8,140.0,100.0,0.0,0.80,11.0,160.0,ERR
            0.2,4000,1.0,1.0,3.1,160.0,100.0,0.0,0.80,12.0,170.0,0.81
            0.3,NaN,1.0,1.0,3.2,170.0,100.0,0.0,0.80,12.5,175.0,0.81
            """.trimIndent()
        )
        val customHeaders = Me7LogFileContract.DEFAULT_HEADERS +
            (Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to "AFR")
        val parsed = Me7LogParser(customHeaders).parseLogFile(Me7LogParser.LogType.OPEN_LOOP, csv)
        val times = parsed[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val maf = parsed[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER].orEmpty()
        val rpms = parsed[Me7LogFileContract.Header.RPM_COLUMN_HEADER].orEmpty()
        assertEquals(2, times.size, "Valid rows should be preserved; malformed WBO2 and NaN RPM rows skipped")
        assertEquals(times.size, maf.size)
        assertTrue(rpms.all { it.isFinite() })

        // AfrLogParser.parseMe7Log must not crash with NoSuchElementException when START_TIME_HEADER is empty
        val afr = AfrLogParser.parseMe7Log(parsed)
        assertEquals(2, afr[data.contract.AfrLogFileContract.AFR_HEADER]?.size)
    }

    @Test
    fun `Med17LogParser rejects NaN and Infinity cells in DS1 CSV logs instead of accepting them as finite numbers`() {
        val csv = File(tempDir, "ds1_nan_inf.csv")
        csv.writeText(
            """
            DS1 firmware:test,MED17_1_62
            Time(s),Eng spd(nmot_w) (1/min),Load rel(rl_w) (%),STFT(frm_w) (-)
            0.0,2500,50.0,1.05
            0.1,NaN,50.0,1.05
            0.2,2600,Infinity,1.05
            """.trimIndent()
        )
        assertThrows(IllegalArgumentException::class.java) {
            Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, csv)
        }
    }

    // ── Bug 8: InjectorScalingSolver zero/negative pressure and Infinity flow ──

    @Test
    fun `InjectorScalingSolver rejects zero or negative fuel pressure, Infinity flow, and negative or NaN dead time`() {
        assertThrows(IllegalArgumentException::class.java) {
            InjectorScalingSolver.computeKrkteScaling(
                InjectorSpec(flowRateCcPerMin = 500.0, fuelPressureBar = 0.0),
                InjectorSpec(flowRateCcPerMin = 1000.0, fuelPressureBar = 4.0)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            InjectorScalingSolver.computeKrkteScaling(
                InjectorSpec(flowRateCcPerMin = 500.0, fuelPressureBar = -4.0),
                InjectorSpec(flowRateCcPerMin = 1000.0, fuelPressureBar = 4.0)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            InjectorScalingSolver.computeKrkteScaling(
                InjectorSpec(flowRateCcPerMin = Double.POSITIVE_INFINITY, fuelPressureBar = 4.0),
                InjectorSpec(flowRateCcPerMin = 1000.0, fuelPressureBar = 4.0)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            InjectorScalingSolver.computeKrkteScaling(
                InjectorSpec(flowRateCcPerMin = 500.0, fuelPressureBar = 4.0, deadTimeMs = -1.0),
                InjectorSpec(flowRateCcPerMin = 1000.0, fuelPressureBar = 4.0)
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            InjectorScalingSolver.computeKrkteScaling(
                InjectorSpec(flowRateCcPerMin = 500.0, fuelPressureBar = 4.0, deadTimeMs = Double.NaN),
                InjectorSpec(flowRateCcPerMin = 1000.0, fuelPressureBar = 4.0)
            )
        }
    }

    // ── Bug 9: Plsol NaN / Infinity / absolute-zero temperature ──

    @Test
    fun `Plsol never returns NaN or Infinity on NaN, Infinity, or absolute-zero inputs`() {
        assertTrue(Plsol.psrs(100.0, Double.NaN, 300.0).isFinite())
        assertTrue(Plsol.psrs(100.0, 0.1, Double.NaN).isFinite())
        assertTrue(Plsol.psrs(100.0, Double.POSITIVE_INFINITY, 300.0).isFinite())
        assertTrue(Plsol.plsol(1013.0, 1013.0, -273.0, -273.0, 0.106, 100.0).isFinite())
        assertTrue(Plsol.plsol(1013.0, 1013.0, 20.0, 96.0, Double.NaN, 100.0).isFinite())
        assertTrue(Plsol.plsol(Double.NaN, Double.NaN, 20.0, 96.0, 0.106, 100.0).isFinite())
    }

    // ── Bug 10: MonotoneCubicInterpolator duplicate xs, Kfzw 1-col/duplicate x, LdrpidCalculator mismatched cols ──

    @Test
    fun `MonotoneCubicInterpolator and LinearExtrapolation and Kfzw handle duplicate or single breakpoints without NaN or AIOOBE`() {
        val mci = MonotoneCubicInterpolator.interpolate(
            doubleArrayOf(5.0, 10.0, 10.0, 20.0),
            doubleArrayOf(10.0, 40.0, 50.0, 90.0),
            12.0
        )
        assertTrue(mci.isFinite(), "MonotoneCubicInterpolator returned non-finite $mci on duplicate x")

        val lin = LinearExtrapolation.extrapolate(arrayOf(100.0, 100.0), arrayOf(15.0, 20.0), 110.0)
        assertTrue(lin.isFinite(), "LinearExtrapolation returned non-finite $lin when x0==x1")

        // 1-column KFZW must not throw ArrayIndexOutOfBoundsException(-1)
        val singleCol = Kfzw.generateKfzw(
            arrayOf(50.0),
            arrayOf(arrayOf(12.0)),
            arrayOf(60.0)
        )
        assertEquals(1, singleCol.size)
        assertTrue(singleCol[0][0].isFinite())

        // Duplicate breakpoint in xAxisOld (as found in real MED17 BINs) must not emit NaN
        val dupAxis = Kfzw.generateKfzw(
            arrayOf(10.0, 100.0, 100.0, 150.0),
            arrayOf(arrayOf(30.0, 20.0, 18.0, 10.0)),
            arrayOf(10.0, 80.0, 120.0, 200.0)
        )
        assertTrue(dupAxis[0].all { it.isFinite() }, "Kfzw emitted NaN on duplicate breakpoint: ${dupAxis[0].toList()}")
    }

    @Test
    fun `LdrpidCalculator handles mismatched column lengths and non-finite boost without crashing or emitting NaN`() {
        val kfldrl = Map3d(
            arrayOf(0.0, 30.0, 60.0, 95.0),
            arrayOf(2000.0, 3000.0, 4000.0),
            Array(3) { Array(4) { c -> c * 25.0 } }
        )
        val kfldimx = Map3d(
            arrayOf(200.0, 600.0, 1000.0, 1400.0),
            arrayOf(2000.0, 3000.0, 4000.0),
            Array(3) { Array(4) { c -> 20.0 + c * 20.0 } }
        )
        // Shorter baro list + Infinity boost value
        val values = mapOf(
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(100.0, 100.0, 100.0, 100.0, 100.0),
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(3000.0, 3000.0, 3000.0, 3000.0),
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(30.0, 60.0, 95.0, 95.0),
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1500.0, 2000.0, Double.POSITIVE_INFINITY, 2500.0)
        )
        val res = LdrpidCalculator.calculateWithCounts(values, kfldrl, kfldimx)
        assertTrue(res.kfldrl.zAxis.all { row -> row.all { it.isFinite() } })
        assertTrue(res.kfldimx.zAxis.all { row -> row.all { it.isFinite() } })
    }

    // ── Bug 11: AlphaNDiagnostic divide-by-zero on msdk==0, infinite loop on Infinity RPM, bad displacement ──

    @Test
    @Timeout(value = 3, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun `AlphaNDiagnostic handles zero msdk, Infinity RPM, and non-positive displacement without Infinity or infinite loop`() {
        val n = 25
        val log = mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { i ->
                if (i == 0) Double.POSITIVE_INFINITY else 2000.0 + i * 100.0
            },
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 50.0 + it * 2.0 },
            // Include msdk == 0.0 samples and 20% multiplicative error
            Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER to List(n) { i ->
                if (i == 1) 0.0 else (50.0 + i * 2.0) * 0.8
            },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 85.0 },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 1800.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1000.0 }
        )
        val result = AlphaNDiagnostic.analyze(log, displacement = 0.0)
        assertNotNull(result)
        result!!
        assertTrue(result.avgErrorPercent.isFinite())
        assertTrue(result.rmsErrorPercent.isFinite())
        result.estimatedMultiplicativeCorrection?.let {
            assertTrue(it.isFinite(), "estimatedMultiplicativeCorrection was non-finite: $it")
        }
    }

    // ── Bug 12: Malformed XDF + truncated BIN stress & private XDF corpus sweep ──

    @Test
    fun `XdfParser and BinParser reject negative indexcount cleanly and handle zero sizeBits, minorStride past EOF, and truncated BIN`() {
        val negCountXdf = """
            <XDFFORMAT version="1.60">
              <XDFTABLE uniqueid="0x1">
                <title>NegativeCountVirtual</title>
                <XDFAXIS id="x">
                  <indexcount>-5</indexcount>
                  <LABEL index="0" value="1.0"/>
                </XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x00" mmedelementsizebits="8" mmedrowcount="1" mmedcolcount="1"/>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
        """.trimIndent()
        val (_, negDefs) = XdfParser.parseToList(ByteArrayInputStream(negCountXdf.toByteArray()))
        val tinyBin = ByteArray(16) { it.toByte() }
        // Must fail cleanly with IllegalArgumentException (published to BinParser.parseError), never NegativeArraySizeException.
        assertThrows(IllegalArgumentException::class.java) {
            BinParser.parseToList(ByteArrayInputStream(tinyBin), negDefs)
        }

        val badXdf = """
            <XDFFORMAT version="1.60">
              <XDFHEADER>
                <DEFAULTS datasizeinbits="0" sigdigits="2" lsbfirst="1" signed="0" float="0"/>
              </XDFHEADER>
              <XDFTABLE uniqueid="0x1">
                <title>ZeroSizeBits</title>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x10" mmedelementsizebits="0" mmedrowcount="2" mmedcolcount="2" mmedminorstridebits="16"/>
                </XDFAXIS>
              </XDFTABLE>
              <XDFTABLE uniqueid="0x2">
                <title>MinorStrideNearEof</title>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x08" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2" mmedminorstridebits="16"/>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
        """.trimIndent()
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(badXdf.toByteArray()))
        val parsed = BinParser.parseToList(ByteArrayInputStream(tinyBin), defs)
        assertEquals(defs.size, parsed.size)
        parsed.forEach { (_, map) ->
            assertTrue(map.xAxis.all { it.isFinite() })
            assertTrue(map.yAxis.all { it.isFinite() })
            assertTrue(map.zAxis.all { row -> row.all { it.isFinite() } })
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `XdfParser and BinParser parse every installed MED17 XDF cleanly without unhandled errors`() {
        val med17Root = PrivateTestData.file("example/med17/404E/404E_normal.xdf").parentFile.parentFile
        val xdfFiles = med17Root.walkTopDown()
            .filter { it.isFile && it.extension.equals("xdf", ignoreCase = true) }
            .sortedBy { it.path }
            .toList()
        assertTrue(xdfFiles.isNotEmpty(), "Expected private XDF corpus under example/med17")
        val med17Bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").readBytes()
        for (xdf in xdfFiles) {
            val (_, defs) = FileInputStream(xdf).use { XdfParser.parseToList(it) }
            assertTrue(defs.isNotEmpty(), "XDF produced 0 definitions: ${xdf.name}")
            // Decode against a real binary to catch any parser crash across all real XDF quirks
            val maps = BinParser.parseToList(ByteArrayInputStream(med17Bin), defs)
            assertEquals(defs.size, maps.size, "Decoded map count mismatch for ${xdf.name}")
        }
    }
}
