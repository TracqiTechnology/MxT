package domain.model

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.krkte.KrkteCalculator
import domain.model.me7.Hack5120Mode
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.OptimizerCalculator
import domain.model.pfi.FuelRailDiagnostics
import domain.model.presets.FuelPresets
import domain.model.wdkugdn.Wdkugdn
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ground-truth regression tests pinning real-world ME7 (including 5120-hack) and
 * MED17 DS1 findings verified against actual tuned binaries and road logs.
 */
class GroundTruthRegressionTest {

    private fun scalarDef(name: String, desc: String, equation: String, unit: String = ""): TableDefinition =
        TableDefinition(
            tableName = name,
            tableDescription = desc,
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z",
                type = 0,
                address = 0x1000,
                indexCount = 1,
                sizeBits = 16,
                rowCount = 1,
                columnCount = 1,
                unit = unit,
                equation = equation,
                varId = "X",
                axisValues = emptyList()
            )
        )

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(
            x.toTypedArray(),
            y.toTypedArray(),
            Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } }
        )

    // ── ME7 8-bit rl saturation vs 16-bit rl_w ──────────────────────────

    @Test
    fun `OptimizerCalculator switches from saturated 8-bit rl to 16-bit rl_w on high-load pulls`() {
        val n = 12
        val baseLog = mutableMapOf<Me7LogFileContract.Header, List<Double>>(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(n) { 3000.0 + it * 300.0 },
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to List(n) { 280.0 + it * 4.0 },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to List(n) { 191.25 }, // 8-bit rl hard ceiling
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 275.0 + it * 4.5 }, // 16-bit rl_w
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to List(n) { 3400.0 },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 3380.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 980.0 },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 80.0 }
        )

        val entries = OptimizerCalculator.filterWotEntries(baseLog, minThrottleAngle = 80.0)
        assertEquals(n, entries.size)
        assertTrue(
            entries.maxOf { it.actualLoad } > 315.0,
            "Saturated 8-bit rl (191.25%) must automatically switch to 16-bit rl_w, got max=${entries.maxOf { it.actualLoad }}"
        )

        // Stock pull below 190.5% must keep ACTUAL_LOAD_HEADER (rl) untouched
        val stockLog = baseLog.toMutableMap().apply {
            this[Me7LogFileContract.Header.ACTUAL_LOAD_HEADER] = List(n) { 160.0 + it }
            this[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] = List(n) { 162.0 + it }
        }
        val stockEntries = OptimizerCalculator.filterWotEntries(stockLog, minThrottleAngle = 80.0)
        assertEquals(160.0, stockEntries.first().actualLoad, 1e-6)
    }

    // ── 5120 XDF duplicate DSLGRAD / DSLOFS disambiguation & detection ───

    @Test
    fun `MapSensorWizard prefers native 1x DSLGRAD and DSLOFS over 2x view even with identical descriptions`() {
        val grad2x = scalarDef("DSLGRAD", "Slope of MAP sensor pressure", "0.03125 * X", "hPa/V")
        val grad1x = scalarDef("DSLGRAD", "Slope of MAP sensor pressure", "0.015625 * X", "hPa/V")
        val ofs2x = scalarDef("DSLOFS", "Offset of MAP sensor pressure", "0.078125 * X", "hPa")
        val ofs1x = scalarDef("DSLOFS", "Offset of MAP sensor pressure", "0.0390625 * X", "hPa")

        val maps = listOf(
            grad2x to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(875.0))),
            grad1x to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(437.5))),
            ofs2x to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(150.0))),
            ofs1x to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(75.0)))
        )

        val (pickedGrad, pickedOfs) = MapSensorWizard.resolveDslDefinitions(maps)
        assertNotNull(pickedGrad)
        assertNotNull(pickedOfs)
        assertEquals("0.015625 * X", pickedGrad.first.zAxis.equation)
        assertEquals("0.0390625 * X", pickedOfs.first.zAxis.equation)
        assertEquals(437.5, pickedGrad.second.zAxis[0][0], 1e-6)

        val hint = Hack5120Mode.detectHintFromBin(maps)
        assertNotNull(hint, "Native halved DSLGRAD must trigger 5120-hack detection even when 2x view is listed first")
    }

    @Test
    fun `Hack5120Mode detects halved KFDLULS or KFLDRQ2 axis when DSLGRAD is absent`() {
        val kfdlulsDef = scalarDef("KFDLULS", "Overboost threshold", "X")
        val halvedKfdluls = map2d(
            x = doubleArrayOf(50.0, 200.0, 400.0, 700.0), // halved delta pressure axis
            y = doubleArrayOf(1000.0, 3000.0, 6000.0)
        ) { _, _ -> 350.0 }
        val stockKfdluls = map2d(
            x = doubleArrayOf(100.0, 400.0, 900.0, 1400.0),
            y = doubleArrayOf(1000.0, 3000.0, 6000.0)
        ) { _, _ -> 350.0 }

        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(kfdlulsDef to halvedKfdluls)))
        assertNull(Hack5120Mode.detectHintFromBin(listOf(kfdlulsDef to stockKfdluls)))
    }

    // ── KFMIZUFIL pedal-axis vs load-axis audit ─────────────────────────

    @Test
    fun `checkKfmizufil audits only top-pedal WOT row when KFMIZUFIL uses pedal-position axis`() {
        val rpms = doubleArrayOf(1000.0, 2000.0, 4000.0, 6000.0)
        val loads = doubleArrayOf(20.0, 80.0, 160.0, 240.0)
        val kfmiop = map2d(loads, rpms) { load, _ -> (load * 0.35).coerceAtMost(85.0) }

        // Real ME7 KFMIZUFIL: RPM (X) x Pedal % (Y = 0..60% PED).
        // Low pedal rows intentionally have low torque limits (~15%), WOT row allows 95%.
        val pedalAxis = doubleArrayOf(0.0, 10.0, 30.0, 60.0)
        val healthyZufil = map2d(rpms, pedalAxis) { _, ped ->
            if (ped >= 55.0) 95.0 else 15.0 + ped * 0.6
        }
        val cleanAudit = Me7ProtectionMaps.checkKfmizufil(kfmiop, healthyZufil)
        assertEquals(0, cleanAudit.exceededCellCount, "Low-pedal rows must not false-alarm against KFMIOP load rows")
        assertEquals(rpms.size, cleanAudit.totalCells)
        assertNull(cleanAudit.warning)

        // Now drop WOT pedal row below peak KFMIOP (84%) at 4000 & 6000 RPM -> must flag!
        val restrictiveZufil = map2d(rpms, pedalAxis) { rpm, ped ->
            if (ped >= 55.0 && rpm >= 4000.0) 70.0 else if (ped >= 55.0) 95.0 else 15.0
        }
        val flaggedAudit = Me7ProtectionMaps.checkKfmizufil(kfmiop, restrictiveZufil)
        assertEquals(2, flaggedAudit.exceededCellCount)
        assertNotNull(flaggedAudit.warning)
    }

    // ── 5120-aware WDKUGDN & KfurlSolver ────────────────────────────────

    @Test
    fun `Wdkugdn with 506_5 hPa reference matches standard 1013 hPa on doubled KFURL and halved KFPRG`() {
        val rpms = doubleArrayOf(1000.0, 2500.0, 4500.0, 6500.0)
        val cams = doubleArrayOf(0.0, 20.0)
        val wdk = Map3d(rpms.toTypedArray(), emptyArray(), arrayOf(Array(rpms.size) { 0.0 }))
        val kfwdkmsn = map2d(rpms, doubleArrayOf(0.0, 200.0, 500.0, 1000.0)) { _, flow ->
            (flow / 12.0).coerceIn(0.0, 85.0)
        }
        val kfurlStd = map2d(rpms, cams) { rpm, _ -> 0.120 - (rpm - 1000.0) * 1.5e-6 }
        val kfprgStd = map2d(rpms, cams) { _, _ -> 48.0 }

        val kfurl5120 = map2d(rpms, cams) { rpm, _ -> 2.0 * (0.120 - (rpm - 1000.0) * 1.5e-6) }
        val kfprg5120 = map2d(rpms, cams) { _, _ -> 24.0 }

        val stdRes = Wdkugdn.calculate(
            Wdkugdn.Inputs(wdk, kfwdkmsn, kfurlStd, kfprgStd, kumsrl = 0.001056, klaf = 0.5625, referencePvdkHpa = 1013.0),
            List(rpms.size) { null }
        ) as Wdkugdn.Calculation.Done
        val hackRes = Wdkugdn.calculate(
            Wdkugdn.Inputs(wdk, kfwdkmsn, kfurl5120, kfprg5120, kumsrl = 0.001056, klaf = 0.5625, referencePvdkHpa = 506.5),
            List(rpms.size) { null }
        ) as Wdkugdn.Calculation.Done

        for (i in rpms.indices) {
            assertEquals(
                stdRes.map.zAxis[0][i],
                hackRes.map.zAxis[0][i],
                1e-6,
                "5120 WDKUGDN at ${rpms[i]} RPM must match standard formula identically"
            )
        }
    }

    @Test
    fun `KfurlSolver expands search upper bound past 0_200 on 5120-halved barometric logs`() {
        // Synthetic 5120-halved pull: ps ~ 1400 hPa (half of 2800), baro ~ 500 hPa, load ~ 310% -> native KFURL ~ 0.23
        val entries = (0 until 15).map { i ->
            val ps = 1100.0 + i * 35.0
            val rl = 0.235 * (ps - 25.0)
            OptimizerCalculator.WotLogEntry(
                rpm = 2800.0 + i * 220.0,
                requestedLoad = rl,
                actualLoad = rl,
                requestedMap = ps,
                actualMap = ps,
                barometricPressure = 500.0,
                wgdc = 75.0,
                throttleAngle = 100.0
            )
        }
        val fit = KfurlSolver.solve(entries)
        assertTrue(
            fit.optimalKfurl > 0.20,
            "5120-halved barometric pull must not clip KFURL at 0.200, got ${fit.optimalKfurl}"
        )
    }

    // ── MED17 Real DS1 Logs & OTS BIN Ground-Truth Checks ───────────────

    @Nested
    @RequiresPrivateTestData
    inner class Med17RealFixtureGroundTruth {

        @Test
        fun `DS1 logs parse prroh_w and pbkist_w into realistic bar ranges without false healthy alarms`() {
            val logDir = File("example/med17/logs")
            val logs = logDir.listFiles()?.filter { it.name.endsWith(".csv") }?.sortedBy { it.name }.orEmpty()
            assertTrue(logs.isNotEmpty(), "Expected DS1 CSV logs under example/med17/logs")

            val parser = Med17LogParser()
            var parsedWithRails = 0
            var cleanHealthyLogs = 0
            var caughtLpfpDroop = 0

            for (lf in logs) {
                val pfiLog = parser.parseLogFile(Med17LogParser.LogType.PFI_SPLIT, lf)
                val diag = FuelRailDiagnostics.analyze(pfiLog)
                if (diag.hpfpMaxBar != null && diag.lpfpMaxBar != null) {
                    parsedWithRails++
                    assertTrue(diag.hpfpMaxBar!! in 25.0..360.0, "${lf.name}: HPFP max ${diag.hpfpMaxBar} bar out of realistic DI range")
                    assertTrue(diag.lpfpMaxBar!! in 2.0..12.0, "${lf.name}: LPFP max ${diag.lpfpMaxBar} bar out of realistic port-rail range (kPa scaling check)")
                    if (diag.hpfpWarning == null && diag.lpfpWarning == null) cleanHealthyLogs++
                    if (diag.lpfpWarning != null) caughtLpfpDroop++
                }
            }

            assertTrue(parsedWithRails >= 5, "Expected at least 5 DS1 logs with both HPFP & LPFP rail channels parsed, got $parsedWithRails")
            assertTrue(cleanHealthyLogs >= 3, "Healthy DS1 logs must not false-alarm on rail pressure, got $cleanHealthyLogs clean of $parsedWithRails")
            assertTrue(caughtLpfpDroop >= 1, "Aggressive high-boost DS1 log with WOT differential droop must trigger LPFP warning")
        }

        @Test
        fun `KfzwKnockOverlay extracts real wkrv knock retard from DS1 logs`() {
            val xdf = File("example/med17/404E/404E_normal.xdf")
            val bin = File("example/med17/404E/MED17_1_62_STOCK.bin")
            val logs = File("example/med17/logs").listFiles()?.filter { it.name.endsWith(".csv") }.orEmpty()
            assertTrue(xdf.isFile && bin.isFile && logs.isNotEmpty())

            val (_, defs) = FileInputStream(xdf).use { XdfParser.parseToList(it) }
            val maps = FileInputStream(bin).use { BinParser.parseToList(it, defs) }
            val kfzw = maps.first { (d, m) -> d.tableDescription.contains("IgCtl_agGDIout_GM", true) && m.zAxis.size >= 8 }.second

            val knock = KfzwKnockOverlay.analyzeFiles(logs, EcuPlatform.MED17, kfzw, headers = LogHeaderConfig.DEFAULT)
            assertTrue(knock.totalSamples > 100, "Expected DS1 knock overlay to parse log samples, got ${knock.totalSamples}")
            assertTrue(knock.knockEventSamples > 0, "Expected DS1 corpus logs to register real knock-retard events")
            assertTrue(knock.maxKrObservedDeg > 1.0, "Expected realistic max knock retard > 1 deg, got ${knock.maxKrObservedDeg}")
        }

        @Test
        fun `OTS 850cc and 980cc KRKTE_PFI ratio and rail-pressure-corrected KrkteCalculator match physics`() {
            val xdf = File("example/med17/404E/404E_normal.xdf")
            val bin850 = File("example/med17/404E/ots/ots-stage-2-850cc.bin")
            val bin980 = File("example/med17/404E/ots/ots-stage-2-980cc.bin")
            assertTrue(xdf.isFile && bin850.isFile && bin980.isFile)

            val (_, defs) = FileInputStream(xdf).use { XdfParser.parseToList(it) }
            val maps850 = FileInputStream(bin850).use { BinParser.parseToList(it, defs) }
            val maps980 = FileInputStream(bin980).use { BinParser.parseToList(it, defs) }

            fun pfiKrkteSlot(maps: List<Pair<TableDefinition, Map3d>>, fuelToken: String): Double {
                val pair = maps.first { (d, _) ->
                    d.tableDescription.contains("KRKATEPFI", true) &&
                        d.tableDescription.contains("$fuelToken 0", true)
                }
                return pair.second.zAxis.flatMap { it.asList() }.average()
            }

            // Also verify enumerateDs1Slots finds all 10 Gasoline + 10 Ethanol PFI & GDI slots
            val pfiSlots = KrkteCalculator.enumerateDs1Slots(maps850, isGdi = false)
            val gdiSlots = KrkteCalculator.enumerateDs1Slots(maps850, isGdi = true)
            assertEquals(10, pfiSlots.gasolineSlots.size)
            assertEquals(10, pfiSlots.ethanolSlots.size)
            assertEquals(10, gdiSlots.gasolineSlots.size)
            assertEquals(10, gdiSlots.ethanolSlots.size)

            val k850Gas = pfiKrkteSlot(maps850, "Gasoline")
            val k980Gas = pfiKrkteSlot(maps980, "Gasoline")
            val k850Eth = pfiKrkteSlot(maps850, "Ethanol")
            val k980Eth = pfiKrkteSlot(maps980, "Ethanol")
            val expectedRatio = 980.0 / 850.0
            assertTrue(
                abs((k850Gas / k980Gas) - expectedRatio) / expectedRatio < 0.005,
                "850cc/980cc Gasoline KRKATEPFI ratio (${k850Gas / k980Gas}) must match 980/850 ($expectedRatio) within 0.5%"
            )
            assertTrue(
                abs((k850Eth / k980Eth) - expectedRatio) / expectedRatio < 0.005,
                "850cc/980cc Ethanol KRKATEPFI ratio (${k850Eth / k980Eth}) must match 980/850 ($expectedRatio) within 0.5%"
            )

            // With 4.0 bar rated injectors running on 3.0 bar effective port rail pressure differential:
            val cylDisp = 2.480 / 5.0
            val pressureFactor = sqrt(3.0 / 4.0)
            val calc850E0 = KrkteCalculator.calculateKrkte(
                1.2929, cylDisp, 850.0 * pressureFactor, FuelPresets.E0.densityGPerCc, FuelPresets.E0.stoichAfr
            )
            val calc980E0 = KrkteCalculator.calculateKrkte(
                1.2929, cylDisp, 980.0 * pressureFactor, FuelPresets.E0.densityGPerCc, FuelPresets.E0.stoichAfr
            )
            val calc850E100 = KrkteCalculator.calculateKrkte(
                1.2929, cylDisp, 850.0 * pressureFactor, FuelPresets.E100.densityGPerCc, FuelPresets.E100.stoichAfr
            )
            val calc980E100 = KrkteCalculator.calculateKrkte(
                1.2929, cylDisp, 980.0 * pressureFactor, FuelPresets.E100.densityGPerCc, FuelPresets.E100.stoichAfr
            )
            assertTrue(
                abs(calc850E0 - k850Gas) / k850Gas < 0.015,
                "Pressure-corrected KrkteCalculator 850cc E0 ($calc850E0) must match OTS Gasoline ($k850Gas) within 1.5%"
            )
            assertTrue(
                abs(calc980E0 - k980Gas) / k980Gas < 0.015,
                "Pressure-corrected KrkteCalculator 980cc E0 ($calc980E0) must match OTS Gasoline ($k980Gas) within 1.5%"
            )
            assertTrue(
                abs(calc850E100 - k850Eth) / k850Eth < 0.025,
                "Pressure-corrected KrkteCalculator 850cc E100 ($calc850E100) must match OTS Ethanol ($k850Eth) within 2.5%"
            )
            assertTrue(
                abs(calc980E100 - k980Eth) / k980Eth < 0.025,
                "Pressure-corrected KrkteCalculator 980cc E100 ($calc980E100) must match OTS Ethanol ($k980Eth) within 2.5%"
            )
        }
    }
}
