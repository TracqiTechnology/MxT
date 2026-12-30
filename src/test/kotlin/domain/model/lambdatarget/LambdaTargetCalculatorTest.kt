package domain.model.lambdatarget

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.csv.WithheldCsvMap
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.boostrequest.Ds1Fuel
import domain.model.med17.rows.FlapPosition
import domain.model.med17.rows.ValveLift
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import domain.port.CalibrationState
import ecu.registry.EcuModules
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class LambdaTargetCalculatorTest {

    @TempDir
    lateinit var tmp: File

    private val me7Resolver: LambdaTargetResolver =
        requireNotNull(EcuModules.forPlatform(EcuPlatform.ME7).workflow.lambdaTarget)
    private val med17Resolver: LambdaTargetResolver =
        requireNotNull(EcuModules.forPlatform(EcuPlatform.MED17).workflow.lambdaTarget)

    private fun axis(
        id: String = "z",
        addr: Int = 0x1000,
        sizeBits: Int = 8,
        unit: String = "",
        eq: String = "X*0.0078125",
    ) = AxisDefinition(
        id = id,
        type = 0,
        address = addr,
        indexCount = 1,
        sizeBits = sizeBits,
        rowCount = 1,
        columnCount = 1,
        unit = unit,
        equation = eq,
        varId = "X",
        axisValues = emptyList(),
    )

    private fun tableDef(
        name: String,
        desc: String,
        addr: Int,
        unit: String = "--",
        eq: String = "X*0.0078125",
        sizeBits: Int = 8,
    ) = TableDefinition(
        tableName = name,
        tableDescription = desc,
        xAxis = axis("x", addr + 0x10, 16, "%", "X"),
        yAxis = axis("y", addr + 0x20, 16, "rpm", "X"),
        zAxis = axis("z", addr, sizeBits, unit, eq),
    )

    private fun curveDef(
        name: String,
        desc: String,
        addr: Int,
        unit: String = "Grad C",
        eq: String = "X*0.0234375-273.15",
    ) = TableDefinition(
        tableName = name,
        tableDescription = desc,
        xAxis = axis("x", addr + 0x10, 16, "rpm", "X"),
        yAxis = null,
        zAxis = axis("z", addr, 16, unit, eq),
    )

    private fun map2d(
        x: DoubleArray,
        y: DoubleArray,
        z: Array<DoubleArray>,
    ) = Map3d(
        x.toTypedArray(),
        y.toTypedArray(),
        Array(z.size) { r -> z[r].toTypedArray() },
    )

    private fun curve1d(x: DoubleArray, z: DoubleArray) =
        Map3d(x.toTypedArray(), arrayOf(0.0), arrayOf(z.toTypedArray()))

    @Test
    fun `ME7 public 551M verifies hand-derived LDRXN bytes, falling tail, and AFR alias rejection`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(xdf.exists(), "Missing public XDF: ${xdf.absolutePath}")
        assertTrue(bin.exists(), "Missing public BIN: ${bin.absolutePath}")

        val bytes = bin.readBytes()
        // Hand-derived from BIN at 0x1DCF4 (16-bit LE, eq 0.023438 * X):
        // index 0 (1000 rpm): 0x1255 = 4693 -> 4693 * 0.023438 = 109.994534 %
        // index 3 (1850 rpm): 0x184D = 6221 -> 6221 * 0.023438 = 145.807798 %
        val raw0 = ByteBuffer.wrap(bytes, 0x1DCF4, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        val raw3 = ByteBuffer.wrap(bytes, 0x1DCF4 + 6, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        assertEquals(0x1255, raw0)
        assertEquals(0x184D, raw3)

        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val parsed = BinParser.parseToList(ByteArrayInputStream(bytes), defs)
        val file = me7Resolver.resolve(CalibrationState(tables = parsed), hack5120 = false)

        assertEquals(LambdaTargetMode.ME7_LAMFA, file.mode)
        val lamfa = requireNotNull(file.tables[LambdaTargetKey.Me7Lamfa])
        assertFalse(lamfa.definition.tableDescription.contains("AFR", ignoreCase = true))
        val ldrxn = requireNotNull(file.loadCurve)
        assertEquals(0x1255 * 0.023438, ldrxn.evaluateAt(1000.0), 1e-4)
        assertEquals(0x184D * 0.023438, ldrxn.evaluateAt(1850.0), 1e-4)
        // Falling tail after peak must hold the running maximum.
        val peak = ldrxn.peakLoadPct
        assertTrue(peak > 140.0)
        assertTrue(ldrxn.evaluateAt(6000.0) < peak, "551M LDRXN falls at high rpm")
        assertEquals(peak, ldrxn.runningMaxAt(6000.0), 1e-6)

        // Opening displays actual cells with zero diff.
        val evalOpen = LambdaTargetCalculator.evaluate(file)
        assertTrue(evalOpen.writes.isEmpty())
        assertNotNull(evalOpen.fileFullLoadLambda)
    }

    @Test
    fun `ME7 fractional and percent request axes produce identical ramp weights and keep f=0 cells identical`() {
        val ldrxnPair = curveDef("LDRXN", "Maximum specified load", 0x2000, "%", "X*0.023438") to
            curve1d(doubleArrayOf(1000.0, 2000.0, 3000.0, 5000.0), doubleArrayOf(90.0, 125.0, 160.0, 140.0))

        val rpm = doubleArrayOf(1000.0, 2000.0, 3000.0, 5000.0)
        val z = arrayOf(
            doubleArrayOf(1.00, 1.00, 1.00, 1.00),
            doubleArrayOf(1.00, 0.99, 0.96, 0.92),
            doubleArrayOf(1.00, 0.98, 0.90, 0.85),
            doubleArrayOf(1.00, 0.98, 0.90, 0.84),
        )
        val pctLamfa = tableDef("LAMFA", "Lambda - driver desired", 0x1000) to
            map2d(doubleArrayOf(50.0, 70.0, 80.0, 100.0), rpm, z)
        val fracLamfa = tableDef("LAMFA", "Lambda - driver desired", 0x1000) to
            map2d(doubleArrayOf(0.50, 0.70, 0.80, 1.00), rpm, z)

        val pctFile = me7Resolver.resolve(CalibrationState(tables = listOf(pctLamfa, ldrxnPair)), false)
        val fracFile = me7Resolver.resolve(CalibrationState(tables = listOf(fracLamfa, ldrxnPair)), false)

        assertFalse(pctFile.tables.values.single().fractionalRequestAxis)
        assertTrue(fracFile.tables.values.single().fractionalRequestAxis)

        val pctProp = LambdaTargetCalculator.evaluate(pctFile, explicitTargets = mapOf(null to 0.80))
            .tables.getValue(LambdaTargetKey.Me7Lamfa).proposed
        val fracProp = LambdaTargetCalculator.evaluate(fracFile, explicitTargets = mapOf(null to 0.80))
            .tables.getValue(LambdaTargetKey.Me7Lamfa).proposed

        for (r in rpm.indices) {
            for (c in 0 until 4) {
                assertEquals(pctProp.zAxis[r][c], fracProp.zAxis[r][c], 1e-9, "mismatch at [$r,$c]")
            }
        }
        // Row 0 (1000 rpm, load 90 <= 100): f = 0 everywhere -> unchanged.
        assertArrayEquals(z[0], pctProp.zAxis[0].toDoubleArray(), 1e-9)
        // Row 1 (2000 rpm, load 125 -> loadWeight = 0.5):
        // col 1 (70%): f = 0 -> edge = 0.99 (preserved byte-identical)
        // col 2 (80%): reqWeight = 0.5, f = 0.25 -> 0.99 + 0.25 * (0.80 - 0.99) = 0.9425
        // col 3 (100%): reqWeight = 1.0, f = 0.50 -> 0.99 + 0.50 * (0.80 - 0.99) = 0.895
        assertEquals(0.99, pctProp.zAxis[1][1], 1e-9)
        assertEquals(0.99 + 0.25 * (0.80 - 0.99), pctProp.zAxis[1][2], 1e-9)
        assertEquals(0.99 + 0.50 * (0.80 - 0.99), pctProp.zAxis[1][3], 1e-9)
        // Row 3 (5000 rpm, falling tail 140 held at peak 160 -> loadWeight = 1.0):
        // col 3 (100%): f = 1.0 -> 0.80
        assertEquals(0.80, pctProp.zAxis[3][3], 1e-9)
    }

    @Test
    fun `ME7 rejects pressure-only LDRXN fallback and allows manual cell editing`() {
        val psiLdrxn = curveDef("LDRXN_1_A", "Maximum specified load (PSI)", 0x2000, "psi", "X*0.004318-13.55") to
            curve1d(doubleArrayOf(1000.0, 3000.0), doubleArrayOf(10.0, 18.0))
        val lamfa = tableDef("LAMFA", "Lambda - driver desired", 0x1000) to
            map2d(doubleArrayOf(60.0, 100.0), doubleArrayOf(2000.0, 4000.0), arrayOf(doubleArrayOf(1.0, 0.90), doubleArrayOf(1.0, 0.85)))

        val file = me7Resolver.resolve(CalibrationState(tables = listOf(lamfa, psiLdrxn)), false)
        assertNull(file.loadCurve)
        assertNotNull(file.loadCurveIssue)

        val eval = LambdaTargetCalculator.evaluate(
            file = file,
            handEdits = mapOf(LambdaTargetKey.Me7Lamfa to mapOf((1 to 1) to 0.80)),
        )
        assertNotNull(eval.targetUnavailableReason)
        assertNull(eval.fileFullLoadLambda)
        assertEquals(1, eval.writes.size)
        assertEquals(0.80, eval.writes.single().second.zAxis[1][1], 1e-9)
    }

    @Test
    fun `MED17 unity-row rule preserves mixed all-unity rows, follows on all-unity table even after writing 1, and A-write-B matches direct B`() {
        val load = doubleArrayOf(60.0, 100.0, 125.0, 150.0, 200.0)
        val rpm = doubleArrayOf(1000.0, 2000.0, 4000.0)
        // Mixed table: row 0 is all 1.0 (untouched), rows 1-2 have enriched cells (eligible) and low-load slightly off 1 (0.99).
        val mixedZ = arrayOf(
            doubleArrayOf(1.00, 1.00, 1.00, 1.00, 1.00),
            doubleArrayOf(0.99, 0.99, 0.92, 0.86, 0.84),
            doubleArrayOf(1.00, 0.98, 0.90, 0.84, 0.82),
        )
        val mixedDef = tableDef("Lambda tgt", "KFLBTS rl_w(%) vs nmot_w(1/min) = --", 0x3000)
        val mixedFile = med17Resolver
            .resolve(CalibrationState(tables = listOf(mixedDef to map2d(load, rpm, mixedZ)), hasMed17Switches = false), false)

        // Direct B = 0.78
        val directB = LambdaTargetCalculator.evaluate(mixedFile, explicitTargets = mapOf(null to 0.78))
            .tables.values.single().proposed
        // Row 0 stays all 1.0; row 1 low-load 0.99 stays 0.99; row 1 load 125 (f=0.5) = 0.99 + 0.5*(0.78 - 0.99) = 0.885.
        assertArrayEquals(doubleArrayOf(1.0, 1.0, 1.0, 1.0, 1.0), directB.zAxis[0].toDoubleArray(), 1e-9)
        assertEquals(0.99, directB.zAxis[1][0], 1e-9)
        assertEquals(0.99, directB.zAxis[1][1], 1e-9)
        assertEquals(0.99 + 0.5 * (0.78 - 0.99), directB.zAxis[1][2], 1e-9)
        assertEquals(0.78, directB.zAxis[1][3], 1e-9)
        assertEquals(0.78, directB.zAxis[1][4], 1e-9)

        // A = 0.82 -> write -> B = 0.78 must match direct B exactly!
        val afterA = LambdaTargetCalculator.evaluate(mixedFile, explicitTargets = mapOf(null to 0.82))
            .tables.values.single().proposed
        val fileAfterA = med17Resolver
            .resolve(CalibrationState(tables = listOf(mixedDef to afterA), hasMed17Switches = false), false)
        val aThenB = LambdaTargetCalculator.evaluate(fileAfterA, explicitTargets = mapOf(null to 0.78))
            .tables.values.single().proposed
        for (r in rpm.indices) {
            assertArrayEquals(directB.zAxis[r].toDoubleArray(), aThenB.zAxis[r].toDoubleArray(), 1e-9)
        }

        // All-unity table: all rows follow even after writing 1.0!
        val unityZ = Array(3) { DoubleArray(5) { 1.0 } }
        val unityFile = med17Resolver
            .resolve(CalibrationState(tables = listOf(mixedDef to map2d(load, rpm, unityZ)), hasMed17Switches = false), false)
        val afterWriteOne = LambdaTargetCalculator.evaluate(unityFile, explicitTargets = mapOf(null to 1.0))
            .tables.values.single().proposed
        val unityAfterOne = med17Resolver
            .resolve(CalibrationState(tables = listOf(mixedDef to afterWriteOne), hasMed17Switches = false), false)
        val unityTo78 = LambdaTargetCalculator.evaluate(unityAfterOne, explicitTargets = mapOf(null to 0.78))
            .tables.values.single().proposed
        for (r in rpm.indices) {
            assertEquals(0.78, unityTo78.zAxis[r][3], 1e-9, "All-unity row $r should follow target")
        }
    }

    @Test
    fun `MED17 DS1 propagation covers 1, 2, 10, 20 maps, sparse slots, and scoped hand edits`() {
        val load = doubleArrayOf(80.0, 100.0, 150.0)
        val rpm = doubleArrayOf(2000.0, 4000.0)
        val tables = mutableListOf<Pair<TableDefinition, Map3d>>()
        for (sw in 0 until 10) {
            for (fuel in Ds1Fuel.entries) {
                val baseVal = if (fuel == Ds1Fuel.GASOLINE) 0.82 else 0.79
                val addr = 0x10000 + sw * 0x400 + fuel.ordinal * 0x200
                tables += tableDef(
                    name = "Lambda tgt for comp prot ${fuel.label} $sw",
                    desc = "KFLBTS ${fuel.label} $sw rl_w(%) vs nmot_w(1/min) = --",
                    addr = addr,
                ) to map2d(load, rpm, arrayOf(doubleArrayOf(1.0, 1.0, baseVal), doubleArrayOf(1.0, 1.0, baseVal)))
            }
        }
        val state = CalibrationState(
            tables = tables,
            platformPair = PlatformPair(CalibrationPlatform.MED17_DS1, CalibrationPlatform.MED17_DS1),
            hasMed17Switches = true,
        )
        val file = med17Resolver.resolve(state, false)
        assertEquals(LambdaTargetMode.MED17_DS1, file.mode)
        assertEquals(20, file.tables.size)

        // 1 fuel × 1 switch = 1 write
        val one = LambdaTargetCalculator.evaluate(
            file, selectedFuel = Ds1Fuel.GASOLINE, selectedSwitch = 2, allSwitches = false,
            explicitTargets = mapOf(Ds1Fuel.GASOLINE to 0.77),
        )
        assertEquals(1, one.writes.size)
        assertEquals(listOf(LambdaTargetKey.Med17Switch(Ds1Fuel.GASOLINE, 2)), one.changedTableKeys)

        // 2 fuels × 1 switch = 2 writes
        val two = LambdaTargetCalculator.evaluate(
            file, selectedFuel = Ds1Fuel.GASOLINE, selectedSwitch = 2, allSwitches = false,
            explicitTargets = mapOf(Ds1Fuel.GASOLINE to 0.77, Ds1Fuel.ETHANOL to 0.75),
        )
        assertEquals(2, two.writes.size)

        // 1 fuel × all 10 = 10 writes (untouched Ethanol stays unwritten)
        val ten = LambdaTargetCalculator.evaluate(
            file, selectedFuel = Ds1Fuel.GASOLINE, selectedSwitch = 2, allSwitches = true,
            explicitTargets = mapOf(Ds1Fuel.GASOLINE to 0.77),
        )
        assertEquals(10, ten.writes.size)
        assertTrue(ten.changedTableKeys.all { (it as LambdaTargetKey.Med17Switch).fuel == Ds1Fuel.GASOLINE })

        // 2 fuels × all 10 = 20 writes
        val twenty = LambdaTargetCalculator.evaluate(
            file, selectedFuel = Ds1Fuel.GASOLINE, selectedSwitch = 2, allSwitches = true,
            explicitTargets = mapOf(Ds1Fuel.GASOLINE to 0.77, Ds1Fuel.ETHANOL to 0.75),
        )
        assertEquals(20, twenty.writes.size)

        // Hand edit on switch 3 does NOT write when selectedSwitch = 2 and allSwitches = false.
        val scopedEdit = LambdaTargetCalculator.evaluate(
            file, selectedFuel = Ds1Fuel.GASOLINE, selectedSwitch = 2, allSwitches = false,
            handEdits = mapOf(LambdaTargetKey.Med17Switch(Ds1Fuel.GASOLINE, 3) to mapOf((1 to 2) to 0.74)),
        )
        assertTrue(scopedEdit.writes.isEmpty())

        // Sparse slots (drop switch 5 Ethanol): warns & counts missing, remaining 19 writable.
        val sparse = med17Resolver
            .resolve(state.copy(tables = tables.filterNot { it.first.tableName.endsWith("Ethanol 5") }), false)
        assertEquals(19, sparse.tables.size)
        assertEquals(1, sparse.missingCount)
        assertTrue(sparse.warnings.isNotEmpty())
    }

    @Test
    fun `MED17 stock 4-state, KLTAIKRBTS threshold rules, and rich-limit floor advisory`() {
        val load = doubleArrayOf(80.0, 100.0, 150.0)
        val rpm = doubleArrayOf(2000.0, 4000.0)
        val z = arrayOf(doubleArrayOf(1.0, 1.0, 0.82), doubleArrayOf(1.0, 1.0, 0.82))
        val stockMaps = listOf(
            tableDef("LAMBTS KFLBTS", "KFLBTS rl_w(%) vs nmot_w(1/min)", 0x4000) to map2d(load, rpm, z),
            tableDef("LAMBTS KFLBTSLBKO", "KFLBTSLBKO rl_w(%) vs nmot_w(1/min)", 0x4200) to map2d(load, rpm, z),
            tableDef("LAMBTS KFLBTSSP", "KFLBTSSP rl_w(%) vs nmot_w(1/min)", 0x4400) to map2d(load, rpm, z),
            tableDef("LAMBTS KFLBTSLBSP", "KFLBTSLBSP rl_w(%) vs nmot_w(1/min)", 0x4600) to map2d(load, rpm, z),
        )
        // Mixed threshold curve: one point <= 300, one point 870 > 300 -> visible!
        val thrPair = curveDef("KLTAIKRBTS", "KLTAIKRBTS nmot(1/min) vs - = Grad C", 0x5000) to
            curve1d(doubleArrayOf(1000.0, 4000.0), doubleArrayOf(280.0, 870.0))
        // Rich limits: CoEng_ratLamHomMin_Crv at hottest coolant = 0.75, KFLBTSBG = 0.77 at high load
        val homMinPair = curveDef("CoEng_ratLamHomMin_Crv", "CoEng_ratLamHomMin_Crv tmot(Grad C) vs - = --", 0x5200, "--", "X*0.000244140625") to
            curve1d(doubleArrayOf(20.0, 90.0), doubleArrayOf(0.70, 0.75))
        val btsBgPair = tableDef("KFLBTSBG", "KFLBTSBG rl_w(%) vs nmot_w(1/min)", 0x5400) to
            map2d(load, rpm, arrayOf(doubleArrayOf(0.72, 0.72, 0.77), doubleArrayOf(0.72, 0.72, 0.77)))

        val state = CalibrationState(
            tables = stockMaps + thrPair + homMinPair + btsBgPair,
            platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK),
            hasMed17Switches = false,
        )
        val file = med17Resolver.resolve(state, false)
        assertEquals(LambdaTargetMode.MED17_STOCK, file.mode)
        assertEquals(4, file.tables.size)
        assertNotNull(file.threshold)
        assertEquals(5, file.ownedDefinitions.size) // 4 tables + threshold (never rich limits!)

        // Opening alone does nothing.
        val openEval = LambdaTargetCalculator.evaluate(file)
        assertTrue(openEval.writes.isEmpty())
        assertTrue(openEval.threshold!!.visible)
        assertFalse(openEval.threshold!!.includedInWrite)
        assertNull(openEval.richLimitAdvisory)

        // Target change writes 4+1 = 5 maps (4 stock states + KLTAIKRBTS = 300.0).
        val targetEval = LambdaTargetCalculator.evaluate(file, explicitTargets = mapOf(null to 0.78))
        assertEquals(5, targetEval.writes.size)
        assertTrue(targetEval.threshold!!.includedInWrite)
        assertEquals(CalibrationDefaults.MED17_LAMBDA_EXHAUST_C, targetEval.threshold!!.proposedValueC, 1e-9)

        // Threshold alone when explicitly typed = 1 map.
        val thrOnly = LambdaTargetCalculator.evaluate(file, explicitThresholdC = 250.0)
        assertEquals(1, thrOnly.writes.size)
        assertEquals("KLTAIKRBTS", thrOnly.writes.single().first.tableName)

        // Low/equal threshold (<= 300) is hidden and never written.
        val lowThr = curveDef("KLTAIKRBTS", "KLTAIKRBTS nmot(1/min) vs - = Grad C", 0x5000) to
            curve1d(doubleArrayOf(1000.0, 4000.0), doubleArrayOf(300.0, 300.0))
        val lowFile = med17Resolver
            .resolve(state.copy(tables = stockMaps + lowThr), false)
        assertFalse(LambdaTargetCalculator.evaluate(lowFile, explicitTargets = mapOf(null to 0.78)).threshold!!.visible)
        assertEquals(4, LambdaTargetCalculator.evaluate(lowFile, explicitTargets = mapOf(null to 0.78)).writes.size)

        // Rich limit equality (0.77) is silent; one count below (0.769) reports higher floor (0.77);
        // below both (0.74) still reports higher floor (0.77) and write remains available (never writes limits).
        val atEq = LambdaTargetCalculator.evaluate(file, explicitTargets = mapOf(null to 0.77))
        assertNull(atEq.richLimitAdvisory)
        val oneBelow = LambdaTargetCalculator.evaluate(file, explicitTargets = mapOf(null to 0.769))
        assertNotNull(oneBelow.richLimitAdvisory)
        assertEquals(0.77, oneBelow.richLimitAdvisory!!.highestFloorLambda, 1e-9)
        assertTrue(oneBelow.richLimitAdvisory!!.fromKflbtsbg)
        assertFalse(oneBelow.richLimitAdvisory!!.fromHomMinCurve)
        val belowBoth = LambdaTargetCalculator.evaluate(file, explicitTargets = mapOf(null to 0.74))
        assertEquals(0.77, belowBoth.richLimitAdvisory!!.highestFloorLambda, 1e-9)
        assertTrue(belowBoth.richLimitAdvisory!!.fromHomMinCurve)
        assertTrue(belowBoth.richLimitAdvisory!!.fromKflbtsbg)
        assertEquals(5, belowBoth.writes.size)
        assertFalse(belowBoth.writes.any { it.first.tableName in setOf("CoEng_ratLamHomMin_Crv", "KFLBTSBG") })
    }

    @Test
    fun `stock definition stays native even with library switches and withheld definitions are warned`() {
        val load = doubleArrayOf(80.0, 100.0, 150.0)
        val rpm = doubleArrayOf(2000.0, 4000.0)
        val z = arrayOf(doubleArrayOf(1.0, 1.0, 0.82), doubleArrayOf(1.0, 1.0, 0.82))
        val stockTable = tableDef("LAMBTS KFLBTS", "KFLBTS rl_w(%) vs nmot_w(1/min)", 0x4000) to map2d(load, rpm, z)
        val librarySwitch = tableDef("Lambda tgt Gasoline 0", "KFLBTS Gasoline 0 rl_w(%) vs nmot_w(1/min)", 0x9000) to map2d(load, rpm, z)

        // Stock definition + DS1 BIN (library switch present in tables): must stay MED17_STOCK!
        val stockDefState = CalibrationState(
            tables = listOf(stockTable, librarySwitch),
            platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.MED17_DS1),
            hasMed17Switches = false,
            withheldDefinitions = listOf(WithheldCsvMap("KFLBTSLBKO", "unsupported axis type")),
        )
        val resolved = med17Resolver.resolve(stockDefState, false)
        assertEquals(LambdaTargetMode.MED17_STOCK, resolved.mode)
        assertEquals(1, resolved.tables.size)
        assertTrue(resolved.warnings.any { it.contains("KFLBTSLBKO") && it.contains("unsupported axis type") })
    }

    @Test
    fun `ME7 LAMFA cell below 0_25 stays resolved while AFR views remain excluded`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val (_, defs) = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes()))
        val bytes = bin.readBytes()
        // Mutate LAMFA [14, 5] at 0x1C3E7 to raw byte 25 (25 * 0.007813 = 0.195325 < 0.25).
        bytes[0x1C3E7] = 25.toByte()
        val parsed = BinParser.parseToList(ByteArrayInputStream(bytes), defs)

        val resolved = me7Resolver.resolve(CalibrationState(tables = parsed), hack5120 = false)
        assertTrue(resolved.hasAnyWritable, "LAMFA must remain resolved when a cell is below 0.25")
        val lamfa = requireNotNull(resolved.tables[LambdaTargetKey.Me7Lamfa])
        assertFalse(lamfa.definition.tableDescription.contains("AFR", ignoreCase = true))
        assertEquals(25 * 0.007813, lamfa.map.zAxis[14][5], 1e-5)

        // AFR-only LAMFA definition is still rejected.
        val afrOnly = parsed.filter { (d, _) ->
            d.tableName.equals("LAMFA", ignoreCase = true) && d.tableDescription.contains("AFR", ignoreCase = true)
        }
        assertTrue(afrOnly.isNotEmpty())
        val afrResolved = me7Resolver.resolve(CalibrationState(tables = afrOnly), hack5120 = false)
        assertFalse(afrResolved.hasAnyWritable, "AFR-only LAMFA view must be rejected")
        assertTrue(afrResolved.warnings.any { it.contains("AFR", ignoreCase = true) })
    }

    @Test
    fun `MED17 stock and DS1 tables stay resolved after typing cells below 0_25 or above 5_0 while AFR views are excluded`() {
        val load = doubleArrayOf(80.0, 100.0, 150.0)
        val rpm = doubleArrayOf(2000.0, 4000.0)
        val extremeZ = arrayOf(doubleArrayOf(1.0, 0.20, 6.0), doubleArrayOf(1.0, 1.0, 0.80))

        // Stock layout with extreme storable cells
        val stockPair = tableDef("LAMBTS KFLBTS", "KFLBTS rl_w(%) vs nmot_w(1/min)", 0x4000) to map2d(load, rpm, extremeZ)
        val stockAfr = tableDef("LAMBTS KFLBTS AFR", "KFLBTS AFR rl_w(%) vs nmot_w(1/min)", 0x4100, unit = "AFR", eq = "X*0.0078125*14.7") to
            map2d(load, rpm, arrayOf(doubleArrayOf(14.7, 14.7, 12.0), doubleArrayOf(14.7, 14.7, 12.0)))
        val stockFile = med17Resolver.resolve(
            CalibrationState(
                tables = listOf(stockPair, stockAfr),
                platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK),
                hasMed17Switches = false,
            ),
            false,
        )
        assertEquals(LambdaTargetMode.MED17_STOCK, stockFile.mode)
        assertEquals(1, stockFile.tables.size, "Stock lambda table must remain resolved with extreme cell values")
        assertEquals(0.20, stockFile.tables.values.single().map.zAxis[0][1], 1e-9)

        // DS1 layout with extreme storable cells
        val ds1Pair = tableDef("Lambda tgt Gasoline 0", "KFLBTS Gasoline 0 rl_w(%) vs nmot_w(1/min)", 0x9000) to map2d(load, rpm, extremeZ)
        val ds1Afr = tableDef("Lambda tgt Gasoline 0 AFR", "KFLBTS Gasoline 0 AFR", 0x9100, unit = "AFR", eq = "X*0.0078125*14.7") to
            map2d(load, rpm, arrayOf(doubleArrayOf(14.7, 14.7, 12.0), doubleArrayOf(14.7, 14.7, 12.0)))
        val ds1File = med17Resolver.resolve(
            CalibrationState(
                tables = listOf(ds1Pair, ds1Afr),
                platformPair = PlatformPair(CalibrationPlatform.MED17_DS1, CalibrationPlatform.MED17_DS1),
                hasMed17Switches = true,
            ),
            false,
        )
        assertEquals(LambdaTargetMode.MED17_DS1, ds1File.mode)
        assertTrue(LambdaTargetKey.Med17Switch(Ds1Fuel.GASOLINE, 0) in ds1File.tables)
        assertEquals(6.0, ds1File.tables.getValue(LambdaTargetKey.Med17Switch(Ds1Fuel.GASOLINE, 0)).map.zAxis[0][2], 1e-9)
    }

    @Test
    fun `MED17 threshold withholds Fahrenheit units and accepts verified Celsius units`() {
        val load = doubleArrayOf(80.0, 100.0, 150.0)
        val rpm = doubleArrayOf(2000.0, 4000.0)
        val stockPair = tableDef("LAMBTS KFLBTS", "KFLBTS rl_w(%) vs nmot_w(1/min)", 0x4000) to
            map2d(load, rpm, arrayOf(doubleArrayOf(1.0, 1.0, 0.82), doubleArrayOf(1.0, 1.0, 0.82)))
        val baseState = CalibrationState(
            platformPair = PlatformPair(CalibrationPlatform.STOCK, CalibrationPlatform.STOCK),
            hasMed17Switches = false,
        )

        for (badUnit in listOf("degF", "Grad F", "°F", "F", "K", "")) {
            val badThr = curveDef("KLTAIKRBTS", "KLTAIKRBTS", 0x5000, unit = badUnit) to
                curve1d(doubleArrayOf(1000.0, 4000.0), doubleArrayOf(900.0, 900.0))
            val file = med17Resolver.resolve(baseState.copy(tables = listOf(stockPair, badThr)), false)
            assertNull(file.threshold, "Unit '$badUnit' must not be treated as Celsius")
            assertEquals(1, file.tables.size, "Withholding unsupported threshold keeps lambda tables writable")
            assertTrue(file.warnings.any { it.contains("not Celsius") }, "Missing warning for '$badUnit': ${file.warnings}")
        }

        for (goodUnit in listOf("Grad C", "deg C", "°C", "C")) {
            val goodThr = curveDef("KLTAIKRBTS", "KLTAIKRBTS", 0x5000, unit = goodUnit) to
                curve1d(doubleArrayOf(1000.0, 4000.0), doubleArrayOf(900.0, 900.0))
            val file = med17Resolver.resolve(baseState.copy(tables = listOf(stockPair, goodThr)), false)
            assertNotNull(file.threshold, "Unit '$goodUnit' must be accepted as Celsius")
        }
    }

    @Test
    fun `MED17 full-throttle wideband log dots preserve throttle alignment and filter by switch and fuel`() {
        val csv = File(tmp, "ds1_wot.csv").apply {
            val header = listOf(
                "DS1 firmware: 1.0,WUAZZZFFXJ1900001,MED17_1_62,0,Last flash:stock.bin",
                "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba_w) (%),Lambda(lamsoni_w) (-),Map Switch(ds1_map_switch) (-),Fuel Blend(ds1_fuel_blend) (%)",
            )
            val rows = mutableListOf<String>()
            // 10 qualifying WOT rows on Sw 0 Gasoline (blend 0%)
            repeat(10) { i ->
                rows += "${"%.2f".format(java.util.Locale.ROOT, i * 0.1)},${3000 + i * 250},95.0,0.80,0,0.0"
            }
            // 10 qualifying WOT rows on Sw 1 Ethanol (blend 100%)
            repeat(10) { i ->
                rows += "${"%.2f".format(java.util.Locale.ROOT, 2.0 + i * 0.1)},${3100 + i * 250},98.0,0.78,1,100.0"
            }
            // 5 part-throttle rows (wdkba_w < 80%) that must be excluded
            repeat(5) { i ->
                rows += "${"%.2f".format(java.util.Locale.ROOT, 5.0 + i * 0.1)},${2200 + i * 100},30.0,1.00,0,0.0"
            }
            writeText((header + rows).joinToString("\n") + "\n")
        }

        val dots = LambdaTargetLogs.readFullThrottleDots(
            platform = EcuPlatform.MED17,
            files = listOf(csv),
            me7Headers = emptyMap(),
            med17Headers = mapOf(
                data.contract.Med17LogFileContract.Header.RPM_COLUMN_HEADER to "nmot_w",
                data.contract.Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to "wdkba_w",
                data.contract.Med17LogFileContract.Header.WIDE_BAND_O2_HEADER to "lamsoni_w",
                data.contract.Med17LogFileContract.Header.MAP_SWITCH_HEADER to "ds1_map_switch",
                data.contract.Med17LogFileContract.Header.FUEL_BLEND_HEADER to "ds1_fuel_blend",
            ),
        )
        assertEquals(20, dots.size, "All 20 WOT rows must survive throttle alignment")
        val gasSw0 = LambdaTargetLogs.dotsForSelection(dots, LambdaTargetMode.MED17_DS1, Ds1Fuel.GASOLINE, 0)
        val ethSw1 = LambdaTargetLogs.dotsForSelection(dots, LambdaTargetMode.MED17_DS1, Ds1Fuel.ETHANOL, 1)
        val ethSw0 = LambdaTargetLogs.dotsForSelection(dots, LambdaTargetMode.MED17_DS1, Ds1Fuel.ETHANOL, 0)
        assertEquals(10, gasSw0.size)
        assertEquals(10, ethSw1.size)
        assertEquals(0, ethSw0.size)
        assertTrue(gasSw0.all { abs(it.second - 0.80) < 1e-6 })
        assertTrue(ethSw1.all { abs(it.second - 0.78) < 1e-6 })
    }
    @Test
    fun `Lambda Target dots split pure fuel endpoints without a blend curve`() {
        val csv = File(tmp, "fuel.csv").apply {
            writeText(
                "Time(s),Speed(nmot_w),Throttle(wdkba),Lambda(lamsoni_w),Switch(mapswitch),Ethanol(ethanolpercent)\n" +
                    "0.0,3000,95,0.80,0,0\n" +
                    "0.1,3500,95,0.78,0,100\n" +
                    "0.2,4000,95,0.83,0,40\n" +
                    "0.3,4500,30,1.00,0,40\n",
            )
        }
        val dots = LambdaTargetLogs.readFullThrottleDots(EcuPlatform.MED17, listOf(csv), emptyMap(), emptyMap())
        fun shown(fuel: Ds1Fuel) = LambdaTargetLogs.dotsForSelection(dots, LambdaTargetMode.MED17_DS1, fuel, 0)
        assertEquals(listOf(3000.0 to 0.80, 4000.0 to 0.83), shown(Ds1Fuel.GASOLINE))
        assertEquals(listOf(3500.0 to 0.78, 4000.0 to 0.83), shown(Ds1Fuel.ETHANOL))
    }
}
