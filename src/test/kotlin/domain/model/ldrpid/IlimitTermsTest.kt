package domain.model.ldrpid

import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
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
