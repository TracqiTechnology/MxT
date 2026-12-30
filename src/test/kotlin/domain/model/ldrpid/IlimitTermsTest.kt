package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.session.PidGainMap
import domain.session.optimizePidGains
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import support.PrivateTestData
import support.RequiresPrivateTestData

class IlimitTermsTest {

    private fun axis(id: String, unit: String): AxisDefinition = AxisDefinition(
        id = id,
        type = 0,
        address = 0,
        indexCount = 1,
        sizeBits = 16,
        rowCount = 1,
        columnCount = 1,
        unit = unit,
        equation = "X",
        varId = "X",
        axisValues = emptyList(),
    )

    private fun def(
        name: String,
        description: String = "",
        xUnit: String = "",
        yUnit: String = "",
        zUnit: String = "%",
    ): TableDefinition = TableDefinition(
        tableName = name,
        tableDescription = description,
        xAxis = axis("x", xUnit),
        yAxis = axis("y", yUnit),
        zAxis = axis("z", zUnit),
    )

    private fun map2d(x: Array<Double>, y: Array<Double>, z: Array<Array<Double>>) = Map3d(x, y, z)
    private fun map1d(x: Array<Double>, z: Array<Double>) = Map3d(x, arrayOf(0.0), arrayOf(z))
    private fun scalar(v: Double) = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(v)))

    @Test
    fun `hand-computed sum subtracts every additive ECU term in controller domain`() {
        // KFLDRL maps controller duty [0, 50, 100] -> actuator duty [0, 70, 100] at 4000 rpm.
        // Logged actuator duty = 70% => controller duty = 50%.
        val kfldrl = map2d(
            x = arrayOf(0.0, 50.0, 100.0),
            y = arrayOf(3000.0, 4000.0),
            z = arrayOf(
                arrayOf(0.0, 60.0, 100.0),
                arrayOf(0.0, 70.0, 100.0),
            ),
        )
        // KFLDIOPU at (950 hPa, 4000 rpm) = -4.0% (halfway between 900 -> -6.0 and 1000 -> -2.0)
        val kfldiopu = map2d(
            x = arrayOf(900.0, 1000.0),
            y = arrayOf(3000.0, 4000.0),
            z = arrayOf(
                arrayOf(-5.0, -1.0),
                arrayOf(-6.0, -2.0),
            ),
        )
        // KFLDIWL warm corner (last x, last y) = +2.5%
        val kfldiwl = map2d(
            x = arrayOf(0.5, 5.0),
            y = arrayOf(20.0, 80.0),
            z = arrayOf(
                arrayOf(10.0, 4.0),
                arrayOf(6.0, 2.5),
            ),
        )
        // LDIATA at tans = 30°C = -1.5% (halfway between 20 -> 0.0 and 40 -> -3.0)
        val ldiata = map1d(
            x = arrayOf(20.0, 40.0),
            z = arrayOf(0.0, -3.0),
        )
        // KFLDIBS (mV axis) at 13.5 V = 13500 mV, 4000 rpm = +1.0% (halfway between 13000 -> 2.0 and 14000 -> 0.0)
        val kfldibs = map2d(
            x = arrayOf(13000.0, 14000.0),
            y = arrayOf(3000.0, 4000.0),
            z = arrayOf(
                arrayOf(3.0, 1.0),
                arrayOf(2.0, 0.0),
            ),
        )

        val maps = IlimitMaps.resolve(
            listOf(
                def("KFLDIOPU", xUnit = "hPa", yUnit = "1/min") to kfldiopu,
                def("KFLDIWL", xUnit = "kg", yUnit = "Grad C") to kfldiwl,
                def("LDIATA", xUnit = "Grad C") to ldiata,
                def("KFLDIBS", xUnit = "mV", yUnit = "1/min") to kfldibs,
            )
        )
        assertTrue(maps.missingMaps.isEmpty())
        assertTrue(maps.warnings.isEmpty())

        val ctrlDuty = IlimitTerms.controllerDuty(loggedDuty = 70.0, rpm = 4000.0, kfldrl = kfldrl)
        assertEquals(50.0, ctrlDuty, 1e-6)

        val row = IlimitTerms.RowInput(
            rpm = 4000.0,
            relReqInMapUnits = 1200.0,
            baroPhysicalHpa = 950.0,
            tansC = 30.0,
            coolantC = 90.0,
            batteryVoltage = 13.5, // V, converted to 13500 mV for KFLDIBS
        )
        val terms = IlimitTerms.rowTerms(row, maps)
        // staticTerms = -4.0 (KFLDIOPU) + 2.5 (KFLDIWL) + (-1.5) (LDIATA) + 1.0 (KFLDIBS) = -2.0%
        assertEquals(-2.0, terms.staticTerms, 1e-6)
        assertEquals(0.0, terms.adaptation, 1e-6)
        assertEquals(-2.0, terms.total, 1e-6)
        assertFalse(terms.missingWarmCoolant)
        assertFalse(terms.missingBatteryVoltage)
        // mapDuty = 50.0 - (-2.0) = 52.0%
        assertEquals(52.0, IlimitTerms.mapDuty(ctrlDuty, terms), 1e-6)
    }

    @Test
    fun `KFLDIOPU and KFLDIWL pair is left uncorrected and counted when coolant is absent or cold`() {
        val kfldiopu = map2d(arrayOf(800.0, 1000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(-10.0, -5.0), arrayOf(-12.0, -6.0)))
        val kfldiwl = map2d(arrayOf(1.0, 5.0), arrayOf(20.0, 80.0), arrayOf(arrayOf(8.0, 6.0), arrayOf(6.0, 5.5)))
        val ldiata = map1d(arrayOf(20.0, 40.0), arrayOf(0.0, -2.0))
        val maps = IlimitMaps.resolve(
            listOf(
                def("KFLDIOPU", xUnit = "hPa", yUnit = "rpm") to kfldiopu,
                def("KFLDIWL", xUnit = "kg", yUnit = "C") to kfldiwl,
                def("LDIATA", xUnit = "C") to ldiata,
            )
        )

        val missingCoolant = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 4000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 1000.0, tansC = 40.0, coolantC = Double.NaN),
            maps,
        )
        assertTrue(missingCoolant.missingWarmCoolant)
        assertEquals(-2.0, missingCoolant.staticTerms, 1e-6) // Only LDIATA applied; KFLDIOPU+KFLDIWL skipped

        val coldCoolant = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 4000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 1000.0, tansC = 40.0, coolantC = 55.0),
            maps,
        )
        assertTrue(coldCoolant.missingWarmCoolant)
        assertEquals(-2.0, coldCoolant.staticTerms, 1e-6)

        val warmCoolant = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 4000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 1000.0, tansC = 40.0, coolantC = 72.0),
            maps,
        )
        assertFalse(warmCoolant.missingWarmCoolant)
        // KFLDIOPU(1000, 4000) = -5.5, KFLDIWL warm = +5.5, LDIATA(40) = -2.0 -> total = -2.0
        assertEquals(-2.0, warmCoolant.staticTerms, 1e-6)
    }

    @Test
    fun `KFLDIOPU without KFLDIWL applies alone on ME7 zero-at-sea-level map but skips and warns on MED17 non-zero map`() {
        val me7Iopu = map2d(arrayOf(800.0, 1010.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(-4.0, 0.0), arrayOf(-5.0, 0.0)))
        val ldiata = map1d(arrayOf(20.0, 40.0), arrayOf(0.0, -1.0))
        val me7Maps = IlimitMaps.resolve(
            listOf(
                def("KFLDIOPU", xUnit = "hPa", yUnit = "Upm") to me7Iopu,
                def("LDIATA", xUnit = "Grad C") to ldiata,
            )
        )
        assertTrue(me7Maps.kfldiopuStandaloneAllowed)
        assertFalse(me7Maps.kfldiopuSkippedWithoutKfldiwl)
        assertTrue(me7Maps.warnings.isEmpty())
        val me7Terms = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 3000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 800.0, tansC = 20.0),
            me7Maps,
        )
        assertEquals(-4.0, me7Terms.staticTerms, 1e-6)

        // Non-zero sea-level offset without KFLDIWL -> neither subtracted, warning emitted
        val med17UnpairedIopu = map2d(arrayOf(800.0, 1010.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(-18.0, -12.0), arrayOf(-20.0, -14.0)))
        val unpairedMaps = IlimitMaps.resolve(
            listOf(
                def("KFLDIOPU", xUnit = "hPa", yUnit = "1/min") to med17UnpairedIopu,
                def("LDIATA", xUnit = "Grad C") to ldiata,
            )
        )
        assertFalse(unpairedMaps.kfldiopuStandaloneAllowed)
        assertTrue(unpairedMaps.kfldiopuSkippedWithoutKfldiwl)
        assertTrue(unpairedMaps.warnings.any { it.contains("KFLDIWL not found") })
        val unpairedTerms = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 3000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 800.0, tansC = 20.0),
            unpairedMaps,
        )
        assertEquals(0.0, unpairedTerms.staticTerms, 1e-6)
    }

    @Test
    fun `logged limit channels compute adaptation and static terms only on rows where finite`() {
        val runKfldimx = map2d(
            x = arrayOf(800.0, 1400.0),
            y = arrayOf(3000.0, 5000.0),
            z = arrayOf(
                arrayOf(50.0, 70.0),
                arrayOf(55.0, 75.0),
            ),
        )
        val me7Iopu = map2d(arrayOf(800.0, 1000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(-3.0, 0.0), arrayOf(-3.0, 0.0)))
        val ldiata = map1d(arrayOf(20.0, 40.0), arrayOf(0.0, -2.0))
        val maps = IlimitMaps.resolve(
            listOf(
                def("KFLDIOPU", xUnit = "hPa", yUnit = "rpm") to me7Iopu,
                def("LDIATA", xUnit = "C") to ldiata,
            )
        )

        // Row with logged ldimxr_w and ldimxrk_w and known run-file KFLDIMX:
        // runFileKfldimx(1100, 4000) = 62.5%. ldimxr_w = 59.0% => static = -3.5%. ldimxrk_w = 60.5% => adaptation = +1.5%.
        val loggedRow = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(
                rpm = 4000.0,
                relReqInMapUnits = 1100.0,
                baroPhysicalHpa = 1000.0,
                tansC = 20.0,
                loggedIlimitRef = 59.0,
                loggedIlimitCorr = 60.5,
            ),
            maps,
            runFileKfldimx = runKfldimx,
        )
        assertTrue(loggedRow.usedLoggedRef)
        assertTrue(loggedRow.usedLoggedAdaptation)
        assertEquals(-3.5, loggedRow.staticTerms, 1e-6)
        assertEquals(1.5, loggedRow.adaptation, 1e-6)
        assertEquals(-2.0, loggedRow.total, 1e-6)

        // Without run-file KFLDIMX, falls back to map lookup for static terms while still taking logged adaptation.
        val noRunFile = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(
                rpm = 4000.0,
                relReqInMapUnits = 1100.0,
                baroPhysicalHpa = 800.0,
                tansC = 40.0,
                loggedIlimitRef = 59.0,
                loggedIlimitCorr = 60.5,
            ),
            maps,
            runFileKfldimx = null,
        )
        assertFalse(noRunFile.usedLoggedRef)
        assertTrue(noRunFile.usedLoggedAdaptation)
        assertEquals(-5.0, noRunFile.staticTerms, 1e-6) // -3.0 + -2.0
        assertEquals(1.5, noRunFile.adaptation, 1e-6)

        // Sparse NaN row: falls back to maps and adaptation = 0 (never carried forward).
        val sparseRow = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(
                rpm = 4000.0,
                relReqInMapUnits = 1100.0,
                baroPhysicalHpa = 800.0,
                tansC = 40.0,
                loggedIlimitRef = Double.NaN,
                loggedIlimitCorr = Double.NaN,
            ),
            maps,
            runFileKfldimx = runKfldimx,
        )
        assertFalse(sparseRow.usedLoggedRef)
        assertFalse(sparseRow.usedLoggedAdaptation)
        assertEquals(-5.0, sparseRow.staticTerms, 1e-6)
        assertEquals(0.0, sparseRow.adaptation, 1e-6)
    }

    @Test
    fun `CWLDIMX nonzero warns and missing KFLDIOPU or LDIATA are reported once`() {
        val maps = IlimitMaps.resolve(
            listOf(
                def("CWLDIMX", description = "CWLDIMX codeword") to scalar(1.0),
            )
        )
        assertEquals(listOf("KFLDIOPU not found", "LDIATA not found"), maps.missingMaps)
        assertNotNull(maps.cwldimxWarning)
        assertTrue(maps.warnings.any { it.contains("CWLDIMX") })

        val zeroCw = IlimitMaps.resolve(
            listOf(
                def("CWLDIMX") to scalar(0.0),
            )
        )
        assertNull(zeroCw.cwldimxWarning)
    }

    @Test
    fun `missing battery voltage is counted when KFLDIBS is present and mV values pass through unchanged`() {
        val kfldibs = map2d(
            x = arrayOf(12000.0, 14000.0),
            y = arrayOf(3000.0, 5000.0),
            z = arrayOf(arrayOf(4.0, 0.0), arrayOf(4.0, 0.0)),
        )
        val maps = IlimitMaps.resolve(
            listOf(
                def("KFLDIBS", xUnit = "mV", yUnit = "1/min") to kfldibs,
            )
        )
        val missing = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 4000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 1000.0, batteryVoltage = Double.NaN),
            maps,
        )
        assertTrue(missing.missingBatteryVoltage)
        assertEquals(0.0, missing.staticTerms, 1e-6)

        val inMv = IlimitTerms.rowTerms(
            IlimitTerms.RowInput(rpm = 4000.0, relReqInMapUnits = 1000.0, baroPhysicalHpa = 1000.0, batteryVoltage = 13000.0),
            maps,
        )
        assertFalse(inMv.missingBatteryVoltage)
        assertEquals(2.0, inMv.staticTerms, 1e-6)
    }

    @Test
    fun `effectiveLimit prefers logged ldimx_w and otherwise sums file KFLDIMX and terms`() {
        val fileImx = map2d(arrayOf(800.0, 1400.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(60.0, 80.0), arrayOf(60.0, 80.0)))
        val ldiata = map1d(arrayOf(20.0, 40.0), arrayOf(0.0, -3.0))
        val maps = IlimitMaps.resolve(listOf(def("LDIATA", xUnit = "C") to ldiata))

        val fromMap = IlimitTerms.effectiveLimit(
            IlimitTerms.RowInput(rpm = 4000.0, relReqInMapUnits = 1100.0, baroPhysicalHpa = 1000.0, tansC = 40.0),
            fileImx,
            maps,
        )
        assertEquals(67.0, fromMap, 1e-6) // 70.0 + (-3.0)

        val fromLog = IlimitTerms.effectiveLimit(
            IlimitTerms.RowInput(
                rpm = 4000.0,
                relReqInMapUnits = 1100.0,
                baroPhysicalHpa = 1000.0,
                tansC = 40.0,
                loggedIlimit = 73.5,
            ),
            fileImx,
            maps,
        )
        assertEquals(73.5, fromLog, 1e-6)
    }

    @Test
    fun `rowBaseBoost prefers plgru_w then request minus plsolr_w else NaN`() {
        assertEquals(1420.0, IlimitTerms.rowBaseBoost(1420.0, 2200.0, 750.0), 1e-6)
        assertEquals(1450.0, IlimitTerms.rowBaseBoost(Double.NaN, 2200.0, 750.0), 1e-6)
        assertTrue(IlimitTerms.rowBaseBoost(Double.NaN, 2200.0, Double.NaN).isNaN())
        assertTrue(IlimitTerms.rowBaseBoost(Double.NaN, Double.NaN, 750.0).isNaN())
    }

    private fun cwldimxFixtureMaps(): Pair<Map3d, Map3d> {
        val kfldrl = map2d(
            x = arrayOf(0.0, 50.0, 100.0),
            y = arrayOf(3000.0, 5000.0),
            z = arrayOf(
                arrayOf(0.0, 50.0, 100.0),
                arrayOf(0.0, 50.0, 100.0),
            ),
        )
        val kfldimx = map2d(
            x = arrayOf(0.0, 400.0, 800.0, 1200.0, 1600.0),
            y = arrayOf(3000.0, 5000.0),
            z = arrayOf(
                arrayOf(10.0, 25.0, 45.0, 65.0, 85.0),
                arrayOf(15.0, 30.0, 50.0, 70.0, 90.0),
            ),
        )
        return kfldrl to kfldimx
    }

    /**
     * Synthetic 2-RPM WOT log at 1000 hPa ambient:
     * - 3000 RPM: actual boost = 1400 / 1900 / 2400 hPa at 0 / 50 / 100 % duty (400 / 900 / 1400 over ambient; 0 / 500 / 1000 over base boost 1400)
     * - 5000 RPM: actual boost = 1600 / 2100 / 2600 hPa at 0 / 50 / 100 % duty (600 / 1100 / 1600 over ambient; 0 / 500 / 1000 over base boost 1600)
     */
    private fun cwldimxLog(
        relativeRequests: List<Double>? = null,
    ): Map<Header, List<Double>> {
        val rpms = listOf(3000.0, 3000.0, 3000.0, 5000.0, 5000.0, 5000.0)
        val duties = listOf(0.0, 50.0, 100.0, 0.0, 50.0, 100.0)
        val actuals = listOf(1400.0, 1900.0, 2400.0, 1600.0, 2100.0, 2600.0)
        val requests = listOf(2200.0, 2200.0, 2200.0, 2400.0, 2400.0, 2400.0)
        val ambient = List(6) { 1000.0 }
        val throttle = List(6) { 100.0 }
        val tans = List(6) { 20.0 }
        val times = listOf(0.0, 0.1, 0.2, 0.3, 0.4, 0.5)
        return buildMap {
            put(Header.TIME_STAMP_COLUMN_HEADER, times)
            put(Header.RPM_COLUMN_HEADER, rpms)
            put(Header.THROTTLE_PLATE_ANGLE_HEADER, throttle)
            put(Header.WASTEGATE_DUTY_CYCLE_HEADER, duties)
            put(Header.BAROMETRIC_PRESSURE_HEADER, ambient)
            put(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, actuals)
            put(Header.REQUESTED_PRESSURE_HEADER, requests)
            put(Header.INTAKE_TEMPERATURE_HEADER, tans)
            if (relativeRequests != null) {
                put(Header.RELATIVE_REQUESTED_PRESSURE_HEADER, relativeRequests)
            }
        }
    }

    @Test
    fun `CWLDIMX 0 keeps linearized KFLDIMX over ambient and emits no warning`() {
        val (kfldrl, kfldimx) = cwldimxFixtureMaps()
        val values = cwldimxLog()
        val mapsZero = IlimitMaps.resolve(
            listOf(
                def("CWLDIMX") to scalar(0.0),
                def("KFLDIOPU", xUnit = "hPa", yUnit = "rpm") to map2d(arrayOf(900.0, 1000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))),
                def("LDIATA", xUnit = "C") to map1d(arrayOf(20.0, 40.0), arrayOf(0.0, 0.0)),
            )
        )
        val mapsMissing = mapsZero.copy(cwldimx = null)

        val propZero = BoostControlProposal.propose(
            values = values,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
            ilimitMaps = mapsZero,
            ilimitChannels = IlimitChannels(baseBoostPressure = listOf(1400.0, 1400.0, 1400.0, 1600.0, 1600.0, 1600.0)),
            maxFileRequestMbar = 1800.0,
        )
        val propMissing = BoostControlProposal.propose(
            values = values,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
            ilimitMaps = mapsMissing,
            ilimitChannels = IlimitChannels(baseBoostPressure = listOf(1400.0, 1400.0, 1400.0, 1600.0, 1600.0, 1600.0)),
            maxFileRequestMbar = 1800.0,
        )

        assertTrue(propZero.ilimitWarnings.isEmpty())
        // Hand derivation (greedy max-error axis placement, 5 cols):
        // - Fixed anchors: flat-prefix end = 0 hPa (col 1 differs), logged span 400..1700 hPa
        //   (1600 * 0.0145038 * 68.9476 -> ceil 1700), top = maxFileRequestMbar = 1800 hPa -> [0, 400, 1700, 1800].
        // - Desired at anchors = [0, 0, 100, 100] on both rows; linear interp on [400, 1700] is 100*(x-400)/1300.
        // - Candidates between 0 and 1800: {600, 800, 1200, 1400, 1600}:
        //     600: approx 15.38%, desired 20/0  -> max err 15.38%
        //     800: approx 30.77%, desired 40/20 -> max err 10.77%
        //    1200: approx 61.54%, desired 80/60 -> max err 18.46%
        //    1400: approx 76.92%, desired 100/80 -> max err 23.08% (largest, 3000 rpm knee)
        //    1600: approx 92.31%, desired 100/100 -> max err 7.69%
        // - Final axis: [0, 400, 1400, 1700, 1800] (within 0.01 hPa for the hPa->psi->hPa round-trip).
        val expectedAxis = listOf(0.0, 400.0, 1400.0, 1700.0, 1800.0)
        assertEquals(expectedAxis.size, propZero.kfldimx.xAxis.size)
        expectedAxis.forEachIndexed { idx, want ->
            assertEquals(want, propZero.kfldimx.xAxis[idx], 0.01, "unshifted xAxis[$idx]")
        }
        // At 3000 RPM, boost over ambient is 400..1400 -> 0..100% duty (10% per 100 hPa):
        // col 0 (0 hPa < 400): file 10% capped at line start 0% -> 0%
        // col 1 (400 hPa): 0%, col 2 (1400 hPa): 100%, col 3/4 (1700/1800 hPa): held at 100%
        assertEquals(0.0, propZero.kfldimx.zAxis[0][0], 0.2)
        assertEquals(0.0, propZero.kfldimx.zAxis[0][1], 0.2)
        assertEquals(100.0, propZero.kfldimx.zAxis[0][2], 0.2)
        assertEquals(100.0, propZero.kfldimx.zAxis[0][4], 0.2)
        // At 5000 RPM, boost over ambient is 600..1600 -> 0..100% duty:
        // col 2 (1400 hPa): 100 * (1400 - 600) / (1600 - 600) = 80%
        assertEquals(80.0, propZero.kfldimx.zAxis[1][2], 0.2)
        // CWLDIMX = 0 and missing produce identical tables
        assertEquals(propMissing.kfldimx.xAxis.toList(), propZero.kfldimx.xAxis.toList())
        assertEquals(propMissing.kfldimx.zAxis[0].toList(), propZero.kfldimx.zAxis[0].toList())
        assertEquals(propMissing.kfldimx.zAxis[1].toList(), propZero.kfldimx.zAxis[1].toList())
    }

    @Test
    fun `CWLDIMX above 0 with plgru_w shifts linearized KFLDIMX and request axis per RPM and clears warning`() {
        val (kfldrl, kfldimx) = cwldimxFixtureMaps()
        val values = cwldimxLog(relativeRequests = null) // no plsolr_w, only plgru_w
        val maps = IlimitMaps.resolve(
            listOf(
                def("CWLDIMX") to scalar(1.0),
                def("KFLDIOPU", xUnit = "hPa", yUnit = "rpm") to map2d(arrayOf(900.0, 1000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))),
                def("LDIATA", xUnit = "C") to map1d(arrayOf(20.0, 40.0), arrayOf(0.0, 0.0)),
            )
        )
        // Base boost = 1400 at 3000 RPM (shift = 400), 1600 at 5000 RPM (shift = 600); smallest shift = 400.
        // maxFileRequestMbar = 1800 over ambient -> shifted by min(400, 600) = 400 -> 1400 over base boost so
        // 3000 RPM's request (1800 - 400 = 1400) still lies on the pressure axis.
        // Observed boost over base boost is [0, 500, 1000] on both RPM rows -> axis = [0, 700, 1400].
        val proposal = BoostControlProposal.propose(
            values = values,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
            ilimitMaps = maps,
            ilimitChannels = IlimitChannels(baseBoostPressure = listOf(1400.0, 1400.0, 1400.0, 1600.0, 1600.0, 1600.0)),
            maxFileRequestMbar = 1800.0,
        )

        assertTrue(proposal.ilimitWarnings.isEmpty(), "Expected no CWLDIMX warning when plgru_w provides base boost")
        // Hand derivation (greedy max-error axis placement, 5 cols):
        // - Both rows span [0..1000] over base boost linearly over [0..100]% duty, held at 100% above 1000.
        // - Fixed anchors: loggedLow = 0 (matches flat-prefix end), loggedHigh = ceil(1000.0035/100)*100 = 1100,
        //   top = 1800 - min(400, 600) = 1400 -> [0, 1100, 1400], desired [0, 100, 100].
        // - Candidates between 0 and 1400: {400, 800, 1000, 1200}.
        //   Step 1: approx on [0, 1100] is 100*x/1100; errors: 400 -> 3.64%, 800 -> 7.27%, 1000 -> 9.09% (largest), 1200 -> 0%.
        //           Adds 1000 -> [0, 1000, 1100, 1400].
        //   Step 2: desired is exact piecewise-linear on [0, 1000, 1100, 1400], so all remaining candidates have 0% error;
        //           bisects widest gap [0, 1000] -> 500.
        // - Final axis: [0, 500, 1000, 1100, 1400] (within 0.01 hPa for the psi round-trip); duties [0, 50, 100, 100, 100].
        val expectedAxis = listOf(0.0, 500.0, 1000.0, 1100.0, 1400.0)
        assertEquals(expectedAxis.size, proposal.kfldimx.xAxis.size)
        expectedAxis.forEachIndexed { idx, want ->
            assertEquals(want, proposal.kfldimx.xAxis[idx], 0.01, "shifted xAxis[$idx]")
        }
        val expectedDuties = listOf(0.0, 50.0, 100.0, 100.0, 100.0)
        for (row in 0..1) {
            expectedDuties.forEachIndexed { col, want ->
                assertEquals(want, proposal.kfldimx.zAxis[row][col], 0.2, "shifted row $row col $col")
            }
        }

        // Also verify computeRowTerms uses request - plgru_w (800 hPa) to read ldimxr_w - runFileKfldimx when plsolr_w is absent:
        // runFileKfldimx maps [0, 800, 1200] -> [0, 50, 80]. ldimxr_w = 56% => staticTerms = 56 - 50 = +6%.
        // (If it erroneously used request - ambient = 1200, it would subtract 80% and get -24%!)
        val runImx = map2d(
            x = arrayOf(0.0, 800.0, 1200.0),
            y = arrayOf(3000.0, 5000.0),
            z = arrayOf(arrayOf(0.0, 50.0, 80.0), arrayOf(0.0, 50.0, 80.0)),
        )
        val withLoggedRef = BoostControlProposal.propose(
            values = values,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
            ilimitMaps = maps,
            ilimitChannels = IlimitChannels(
                baseBoostPressure = listOf(1400.0, 1400.0, 1400.0, 1600.0, 1600.0, 1600.0),
                iLimitRef = List(6) { 56.0 },
            ),
            runFileKfldimxByRow = List(6) { runImx },
            maxFileRequestMbar = 1800.0,
        )
        // Hand derivation with +6% static term: desired(x) = clamp(min(100, x/10) - 6, 0, 100)
        // (clamped at 0% on [0, 60], linear 0.1*x - 6 on [60, 1000], flat 94% on [1000, 1400]).
        // - Step 1 on [0, 1100, 1400] (desired [0, 94, 94]): 1000 has max err |94 - 85.45| = 8.55% -> adds 1000.
        // - Step 2 on [0, 1000, 1100, 1400] (desired [0, 94, 94, 94]): approx on [0, 1000] is 0.094*x;
        //   the 0%-clamp bend makes x = 400 miss by |34 - 37.6| = 3.6% vs x = 800 by |74 - 75.2| = 1.2% -> adds 400.
        // - Final axis: [0, 400, 1000, 1100, 1400]; duties at 3000 rpm: [0, 34, 94, 94, 94].
        val expectedRefAxis = listOf(0.0, 400.0, 1000.0, 1100.0, 1400.0)
        assertEquals(expectedRefAxis.size, withLoggedRef.kfldimx.xAxis.size)
        expectedRefAxis.forEachIndexed { idx, want ->
            assertEquals(want, withLoggedRef.kfldimx.xAxis[idx], 0.01, "shifted+ref xAxis[$idx]")
        }
        val expectedRefDuties = listOf(0.0, 34.0, 94.0, 94.0, 94.0)
        expectedRefDuties.forEachIndexed { col, want ->
            assertEquals(want, withLoggedRef.kfldimx.zAxis[0][col], 0.2, "shifted+ref row 0 col $col")
        }
    }

    @Test
    fun `CWLDIMX above 0 with only plsolr_w derives base boost as request minus plsolr_w and clears warning`() {
        val (kfldrl, kfldimx) = cwldimxFixtureMaps()
        // request = 2200 at 3000 RPM, plsolr_w = 800 => baseBoost = 1400 (shift 400)
        // request = 2400 at 5000 RPM, plsolr_w = 800 => baseBoost = 1600 (shift 600)
        val values = cwldimxLog(relativeRequests = List(6) { 800.0 })
        val maps = IlimitMaps.resolve(
            listOf(
                def("CWLDIMX") to scalar(1.0),
                def("KFLDIOPU", xUnit = "hPa", yUnit = "rpm") to map2d(arrayOf(900.0, 1000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))),
                def("LDIATA", xUnit = "C") to map1d(arrayOf(20.0, 40.0), arrayOf(0.0, 0.0)),
            )
        )

        val proposal = BoostControlProposal.propose(
            values = values,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
            ilimitMaps = maps,
            ilimitChannels = IlimitChannels.EMPTY, // no plgru_w
            maxFileRequestMbar = 1800.0,
        )

        assertTrue(proposal.ilimitWarnings.isEmpty(), "Expected no CWLDIMX warning when request and plsolr_w provide base boost")
        // Same base-boost shifts (400 / 600 hPa) as the plgru_w test above -> greedy axis [0, 500, 1000, 1100, 1400]
        // and duties [0, 50, 100, 100, 100] in both rows.
        val expectedAxis = listOf(0.0, 500.0, 1000.0, 1100.0, 1400.0)
        assertEquals(expectedAxis.size, proposal.kfldimx.xAxis.size)
        expectedAxis.forEachIndexed { idx, want ->
            assertEquals(want, proposal.kfldimx.xAxis[idx], 0.01, "plsolr_w shifted xAxis[$idx]")
        }
        val expectedDuties = listOf(0.0, 50.0, 100.0, 100.0, 100.0)
        for (row in 0..1) {
            expectedDuties.forEachIndexed { col, want ->
                assertEquals(want, proposal.kfldimx.zAxis[row][col], 0.2, "plsolr_w shifted row $row col $col")
            }
        }
    }

    @Test
    fun `CWLDIMX above 0 with neither plgru_w nor plsolr_w warns, fits unshifted, and falls back to maps instead of ldimxr_w`() {
        val (kfldrl, kfldimx) = cwldimxFixtureMaps()
        val values = cwldimxLog(relativeRequests = null) // neither plsolr_w nor plgru_w
        val maps = IlimitMaps.resolve(
            listOf(
                def("CWLDIMX") to scalar(1.0),
                def("KFLDIOPU", xUnit = "hPa", yUnit = "rpm") to map2d(arrayOf(900.0, 1000.0), arrayOf(3000.0, 5000.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))),
                def("LDIATA", xUnit = "C") to map1d(arrayOf(20.0, 40.0), arrayOf(3.0, 3.0)), // +3% map term
            )
        )
        // runFileKfldimx at request-ambient (1200 hPa) would give 80%; ldimxr_w = 55% would wrongly imply -25% offset.
        // Because neither plsolr_w nor plgru_w is present under CWLDIMX > 0, computeRowTerms must NOT use ldimxr_w - KFLDIMX
        // and must instead take the +3% term from LDIATA.
        val runImx = map2d(
            x = arrayOf(0.0, 800.0, 1200.0),
            y = arrayOf(3000.0, 5000.0),
            z = arrayOf(arrayOf(0.0, 50.0, 80.0), arrayOf(0.0, 50.0, 80.0)),
        )

        val proposal = BoostControlProposal.propose(
            values = values,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
            ilimitMaps = maps,
            ilimitChannels = IlimitChannels(iLimitRef = List(6) { 55.0 }),
            runFileKfldimxByRow = List(6) { runImx },
            maxFileRequestMbar = 1800.0,
        )

        assertTrue(proposal.proposesKfldimx, "CWLDIMX > 0 without base boost must warn, never block")
        assertEquals(
            listOf("CWLDIMX is 1: the KFLDIMX pressure columns count from base boost, which these logs do not have"),
            proposal.ilimitWarnings,
        )
        // Hand derivation (unshifted over ambient with +3% LDIATA offset):
        // - Anchors [0, 400, 1700, 1800] have desired [0, 0, 97, 97] on both rows; linear interp on [400, 1700]
        //   is 97*(x-400)/1300. At 1400 hPa approx = 74.62% vs 3000 rpm desired 97% -> err 22.38% (largest of all
        //   candidates {600, 800, 1200, 1400, 1600}). Final axis: [0, 400, 1400, 1700, 1800].
        // - Col 2 (1400 hPa): 3000 RPM raw 100% - 3% = 97%; 5000 RPM raw 80% - 3% = 77%.
        //   (If it had wrongly used ldimxr_w - KFLDIMX(1200) = -25%, 3000 RPM would clamp to 100% and 5000 RPM to 100%!)
        val expectedAxis = listOf(0.0, 400.0, 1400.0, 1700.0, 1800.0)
        assertEquals(expectedAxis.size, proposal.kfldimx.xAxis.size)
        expectedAxis.forEachIndexed { idx, want ->
            assertEquals(want, proposal.kfldimx.xAxis[idx], 0.01, "fallback unshifted xAxis[$idx]")
        }
        assertEquals(97.0, proposal.kfldimx.zAxis[0][2], 0.2)
        assertEquals(77.0, proposal.kfldimx.zAxis[1][2], 0.2)
    }

    @Test
    fun `PidAnalysis optimizePidGains uses logged plsolr_w first when detecting rows on the I-limit`() {
        // KFLDIMX gives 55% at plsolr_w = 500 hPa, but 90% at (request - ambient) = 1400 hPa.
        // The pull underboosts while WGDC sits at 55% (right on KFLDIMX(500) = 55%, well below KFLDIMX(1400) = 90%).
        // Using logged plsolr_w = 500 detects that duty sat on the I-limit and withholds I-gain increase;
        // falling back to request - ambient = 1400 would miss the limit and suggest raising I-gain.
        val kfldrl = map2d(
            x = arrayOf(0.0, 50.0, 100.0),
            y = arrayOf(2500.0, 5500.0),
            z = arrayOf(arrayOf(0.0, 50.0, 100.0), arrayOf(0.0, 50.0, 100.0)),
        )
        val kfldimx = map2d(
            x = arrayOf(500.0, 1400.0),
            y = arrayOf(2500.0, 5500.0),
            z = arrayOf(arrayOf(55.0, 90.0), arrayOf(55.0, 90.0)),
        )
        val q1 = map2d(
            x = arrayOf(100.0, 300.0, 500.0),
            y = arrayOf(3000.0, 4000.0, 5000.0),
            z = arrayOf(
                arrayOf(4.0, 4.0, 4.0),
                arrayOf(4.0, 4.0, 4.0),
                arrayOf(4.0, 4.0, 4.0),
            ),
        )
        val n = 20
        val rpms = List(n) { 3000.0 + it * 100.0 }
        val baseValues = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to rpms,
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1000.0 },
            Header.REQUESTED_PRESSURE_HEADER to List(n) { 2400.0 }, // request - ambient = 1400 hPa
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 2150.0 }, // 250 hPa underboost
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 55.0 }, // sitting right on KFLDIMX(500) = 55%
            Header.INTAKE_TEMPERATURE_HEADER to List(n) { 20.0 },
        )

        val withPlsolr = optimizePidGains(
            values = baseValues + (Header.RELATIVE_REQUESTED_PRESSURE_HEADER to List(n) { 500.0 }),
            q0 = null,
            q1 = PidGainMap(q1, 100.0),
            q2 = null,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = EcuPlatform.MED17,
            ilimitMaps = IlimitMaps(cwldimx = 1.0),
        )
        val withoutPlsolr = optimizePidGains(
            values = baseValues,
            q0 = null,
            q1 = PidGainMap(q1, 100.0),
            q2 = null,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = EcuPlatform.MED17,
            ilimitMaps = IlimitMaps(cwldimx = 0.0),
        )

        assertNotNull(withPlsolr)
        assertNotNull(withoutPlsolr)
        assertNull(
            withPlsolr.suggestedKfldrq1,
            "With logged plsolr_w = 500, duty 55% sits on KFLDIMX(500) = 55% so I-gain must not be raised",
        )
        val suggestedWithoutPlsolr = assertNotNull(
            withoutPlsolr.suggestedKfldrq1,
            "Control case without plsolr_w (KFLDIMX(1400) = 90%) must suggest raising I-gain",
        )
        val maxWithoutPlsolr = suggestedWithoutPlsolr.zAxis.flatMap { it.toList() }.max()
        assertTrue(
            maxWithoutPlsolr > 4.0 + 1e-6,
            "Control case without plsolr_w (KFLDIMX(1400) = 90%) must increase I-gain (got $maxWithoutPlsolr)",
        )
    }

    @RequiresPrivateTestData
    @Test
    fun `MED17 stock definition resolves all four I-limit maps and requires KFLDIWL paired with KFLDIOPU`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val defs = XdfParser.parseToList(FileInputStream(xdf)).second
        val tables = BinParser.parseToList(FileInputStream(bin), defs)

        val maps = IlimitMaps.resolve(tables)
        assertNotNull(maps.kfldiopu, "KFLDIOPU must resolve on MED17 stock definition")
        assertNotNull(maps.ldiata, "LDIATA must resolve on MED17 stock definition")
        assertNotNull(maps.kfldiwl, "KFLDIWL must resolve on MED17 stock definition")
        assertNotNull(maps.kfldibs, "KFLDIBS must resolve on MED17 stock definition")
        assertTrue(maps.missingMaps.isEmpty(), "Expected no missing maps on stock MED17 definition")
        assertFalse(maps.kfldiopuSkippedWithoutKfldiwl)

        // Dropping KFLDIWL from the same MED17 definition must refuse to subtract KFLDIOPU alone.
        val withoutIwl = IlimitMaps(
            kfldiopu = maps.kfldiopu,
            ldiata = maps.ldiata,
            kfldiwl = null,
            kfldibs = maps.kfldibs,
            cwldimx = maps.cwldimx,
        )
        assertTrue(
            withoutIwl.kfldiopuSkippedWithoutKfldiwl,
            "Without KFLDIWL, KFLDIOPU alone must be skipped because its sea-level offset is paired with KFLDIWL",
        )

        // On warm full-throttle rows >= 3500 rpm from an installed MED17 log, KFLDIOPU + KFLDIWL stays bounded
        // whereas KFLDIOPU alone would bias the duty by a large constant offset.
        val logFile = PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")
        val parser = Med17LogParser()
        val parsed = parser.parseLogFile(Med17LogParser.LogType.LDRPID, logFile)
        val channels = parser.ilimitChannels
        val rpms = parsed.getValue(data.contract.Med17LogFileContract.Header.RPM_COLUMN_HEADER)
        val throttles = parsed.getValue(data.contract.Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER)
        val baros = parsed.getValue(data.contract.Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER)
        val tans = parsed.getValue(data.contract.Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER)

        var checked = 0
        for (i in rpms.indices) {
            if (throttles[i] < 80.0 || rpms[i] < 3500.0) continue
            val coolant = channels.coolantC.getOrElse(i) { Double.NaN }
            if (!maps.isWarmCoolant(coolant)) continue
            val iopuOnly = maps.lookupKfldiopu(baros[i], rpms[i])
            val paired = iopuOnly + maps.kfldiwlWarmValue
            val terms = IlimitTerms.rowTerms(
                IlimitTerms.RowInput(
                    rpm = rpms[i],
                    relReqInMapUnits = 0.0,
                    baroPhysicalHpa = baros[i],
                    tansC = tans[i],
                    coolantC = coolant,
                    batteryVoltage = channels.batteryVoltage.getOrElse(i) { Double.NaN },
                ),
                maps,
            )
            assertFalse(terms.missingWarmCoolant)
            assertTrue(
                abs(paired) < abs(iopuOnly),
                "Paired KFLDIOPU + KFLDIWL offset must cancel the large sea-level bias of KFLDIOPU alone",
            )
            checked++
        }
        assertTrue(checked > 0, "Expected warm high-RPM WOT rows in the installed MED17 log")
    }
}
