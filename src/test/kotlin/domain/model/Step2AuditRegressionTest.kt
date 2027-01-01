package domain.model

import data.contract.LogHeaderConfig
import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logger.CsvExporter
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logs.LogDetector
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.LogPulls
import data.logs.StoredLog
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.afrlog.AfrLogParser
import data.parser.bin.BinParser
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import data.project.Revision
import data.project.draft.DraftCar
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.AxisRescaler
import domain.math.MonotoneCubicInterpolator
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.me7.MapSensorPreset
import domain.model.me7.MapSensorWizard
import domain.model.simulator.plant.PlantLogLoader
import domain.model.wdkugdn.WdkugdnSetup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import ui.components.tq.StatusKind
import ui.screens.logs.linkedRows
import java.io.ByteArrayInputStream
import java.io.File
import java.time.LocalDate
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression suite for every correctness and safety bug class fixed in the Step 2 full-subsystem audit:
 * A2L alignment & FIX_AXIS, strided BinWriter writes, descending SharedAxisBatch, 5120 MapSensorWizard
 * double-halving guard, WDKUGDN 5120 scale mismatch guard, CsvExporter TimeStamp alignment,
 * PowerPC BE sniffer platform config, AxisRescaler 1-ULP tolerance & MonotoneCubic descending axes,
 * Draft definitionId preservation, European semicolon/comma-decimal logs, and LogDetail flash mismatch.
 */
class Step2AuditRegressionTest {

    private fun axis(
        id: String,
        address: Int,
        indexCount: Int,
        sizeBits: Int = 16,
        rowCount: Int = 1,
        columnCount: Int = indexCount,
        unit: String = "",
        equation: String = "X",
        signed: Boolean = false,
        lsbFirst: Boolean = true,
        majorStrideBits: Int = 0,
        minorStrideBits: Int = 0,
        axisValues: List<Pair<Int, Float>> = emptyList()
    ) = AxisDefinition(
        id = id,
        type = if (signed) 1 else 0,
        address = address,
        indexCount = indexCount,
        sizeBits = sizeBits,
        rowCount = rowCount,
        columnCount = columnCount,
        unit = unit,
        equation = equation,
        varId = "X",
        axisValues = axisValues,
        majorStrideBits = majorStrideBits,
        minorStrideBits = minorStrideBits,
        lsbFirst = lsbFirst
    )

    @Test
    fun `A2lParser applies MOD_COMMON alignment padding and synthesizes FIX_AXIS virtual breakpoints`() {
        val a2l = """
            /begin PROJECT Test ""
              /begin MODULE TestMod ""
                /begin MOD_COMMON ""
                  BYTE_ORDER MSB_FIRST
                  ALIGNMENT_BYTE 1
                  ALIGNMENT_WORD 2
                  ALIGNMENT_LONG 4
                /end MOD_COMMON
                /begin COMPU_METHOD CM_ID "" RAT_FUNC "%.2f" "pct"
                  COEFFS 0 1 0 0 0 1
                /end COMPU_METHOD
                /begin RECORD_LAYOUT RL_ALIGNED_CURVE
                  NO_AXIS_PTS_X 1 UBYTE
                  AXIS_PTS_X 2 UWORD INDEX_INCR DIRECT
                  FNC_VALUES 3 UWORD COLUMN_DIR DIRECT
                /end RECORD_LAYOUT
                /begin RECORD_LAYOUT RL_FIX_CURVE
                  FNC_VALUES 1 UBYTE COLUMN_DIR DIRECT
                /end RECORD_LAYOUT
                /begin CHARACTERISTIC ALIGNED_MAP "Aligned curve"
                  CURVE 0x0010 RL_ALIGNED_CURVE 0 CM_ID 0 100
                  /begin AXIS_DESCR STD_AXIS NO_INPUT_QUANTITY CM_ID 3 0 100
                  /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC FIX_MAP "Fixed axis curve"
                  CURVE 0x0040 RL_FIX_CURVE 0 CM_ID 0 100
                  /begin AXIS_DESCR FIX_AXIS NO_INPUT_QUANTITY CM_ID 4 0 100
                    FIX_AXIS_PAR_DIST 10 5 4
                  /end AXIS_DESCR
                /end CHARACTERISTIC
              /end MODULE
            /end PROJECT
        """.trimIndent()

        val doc = A2lParser.parse(a2l)
        assertEquals(2, doc.modCommon.alignmentWord)
        val defs = doc.toTableDefinitions()
        val aligned = defs.first { it.tableName == "ALIGNED_MAP" }
        // NO_AXIS_PTS_X is 1 byte at 0x0010, padded to 2-byte word alignment -> AXIS_PTS_X at 0x0012 (not 0x0011)
        assertEquals(0x0012, aligned.xAxis!!.address, "UWORD axis after UBYTE count must be 2-byte aligned")
        // 3 UWORDs (6 bytes) -> FNC_VALUES starts at 0x0018
        assertEquals(0x0018, aligned.zAxis.address)

        val fixed = defs.first { it.tableName == "FIX_MAP" }
        assertNotNull(fixed.xAxis, "FIX_AXIS must synthesize a virtual AxisDefinition")
        assertTrue(fixed.xAxis!!.isVirtual, "FIX_AXIS must be marked virtual (majorStrideBits == -32)")
        assertEquals(listOf(10f, 15f, 20f, 25f), fixed.xAxis!!.axisValues.map { it.second })
    }

    @Test
    fun `BinWriter writes strided tables while preserving untouched interleaved padding bytes`(@TempDir dir: File) {
        // 2x2 u16 LE table with minorStrideBits = 32 (2-byte data + 2-byte sentinel padding per cell)
        val bin = File(dir, "strided.bin")
        val original = ByteArray(64) { 0x5A.toByte() }
        for ((idx, v) in listOf(10, 20, 30, 40).withIndex()) {
            val off = 0x10 + idx * 4
            original[off] = (v and 0xFF).toByte()
            original[off + 1] = ((v ushr 8) and 0xFF).toByte()
            original[off + 2] = 0xAA.toByte()
            original[off + 3] = 0xBB.toByte()
        }
        bin.writeBytes(original)

        val def = TableDefinition(
            tableName = "STRIDED_MAP",
            tableDescription = "Strided test",
            xAxis = axis("x", 0, 2, majorStrideBits = -32, axisValues = listOf(0 to 1f, 1 to 2f)),
            yAxis = axis("y", 0, 2, majorStrideBits = -32, axisValues = listOf(0 to 10f, 1 to 20f)),
            // 16-bit element (2 bytes) + 16-bit minorStrideBits skip (2 bytes padding) = 4-byte cell step
            zAxis = axis("z", 0x10, 2, rowCount = 2, columnCount = 2, minorStrideBits = 16)
        )

        val parsedBefore = BinParser.parseToList(ByteArrayInputStream(bin.readBytes()), listOf(def)).single().second
        assertEquals(10.0, parsedBefore.zAxis[0][0], 1e-6)
        assertEquals(40.0, parsedBefore.zAxis[1][1], 1e-6)

        val updated = Map3d(parsedBefore).apply {
            zAxis[0][0] = 100.0
            zAxis[0][1] = 200.0
            zAxis[1][0] = 300.0
            zAxis[1][1] = 400.0
        }
        BinWriter.write(bin, def, updated)

        val afterBytes = bin.readBytes()
        for (idx in 0 until 4) {
            val off = 0x10 + idx * 4
            assertEquals(0xAA.toByte(), afterBytes[off + 2], "Padding byte +2 at cell $idx must remain untouched")
            assertEquals(0xBB.toByte(), afterBytes[off + 3], "Padding byte +3 at cell $idx must remain untouched")
        }
        val parsedAfter = BinParser.parseToList(ByteArrayInputStream(afterBytes), listOf(def)).single().second
        assertEquals(100.0, parsedAfter.zAxis[0][0], 1e-6)
        assertEquals(200.0, parsedAfter.zAxis[0][1], 1e-6)
        assertEquals(300.0, parsedAfter.zAxis[1][0], 1e-6)
        assertEquals(400.0, parsedAfter.zAxis[1][1], 1e-6)
    }

    @Test
    fun `SharedAxisBatch resamples strictly descending shared axes accurately`() {
        val primaryDef = TableDefinition(
            tableName = "PRIMARY",
            tableDescription = "",
            xAxis = axis("x", 0x10, 4),
            yAxis = axis("y", 0x20, 2),
            zAxis = axis("z", 0x30, 4, rowCount = 2, columnCount = 4)
        )
        val siblingDef = TableDefinition(
            tableName = "SIBLING",
            tableDescription = "",
            xAxis = axis("x", 0x10, 4),
            yAxis = axis("y", 0x40, 2),
            zAxis = axis("z", 0x50, 4, rowCount = 2, columnCount = 4)
        )
        val oldDescX = arrayOf(100.0, 75.0, 50.0, 25.0)
        val newDescX = arrayOf(100.0, 80.0, 60.0, 20.0)
        val y = arrayOf(1000.0, 2000.0)
        val siblingMap = Map3d(oldDescX, y, arrayOf(arrayOf(100.0, 75.0, 50.0, 25.0), arrayOf(200.0, 150.0, 100.0, 50.0)))
        val primaryNew = Map3d(newDescX, y, arrayOf(arrayOf(1.0, 2.0, 3.0, 4.0), arrayOf(5.0, 6.0, 7.0, 8.0)))

        val batch = SharedAxisBatch.build(primaryDef to primaryNew, listOf(siblingDef to siblingMap))
        val resampledSibling = batch[1].second
        assertEquals(80.0, resampledSibling.zAxis[0][1], 1e-6)
        assertEquals(60.0, resampledSibling.zAxis[0][2], 1e-6)
        assertEquals(25.0, resampledSibling.zAxis[0][3], 1e-6)
        assertEquals(160.0, resampledSibling.zAxis[1][1], 1e-6)
    }

    @Test
    fun `MapSensorWizard does not double-halve DSLGRAD on 5120-scaled 2x XDF equations`(@TempDir dir: File) {
        val bosch4Bar = MapSensorWizard.PRESETS.first { it.maxPressureBar == 4.0 }
        val stockDef = TableDefinition(
            tableName = "DSLGRAD", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x04, 1, unit = "hPa/V", equation = "0.015625*X")
        )
        val hack5120XdfDef = TableDefinition(
            tableName = "DSLGRAD", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x04, 1, unit = "hPa/V", equation = "0.03125*X")
        )
        val stockOfsDef = TableDefinition(
            tableName = "DSLOFS", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x06, 1, unit = "hPa", equation = "0.0390625*X", signed = true)
        )
        val hack5120OfsDef = TableDefinition(
            tableName = "DSLOFS", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x06, 1, unit = "hPa", equation = "0.078125*X", signed = true)
        )

        val cal = MapSensorWizard.calculate(bosch4Bar.v1, bosch4Bar.p1Hpa, bosch4Bar.v2, bosch4Bar.p2Hpa, hack5120 = true)
        val (gradStock, ofsStock) = MapSensorWizard.writeValuesForDefinitions(cal, stockDef, stockOfsDef)
        val (grad5120, ofs5120) = MapSensorWizard.writeValuesForDefinitions(cal, hack5120XdfDef, hack5120OfsDef)

        assertEquals(cal.ecuDslgradHpaPerV, gradStock, 1e-6)
        assertEquals(cal.realSlopeHpaPerV, grad5120, 1e-6)
        assertEquals(cal.ecuDslofsHpa, ofsStock, 1e-6)
        assertEquals(cal.realOffsetHpa, ofs5120, 1e-6)

        val binStock = File(dir, "stock.bin").apply { writeBytes(ByteArray(16)) }
        val bin5120 = File(dir, "5120.bin").apply { writeBytes(ByteArray(16)) }
        BinWriter.write(binStock, stockDef, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(gradStock))))
        BinWriter.write(bin5120, hack5120XdfDef, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(grad5120))))
        assertTrue(binStock.readBytes().contentEquals(bin5120.readBytes()), "Both XDFs must write identical raw ECU bytes")
    }

    @Test
    fun `WdkugdnSetup detects 5120 pressure scale from XDF equation and refuses mismatched KFURL and KFPRG`() {
        val stockKfurlDef = TableDefinition(
            tableName = "KFURL", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x10, 2, unit = "%/hPa", equation = "0.00000457763671875*X")
        )
        val hackKfurlDef = TableDefinition(
            tableName = "KFURL", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x10, 2, unit = "%/hPa", equation = "0.000002288818359375*X")
        )
        val stockKfprgDef = TableDefinition(
            tableName = "KFPRG", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x20, 2, unit = "hPa", equation = "0.0390625*X")
        )
        val hackKfprgDef = TableDefinition(
            tableName = "KFPRG", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x20, 2, unit = "hPa", equation = "0.078125*X")
        )
        val kumsrlDef = TableDefinition(
            tableName = "KUMSRL", tableDescription = "",
            xAxis = null, yAxis = null,
            zAxis = axis("z", 0x40, 1, unit = "(kg/h)/(1/min)(%)", equation = "X")
        )
        val stockKfurlMap = Map3d(arrayOf(1000.0, 2000.0), arrayOf(0.0), arrayOf(arrayOf(0.106, 0.110)))
        val raw5120KfurlMap = Map3d(arrayOf(1000.0, 2000.0), arrayOf(0.0), arrayOf(arrayOf(0.212, 0.220)))
        val dummyKfprg = Map3d(arrayOf(1000.0, 2000.0), arrayOf(0.0), arrayOf(arrayOf(70.0, 65.0)))
        val kumsrlMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.00018)))

        // 1. Mismatched scales (stock KFURL + 5120 physical KFPRG) must be refused!
        val mismatchSetup = WdkugdnSetup.resolve(
            listOf(stockKfurlDef to stockKfurlMap, hackKfprgDef to dummyKfprg, kumsrlDef to kumsrlMap),
            assignedKfurl = stockKfurlDef to stockKfurlMap,
            assignedKfprg = hackKfprgDef to dummyKfprg
        )
        assertTrue(mismatchSetup.refusals.any { it.contains("5120", ignoreCase = true) }, "Mismatched scales must produce a refusal")

        // 2. Native ECU 5120 (stock XDF + doubled KFURL values ~0.21) halves reference pvdk to 506.5 hPa
        val native5120Setup = WdkugdnSetup.resolve(
            listOf(stockKfurlDef to raw5120KfurlMap, stockKfprgDef to dummyKfprg, kumsrlDef to kumsrlMap),
            assignedKfurl = stockKfurlDef to raw5120KfurlMap,
            assignedKfprg = stockKfprgDef to dummyKfprg
        )
        assertTrue(native5120Setup.refusals.isEmpty())
        assertEquals(506.5, native5120Setup.referencePvdkHpa(hack5120 = true), 1e-6)

        // 3. 5120-physical XDF (halved KFURL slope + doubled KFPRG slope) operates in physical 1013 hPa space
        val phys5120Setup = WdkugdnSetup.resolve(
            listOf(hackKfurlDef to raw5120KfurlMap, hackKfprgDef to dummyKfprg, kumsrlDef to kumsrlMap),
            assignedKfurl = hackKfurlDef to raw5120KfurlMap,
            assignedKfprg = hackKfprgDef to dummyKfprg
        )
        assertTrue(phys5120Setup.refusals.isEmpty())
        assertEquals(1013.0, phys5120Setup.referencePvdkHpa(hack5120 = true), 1e-6)
    }

    @Test
    fun `CsvExporter prepends TimeStamp column for 1-based native logger variables and preserves values`(@TempDir dir: File) {
        val vars = listOf(
            LogVariable(name = "nmot", alias = "RPM", unit = "1/min", index = 1),
            LogVariable(name = "rl_w", alias = "Load", unit = "%", index = 2),
        )
        val session = LogSession(
            variables = vars,
            samples = mutableListOf(
                LogSample(timestamp = 0.250, values = doubleArrayOf(0.250, 3200.0, 145.5))
            )
        )
        val out = File(dir, "native_export.csv")
        CsvExporter.export(session, out)
        val lines = out.readLines().filter { it.isNotBlank() && !it.startsWith(";") }
        assertEquals(listOf("TimeStamp", "nmot", "rl_w"), lines[0].split(",").map { it.trim() })
        val dataCells = lines[3].split(",").map { it.trim().toDouble() }
        assertEquals(0.250, dataCells[0], 1e-3)
        assertEquals(3200.0, dataCells[1], 1e-3)
        assertEquals(145.5, dataCells[2], 1e-3)
    }

    @Test
    fun `EcuPlatform MED9 configures PowerPC Big-Endian and non-empty calibration dataRanges`() {
        assertTrue(EcuPlatform.MED9.isBigEndian, "MED9 MPC5xx PowerPC must be Big-Endian")
        assertFalse(EcuPlatform.ME7.isBigEndian, "ME7 C167 must be Little-Endian")
        assertFalse(EcuPlatform.MED17.isBigEndian, "MED17 TriCore must be Little-Endian")
        assertTrue(EcuPlatform.MED9.dataRanges.isNotEmpty())
    }

    @Test
    fun `AxisRescaler and RescaleAxis have zero false 1-ULP extrapolation and MonotoneCubic handles descending axes`() {
        val x = arrayOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0)
        val y = arrayOf(1000.0, 2000.0, 3000.0)
        val z = Array(3) { r -> Array(7) { c -> (r + 1) * 10.0 + c } }
        val map = Map3d(x, y, z)

        val rescaledX = RescaleAxis.rescaleAxis(x, 70.0)
        assertEquals(70.0, rescaledX.last(), 0.0, "Final breakpoint must be pinned exactly to max")
        val res = AxisRescaler.rescaleMap(map, newXAxis = rescaledX)
        assertEquals(0, res.extrapolatedCount, "Same-range rescale must never flag 1-ULP extrapolation")
        assertTrue(res.droppedEdges.isEmpty())

        // MonotoneCubicInterpolator on strictly descending x must sort and interpolate instead of collapsing
        val descX = doubleArrayOf(100.0, 50.0, 0.0)
        val descY = doubleArrayOf(10.0, 5.0, 0.0)
        val mid = MonotoneCubicInterpolator.interpolate(descX, descY, 75.0)
        assertEquals(7.5, mid, 1e-6, "Descending axis must interpolate cleanly")
    }

    @Test
    fun `DraftRepository persists definitionId and switches active definition when creating or opening draft`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256) { it.toByte() }) }
        val xdfA = File(dir, "defA.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }
        val xdfB = File(dir, "defB.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }
        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.controller.addCustomer("Tuner")
            val car = fixture.controller.createCar(
                customerId = customer.id, name = "S4", family = EcuPlatform.ME7,
                stockBin = bin, definitions = CarDefinitions(xdf = xdfA.absolutePath),
                profileName = null, partNumber = null
            )
            val defAId = car.definitionLibrary.single().id
            val defB = fixture.controller.addDefinition(car.id, CarDefinitions(xdf = xdfB.absolutePath))
            val r1 = fixture.controller.importRevision(car.id, bin, "v2", LocalDate.now(), onTheCar = false, definitionId = defB.id)
            fixture.controller.openCar(car.id)
            val draftCar = DraftCar(car.id, fixture.controller.carDir(car.id))
            val draft = fixture.drafts.create(draftCar, fromParent = r1.number)
            assertEquals(defB.id, draft.definitionId)
            assertEquals(xdfB.absolutePath, fixture.openCar!!.definitions.xdf, "Draft must switch live definition to parent's defB")
            assertNotNull(defAId)
        }
    }

    @Test
    fun `European semicolon comma-decimal logs parse across all log parsers and LogPulls`(@TempDir dir: File) {
        val me7Csv = File(dir, "me7_eu.csv")
        me7Csv.writeText(
            "\uFEFFLogfile created by ME7-Logger v1.20\n" +
                "PartNumber = 8D0907551M\n" +
                "\"TIME\";\"nmot\";\"wdkba\";\"pus_w\";\"pvdks_w\";\"ldtvm\";\"pssol_w\";\"rlsol_w\";\"rl_w\";\"rl\";\"ti_b1\";\"fr_w\"\n" +
                "s;1/min;%;mbar;mbar;%;mbar;%;%;%;ms;-\n" +
                "0,100;3000,5;100,0;1012,5;2150,25;75,5;2200,0;185,5;180,25;180,0;6,25;1,05\n" +
                "0,200;3500,0;100,0;1012,5;2250,50;80,0;2250,0;190,0;188,50;188,0;6,50;1,04\n"
        )
        val me7Facts = LogDetector.inspect(me7Csv)
        assertEquals(LogKind.ME7LOGGER_CSV, me7Facts.kind)
        assertEquals(2, me7Facts.rows)
        val me7Parsed = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPTIMIZER, me7Csv)
        assertEquals(2, me7Parsed[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(3000.5, me7Parsed[Me7LogFileContract.Header.RPM_COLUMN_HEADER]!![0], 1e-6)
        assertEquals(2150.25, me7Parsed[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]!![0], 1e-6)

        val fkkvsSamples = FkkvsAnalyzer.loadMe7Files(listOf(me7Csv), LogHeaderConfig.DEFAULT)
        assertEquals(2, fkkvsSamples.size)
        assertEquals(6.25, fkkvsSamples[0].injectionTimeMs, 1e-6)

        val plantMe7 = PlantLogLoader.loadFiles(listOf(me7Csv), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
        assertEquals(2, plantMe7.size)
        assertEquals(3000.5, plantMe7[0].rpm, 1e-6)

        val ds1Csv = File(dir, "ds1_eu.csv")
        ds1Csv.writeText(
            "DS1 firmware:1.0;WUAZZZ12345678901;MED17_1_62;;Last flash:ots.bin\n" +
                "Time(s);Eng spd(nmot_w) (1/min);Throttle(wdkba) (%);Baro(pu_w) (hPa);Boost(pvdg1_w) (hPa);WGDC(ldtvm_w) (%)\n" +
                "0,10;3200,5;99,8;1010,0;2400,5;65,2\n" +
                "0,20;3600,0;100,0;1010,0;2500,0;68,5\n"
        )
        val ds1Facts = LogDetector.inspect(ds1Csv)
        assertEquals(LogKind.DS1_CSV, ds1Facts.kind)
        assertEquals(2, ds1Facts.rows)
        val ds1Parsed = Med17LogParser().parseLogFile(Med17LogParser.LogType.LDRPID, ds1Csv)
        assertEquals(2, ds1Parsed[Med17LogFileContract.Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(3200.5, ds1Parsed[Med17LogFileContract.Header.RPM_COLUMN_HEADER]!![0], 1e-6)
        val plantDs1 = PlantLogLoader.loadFiles(listOf(ds1Csv), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)
        assertEquals(2, plantDs1.size)
        assertEquals(3200.5, plantDs1[0].rpm, 1e-6)

        val ds1Vars = listOf(
            LogVariable("Time(s)", "Time", "s", 0),
            LogVariable("Eng spd(nmot_w) (1/min)", "RPM", "1/min", 1),
            LogVariable("Throttle(wdkba) (%)", "TPS", "%", 2),
        )
        val ds1Samples = (0..10).map { i ->
            LogSample(i * 0.1, doubleArrayOf(i * 0.1, 2500.0 + i * 350.0, 99.5))
        }
        assertIs<LogPulls.Result.Found>(LogPulls.of(ds1Vars, ds1Samples, minThrottle = 80.0))

        val afrCsv = File(dir, "zeit_eu.csv")
        afrCsv.writeText(
            "Time;Zt-2 AFR;Zt-2 RPM;Zt-2 TPS;Zt-2 Boost\n" +
                "12:00:01,000;11,8;3500,0;100,0;18,5\n" +
                "12:00:01,500;11,6;4000,0;100,0;20,0\n"
        )
        val afrFacts = LogDetector.inspect(afrCsv)
        assertEquals(LogKind.WIDEBAND_CSV, afrFacts.kind)
        assertEquals(2, afrFacts.rows)
        val method = AfrLogParser::class.java.getDeclaredMethod("parseFile", File::class.java).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val afrMap = method.invoke(AfrLogParser, afrCsv) as Map<String, List<Double>>
        assertEquals(2, afrMap[AfrLogFileContract.AFR_HEADER]!!.size)
        assertEquals(11.8, afrMap[AfrLogFileContract.AFR_HEADER]!![0], 1e-6)
    }

    @Test
    fun `LogDetail linkedRows flags mismatched DS1 last-flashed revision as Bad and shows revision definition`() {
        val def0 = DefinitionEntry("def0", "old.xdf", CarDefinitions(xdf = "/tmp/old.xdf"))
        val def1 = DefinitionEntry("def1", "new.xdf", CarDefinitions(xdf = "/tmp/new.xdf"))
        val car = Car(
            id = "c1", customerId = "u1", name = "RS3", family = EcuPlatform.MED17,
            definitions = def1.definitions,
            definitionLibrary = listOf(def0, def1),
            revisions = listOf(
                Revision(0, "Stock", null, "R0.bin", "stock.bin", null, false, "2026-01-01T00:00:00Z", definitionId = "def0"),
                Revision(1, "Stage 2", 0, "R1.bin", "stage2.bin", null, true, "2026-01-02T00:00:00Z", definitionId = "def1"),
            ),
            createdAt = "2026-01-01T00:00:00Z"
        )
        val log = StoredLog(
            carId = "c1", revision = 0, file = File("/tmp/pull.csv"),
            origin = LogOrigin.IMPORTED, originalName = "pull.csv", addedAt = "2026-01-03T00:00:00Z",
            sha256 = "abc",
            facts = LogFacts(kind = LogKind.DS1_CSV, lastFlash = "stage2.bin", rows = 100)
        )
        val rows = linkedRows(car, "Customer", log)
        val revRow = rows.first { it.kicker == "Revision" }
        assertEquals(StatusKind.Bad, revRow.dot, "Filing an R1 flash log under R0 must show coral/Bad dot")
        assertTrue(revRow.verdict!!.text.contains("Rev. 1"), "Verdict must identify mismatched R1")
        val defRow = rows.first { it.kicker == "Definitions" }
        assertEquals("old.xdf", defRow.how, "Definitions row must show R0's definition (old.xdf), not currently active new.xdf")
    }
}
