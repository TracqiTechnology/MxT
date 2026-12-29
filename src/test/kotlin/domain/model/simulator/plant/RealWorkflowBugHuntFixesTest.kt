package domain.model.simulator.plant

import agent.MxTAgentEngine
import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.CarDefinitions
import data.project.MapAssignment
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.mlhfm.MlhfmCurve
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.align.AlignedLogs
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.optimizer.MapDelta
import domain.model.pfi.PfiShareCalculator
import domain.model.platform.CalibrationPlatform
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.simulator.Me7Simulator
import domain.port.CalibrationMapSlot
import ecu.api.MapWriteTargetPolicy
import ecu.registry.EcuModules
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.w3c.dom.Element
import support.OpenLoopPair
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Red-before-green TDD regression tests and end-to-end directional workflow verification
 * covering real ME7 and MED17 calibration workflows through `BinWriter`, `MxTAgentEngine`,
 * and `ClosedLoopEngineSimulator`.
 */
class RealWorkflowBugHuntFixesTest {

    private fun parseXdf(file: File): List<TableDefinition> =
        FileInputStream(file).use { XdfParser.parseToList(it).second }

    private fun parseBin(bin: File, defs: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(bin).use { BinParser.parseToList(it, defs) }

    private fun scaleMap(m: Map3d, factor: Double, add: Double = 0.0): Map3d = Map3d(
        xAxis = m.xAxis.copyOf(),
        yAxis = m.yAxis.copyOf(),
        zAxis = Array(m.zAxis.size) { r -> Array(m.zAxis[r].size) { c -> m.zAxis[r][c] * factor + add } }
    )

    private fun buildSharedAxisBatch(
        primaryDef: TableDefinition,
        primaryMap: Map3d,
        currentPrimary: Map3d,
        allDefs: List<TableDefinition>,
        allMaps: List<Pair<TableDefinition, Map3d>>
    ): List<Pair<TableDefinition, Map3d>> {
        val impacts = SharedAxisQuery.affectedTables(allDefs, primaryDef, primaryMap, currentPrimary)
        return SharedAxisBatch.build(primaryDef to primaryMap, SharedAxisWritePlanner.siblingPairs(impacts, allMaps))
    }

    private fun syntheticDynoPlant(): DynoPlantModel = DynoPlantModel(
        rpmGrid = doubleArrayOf(2000.0, 4000.0, 6000.0, 7500.0),
        torqueNmPerLoadPct = doubleArrayOf(2.5, 2.6, 2.5, 2.3),
        effectiveInertiaNmPerRpmSec = 0.55,
        dragBaseNm = 35.0,
        dragQuadCoeff = 1.2,
        calibratedGear = 3,
        calibratedFromLoggedPulls = true,
        calibratedFromLoggedTorque = false,
        platform = EcuPlatform.MED17
    )

    // ── Bug 1: DynoPlantModel.ignitionEfficiency & predictTorqueNm across full WOT retard range ──

    @Test
    fun `Bug 1 - ignitionEfficiency and predictTorqueNm distinguish timing changes past 21 deg retard and wide bounds`() {
        val optMbt = 40.0
        assertEquals(1.0, DynoPlantModel.ignitionEfficiency(actualDeg = optMbt, optimalDeg = optMbt), 1e-9)
        val eta12 = DynoPlantModel.ignitionEfficiency(actualDeg = 12.0, optimalDeg = optMbt) // delta = 28 deg
        val eta07 = DynoPlantModel.ignitionEfficiency(actualDeg = 7.0, optimalDeg = optMbt)  // delta = 33 deg
        val eta15 = DynoPlantModel.ignitionEfficiency(actualDeg = 15.0, optimalDeg = optMbt) // delta = 25 deg

        assertTrue(eta15 > eta12 + 0.03, "Advancing 12->15 deg at delta=28->25 deg must raise efficiency: eta15=$eta15 eta12=$eta12")
        assertTrue(eta07 < eta12 - 0.03, "Retarding 12->7 deg at delta=28->33 deg must reduce efficiency: eta07=$eta07 eta12=$eta12")
        // Hand-derived Bosch ETAZWBM at delta=33 deg: exp(-0.00044 * 1089) = exp(-0.47916) = 0.619303
        assertEquals(0.619303, eta07, 1e-5, "Efficiency at 33 deg retard must match hand-derived 0.619303")

        // Symmetry past MBT and 0.25 floor at extreme retard
        assertEquals(
            DynoPlantModel.ignitionEfficiency(actualDeg = 30.0, optimalDeg = optMbt),
            DynoPlantModel.ignitionEfficiency(actualDeg = 50.0, optimalDeg = optMbt),
            1e-9,
            "Over-advance past MBT must lose efficiency symmetrically"
        )
        assertEquals(0.25, DynoPlantModel.ignitionEfficiency(actualDeg = -30.0, optimalDeg = optMbt), 1e-9)

        val dyno = syntheticDynoPlant()
        val baseTq = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = 12.0, optimalTimingDeg = optMbt, baseTimingDeg = 12.0)
        val retardedTq = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = 7.0, optimalTimingDeg = optMbt, baseTimingDeg = 12.0)
        val advancedTq = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = 15.0, optimalTimingDeg = optMbt, baseTimingDeg = 12.0)
        assertTrue(retardedTq < baseTq * 0.94, "Retarding -5 deg at WOT must reduce torque by >6%: base=$baseTq retarded=$retardedTq")
        assertTrue(advancedTq > baseTq * 1.03, "Advancing +3 deg toward MBT must increase torque by >3%: base=$baseTq advanced=$advancedTq")

        // Exercise widened predictTorqueNm bounds: upper clamp at 1.35 and lower clamp at 0.60
        val deepBaseTq = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = -2.0, optimalTimingDeg = optMbt, baseTimingDeg = -2.0)
        val deepAdvTq = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = 12.0, optimalTimingDeg = optMbt, baseTimingDeg = -2.0)
        assertEquals(deepBaseTq * 1.35, deepAdvTq, 1e-3)

        val severeRetardBase = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = 20.0, optimalTimingDeg = optMbt, baseTimingDeg = 20.0)
        val severeRetardTq = dyno.predictTorqueNm(5500.0, 240.0, timingDeg = -15.0, optimalTimingDeg = optMbt, baseTimingDeg = 20.0)
        assertEquals(severeRetardBase * 0.60, severeRetardTq, 1e-3)
    }

    // ── Bug 2: Stock vs 5120 ME7 snapshot, Hack5120 KFURL detection, LAMFA 2D guard, 5120 WDKUGDN/Optimizer ──

    @Test
    fun `Bug 2 - stock and 5120 ME7 resolve native KFURL, KFPRG, PID gains, Lambda LAMFA, and consistent WDKUGDN`(@TempDir dir: File) {
        val xdfSrc = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBinSrc = File("example/me7/bin/8D0907551M-0002.bin")
        val bin5120Src = File("example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin")
        assertTrue(xdfSrc.exists() && stockBinSrc.exists() && bin5120Src.exists(), "Required public ME7 fixtures must exist")
        // Copy committed fixtures into @TempDir before loading into MxTAgentEngine (temp-copy rule)
        val xdf = xdfSrc.copyTo(File(dir, "551m.xdf"), overwrite = true)
        val stockBin = stockBinSrc.copyTo(File(dir, "551m_stock.bin"), overwrite = true)
        val bin5120 = bin5120Src.copyTo(File(dir, "551m_5120.bin"), overwrite = true)
        val defs = parseXdf(xdf)
        val snap = EcuCalibrationSnapshot.fromBin(stockBin, defs, EcuPlatform.ME7, label = "551M-Stock", hack5120 = false)

        // Stock 551M KFURL native factor is 0.00000457763671875 * X -> max ~0.122 %/hPa (5120 2x alias gives ~0.080)
        val kfurlMax = assertNotNull(snap.kfurl).zAxis.maxOf { it.max() }
        assertTrue(kfurlMax in 0.105..0.135, "Stock 551M KFURL must use native equation (~0.122 %/hPa), not 5120 alias (0.080), got $kfurlMax")

        // Stock 551M KFPRG native factor is 0.0390625 * X -> first cell ~135 hPa (5120 1/2 alias gives ~270 hPa)
        val kfprgFirst = assertNotNull(snap.kfprg).zAxis[0][0]
        assertTrue(kfprgFirst in 120.0..150.0, "Stock 551M KFPRG[0,0] must use native equation (~135 hPa), not 5120 alias (270 hPa), got $kfprgFirst")

        // Stock 551M PID gains native factor is 0.05 * X (5120 alias gives half via 0.025 * X)
        val q2Max = assertNotNull(snap.kfldrq2).zAxis.maxOf { it.max() }
        val q0dyMax = assertNotNull(snap.ldrq0dy).zAxis.maxOf { it.max() }
        val q0s = assertNotNull(snap.ldrq0s)
        val q1dyMax = assertNotNull(snap.ldrq1dy).zAxis.maxOf { it.max() }
        val q1stMax = assertNotNull(snap.ldrq1st).zAxis.maxOf { it.max() }
        assertTrue(q2Max in 20.0..30.0, "Stock KFLDRQ2 must use native 0.05*X (~25.0), got $q2Max")
        assertTrue(q0dyMax in 25.0..35.0, "Stock LDRQ0DY must use native 0.05*X (~30.0), got $q0dyMax")
        assertTrue(q0s in 1.5..2.5, "Stock LDRQ0S must use native 0.05*X (~2.0), got $q0s")
        assertTrue(q1dyMax in 15.0..25.0, "Stock LDRQ1DY must use native 0.05*X (~20.0), got $q1dyMax")
        assertTrue(q1stMax in 0.40..0.60, "Stock LDRQ1ST must use native 0.05*X (~0.50), got $q1stMax")

        // Stock LAMFA must use Lambda view (~1.00), NOT AFR view (~14.70)
        val lamfaMax = assertNotNull(snap.lamfa).zAxis.maxOf { it.max() }
        assertTrue(lamfaMax in 0.80..1.15, "LAMFA must pick Lambda view (~1.00), not AFR view (~14.70), got $lamfaMax")

        // Real 5120 BIN opened with dual 20190711 XDF (hack5120=false auto-detect) must normalize physical values
        val maps5120 = parseBin(bin5120, defs)
        val snap5120 = EcuCalibrationSnapshot.fromMapList(maps5120, EcuPlatform.ME7, label = "551M-5120-DualXdf")
        val kfurl5120Max = assertNotNull(snap5120.kfurl).zAxis.maxOf { it.max() }
        assertTrue(abs(kfurl5120Max - kfurlMax) < 0.005, "5120 physical KFURL ($kfurl5120Max) must match stock ($kfurlMax)")
        val kfprg5120First = assertNotNull(snap5120.kfprg).zAxis[0][0]
        assertTrue(abs(kfprg5120First - kfprgFirst) < 2.0, "5120 physical KFPRG ($kfprg5120First) must match stock ($kfprgFirst)")
        val q0dy5120Max = assertNotNull(snap5120.ldrq0dy).zAxis.maxOf { it.max() }
        assertTrue(abs(q0dy5120Max - q0dyMax) < 1.0, "5120 physical LDRQ0DY ($q0dy5120Max) must match stock ($q0dyMax)")

        // Isolated KFURL-only dual-view mapList (5120 2x alias BEFORE native, plus high-slope axis/pointer decoys)
        // must ignore axis/addr tables and detect 5120 via native KFURL!
        val kfurlOnlyDual = maps5120.filter { (d, _) -> d.tableName.equals("KFURL", ignoreCase = true) }
            .sortedBy { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
        assertEquals(2, kfurlOnlyDual.size)
        val kfurlAxisDecoy = TableDefinition(
            "KFURL x nmot_w", "x axis", null, null,
            AxisDefinition("z", 0x02, 0x02, 4, 16, 1, 4, "rpm", "0.25 * X", "X", emptyList())
        ) to Map3d(arrayOf(1.0, 2.0, 3.0, 4.0), arrayOf(0.0), arrayOf(arrayOf(1000.0, 3000.0, 5000.0, 6800.0)))
        val kfurlRpmAxisDecoy = TableDefinition(
            "KFURL RPM Axis", "", null, null,
            AxisDefinition("z", 0x02, 0x04, 4, 16, 1, 4, "rpm", "0.25 * X", "X", emptyList())
        ) to Map3d(arrayOf(1.0, 2.0, 3.0, 4.0), arrayOf(0.0), arrayOf(arrayOf(1000.0, 3000.0, 5000.0, 6800.0)))
        val kfurlAddrDecoy = TableDefinition(
            "KFURL addr pointer", "RAM pointer", null, null,
            AxisDefinition("z", 0x02, 0x06, 1, 16, 1, 1, "", "0.0001 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.35)))
        // Non-axis, non-pointer KFURL-prefixed decoy outside 0.02..0.45 with higher slope than native KFURL
        val kfurlOutOfRangeDecoy = TableDefinition(
            "KFURL_RAW_COUNT", "Raw scaling table", null, null,
            AxisDefinition("z", 0x02, 0x08, 1, 16, 1, 1, "-", "0.25 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(500.0)))
        val kfurlWithDecoys = listOf(kfurlAxisDecoy, kfurlRpmAxisDecoy, kfurlAddrDecoy, kfurlOutOfRangeDecoy) + kfurlOnlyDual
        val kfurlHint = assertNotNull(Hack5120Mode.detectHintFromBin(kfurlWithDecoys), "Dual-view KFURL with axis/addr/out-of-range decoys must detect 5120")
        assertTrue(kfurlHint.contains("KFURL", ignoreCase = true), "Hint must come from native-slope KFURL, got: $kfurlHint")
        // Verify out-of-range decoy alone ahead of native KFURL is rejected by maxZ in 0.02..0.45 in BOTH detectHintFromBin and resolveNativeKfurl
        val kfurlRangeOnly = listOf(kfurlOutOfRangeDecoy) + kfurlOnlyDual
        assertNotNull(Hack5120Mode.detectHintFromBin(kfurlRangeOnly), "Non-axis KFURL_RAW_COUNT (maxZ=500) must be excluded by 0.02..0.45 range guard")
        fun inspectInEngine(tag: String, maps: List<Pair<TableDefinition, Map3d>>, query: String, hack5120: Boolean = true): String =
            MxTAgentEngine(File(dir, tag)).use { e ->
                e.platform = EcuPlatform.ME7
                e.hack5120 = hack5120
                e.tableDefs = maps.map { it.first }
                e.mapList = maps
                e.callTool("mxt_inspect_map", buildJsonObject { put("map_name", query) })["name"]!!.jsonPrimitive.content
            }
        assertEquals(
            "KFURL",
            inspectInEngine("insp-kfurl-decoys", kfurlWithDecoys, "KFURL"),
            "findMap(KFURL) must ignore KFURL RPM Axis, addr, and out-of-range decoys"
        )
        assertEquals(
            "KFURL",
            inspectInEngine("insp-kfurl-range", kfurlRangeOnly, "KFURL"),
            "resolveNativeKfurl must exclude non-axis KFURL_RAW_COUNT (maxZ=500) via 0.02..0.45 guard"
        )
        // Lower bound (0.02) on KFURL range filter: small-slope (<1e-4) tiny decoy (maxZ=0.005 < 0.02) must be rejected by BOTH detectHintFromBin and resolveNativeKfurl
        val kfurlTinyDecoy = TableDefinition(
            "KFURL_TINY", "Tiny scaling decoy", null, null,
            AxisDefinition("z", 0x02, 0x09, 1, 16, 1, 1, "-", "0.00005 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.005)))
        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(kfurlTinyDecoy) + kfurlOnlyDual), "KFURL_TINY (slope<1e-4, maxZ=0.005 < 0.02) must be excluded")
        assertEquals("KFURL", inspectInEngine("insp-kfurl-tiny", listOf(kfurlTinyDecoy) + kfurlOnlyDual, "KFURL"))
        // Exact "KFURL" with unparseable/null slope (equation = "sin(X)") must still be accepted by BOTH detectHintFromBin and resolveNativeKfurl!
        // Pair with a "2x" KFURL alias (slope < 1e-4, 0.08) so neither findMap nor ctx.nameAnyPair can mask resolveNativeKfurl (kills M8h!)
        val kfurlNullSlopeDef = TableDefinition(
            "KFURL", "Unparseable eq exact KFURL", null, null,
            AxisDefinition("z", 0x02, 0x0A, 1, 16, 1, 1, "%/hPa", "sin(X)", "X", emptyList())
        )
        val kfurlNullSlopeMap = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.21)))
        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(kfurlNullSlopeDef to kfurlNullSlopeMap)), "Exact KFURL with null linearSlope (0.21) must trigger 5120 hint")
        assertEquals("KFURL", inspectInEngine("insp-kfurl-null-slope", listOf(kfurlNullSlopeDef to kfurlNullSlopeMap), "KFURL"))
        val kfurl2xAliasLow = TableDefinition(
            "KFURL_2X", "2x display alias", null, null,
            AxisDefinition("z", 0x02, 0x0B, 1, 16, 1, 1, "%/hPa", "0.000003 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.08)))
        val kfurlNullSlopeStock = kfurlNullSlopeDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.12)))
        val nullSlopeSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(kfurl2xAliasLow, kfurlNullSlopeStock),
            EcuPlatform.ME7, label = "NullSlopeKfurl", profile = null, hack5120 = false
        )
        assertEquals(0.12, assertNotNull(nullSlopeSnap.kfurl).zAxis[0][0], 1e-4, "Me7MapCatalog.resolveNativeKfurl must pick exact null-slope KFURL (0.12) over 2x alias (0.08) (kills M8h)")
        // Verify equal-slope "2x" (KFURL) and "1/2" (KFPRG) description tie-breakers AND slope-only tie-breakers (without "2x"/"1/2" in description!)
        val kfurlEq2x = TableDefinition("KFURL", "2x display alias", null, null, AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "X", "X", emptyList()))
        val kfurlEqNat = TableDefinition("KFURL", "Native Bosch factor", null, null, AxisDefinition("z", 0x02, 0x12, 1, 16, 1, 1, "%/hPa", "X", "X", emptyList()))
        MxTAgentEngine(File(dir, "insp-kfurl-2x-tie")).use { e ->
            e.platform = EcuPlatform.ME7
            val list = listOf(kfurlEq2x to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.11))), kfurlEqNat to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.11))))
            e.tableDefs = list.map { it.first }; e.mapList = list
            assertEquals("Native Bosch factor", e.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFURL") })["description"]!!.jsonPrimitive.content)
        }
        val kfurlSlope5120 = TableDefinition("KFURL", "5120 scaled", null, null, AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.000003 * X", "X", emptyList()))
        val kfurlSlopeNat = TableDefinition("KFURL", "Stock scaled", null, null, AxisDefinition("z", 0x02, 0x12, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList()))
        MxTAgentEngine(File(dir, "insp-kfurl-slope-tie")).use { e ->
            e.platform = EcuPlatform.ME7
            val list = listOf(kfurlSlope5120 to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.11))), kfurlSlopeNat to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.21))))
            e.tableDefs = list.map { it.first }; e.mapList = list
            assertEquals("Stock scaled", e.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFURL") })["description"]!!.jsonPrimitive.content)
        }
        val kfprgEqHalf = TableDefinition("KFPRG", "1/2 display alias", null, null, AxisDefinition("z", 0x02, 0x14, 1, 16, 1, 1, "hPa", "X", "X", emptyList()))
        val kfprgEqNat = TableDefinition("KFPRG", "Native Bosch residual", null, null, AxisDefinition("z", 0x02, 0x16, 1, 16, 1, 1, "hPa", "X", "X", emptyList()))
        MxTAgentEngine(File(dir, "insp-kfprg-half-tie")).use { e ->
            e.platform = EcuPlatform.ME7
            val list = listOf(kfprgEqHalf to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(70.0))), kfprgEqNat to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(70.0))))
            e.tableDefs = list.map { it.first }; e.mapList = list
            assertEquals("Native Bosch residual", e.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFPRG") })["description"]!!.jsonPrimitive.content)
        }
        val kfprgSlope5120 = TableDefinition("KFPRG", "5120 scaled", null, null, AxisDefinition("z", 0x02, 0x14, 1, 16, 1, 1, "hPa", "0.078125 * X", "X", emptyList()))
        val kfprgSlopeNat = TableDefinition("KFPRG", "Stock scaled", null, null, AxisDefinition("z", 0x02, 0x16, 1, 16, 1, 1, "hPa", "0.0390625 * X", "X", emptyList()))
        MxTAgentEngine(File(dir, "insp-kfprg-slope-tie")).use { e ->
            e.platform = EcuPlatform.ME7
            val list = listOf(kfprgSlope5120 to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(140.0))), kfprgSlopeNat to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(70.0))))
            e.tableDefs = list.map { it.first }; e.mapList = list
            assertEquals("Stock scaled", e.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFPRG") })["description"]!!.jsonPrimitive.content)
        }
        // Verify KFURL_ and KFURL (space) prefixes plus 0.32..0.45 5120 KFURL (e.g. 0.3277) and transposed [KFLDRQ2] trigger detectHintFromBin
        for (symTitle in listOf("KFURL_0_A", "KFURL (5120)")) {
            val singleDef = TableDefinition(
                symTitle, "Native KFURL", null, null,
                AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
            )
            val h = assertNotNull(
                Hack5120Mode.detectHintFromBin(listOf(kfurlAddrDecoy, singleDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.33))))),
                "detectHintFromBin must match $symTitle at 0.33 %/hPa while rejecting KFURL addr decoy"
            )
            assertTrue(h.contains("KFURL", ignoreCase = true))
        }
        // M8j: Me7MapCatalog.resolveNativeKfurl must accept native 5120 KFURL peaking in (0.32, 0.45] (e.g., 0.33)
        // ahead of a lower-slope 2x display alias (0.22)!
        val kfurl033NativeDef = TableDefinition(
            "KFURL", "Native 0.33 KFURL", null, null,
            AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
        )
        val kfurl022AliasDef = TableDefinition(
            "KFURL", "2x display alias", null, null,
            AxisDefinition("z", 0x02, 0x12, 1, 16, 1, 1, "%/hPa", "0.0000022888 * X", "X", emptyList())
        )
        val snapKfurl033 = EcuCalibrationSnapshot.fromMapList(
            listOf(
                kfurl022AliasDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.22))),
                kfurl033NativeDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.33))),
            ),
            EcuPlatform.ME7, label = "High5120Kfurl033", profile = null
        )
        assertEquals(0.165, assertNotNull(snapKfurl033.kfurl).zAxis[0][0], 1e-4, "resolveNativeKfurl must accept native 0.33 (halved to 0.165 in 5120) over 0.22 2x alias (M8j)")
        val transposedQ2Only = TableDefinition(
            "[KFLDRQ2] - Transposed 5120", "D-gain", null, null,
            AxisDefinition("z", 0x02, 0x18, 16, 16, 4, 4, "%/hPa", "0.05 * X", "X", emptyList())
        ) to Map3d(
            arrayOf(2000.0, 3500.0, 5000.0, 6500.0),
            arrayOf(0.0, 20.0, 60.0, 350.0),
            Array(4) { Array(4) { 12.0 } }
        )
        assertNotNull(
            Hack5120Mode.detectHintFromBin(listOf(transposedQ2Only)),
            "Transposed [KFLDRQ2] with halved Y-axis (max 350 hPa) must trigger 5120 detection"
        )
        // Negative & boundary guards for Hack5120Mode.detectHintFromBin:
        // (a) Stock native KFURL (0.11) + high-value KFURL addr pointer decoy (0.35) must NOT false-trigger 5120!
        val stockKfurlOnly = TableDefinition(
            "KFURL", "Native stock KFURL", null, null,
            AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.11)))
        assertNull(
            Hack5120Mode.detectHintFromBin(listOf(kfurlAddrDecoy, stockKfurlOnly)),
            "Stock KFURL paired with KFURL addr pointer decoy (maxZ=0.35) must NOT trigger 5120 detection"
        )
        // (b) 5120-display-slope KFURL (slope <= 3.4e-6, maxZ=0.22) must NOT false-trigger native-doubled KFURL detection!
        val halvedSlopeKfurl = TableDefinition(
            "KFURL", "5120 halved display equation", null, null,
            AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.000002288818359375 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.22)))
        assertNull(
            Hack5120Mode.detectHintFromBin(listOf(halvedSlopeKfurl)),
            "Halved-slope (<= 3.4e-6) KFURL must not trigger doubled-KFURL 5120 hint"
        )
        // (c) Sole-indicator canonical [KFDLULS], transposed [KFDLULS], canonical [KFLDRQ2], and non-RPM transposed guard
        val canKfdluls = TableDefinition(
            "[KFDLULS] Overboost", "Overboost limit", null, null,
            AxisDefinition("z", 0x02, 0x18, 8, 16, 2, 4, "hPa", "0.0390625 * X", "X", emptyList())
        ) to Map3d(arrayOf(200.0, 400.0, 700.0, 1000.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 100.0 } })
        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(canKfdluls)), "Canonical [KFDLULS] (xMax=1000) must detect 5120")

        val trpKfdluls = TableDefinition(
            "[KFDLULS] Transposed", "Overboost limit", null, null,
            AxisDefinition("z", 0x02, 0x18, 16, 16, 4, 4, "hPa", "0.0390625 * X", "X", emptyList())
        ) to Map3d(arrayOf(2000.0, 3500.0, 5000.0, 6500.0), arrayOf(200.0, 400.0, 700.0, 1000.0), Array(4) { Array(4) { 100.0 } })
        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(trpKfdluls)), "Transposed [KFDLULS] (xMax=6500, yMax=1000) must detect 5120")

        val lowXNonRpmKfdluls = TableDefinition(
            "[KFDLULS] Non-RPM X", "Overboost limit", null, null,
            AxisDefinition("z", 0x02, 0x18, 16, 16, 4, 4, "hPa", "0.0390625 * X", "X", emptyList())
        ) to Map3d(arrayOf(200.0, 600.0, 1200.0, 2000.0), arrayOf(200.0, 400.0, 700.0, 1000.0), Array(4) { Array(4) { 100.0 } })
        assertNull(Hack5120Mode.detectHintFromBin(listOf(lowXNonRpmKfdluls)), "KFDLULS with xMax=2000 (<=2200) must not trigger transposed-RPM 5120 detection")
        // Bug-Hunter #3: 1D KFDLULS_* decoy (xMax=1000) before stock 2D KFDLULS (xMax=2000) must be excluded by requires2d!
        val kfdluls1dDecoy = TableDefinition(
            "KFDLULS_ERR", "1D overboost error table", null, null,
            AxisDefinition("z", 0x02, 0x19, 4, 16, 1, 4, "hPa", "0.0390625 * X", "X", emptyList())
        ) to Map3d(arrayOf(400.0, 600.0, 800.0, 1000.0), arrayOf(0.0), arrayOf(Array(4) { 100.0 }))
        val stock2dKfdluls = TableDefinition(
            "KFDLULS", "2D stock overboost", null, null,
            AxisDefinition("z", 0x02, 0x1A, 8, 16, 2, 4, "hPa", "0.0390625 * X", "X", emptyList())
        ) to Map3d(arrayOf(800.0, 1400.0, 1700.0, 2000.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 100.0 } })
        assertNull(
            Hack5120Mode.detectHintFromBin(listOf(kfdluls1dDecoy, stock2dKfdluls)),
            "1D KFDLULS_ERR decoy must not false-trigger 5120 detection ahead of stock 2D KFDLULS"
        )
        assertEquals("KFDLULS", Me7ProtectionMaps.resolve(listOf(kfdluls1dDecoy, stock2dKfdluls), Me7ProtectionMaps.Me7MapSpec.KFDLULS)?.first?.tableName)
        // Round-12 Bug-Hunter #1: real ME7.5 1D 1x8 KFDLULS Kennlinie (e.g., 2350WRHJ.xdf / VVT16.bin) MUST still resolve
        // and trigger 5120 detection when no 2D KFDLULS table is present!
        val real1dKfdluls = TableDefinition(
            "KFDLULS - Delta pressure for overloadprotection diagnosis (KFDLULS)", "1D 1x8 KFDLULS", null, null,
            AxisDefinition("z", 0x02, 0x1B, 8, 16, 1, 8, "hPa", "0.0390625 * X", "X", emptyList())
        ) to Map3d(
            arrayOf(300.0, 400.0, 500.0, 600.0, 700.0, 800.0, 850.0, 950.0),
            arrayOf(0.0),
            arrayOf(Array(8) { 100.0 })
        )
        assertEquals(
            real1dKfdluls.first.tableName,
            Me7ProtectionMaps.resolve(listOf(real1dKfdluls), Me7ProtectionMaps.Me7MapSpec.KFDLULS)?.first?.tableName,
            "1D 1x8 KFDLULS Kennlinie (like 2350WRHJ.xdf) must resolve when no 2D KFDLULS exists"
        )
        assertNotNull(
            Hack5120Mode.detectHintFromBin(listOf(real1dKfdluls)),
            "1D 1x8 halved KFDLULS (xMax=950 in 700..1150) must still trigger 5120 auto-detection"
        )
        // Test-Auditor #2: KFDLULS dual-view hack5120=true AND hack5120=false disambiguation (with 1D "1/2" decoy ahead of 2D views!)
        val kfdluls1dHalfDecoy = TableDefinition(
            "KFDLULS_1D_HALF", "1D 1/2 decoy", null, null,
            AxisDefinition("z", 0x02, 0x1C, 4, 16, 1, 4, "hPa", "10.0 * X", "X", emptyList())
        ) to Map3d(arrayOf(400.0, 600.0, 800.0, 1000.0), arrayOf(0.0), arrayOf(Array(4) { 100.0 }))
        val kfdluls2dStock = TableDefinition(
            "KFDLULS", "Stock overboost", null, null,
            AxisDefinition("z", 0x02, 0x1D, 8, 16, 2, 4, "hPa", "5.0 * X", "X", emptyList())
        ) to Map3d(arrayOf(800.0, 1400.0, 1700.0, 2000.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 100.0 } })
        val kfdluls2d5120 = TableDefinition(
            "KFDLULS", "5120 1/2 overboost", null, null,
            AxisDefinition("z", 0x02, 0x1E, 8, 16, 2, 4, "hPa", "10.0 * X", "X", emptyList())
        ) to Map3d(arrayOf(400.0, 700.0, 850.0, 1000.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 200.0 } })
        val resolved5120Kfdluls = assertNotNull(
            Me7ProtectionMaps.resolve(listOf(kfdluls1dHalfDecoy, kfdluls2dStock, kfdluls2d5120), Me7ProtectionMaps.Me7MapSpec.KFDLULS, hack5120 = true)
        )
        assertEquals("KFDLULS", resolved5120Kfdluls.first.tableName, "hack5120=true KFDLULS must reject 1D '1/2' decoy in byDesc (Spec-Auditor Row 3e)")
        assertEquals(2, resolved5120Kfdluls.second.zAxis.size, "hack5120=true KFDLULS must return 2D table, not 1D decoy")
        assertEquals("10.0 * X", resolved5120Kfdluls.first.zAxis.equation)
        val resolvedStockKfdluls = assertNotNull(
            Me7ProtectionMaps.resolve(listOf(kfdluls1dHalfDecoy, kfdluls2d5120, kfdluls2dStock), Me7ProtectionMaps.Me7MapSpec.KFDLULS, hack5120 = false)
        )
        assertEquals("KFDLULS", resolvedStockKfdluls.first.tableName)
        assertEquals("5.0 * X", resolvedStockKfdluls.first.zAxis.equation, "hack5120=false KFDLULS must pick 2D stock (5.0*X) even when 5120 view precedes it")
        // Mutation M1g2: dual 2D KFDLULS WITHOUT "1/2" or "5120" in name/description must disambiguate purely by slope!
        val kfdlulsSlopeStock = TableDefinition(
            "KFDLULS", "Overboost delta A", null, null,
            AxisDefinition("z", 0x02, 0x23, 8, 16, 2, 4, "hPa", "5.0 * X", "X", emptyList())
        ) to Map3d(arrayOf(800.0, 1400.0, 1700.0, 2000.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 100.0 } })
        val kfdlulsSlope5120 = TableDefinition(
            "KFDLULS", "Overboost delta B", null, null,
            AxisDefinition("z", 0x02, 0x24, 8, 16, 2, 4, "hPa", "10.0 * X", "X", emptyList())
        ) to Map3d(arrayOf(400.0, 700.0, 850.0, 1000.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 200.0 } })
        assertEquals(
            "10.0 * X",
            Me7ProtectionMaps.resolve(listOf(kfdlulsSlopeStock, kfdlulsSlope5120), Me7ProtectionMaps.Me7MapSpec.KFDLULS, hack5120 = true)?.first?.zAxis?.equation,
            "Pure-slope hack5120=true KFDLULS must pick higher slope (10.0*X) (M1g2)"
        )
        assertEquals(
            "5.0 * X",
            Me7ProtectionMaps.resolve(listOf(kfdlulsSlope5120, kfdlulsSlopeStock), Me7ProtectionMaps.Me7MapSpec.KFDLULS, hack5120 = false)?.first?.zAxis?.equation,
            "Pure-slope hack5120=false KFDLULS must pick lower slope (5.0*X) (M1g2)"
        )

        // Round-13/14 Bug-Hunter #1 + Test-Auditor #1:
        // (a) Authoritative stock native KFURL (0.02..0.17, slope>3.4e-6) MUST veto weak KFDLULS/KFLDRQ2 axis-max 5120 heuristics
        //     so stock ME7 BINs with tightened KFLDRQ2 (<=400 hPa) or 1.8T/Volvo KFDLULS (<=950 hPa) are NEVER false-detected as 5120!
        // (b) 5120-display-only KFURL (slope <= 3.4e-6) decoded to 0.11 (INSIDE 0.02..0.17!) MUST NOT veto halved DSLGRAD (270.5 hPa/V)
        //     OR 5.0-bar motorsport 5120 MAP sensor (DSLGRAD=562.5 > 485) + halved KFLDRQ2/KFDLULS!
        val tightStockQ2 = TableDefinition(
            "KFLDRQ2", "Tight stock D-gain", null, null,
            AxisDefinition("z", 0x02, 0x1F, 8, 16, 2, 4, "%/hPa", "0.05 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0, 100.0, 250.0, 400.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 10.0 } })
        val stockNativeKfurlForVeto = TableDefinition(
            "KFURL", "Native stock KFURL", null, null,
            AxisDefinition("z", 0x02, 0x20, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.122)))
        val displaySlopeKfurl011 = TableDefinition(
            "KFURL", "5120 display-only KFURL (0.11)", null, null,
            AxisDefinition("z", 0x02, 0x25, 1, 16, 1, 1, "%/hPa", "0.000002288818359375 * X", "X", emptyList())
        ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.11)))
        val dslgrad5Bar5120 = TableDefinition(
            "DSLGRAD", "5.0bar motorsport 5120 MAP slope (2x view)", null, null,
            AxisDefinition("z", 0x02, 0x21, 1, 16, 1, 1, "hPa/V", "0.03125 * X", "X", emptyList())
        ) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(1125.0))) // native = 562.5 > 485!
        val halvedNativeDslgrad = TableDefinition(
            "DSLGRAD", "5120 halved MAP slope", null, null,
            AxisDefinition("z", 0x02, 0x22, 1, 16, 1, 1, "hPa/V", "0.015625 * X", "X", emptyList())
        ) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(270.5)))
        assertNull(
            Hack5120Mode.detectHintFromBin(listOf(stockNativeKfurlForVeto, tightStockQ2, real1dKfdluls)),
            "Stock native KFURL (0.122) must veto tightened KFLDRQ2 (400 hPa) and 1D KFDLULS (950 hPa) false-positive 5120 detection"
        )
        assertNotNull(
            Hack5120Mode.detectHintFromBin(listOf(stockNativeKfurlForVeto, halvedNativeDslgrad)),
            "Stock native KFURL (0.122) must NOT veto authoritative halved DSLGRAD (270.5 hPa/V) on staged 5120 MAP conversion (Round-15 Bug-Hunter #1)"
        )
        assertNotNull(
            Hack5120Mode.detectHintFromBin(listOf(displaySlopeKfurl011, halvedNativeDslgrad)),
            "5120-display-only KFURL (slope <= 3.4e-6, decoded 0.11 in 0.02..0.17) must NOT veto halved DSLGRAD (270.5 hPa/V)"
        )
        assertNotNull(
            Hack5120Mode.detectHintFromBin(listOf(displaySlopeKfurl011, dslgrad5Bar5120, tightStockQ2)),
            "5.0-bar motorsport 5120 MAP sensor (native DSLGRAD=562.5 > 485) with display-only KFURL must still detect 5120 via halved KFLDRQ2 (Round-14 Bug-Hunter #1)"
        )

        val canKfldrq2 = TableDefinition(
            "[KFLDRQ2] Canonical", "D-gain", null, null,
            AxisDefinition("z", 0x02, 0x18, 8, 16, 2, 4, "%/hPa", "0.05 * X", "X", emptyList())
        ) to Map3d(arrayOf(50.0, 150.0, 250.0, 350.0), arrayOf(2000.0, 5000.0), Array(2) { Array(4) { 10.0 } })
        assertNotNull(Hack5120Mode.detectHintFromBin(listOf(canKfldrq2)), "Canonical [KFLDRQ2] (xMax=350) must detect 5120")

        val lowXNonRpmQ2 = TableDefinition(
            "[KFLDRQ2] Non-RPM X", "D-gain", null, null,
            AxisDefinition("z", 0x02, 0x18, 16, 16, 4, 4, "%/hPa", "0.05 * X", "X", emptyList())
        ) to Map3d(arrayOf(200.0, 400.0, 600.0, 800.0), arrayOf(50.0, 150.0, 250.0, 350.0), Array(4) { Array(4) { 10.0 } })
        assertNull(Hack5120Mode.detectHintFromBin(listOf(lowXNonRpmQ2)), "KFLDRQ2 with xMax=800 (<=1000) must not trigger transposed-RPM 5120 detection")

        // Single 5120-display KFURL (slope <= 3.4e-6) and 5120-display KFPRG (slope >= 0.055) must NOT be double-scaled!
        val dispKfurlDef = TableDefinition(
            tableName = "[KFURL] 5120 display",
            tableDescription = "5120 display KFURL",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0x02, address = 0x10, indexCount = 1, sizeBits = 16,
                rowCount = 1, columnCount = 1, unit = "%/hPa", equation = "0.000003 * X", varId = "X", axisValues = emptyList()
            )
        )
        val dispKfprgDef = TableDefinition(
            tableName = "[KFPRG] 5120 display",
            tableDescription = "5120 display KFPRG",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0x02, address = 0x14, indexCount = 1, sizeBits = 16,
                rowCount = 1, columnCount = 1, unit = "hPa", equation = "0.078125 * X", varId = "X", axisValues = emptyList()
            )
        )
        val dispPairList = listOf(
            dispKfurlDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.18))),
            dispKfprgDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(140.0)))
        )
        assertEquals("[KFURL] 5120 display", inspectInEngine("insp-disp-kfurl", dispPairList, "KFURL"))
        assertEquals("[KFPRG] 5120 display", inspectInEngine("insp-disp-kfprg", dispPairList, "KFPRG"))
        val dispKfurlSnap = EcuCalibrationSnapshot.fromMapList(
            dispPairList, EcuPlatform.ME7, label = "5120-Display-KFURL-KFPRG", profile = null, hack5120 = true
        )
        assertEquals(0.18, dispKfurlSnap.kfurl!!.zAxis[0][0], 1e-6, "5120-display [KFURL] (slope <= 3.4e-6) must not be double-halved")
        assertEquals(140.0, dispKfurlSnap.kfprg!!.zAxis[0][0], 1e-6, "5120-display [KFPRG] (slope >= 0.055) must not be double-scaled")

        // 1D non-prefix KFURL/KFPRG + transposed KFLDRQ2 (x=RPM, y=hPa) must still receive 5120 scaling!
        val nonPrefix1dList = listOf(
            TableDefinition(
                "Conversion constant (KFURL)", "KFURL ps->rl", null, null,
                AxisDefinition("z", 0x02, 0x20, 4, 16, 1, 4, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
            ) to Map3d(arrayOf(1000.0, 3000.0, 5000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(0.24, 0.23, 0.22, 0.21))),
            TableDefinition(
                "Residual gas pressure (KFPRG)", "KFPRG", null, null,
                AxisDefinition("z", 0x02, 0x28, 2, 16, 1, 2, "hPa", "0.0390625 * X", "X", emptyList())
            ) to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(70.0, 60.0))),
            TableDefinition(
                "[KFLDRQ2] - Transposed D-gain", "RPM on X, lde on Y", null, null,
                AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(2000.0, 6000.0), arrayOf(50.0, 350.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(24.0, 24.0)))
        )
        val nonPrefixSnap = EcuCalibrationSnapshot.fromMapList(
            nonPrefix1dList, EcuPlatform.ME7, label = "1D-NonPrefix-Transposed-5120", profile = null, hack5120 = true
        )
        assertEquals(0.12, nonPrefixSnap.kfurl!!.zAxis[0][0], 1e-6, "1D non-prefix KFURL must halve to 0.12")
        assertEquals(0.105, nonPrefixSnap.kfurl!!.zAxis[0][3], 1e-6, "1D non-prefix KFURL top cell must halve to 0.105")
        assertEquals(140.0, nonPrefixSnap.kfprg!!.zAxis[0][0], 1e-6, "1D non-prefix KFPRG must double to 140 hPa")
        assertEquals(700.0, nonPrefixSnap.kfldrq2!!.yAxis.last(), 1e-6, "Transposed 5120 KFLDRQ2 Y-axis (lde) must double to 700 hPa")
        assertEquals(12.0, nonPrefixSnap.kfldrq2!!.zAxis[1][1], 1e-6, "Transposed stock-slope 5120 KFLDRQ2 Z must halve to 12.0")
        // Hand derivation at lde=300 hPa along doubled Y=[100, 700] with Z=[5.0, 12.0]: 5.0 + (200/600)*7.0 = 7.3333
        assertEquals(5.0 + (200.0 / 600.0) * 7.0, nonPrefixSnap.pidGainAt(nonPrefixSnap.kfldrq2, 4000.0, 300.0)!!, 1e-4)

        // Isolated Me7ProtectionMaps guards: 2D requirement, " addr" filter, LAMFA_W exclusion, and bracketed [SYMBOL]
        val lamfaRealDef = TableDefinition(
            tableName = "[LAMFA] - Driver requested Lambda",
            tableDescription = "Driver requested lambda",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0, address = 0x20, indexCount = 4, sizeBits = 8,
                rowCount = 2, columnCount = 2, unit = "-", equation = "0.007813 * X", varId = "X", axisValues = emptyList()
            )
        )
        val lamfaRealMap = Map3d(arrayOf(50.0, 100.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.0, 0.90), arrayOf(1.0, 0.85)))
        val lamfa1dDef = TableDefinition(
            tableName = "LAMFA",
            tableDescription = "1D decoy",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x10, 2, 8, 1, 2, "-", "0.007813 * X", "X", emptyList())
        )
        val lamfa1dMap = Map3d(arrayOf(50.0, 100.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 0.99)))
        val lamfa2x1Def = TableDefinition(
            tableName = "LAMFA",
            tableDescription = "2x1 column decoy",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x11, 2, 8, 2, 1, "-", "0.007813 * X", "X", emptyList())
        )
        val lamfa2x1Map = Map3d(arrayOf(50.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.0), arrayOf(0.99)))
        assertEquals(
            lamfaRealDef.tableName,
            Me7ProtectionMaps.resolve(
                listOf(lamfa1dDef to lamfa1dMap, lamfa2x1Def to lamfa2x1Map, lamfaRealDef to lamfaRealMap),
                Me7ProtectionMaps.Me7MapSpec.LAMFA
            )?.first?.tableName,
            "1x2 and 2x1 LAMFA must be rejected by requires2d guard"
        )
        val lamfaAddr2dDef = TableDefinition(
            tableName = "LAMFA addr Lean",
            tableDescription = "ASM RAM pointer table",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x12, 4, 8, 2, 2, "-", "0.007813 * X", "X", emptyList())
        )
        val lamfaDecoy2dMap = Map3d(arrayOf(50.0, 100.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.0, 0.98), arrayOf(1.0, 0.98)))
        assertEquals(
            lamfaRealDef.tableName,
            Me7ProtectionMaps.resolve(listOf(lamfaAddr2dDef to lamfaDecoy2dMap, lamfaRealDef to lamfaRealMap), Me7ProtectionMaps.Me7MapSpec.LAMFA)?.first?.tableName,
            "2D 'LAMFA addr' decoy must be rejected by addr filter"
        )
        val lamfaW2dDef = TableDefinition(
            tableName = "LAMFA_W_CORR",
            tableDescription = "RAM variable mirror",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x14, 4, 8, 2, 2, "-", "0.007813 * X", "X", emptyList())
        )
        assertEquals(
            lamfaRealDef.tableName,
            Me7ProtectionMaps.resolve(listOf(lamfaW2dDef to lamfaDecoy2dMap, lamfaRealDef to lamfaRealMap), Me7ProtectionMaps.Me7MapSpec.LAMFA)?.first?.tableName,
            "2D LAMFA_W_* decoy must be rejected by LAMFA_W guard"
        )
        val lamfaSuffixedDef = TableDefinition(
            tableName = "LAMFA_0_A", tableDescription = "Driver requested lambda",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x16, 4, 8, 2, 2, "-", "0.007813 * X", "X", emptyList())
        )
        assertEquals(
            "LAMFA_0_A",
            Me7ProtectionMaps.resolve(listOf(lamfaW2dDef to lamfaDecoy2dMap, lamfaSuffixedDef to lamfaRealMap), Me7ProtectionMaps.Me7MapSpec.LAMFA)?.first?.tableName,
            "LAMFA_0_A suffixed table must resolve while rejecting LAMFA_W_*"
        )
        val bracketKfldrq2Def = TableDefinition(
            tableName = "[KFLDRQ2] - Boost PID D-gain",
            tableDescription = "D-gain",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x30, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
        )
        val bracketKfldrq2Map = Map3d(arrayOf(100.0, 350.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(10.0, 20.0), arrayOf(12.0, 24.0)))
        val kfldrq21dDecoy = TableDefinition("KFLDRQ2", "1D decoy", null, null, AxisDefinition("z", 0, 0x2E, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val kfldrq21dMap = Map3d(arrayOf(100.0, 350.0), arrayOf(0.0), arrayOf(arrayOf(10.0, 20.0)))
        assertEquals(
            bracketKfldrq2Def.tableName,
            Me7ProtectionMaps.resolve(listOf(kfldrq21dDecoy to kfldrq21dMap, bracketKfldrq2Def to bracketKfldrq2Map), Me7ProtectionMaps.Me7MapSpec.KFLDRQ2)?.first?.tableName,
            "Bracketed 2D [KFLDRQ2] must beat 1D decoy"
        )
        // Pin requires2d for remaining 2D-only Me7MapSpecs: KFTARX, KFMIZUFIL, KFLBTS
        for (spec in listOf(Me7ProtectionMaps.Me7MapSpec.KFTARX, Me7ProtectionMaps.Me7MapSpec.KFMIZUFIL, Me7ProtectionMaps.Me7MapSpec.KFLBTS)) {
            val decoy1d = TableDefinition(spec.key, "1D decoy", null, null, AxisDefinition("z", 0, 0x20, 2, 8, 1, 2, "-", "0.01 * X", "X", emptyList())) to
                Map3d(arrayOf(10.0, 20.0), arrayOf(0.0), arrayOf(arrayOf(0.85, 0.85)))
            val real2d = TableDefinition("[${spec.key}] - 2D real", "2D real", null, null, AxisDefinition("z", 0, 0x24, 4, 8, 2, 2, "-", "0.01 * X", "X", emptyList())) to
                Map3d(arrayOf(10.0, 20.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(0.85, 0.85), arrayOf(0.85, 0.85)))
            assertEquals(
                "[${spec.key}] - 2D real",
                Me7ProtectionMaps.resolve(listOf(decoy1d, real2d), spec)?.first?.tableName,
                "Me7ProtectionMaps.resolve(${spec.key}) must reject 1D decoy via requires2d"
            )
        }
        val bracketLdrxnDef = TableDefinition(
            tableName = "[LDRXN] - Max specified load",
            tableDescription = "Max load (%)",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x38, 2, 16, 1, 2, "%", "0.0234375 * X", "X", emptyList())
        )
        val ldrxnPsiDef = TableDefinition(
            tableName = "LDRXN PSI",
            tableDescription = "Max boost PSI",
            xAxis = null, yAxis = null,
            zAxis = AxisDefinition("z", 0, 0x38, 2, 16, 1, 2, "PSI", "0.01 * X", "X", emptyList())
        )
        assertEquals(
            bracketLdrxnDef.tableName,
            Me7ProtectionMaps.resolve(
                listOf(
                    TableDefinition("LDRXN RPM Axis", "", null, null, AxisDefinition("z", 0, 0x32, 2, 16, 1, 2, "rpm", "0.25 * X", "X", emptyList())) to
                        Map3d(arrayOf(0.0, 1.0), arrayOf(0.0), arrayOf(arrayOf(2000.0, 6500.0))),
                    TableDefinition("LDRXN x nmot_w", "", null, null, AxisDefinition("z", 0, 0x34, 2, 16, 1, 2, "rpm", "0.25 * X", "X", emptyList())) to
                        Map3d(arrayOf(0.0, 1.0), arrayOf(0.0), arrayOf(arrayOf(2000.0, 6500.0))),
                    TableDefinition("LDRXN y nmot_w", "", null, null, AxisDefinition("z", 0, 0x36, 2, 16, 1, 2, "rpm", "0.25 * X", "X", emptyList())) to
                        Map3d(arrayOf(0.0, 1.0), arrayOf(0.0), arrayOf(arrayOf(2000.0, 6500.0))),
                    ldrxnPsiDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(12.0, 15.0))),
                    bracketLdrxnDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(150.0, 190.0)))
                ),
                Me7ProtectionMaps.Me7MapSpec.LDRXN
            )?.first?.tableName,
            "Bracketed [LDRXN] load table must beat axis decoys and PSI alias"
        )
        // Bracketed, space-annotated, and dual gauge-mbar (unit="-", 1734..2000) vs pressure-ratio (2.73..3.0) KFLDHBN, KFLBTS, and bracketed MLHFM (kg/h over g/sec even when g/sec has larger maxZ)
        val unit2d = Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(2.73, 2.85), arrayOf(2.90, 3.00)))
        val gaugeMbar2d = Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1734.375, 1850.0), arrayOf(1900.0, 2000.0)))
        val bracketHbn = TableDefinition("[KFLDHBN] - Max PR", "PR", null, null, AxisDefinition("z", 0, 0x3A, 4, 8, 2, 2, "-", "0.015625 * X", "X", emptyList()))
        val hbn1dDecoy = TableDefinition("KFLDHBN", "1D decoy", null, null, AxisDefinition("z", 0, 0x3B, 2, 8, 1, 2, "-", "0.015625 * X", "X", emptyList()))
        val hbn1dMap = Map3d(arrayOf(10.0, 30.0), arrayOf(0.0), arrayOf(arrayOf(2.8, 2.9)))
        val hbnMbarInRange = TableDefinition("KFLDHBN mbar", "mbar pressure", null, null, AxisDefinition("z", 0, 0x3B, 4, 8, 2, 2, "mbar", "0.015625 * X", "X", emptyList()))
        val hbnBarGauge = TableDefinition("KFLDHBN_bar", "Boost bar", null, null, AxisDefinition("z", 0, 0x3B, 4, 8, 2, 2, "bar", "0.015625 * X - 1.0", "X", emptyList()))
        val barGauge2d = Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.30, 1.40), arrayOf(1.45, 1.50)))
        val spaceHbnGauge = TableDefinition("KFLDHBN - LDR altitude limitation (KFLDHBN)", "KFLDHBN", null, null, AxisDefinition("z", 0, 0x3C, 4, 8, 2, 2, "-", "((X*0.015625)-1)*1000", "X", emptyList()))
        val spaceHbnRatio = TableDefinition("KFLDHBN - LDR altitude limitation (KFLDHBN)", "LDR barometric altitude limitation (pressure ratio)", null, null, AxisDefinition("z", 0, 0x3C, 4, 8, 2, 2, "-", "X*0.015625", "X", emptyList()))
        val psiHbn = TableDefinition("KFLDHBN - Boost PSI", "PSI", null, null, AxisDefinition("z", 0, 0x3E, 4, 8, 2, 2, "PSI", "0.1 * X", "X", emptyList()))
        val psiInRange2d = Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(4.0, 5.0), arrayOf(6.0, 7.5)))
        val psi2d = Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(18.0, 22.0), arrayOf(24.0, 26.0)))
        assertEquals(bracketHbn.tableName, Me7ProtectionMaps.resolve(listOf(hbn1dDecoy to hbn1dMap, bracketHbn to unit2d), Me7ProtectionMaps.Me7MapSpec.KFLDHBN)?.first?.tableName)
        val pickedHbn = assertNotNull(
            Me7ProtectionMaps.resolve(
                listOf(hbn1dDecoy to hbn1dMap, hbnBarGauge to barGauge2d, hbnMbarInRange to unit2d, psiHbn to psiInRange2d, spaceHbnGauge to gaugeMbar2d, spaceHbnRatio to unit2d),
                Me7ProtectionMaps.Me7MapSpec.KFLDHBN
            )
        )
        assertEquals("X*0.015625", pickedHbn.first.zAxis.equation, "KFLDHBN must keep barometric pressure-ratio view (0.5..8.0) over 1D, bar, mbar, in-range PSI, and gauge-mbar views")
        // Round-13 Bug-Hunter Non-Blocking #4: when ratio view's description mentions "bar/bar" alongside KFLDHBN_PSI (22.0),
        // fallback must still prefer in-range (0.5..8.0) view over PSI (22.0)!
        val barOverBarHbn = TableDefinition("KFLDHBN", "Max compressor pressure ratio (bar/bar)", null, null, AxisDefinition("z", 0, 0x3F, 4, 8, 2, 2, "-", "X*0.015625", "X", emptyList()))
        assertEquals(
            "X*0.015625",
            Me7ProtectionMaps.resolve(listOf(psiHbn to psi2d, barOverBarHbn to unit2d), Me7ProtectionMaps.Me7MapSpec.KFLDHBN)?.first?.zAxis?.equation,
            "KFLDHBN fallback must prefer in-range ratio view (bar/bar, 3.0) over out-of-range PSI view (26.0)"
        )
        // Bug-Hunter #5 + M105 + Test-Auditor #2:
        // (1) Auxiliary KFURL_* with slope >= 1e-4 must NEVER false-trigger 5120 even without another prefix KFURL;
        // (2) Out-of-range KFURL (>0.45) and axis-view KFURL with Bosch-small slope (<1e-4) must be rejected by BOTH
        //     detectHintFromBin and resolveNativeKfurl (pinning maxZ in 0.02..0.45 and !isAxisOrPointerTable independently of slope<1e-4);
        // (3) Single-element out-of-range KFURL_RAW_COUNT or KFPRG_PSI must return null from resolveNative* so snapshot falls back to non-prefix KFURL/KFPRG!
        val stockKfurlDef = TableDefinition("KFURL", "Native KFURL", null, null, AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "%/hPa", "0.00000457763671875 * X", "X", emptyList()))
        val auxKfurlOffsetDef = TableDefinition("KFURL_OFFSET", "Aux offset", null, null, AxisDefinition("z", 0x02, 0x32, 4, 16, 2, 2, "-", "0.01 * X", "X", emptyList()))
        val auxKfurlIdentityDef = TableDefinition("KFURL_AUX", "Aux identity slope=1.0", null, null, AxisDefinition("z", 0x02, 0x31, 4, 16, 2, 2, "-", "X", "X", emptyList()))
        val smallSlopeOutOfRangeKfurlDef = TableDefinition("KFURL_WIDE", "Small slope >0.45 decoy", null, null, AxisDefinition("z", 0x02, 0x32, 4, 16, 2, 2, "%/hPa", "0.00005 * X", "X", emptyList()))
        val smallSlopeAxisKfurlDef = TableDefinition("KFURL X axis", "X axis", null, null, AxisDefinition("z", 0x02, 0x33, 4, 16, 2, 2, "%/hPa", "0.00005 * X", "X", emptyList()))
        val stockKfurlMap = Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(0.106, 0.106), arrayOf(0.106, 0.106)))
        val auxKfurlMap = Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(0.25, 0.25), arrayOf(0.25, 0.25)))
        val outOfRangeKfurlMap = Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(1.15, 1.15), arrayOf(1.15, 1.15)))
        val nonPrefixKfurlDef = TableDefinition("Conversion constant (KFURL)", "Non-prefix native", null, null, AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "%/hPa", "0.00000457763671875 * X", "X", emptyList()))
        assertNull(
            Hack5120Mode.detectHintFromBin(listOf(nonPrefixKfurlDef to stockKfurlMap, auxKfurlOffsetDef to auxKfurlMap, auxKfurlIdentityDef to auxKfurlMap)),
            "Auxiliary KFURL_OFFSET (slope=0.01) and non-exact KFURL_AUX (slope=1.0) must not false-trigger 5120"
        )
        assertNull(
            Hack5120Mode.detectHintFromBin(listOf(auxKfurlIdentityDef to auxKfurlMap, smallSlopeAxisKfurlDef to auxKfurlMap, smallSlopeOutOfRangeKfurlDef to outOfRangeKfurlMap, stockKfurlDef to stockKfurlMap)),
            "Non-exact identity KFURL_AUX, small-slope axis decoy, and out-of-range decoy must not override stock KFURL in detectHintFromBin"
        )
        // Test-Auditor #2: small-slope (<1e-4) out-of-range (>0.45) decoy ahead of 5120 KFURL must be rejected by the <=0.45 candidate filter!
        assertNotNull(
            Hack5120Mode.detectHintFromBin(listOf(smallSlopeOutOfRangeKfurlDef to outOfRangeKfurlMap) + kfurlOnlyDual),
            "Small-slope >0.45 KFURL_WIDE decoy must be filtered out by maxZ in 0.02..0.45 so native 5120 KFURL still triggers detection"
        )
        assertEquals(
            "KFURL",
            inspectInEngine(
                "insp-kfurl-aux-offset",
                listOf(auxKfurlIdentityDef to auxKfurlMap, auxKfurlOffsetDef to auxKfurlMap, smallSlopeAxisKfurlDef to auxKfurlMap, smallSlopeOutOfRangeKfurlDef to outOfRangeKfurlMap, stockKfurlDef to stockKfurlMap),
                "KFURL",
                hack5120 = false
            ),
            "Native KFURL (4.58e-6*X) must beat non-exact identity KFURL_AUX, auxiliary KFURL_OFFSET, small-slope axis decoy, and small-slope >0.45 decoy"
        )
        val kfurlRawCountDef = TableDefinition("KFURL_RAW_COUNT", "Raw counts", null, null, AxisDefinition("z", 0x02, 0x31, 4, 16, 2, 2, "-", "0.25 * X", "X", emptyList()))
        val kfurlRawCountMap = Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(500.0, 500.0), arrayOf(500.0, 500.0)))
        val kfprgPsiDef = TableDefinition("KFPRG_PSI", "Residual gas PSI", null, null, AxisDefinition("z", 0x02, 0x34, 4, 16, 2, 2, "PSI", "0.0005665 * X", "X", emptyList()))
        val kfprgHpaDef = TableDefinition("KFPRG", "Residual gas hPa", null, null, AxisDefinition("z", 0x02, 0x36, 4, 16, 2, 2, "hPa", "0.0390625 * X", "X", emptyList()))
        val nonPrefixKfprgDef = TableDefinition("Residual gas pressure (KFPRG)", "Non-prefix native", null, null, AxisDefinition("z", 0x02, 0x36, 4, 16, 2, 2, "hPa", "0.0390625 * X", "X", emptyList()))
        // M85 & M86: non-prefix contains-fallback in resolveNativeKfurl / resolveNativeKfprg MUST reject axis/pointer decoys!
        val nonPrefixKfurlAxisDecoy = TableDefinition("Axis: KFURL X", "Non-prefix axis", null, null, AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "%/hPa", "0.00000457763671875 * X", "X", emptyList()))
        val nonPrefixKfprgAxisDecoy = TableDefinition("Axis: KFPRG X", "Non-prefix axis", null, null, AxisDefinition("z", 0x02, 0x35, 4, 16, 2, 2, "hPa", "0.0390625 * X", "X", emptyList()))
        val singleFallbackSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(
                kfurlRawCountDef to kfurlRawCountMap,
                nonPrefixKfurlAxisDecoy to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(0.30, 0.30), arrayOf(0.30, 0.30))),
                nonPrefixKfurlDef to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(0.22, 0.22), arrayOf(0.22, 0.22))),
                kfprgPsiDef to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(1.1, 1.1), arrayOf(1.1, 1.1))),
                nonPrefixKfprgAxisDecoy to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(99.0, 99.0), arrayOf(99.0, 99.0))),
                nonPrefixKfprgDef to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(70.0, 70.0), arrayOf(70.0, 70.0)))
            ),
            EcuPlatform.ME7, label = "SingleDecoyFallback", profile = null, hack5120 = true
        )
        assertEquals(0.11, singleFallbackSnap.kfurl!!.zAxis[0][0], 1e-4, "Lone out-of-range KFURL_RAW_COUNT + 'Axis: KFURL X' must fall through to non-prefix KFURL (0.22 -> 0.11)")
        assertEquals(140.0, singleFallbackSnap.kfprg!!.zAxis[0][0], 1e-4, "Lone KFPRG_PSI + 'Axis: KFPRG X' must fall through to non-prefix KFPRG (70 -> 140)")
        assertEquals(
            "KFPRG",
            inspectInEngine(
                "insp-kfprg-psi",
                listOf(
                    kfprgPsiDef to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(1.1, 1.1), arrayOf(1.1, 1.1))),
                    kfprgHpaDef to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(75.0, 75.0), arrayOf(75.0, 75.0)))
                ),
                "KFPRG",
                hack5120 = false
            ),
            "Native hPa KFPRG (0.0390625*X) must beat PSI alias (0.0005665*X)"
        )
        // EcuCalibrationSnapshot MUST also pick the pressure-ratio KFLDHBN view (via Me7MapCatalog) when gauge-mbar
        // precedes ratio (so raw fallbackKfldhbn would return null!), AND honor selectedMaps[KFLDHBN]!
        val hbnSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(spaceHbnGauge to gaugeMbar2d, psiHbn to psi2d, spaceHbnRatio to unit2d),
            EcuPlatform.ME7, label = "HbnRatioSnap", profile = null
        )
        val hbnPr = assertNotNull(hbnSnap.kfldhbnAt(3500.0, 20.0), "EcuCalibrationSnapshot must resolve ratio KFLDHBN rather than gauge-mbar decoy")
        assertTrue(hbnPr in 2.70..3.05, "Expected KFLDHBN pressure ratio ~2.87, got $hbnPr")
        val altSlotHbnDef = TableDefinition("ALT_SLOT_HBN", "User Setup KFLDHBN", null, null, AxisDefinition("z", 0, 0x3F, 4, 8, 2, 2, "-", "0.015625 * X", "X", emptyList()))
        val altSlotHbnMap = Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(2.40, 2.40), arrayOf(2.40, 2.40)))
        val hbnSlotSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(spaceHbnRatio to unit2d, altSlotHbnDef to altSlotHbnMap),
            EcuPlatform.ME7,
            label = "HbnSlotSnap",
            profile = null,
            selectedMaps = mapOf(
                CalibrationMapSlot.KFLDHBN.storageKey to MapAssignment(altSlotHbnDef.tableName, altSlotHbnDef.tableDescription, altSlotHbnDef.zAxis.unit)
            )
        )
        assertEquals(2.40, assertNotNull(hbnSlotSnap.kfldhbnAt(3500.0, 20.0)), 1e-4, "EcuCalibrationSnapshot must honor selectedMaps[KFLDHBN]")
        val bracketBts = TableDefinition("[KFLBTS] - EGT Lambda", "Lambda", null, null, AxisDefinition("z", 0, 0x40, 4, 8, 2, 2, "-", "0.007813 * X", "X", emptyList()))
        val spaceBts = TableDefinition("KFLBTS - Component protection", "Lambda", null, null, AxisDefinition("z", 0, 0x42, 4, 8, 2, 2, "-", "0.007813 * X", "X", emptyList()))
        assertEquals(bracketBts.tableName, Me7ProtectionMaps.resolve(listOf(bracketBts to lamfaRealMap), Me7ProtectionMaps.Me7MapSpec.KFLBTS)?.first?.tableName)
        assertEquals(spaceBts.tableName, Me7ProtectionMaps.resolve(listOf(spaceBts to lamfaRealMap), Me7ProtectionMaps.Me7MapSpec.KFLBTS)?.first?.tableName)
        // Test-Auditor #3: pin all 3 g/sec / g/s filter branches independently (name-only, description-only, unit-only)
        val bracketMlhfmNameGs = TableDefinition("[MLHFM] - MAF (g/sec)", "Mass airflow", null, null, AxisDefinition("z", 0, 0x44, 2, 16, 2, 1, "-", "0.02777 * X", "X", emptyList()))
        val bracketMlhfmDescGs = TableDefinition("[MLHFM] - MAF alt", "Converted to g/sec", null, null, AxisDefinition("z", 0, 0x45, 2, 16, 2, 1, "-", "0.02777 * X", "X", emptyList()))
        val bracketMlhfmUnitGs = TableDefinition("[MLHFM] - MAF unit", "Mass airflow", null, null, AxisDefinition("z", 0, 0x46, 2, 16, 2, 1, "g/s", "0.02777 * X", "X", emptyList()))
        val bracketMlhfmKgh = TableDefinition("[MLHFM] - MAF (kg/h)", "kg/h", null, null, AxisDefinition("z", 0, 0x47, 2, 16, 2, 1, "kg/h", "0.1 * X", "X", emptyList()))
        val bigGsMap = Map3d(arrayOf(0.0), arrayOf(1.0, 5.0), arrayOf(arrayOf(5.0), arrayOf(1200.0)))
        val realKghMap = Map3d(arrayOf(0.0), arrayOf(1.0, 5.0), arrayOf(arrayOf(18.0), arrayOf(900.0)))
        for ((tag, gsDecoy) in listOf("name" to bracketMlhfmNameGs, "desc" to bracketMlhfmDescGs, "unit" to bracketMlhfmUnitGs)) {
            assertEquals(
                bracketMlhfmKgh.tableName,
                inspectInEngine("insp-bracket-mlhfm-$tag", listOf(gsDecoy to bigGsMap, bracketMlhfmKgh to realKghMap), "MLHFM", hack5120 = false),
                "Bracketed [MLHFM] kg/h view must beat $tag-only g/sec decoy even when decoy has larger numeric max"
            )
        }
        // Round-13 Bug-Hunter #2: ME7 big-turbo KFLDIMX with relative plsolr_w X-axis starting >= 800 hPa
        // (e.g. VVT16.bin [1100..2500] hPa OR 5120 native-XDF [450..1250] doubled to [900..2500] hPa) MUST query
        // relPressureMbar (NOT absPressureMbar!), while MED17 absolute KFLDIMX (>= 800 mbar) still queries absPressureMbar!
        val bigTurboMe7ImxDef = TableDefinition(
            "[KFLDIMX] 5120", "Big-turbo relative plsolr_w",
            AxisDefinition("x", 0x02, 0x10, 4, 16, 1, 4, "hPa", "0.078125 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x18, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 8, 16, 2, 4, "%", "0.005 * X", "X", emptyList())
        )
        val bigTurboMe7ImxMap = Map3d(
            xAxis = arrayOf(1100.0, 1500.0, 1900.0, 2500.0),
            yAxis = arrayOf(2500.0, 5500.0),
            zAxis = arrayOf(arrayOf(0.0, 26.0, 60.0, 90.0), arrayOf(0.0, 26.0, 60.0, 90.0))
        )
        val bigTurboMe7Snap = EcuCalibrationSnapshot.fromMapList(
            listOf(bigTurboMe7ImxDef to bigTurboMe7ImxMap),
            EcuPlatform.ME7, label = "BigTurboRelativeImx", profile = null, hack5120 = true
        )
        assertEquals(
            6.5,
            assertNotNull(bigTurboMe7Snap.kfldimxAt(4000.0, relPressureMbar = 1200.0, absPressureMbar = 2213.0)),
            0.2,
            "ME7 big-turbo KFLDIMX [1100..2500] hPa must query relPressureMbar (1200 -> 6.5%), NOT absPressureMbar (2213 -> 75.7%)!"
        )
        val absMed17ImxSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(bigTurboMe7ImxDef.copy(tableName = "KFLDIMX") to bigTurboMe7ImxMap),
            EcuPlatform.MED17, label = "AbsMed17Imx", profile = null, hack5120 = false
        )
        assertTrue(
            assertNotNull(absMed17ImxSnap.kfldimxAt(4000.0, relPressureMbar = 1200.0, absPressureMbar = 2213.0)) > 70.0,
            "MED17 absolute KFLDIMX [1100..2500] mbar must still query absPressureMbar (2213 -> ~75.7%)"
        )
        // Spec-Auditor Row 3g + Test-Auditor #2 + M3a/M3b: also pin bar (pMin>=0.8) and PSI (pMin>=11.0) KFLDIMX axes!
        val barImxDef = TableDefinition(
            "KFLDIMX", "Bar relative/abs IMX",
            AxisDefinition("x", 0x02, 0x10, 4, 16, 1, 4, "bar", "0.001 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x18, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 8, 16, 2, 4, "%", "0.005 * X", "X", emptyList())
        )
        val barImxMap = Map3d(arrayOf(1.1, 1.5, 1.9, 2.5), arrayOf(2500.0, 5500.0), bigTurboMe7ImxMap.zAxis)
        val me7BarSnap = EcuCalibrationSnapshot.fromMapList(listOf(barImxDef to barImxMap), EcuPlatform.ME7, label = "Me7BarImx", profile = null, hack5120 = false)
        val med17BarSnap = EcuCalibrationSnapshot.fromMapList(listOf(barImxDef to barImxMap), EcuPlatform.MED17, label = "Med17BarImx", profile = null, hack5120 = false)
        assertEquals(6.5, assertNotNull(me7BarSnap.kfldimxAt(4000.0, relPressureMbar = 1200.0, absPressureMbar = 2213.0)), 0.2, "ME7 bar KFLDIMX [1.1..2.5] must query relPressureMbar (M3a)")
        assertTrue(assertNotNull(med17BarSnap.kfldimxAt(4000.0, relPressureMbar = 1200.0, absPressureMbar = 2213.0)) > 70.0, "MED17 bar KFLDIMX [1.1..2.5] must query absPressureMbar")

        val psiImxDef = TableDefinition(
            "KFLDIMX", "PSI relative/abs IMX",
            AxisDefinition("x", 0x02, 0x10, 4, 16, 1, 4, "PSI", "0.01 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x18, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 8, 16, 2, 4, "%", "0.005 * X", "X", emptyList())
        )
        val psiImxMap = Map3d(arrayOf(15.0, 21.0, 27.0, 35.0), arrayOf(2500.0, 5500.0), bigTurboMe7ImxMap.zAxis)
        val me7PsiSnap = EcuCalibrationSnapshot.fromMapList(listOf(psiImxDef to psiImxMap), EcuPlatform.ME7, label = "Me7PsiImx", profile = null, hack5120 = false)
        val med17PsiSnap = EcuCalibrationSnapshot.fromMapList(listOf(psiImxDef to psiImxMap), EcuPlatform.MED17, label = "Med17PsiImx", profile = null, hack5120 = false)
        assertTrue(assertNotNull(me7PsiSnap.kfldimxAt(4000.0, relPressureMbar = 1200.0, absPressureMbar = 2213.0)) < 15.0, "ME7 PSI KFLDIMX [15..35] must query relPressureMbar ~17.4 PSI (M3b)")
        assertTrue(assertNotNull(med17PsiSnap.kfldimxAt(4000.0, relPressureMbar = 1200.0, absPressureMbar = 2213.0)) > 70.0, "MED17 PSI KFLDIMX [15..35] must query absPressureMbar ~32.1 PSI")
        // High-boost (>18.8 PSI) 5120 KFLDIMX (native 0.039063*X up to 900 hPa ECU = 1800 hPa phys) must un-halve in snapshot;
        // already-physical 5120 KFLDIMX (0.078125*X, max 1400 hPa) must NOT double-scale!
        val imxHighNativeDef = TableDefinition(
            "KFLDIMX", "High-boost native 5120 KFLDIMX",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxHighNativeSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(imxHighNativeDef to Map3d(arrayOf(200.0, 900.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))),
            EcuPlatform.ME7, label = "HighBoost-Native-5120-IMX", profile = null, hack5120 = true
        )
        assertEquals(1800.0, imxHighNativeSnap.kfldimx!!.xAxis.last(), 1e-4, "Native 5120 KFLDIMX at 900 hPa ECU must un-halve to 1800 hPa physical")
        val imxAlreadyPhysDef = TableDefinition(
            "KFLDIMX", "Physical 5120 KFLDIMX",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.078125 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxAlreadyPhysSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(imxAlreadyPhysDef to Map3d(arrayOf(400.0, 1400.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))),
            EcuPlatform.ME7, label = "Phys-5120-IMX", profile = null, hack5120 = true
        )
        assertEquals(1400.0, imxAlreadyPhysSnap.kfldimx!!.xAxis.last(), 1e-4, "Already-physical 0.078125*X KFLDIMX must not double-scale")

        // Annotated bracketed "[KFLDIMX] 5120" with compound physical equation "(X*0.0390630000)*2" must preserve
        // its TableDefinition in EcuCalibrationSnapshot and NOT double-scale 1500 hPa -> 3000 hPa!
        val imxBracketPhysDef = TableDefinition(
            "[KFLDIMX] 5120", "KFLDIMX LDR I-Regulator Limit",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "(X*0.0390630000)*2", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxBracketPhysMap = Map3d(arrayOf(400.0, 1500.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(30.0, 85.0), arrayOf(35.0, 90.0)))
        val imxAxisDecoy = TableDefinition(
            "KFLDIMX", "X axis", null, null,
            AxisDefinition("z", 0x02, 0x08, 4, 16, 2, 2, "hPa", "0.039063 * X", "X", emptyList())
        ) to Map3d(arrayOf(100.0, 200.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        val imxBracketSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(imxAxisDecoy, imxBracketPhysDef to imxBracketPhysMap),
            EcuPlatform.ME7, label = "Bracket-Phys-5120-IMX", hack5120 = true
        )
        assertEquals(1500.0, imxBracketSnap.kfldimx!!.xAxis.last(), 1e-4, "Bracketed [KFLDIMX] 5120 must skip 'X axis' decoy even under default ME7 profile and stay at 1500 hPa")
        // 5120 KFLDIMX upper bound (>1600 hPa must NOT double even when xAxis equation is null!)
        val imxOver1600Def = TableDefinition(
            "KFLDIMX", "High range KFLDIMX", null, null,
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxOver1600Snap = EcuCalibrationSnapshot.fromMapList(
            listOf(imxOver1600Def to Map3d(arrayOf(400.0, 1800.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))),
            EcuPlatform.ME7, label = "Over1600-IMX", profile = null, hack5120 = true
        )
        assertEquals(1800.0, imxOver1600Snap.kfldimx!!.xAxis.last(), 1e-4, "KFLDIMX with xMax > 1600 hPa must not double-scale")
        // Dual-view KFLDIMX stock vs 5120 disambiguation: when [KFLDIMX] (5120) precedes native [KFLDIMX] Map,
        // stock mode (hack5120=false) MUST select the native 1000 hPa map (never 2000 hPa 5120 view!), while 5120 mode selects 5120!
        val dualImx5120Def = TableDefinition(
            "[KFLDIMX] (5120)", "KFLDIMX 5120",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "(X*0.0390630000)*2", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val dualImxStockDef = TableDefinition(
            "[KFLDIMX] Map", "KFLDIMX stock",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "X*0.0390630000", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val dualImxList = listOf(
            dualImx5120Def to Map3d(arrayOf(800.0, 2000.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0))),
            dualImxStockDef to Map3d(arrayOf(400.0, 1000.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        )
        val dualStockSnap = EcuCalibrationSnapshot.fromMapList(dualImxList, EcuPlatform.ME7, label = "DualImxStock", profile = null, hack5120 = false)
        assertEquals(1000.0, dualStockSnap.kfldimx!!.xAxis.last(), 1e-4, "Stock dual-view KFLDIMX snapshot must select native 1000 hPa map")
        assertEquals("[KFLDIMX] Map", inspectInEngine("insp-dual-imx-stock", dualImxList, "KFLDIMX", hack5120 = false))
        assertEquals("[KFLDIMX] (5120)", inspectInEngine("insp-dual-imx-5120", dualImxList, "KFLDIMX", hack5120 = true))
        val dual5120Snap = EcuCalibrationSnapshot.fromMapList(dualImxList, EcuPlatform.ME7, label = "DualImx5120", profile = null, hack5120 = true)
        assertEquals(2000.0, dual5120Snap.kfldimx!!.xAxis.last(), 1e-4, "5120 dual-view KFLDIMX snapshot must keep 2000 hPa (not double to 4000 hPa)")

        // Bug-Hunter #2 + M30/M31/M101 + Test-Auditor #1: resolveKfldimx must reject PSI/bar/kPa display aliases
        // in stock mode, select 5120 view even when stock precedes 5120 (separately pinning name-only "5120" and
        // slope-only >=0.055), and prefer parseable native slope over null/larger non-5120 slope in stock mode!
        val imxPsiDef = TableDefinition(
            "KFLDIMX (PSI)", "Boost PSI",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "PSI", "0.0005665 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxBarDef = TableDefinition(
            "KFLDIMX_bar", "Boost bar",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "bar", "0.000039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxKpaDef = TableDefinition(
            "KFLDIMX_kPa", "Boost kPa",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "kPa", "0.0039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxNullSlopePsiDef = TableDefinition(
            "KFLDIMX_psi_raw", "Boost PSI null slope", null, null,
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxNativeHpaDef = TableDefinition(
            "KFLDIMX", "Native hPa",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxPsiMap = Map3d(arrayOf(5.8, 17.4), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        val imxBarMap = Map3d(arrayOf(0.4, 1.2), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        val imxKpaMap = Map3d(arrayOf(40.0, 120.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        val imxNativeHpaMap = Map3d(arrayOf(400.0, 1200.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        val imxAliasSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(imxPsiDef to imxPsiMap, imxBarDef to imxBarMap, imxKpaDef to imxKpaMap, imxNullSlopePsiDef to imxPsiMap, imxNativeHpaDef to imxNativeHpaMap),
            EcuPlatform.ME7, label = "ImxPsiBarKpa", profile = null, hack5120 = false
        )
        assertEquals(1200.0, imxAliasSnap.kfldimx!!.xAxis.last(), 1e-4, "Stock KFLDIMX must reject PSI/bar/kPa aliases and pick native 1200 hPa")
        // Verify null-slope PSI alone (xMax < 100) AND 8-bit PSI (slope = 0.1 >= 0.01 yet xMax = 25.5 < 100, pins M103!) are rejected ahead of native hPa:
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-null-psi", listOf(imxNullSlopePsiDef to imxPsiMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = false)
        )
        val imx8BitPsiDef = TableDefinition(
            "KFLDIMX_8BIT_PSI", "8-bit PSI alias",
            AxisDefinition("x", 0x02, 0x10, 2, 8, 1, 2, "PSI", "0.1 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imx8BitPsiMap = Map3d(arrayOf(5.0, 25.5), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        val imxLowBarDef = TableDefinition(
            "KFLDIMX_LOW_BAR", "8-bit bar alias",
            AxisDefinition("x", 0x02, 0x10, 2, 8, 1, 2, "bar", "0.02 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxLowBarMap = Map3d(arrayOf(0.4, 2.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-8bit-psi", listOf(imx8BitPsiDef to imx8BitPsiMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = false),
            "8-bit PSI alias (slope=0.1 >= 0.01, xMax=25.5 < 100) must be rejected by xMax >= 100.0 in stock mode"
        )
        // M38: pin xMax >= 100.0 independently in BOTH 5120 mode (where 0.1 >= 0.055 would match is5120View!) AND stock mode (0.02 < 0.039063!)
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-8bit-psi-5120", listOf(imx8BitPsiDef to imx8BitPsiMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = true),
            "8-bit PSI alias (slope=0.1 >= 0.055, xMax=25.5 < 100) must be rejected by xMax >= 100.0 in 5120 mode"
        )
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-lowbar-stock", listOf(imxLowBarDef to imxLowBarMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = false),
            "Low-slope bar alias (slope=0.02 in 0.01..0.039, xMax=2.0 < 100) must be rejected by xMax >= 100.0 in stock mode"
        )
        // Bug-Hunter #2a: lone prefix KFLDIMX_PSI + non-prefix axis decoy must fall through to non-prefix hPa "Boost I-Regulator Limit (KFLDIMX)"!
        val nonPrefixImxAxisDecoy = TableDefinition(
            "Axis: KFLDIMX X", "Non-prefix axis",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val nonPrefixImxHpaDef = TableDefinition(
            "Boost I-Regulator Limit (KFLDIMX)", "Non-prefix hPa IMX",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val lonePsiFallbackList = listOf(
            imxPsiDef to imxPsiMap,
            nonPrefixImxAxisDecoy to Map3d(arrayOf(200.0, 800.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(99.0, 99.0), arrayOf(99.0, 99.0))),
            nonPrefixImxHpaDef to imxNativeHpaMap
        )
        assertEquals(
            "Boost I-Regulator Limit (KFLDIMX)",
            inspectInEngine("insp-imx-lone-psi-fallback", lonePsiFallbackList, "KFLDIMX", hack5120 = false),
            "Lone prefix KFLDIMX_PSI + 'Axis: KFLDIMX X' must fall through to non-prefix hPa KFLDIMX"
        )
        assertEquals(
            1200.0,
            EcuCalibrationSnapshot.fromMapList(lonePsiFallbackList, EcuPlatform.ME7, label = "LonePsiImxSnap", profile = null, hack5120 = false).kfldimx!!.xAxis.last(),
            1e-4,
            "Snapshot with lone prefix KFLDIMX_PSI must resolve non-prefix hPa KFLDIMX (1200 hPa)"
        )
        // Test-Auditor #3: pin Me7MapCatalog.matchesSymbolName axis/pointer guard in stock mode with native slope!
        val imxStockAxisDecoyDef = TableDefinition(
            "KFLDIMX X axis", "X axis",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-stock-axis-decoy", listOf(imxStockAxisDecoyDef to imxNativeHpaMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = false),
            "matchesSymbolName must reject 'KFLDIMX X axis' decoy even with native hPa slope in stock mode"
        )
        // Verify kPa alone (xMax = 120 >= 100, slope 0.0039 < 0.01) is rejected ahead of native hPa:
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-kpa", listOf(imxKpaDef to imxKpaMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = false)
        )
        // Stock-first ordering with slope-only 5120 view (NO "5120" in tableName) pins (slope >= 0.055) AND list order:
        val imxSlopeOnly5120Def = TableDefinition(
            "KFLDIMX_PHYS", "Physical scale without 5120 tag",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.078125 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val imxPhys2000Map = Map3d(arrayOf(800.0, 2000.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
        assertEquals(
            "KFLDIMX_PHYS",
            inspectInEngine("insp-imx-slope-only-5120", listOf(imxNativeHpaDef to imxNativeHpaMap, imxSlopeOnly5120Def to imxPhys2000Map), "KFLDIMX", hack5120 = true),
            "5120 mode must prefer slope>=0.055 view even when stock precedes it and name omits '5120'"
        )
        // Stock-first ordering with name-only "5120" view (xAxis = null -> slope == null) pins name.contains("5120"):
        val imxNameOnly5120Def = TableDefinition(
            "KFLDIMX (5120)", "Name-only 5120 view", null, null,
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        assertEquals(
            "KFLDIMX (5120)",
            inspectInEngine("insp-imx-name-only-5120", listOf(imxNativeHpaDef to imxNativeHpaMap, imxNameOnly5120Def to imxPhys2000Map), "KFLDIMX", hack5120 = true),
            "5120 mode must prefer name-containing-'5120' view even when stock precedes it and xAxis slope is null"
        )
        // Stock mode with two non-5120 hPa views (higher/null slope first, native 0.039063 second) pins minByOrNull tie-breaker:
        val imxNullSlopeHpaDef = TableDefinition(
            "KFLDIMX_ALT", "Non-5120 hPa null slope", null, null,
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        assertEquals(
            "KFLDIMX",
            inspectInEngine("insp-imx-stock-minslope", listOf(imxNullSlopeHpaDef to imxNativeHpaMap, imxNativeHpaDef to imxNativeHpaMap), "KFLDIMX", hack5120 = false),
            "Stock mode must prefer parseable native-slope hPa KFLDIMX over null-slope hPa candidate"
        )
        // Non-vacuous static sim predicted_wgdc_pct check: include identity KFLDRL + native KFURL/KFPRG so Me7Simulator
        // actually interpolates KFLDIMX (returns ~72% for 1500 hPa axis, NOT placeholder 50.0% and NOT ~46% for doubled 3000 hPa axis!)
        val identityKfldrlDef = TableDefinition(
            "KFLDRL", "Linearization", null, null,
            AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val identityKfldrlMap = Map3d(arrayOf(0.0, 100.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(0.0, 100.0), arrayOf(0.0, 100.0)))
        fun staticWgdc(tag: String, def: TableDefinition): Double = MxTAgentEngine(File(dir, tag)).use { e ->
            e.platform = EcuPlatform.ME7
            e.hack5120 = true
            e.tableDefs = listOf(def, identityKfldrlDef)
            e.mapList = listOf(def to imxBracketPhysMap, identityKfldrlDef to identityKfldrlMap)
            e.callTool("mxt_simulate", buildJsonObject { put("mode", "static"); put("rpm", 4500.0); put("load", 200.0) })["predicted_wgdc_pct"]!!.jsonPrimitive.double
        }
        val exactWgdc = staticWgdc("static-imx-exact", imxAlreadyPhysDef)
        val bracketWgdc = staticWgdc("static-imx-bracket", imxBracketPhysDef)
        assertTrue(exactWgdc > 60.0, "Static sim with KFLDRL+KFLDIMX must evaluate KFLDIMX (>60%, not placeholder 50%), got $exactWgdc")
        assertEquals(
            exactWgdc,
            bracketWgdc,
            1e-6,
            "Static sim predicted_wgdc_pct must agree for exact KFLDIMX and bracketed [KFLDIMX] 5120"
        )

        // Non-prefix descriptive 5120 titles must preserve TableDefinition on fallback paths in Me7MapCatalog.resolveSnapshotExtras;
        // also verify 2D KFLDRQ0/KFLDRQ1 5120 normalization (Z halved + lde doubled) AND symbolPair precedence over 2D LDRQ0S decoy!
        val nonPrefix5120List = listOf(
            TableDefinition(
                "Conversion factor (KFURL)", "5120 display", null, null,
                AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.000003 * X", "X", emptyList())
            ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.18))),
            TableDefinition(
                "Residual gas pressure (KFPRG)", "5120 display", null, null,
                AxisDefinition("z", 0x02, 0x14, 1, 16, 1, 1, "hPa", "0.078125 * X", "X", emptyList())
            ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(140.0))),
            TableDefinition(
                "KFLDRQ0 - LDRPID Q0", "Stock-slope 5120 transposed", null, null,
                AxisDefinition("z", 0x02, 0x16, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0, 350.0), arrayOf(arrayOf(30.0, 38.4), arrayOf(30.0, 38.4))),
            TableDefinition(
                "KFLDRQ1 - LDRPID Q1", "Stock-slope 5120 transposed", null, null,
                AxisDefinition("z", 0x02, 0x17, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0, 350.0), arrayOf(arrayOf(2.0, 2.0), arrayOf(2.0, 2.0))),
            TableDefinition(
                "Boost PID D-gain (KFLDRQ2)", "Stock-slope 5120", null, null,
                AxisDefinition("z", 0x02, 0x18, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(100.0, 350.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(24.0, 24.0), arrayOf(24.0, 24.0))),
            // Decoy mentioning LDRQ0DY placed AHEAD of Bosch-symbol "Dynamic P-gain" ("LDRQ0DY dynamic P")
            // so resolvePid1d's ctx.symbolPair("LDRQ0DY") must win over ctx.nameAnyPair("LDRQ0DY")!
            TableDefinition(
                "Notes mentioning LDRQ0DY", "Decoy text", null, null,
                AxisDefinition("z", 0x02, 0x1E, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(99.0, 99.0))),
            TableDefinition(
                "Dynamic P-gain", "LDRQ0DY dynamic P", null, null,
                AxisDefinition("z", 0x02, 0x20, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(30.0, 30.0))),
            // 2D decoy mentioning LDRQ0S placed AHEAD of real Bosch-symbol scalar "Quasi-stationary P-gain" ("LDRQ0S gain")
            // so SnapshotResolutionContext.symbolPair(requireScalar=true) must win over nameAnyPair!
            TableDefinition(
                "Notes mentioning LDRQ0S", "2D decoy", null, null,
                AxisDefinition("z", 0x02, 0x22, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(1.0, 2.0), arrayOf(1.0, 2.0), arrayOf(arrayOf(99.0, 99.0), arrayOf(99.0, 99.0))),
            TableDefinition(
                "Quasi-stationary P-gain", "LDRQ0S gain", null, null,
                AxisDefinition("z", 0x02, 0x24, 1, 16, 1, 1, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(20.0))),
            // Non-exact "X axis" view ahead of real "Custom TVUB curve" pins !isAxisView(d) in byNameAnyPair contains branch!
            TableDefinition(
                "MY_TVUB_AXIS", "X axis", null, null,
                AxisDefinition("z", 0x02, 0x26, 2, 16, 1, 2, "V", "X", "X", emptyList())
            ) to Map3d(arrayOf(8.0, 14.0), arrayOf(0.0), arrayOf(arrayOf(99.0, 99.0))),
            TableDefinition(
                "Custom TVUB curve", "Battery latency", null, null,
                AxisDefinition("z", 0x02, 0x28, 2, 16, 1, 2, "ms", "0.01 * X", "X", emptyList())
            ) to Map3d(arrayOf(8.0, 14.0), arrayOf(0.0), arrayOf(arrayOf(1.2, 0.8)))
        )
        val nonPrefix5120Snap = EcuCalibrationSnapshot.fromMapList(
            nonPrefix5120List, EcuPlatform.ME7, label = "NonPrefix-5120", profile = null, hack5120 = true
        )
        assertEquals(0.18, nonPrefix5120Snap.kfurl!!.zAxis[0][0], 1e-4, "Non-prefix 0.000003*X KFURL must stay 0.18")
        assertEquals(140.0, nonPrefix5120Snap.kfprg!!.zAxis[0][0], 1e-4, "Non-prefix 0.078125*X KFPRG must stay 140.0")
        assertEquals(19.2, nonPrefix5120Snap.kfldrq0!!.zAxis[0][1], 1e-4, "5120 0.05*X KFLDRQ0 in snapshot must halve Z to 19.2")
        assertEquals(700.0, nonPrefix5120Snap.kfldrq0!!.yAxis.last(), 1e-4, "5120 transposed KFLDRQ0 in snapshot must double Y lde axis to 700.0")
        assertEquals(1.0, nonPrefix5120Snap.kfldrq1!!.zAxis[0][0], 1e-4, "5120 0.05*X KFLDRQ1 in snapshot must halve Z to 1.0")
        assertEquals(700.0, nonPrefix5120Snap.kfldrq1!!.yAxis.last(), 1e-4, "5120 transposed KFLDRQ1 in snapshot must double Y lde axis to 700.0")
        assertEquals(12.0, nonPrefix5120Snap.kfldrq2!!.zAxis[0][0], 1e-4, "Non-prefix 0.05*X KFLDRQ2 must halve Z to 12.0")
        assertEquals(700.0, nonPrefix5120Snap.kfldrq2!!.xAxis.last(), 1e-4, "Non-prefix KFLDRQ2 must double X to 700.0")
        assertEquals(15.0, assertNotNull(nonPrefix5120Snap.ldrq0dy).zAxis[0][0], 1e-4, "symbolPair(LDRQ0DY) must beat decoy and halve to 15.0")
        assertEquals(10.0, assertNotNull(nonPrefix5120Snap.ldrq0s), 1e-4, "symbolPair(LDRQ0S, requireScalar=true) must beat 2D decoy and halve to 10.0")
        assertEquals(1.2, assertNotNull(nonPrefix5120Snap.tvub).zAxis[0][0], 1e-4, "byNameAnyPair must skip 'X axis' decoy MY_TVUB_AXIS")

        // Verify ConfigurationProfile overrides (Bug-Hunter #3 & Spec 3d-v: KFLDHBN, KFURL, KFPRG, KFLDRQ2, LDRQ0DY/1DY/1ST)
        // beat Bosch-prefix fallbacks, AND pin EcuCalibrationSnapshot's !isCodewordOrSwitch / !isAxisView guards in byProfilePair,
        // byName2dPair, byNameAnyPair, and findLdrxn ("LDRXN RPM Axis" / "LDRXN addr")!
        val customProfKfurlDef = TableDefinition(
            "CUSTOM_PROF_KFURL", "Profile mapped factor", null, null,
            AxisDefinition("z", 0x02, 0x30, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
        )
        val customProfKfprgDef = TableDefinition(
            "CUSTOM_PROF_KFPRG", "Profile mapped kfprg", null, null,
            AxisDefinition("z", 0x02, 0x32, 1, 16, 1, 1, "hPa", "0.0390625 * X", "X", emptyList())
        )
        val customProfQ2Def = TableDefinition(
            "CUSTOM_PROF_Q2", "Profile mapped Q2", null, null,
            AxisDefinition("z", 0x02, 0x34, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
        )
        val customProfQ0DyDef = TableDefinition(
            "CUSTOM_PROF_Q0DY", "Profile mapped Q0DY", null, null,
            AxisDefinition("z", 0x02, 0x36, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList())
        )
        val customProfQ1DyDef = TableDefinition(
            "CUSTOM_PROF_Q1DY", "Profile mapped Q1DY", null, null,
            AxisDefinition("z", 0x02, 0x38, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList())
        )
        val customProfQ1StDef = TableDefinition(
            "CUSTOM_PROF_Q1ST", "Profile mapped Q1ST", null, null,
            AxisDefinition("z", 0x02, 0x3A, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList())
        )
        val boschPrefixKfurlDef = TableDefinition("KFURL", "Bosch KFURL", null, null, AxisDefinition("z", 0x02, 0x40, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList()))
        val boschPrefixKfprgDef = TableDefinition("KFPRG", "Bosch KFPRG", null, null, AxisDefinition("z", 0x02, 0x42, 1, 16, 1, 1, "hPa", "0.0390625 * X", "X", emptyList()))
        val boschPrefixQ2Def = TableDefinition("KFLDRQ2", "Bosch Q2", null, null, AxisDefinition("z", 0x02, 0x44, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val boschPrefixQ0DyDef = TableDefinition("LDRQ0DY", "Bosch Q0DY", null, null, AxisDefinition("z", 0x02, 0x46, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val boschPrefixQ1DyDef = TableDefinition("LDRQ1DY", "Bosch Q1DY", null, null, AxisDefinition("z", 0x02, 0x48, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val boschPrefixQ1StDef = TableDefinition("LDRQ1ST", "Bosch Q1ST", null, null, AxisDefinition("z", 0x02, 0x4A, 2, 16, 1, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val hbn8BitDef = TableDefinition("KFLDHBN", "8-bit ratio", null, null, AxisDefinition("z", 0, 0x31, 4, 8, 2, 2, "-", "0.015625 * X", "X", emptyList()))
        val hbn16BitDef = TableDefinition("KFLDHBN (16bit)", "16-bit ratio", null, null, AxisDefinition("z", 0, 0x33, 4, 16, 2, 2, "-", "0.0001 * X", "X", emptyList()))
        val customProfQ0Def = TableDefinition("CUSTOM_PROF_Q0", "Profile mapped Q0", null, null, AxisDefinition("z", 0x02, 0x35, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val customProfQ1Def = TableDefinition("CUSTOM_PROF_Q1", "Profile mapped Q1", null, null, AxisDefinition("z", 0x02, 0x37, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val customProfImxDef = TableDefinition(
            "CUSTOM_PROF_IMX", "Custom I-Limit",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x39, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val boschPrefixQ0Def = TableDefinition("KFLDRQ0", "Bosch Q0", null, null, AxisDefinition("z", 0x02, 0x45, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val boschPrefixQ1Def = TableDefinition("KFLDRQ1", "Bosch Q1", null, null, AxisDefinition("z", 0x02, 0x47, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList()))
        val profOverrideMaps = listOf(
            boschPrefixKfurlDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.20))),
            customProfKfurlDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.24))),
            boschPrefixKfprgDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(50.0))),
            customProfKfprgDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(85.0))),
            imxNativeHpaDef to Map3d(arrayOf(400.0, 1200.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(50.0, 50.0), arrayOf(50.0, 50.0))),
            customProfImxDef to Map3d(arrayOf(400.0, 1200.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(85.0, 85.0), arrayOf(85.0, 85.0))),
            boschPrefixQ0Def to Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0))),
            customProfQ0Def to Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(38.0, 38.0), arrayOf(38.0, 38.0))),
            boschPrefixQ1Def to Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0))),
            customProfQ1Def to Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(26.0, 26.0), arrayOf(26.0, 26.0))),
            boschPrefixQ2Def to Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0))),
            customProfQ2Def to Map3d(arrayOf(100.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(32.0, 32.0), arrayOf(32.0, 32.0))),
            boschPrefixQ0DyDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0))),
            customProfQ0DyDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(44.0, 44.0))),
            boschPrefixQ1DyDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0))),
            customProfQ1DyDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(28.0, 28.0))),
            boschPrefixQ1StDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(10.0, 10.0))),
            customProfQ1StDef to Map3d(arrayOf(2000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(18.0, 18.0))),
            hbn8BitDef to Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(2.2, 2.2), arrayOf(2.2, 2.2))),
            hbn16BitDef to Map3d(arrayOf(10.0, 30.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(3.4, 3.4), arrayOf(3.4, 3.4))),
            // Bug-Hunter #4 + Spec-Auditor: EcuCalibrationSnapshot.isAxisView must reject "LDRXN RPM Axis", "LDRXN addr",
            // "LDRXN x nmot_w", "LDRXN y nmot_w", AND "Axis: KFPBRK" (via byName2dPair)!
            TableDefinition("LDRXN RPM Axis", "", null, null, AxisDefinition("z", 0x02, 0x50, 2, 16, 1, 2, "rpm", "0.25 * X", "X", emptyList())) to Map3d(arrayOf(2000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(2000.0, 6500.0))),
            TableDefinition("LDRXN addr", "", null, null, AxisDefinition("z", 0x02, 0x52, 2, 16, 1, 2, "-", "X", "X", emptyList())) to Map3d(arrayOf(2000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(999.0, 999.0))),
            TableDefinition("LDRXN x nmot_w", "", null, null, AxisDefinition("z", 0x02, 0x53, 2, 16, 1, 2, "rpm", "0.25 * X", "X", emptyList())) to Map3d(arrayOf(2000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(3333.0, 4444.0))),
            TableDefinition("LDRXN y nmot_w", "", null, null, AxisDefinition("z", 0x02, 0x54, 2, 16, 1, 2, "rpm", "0.25 * X", "X", emptyList())) to Map3d(arrayOf(2000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(5555.0, 6666.0))),
            TableDefinition("[LDRXN] - Max specified load", "Max load", null, null, AxisDefinition("z", 0x02, 0x56, 2, 16, 1, 2, "-", "0.023438 * X", "X", emptyList())) to Map3d(arrayOf(2000.0, 6500.0), arrayOf(0.0), arrayOf(arrayOf(150.0, 190.0))),
            TableDefinition("Axis: KFPBRK", "Shared axis view", null, null, AxisDefinition("z", 0x02, 0x58, 4, 16, 2, 2, "rpm", "0.25 * X", "X", emptyList())) to Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(9.99, 9.99), arrayOf(9.99, 9.99))),
            TableDefinition("Cylinder Charge Factor (KFPBRK)", "Real 2D KFPBRK", null, null, AxisDefinition("z", 0x02, 0x5C, 4, 16, 2, 2, "-", "0.0000305176 * X", "X", emptyList())) to Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(1.03, 1.03), arrayOf(1.03, 1.03))),
        )
        val profOverrideSnap = EcuCalibrationSnapshot.fromMapList(
            profOverrideMaps,
            EcuPlatform.ME7,
            label = "ProfilePairSnap",
            profile = ConfigurationProfile(
                name = "CustomProf",
                mapDefinitions = mapOf(
                    "KFURL" to MapDefinitionRef("CUSTOM_PROF_KFURL", "Profile mapped factor", "%/hPa"),
                    "KFPRG" to MapDefinitionRef("CUSTOM_PROF_KFPRG", "Profile mapped kfprg", "hPa"),
                    "KFLDIMX" to MapDefinitionRef("CUSTOM_PROF_IMX", "Custom I-Limit", "%"),
                    "KFLDRQ0" to MapDefinitionRef("CUSTOM_PROF_Q0", "Profile mapped Q0", "%/hPa"),
                    "KFLDRQ1" to MapDefinitionRef("CUSTOM_PROF_Q1", "Profile mapped Q1", "%/hPa"),
                    "KFLDRQ2" to MapDefinitionRef("CUSTOM_PROF_Q2", "Profile mapped Q2", "%/hPa"),
                    "LDRQ0DY" to MapDefinitionRef("CUSTOM_PROF_Q0DY", "Profile mapped Q0DY", "%/hPa"),
                    "LDRQ1DY" to MapDefinitionRef("CUSTOM_PROF_Q1DY", "Profile mapped Q1DY", "%/hPa"),
                    "LDRQ1ST" to MapDefinitionRef("CUSTOM_PROF_Q1ST", "Profile mapped Q1ST", "%/hPa"),
                    "KFLDHBN" to MapDefinitionRef("KFLDHBN (16bit)", "16-bit ratio", "-"),
                )
            ),
            hack5120 = true
        )
        assertEquals(0.12, profOverrideSnap.kfurl!!.zAxis[0][0], 1e-4, "ConfigurationProfile KFURL override must beat Bosch-prefix KFURL (0.24 -> 0.12)")
        assertEquals(170.0, profOverrideSnap.kfprg!!.zAxis[0][0], 1e-4, "ConfigurationProfile KFPRG override must beat Bosch-prefix KFPRG (85 -> 170)")
        assertEquals(85.0, profOverrideSnap.kfldimx!!.zAxis[0][0], 1e-4, "ConfigurationProfile custom KFLDIMX override must beat stock KFLDIMX (85 vs 50)")
        assertEquals(19.0, profOverrideSnap.kfldrq0!!.zAxis[0][0], 1e-4, "ConfigurationProfile KFLDRQ0 override must beat Bosch-prefix KFLDRQ0 (38 -> 19)")
        assertEquals(13.0, profOverrideSnap.kfldrq1!!.zAxis[0][0], 1e-4, "ConfigurationProfile KFLDRQ1 override must beat Bosch-prefix KFLDRQ1 (26 -> 13)")
        assertEquals(16.0, profOverrideSnap.kfldrq2!!.zAxis[0][0], 1e-4, "ConfigurationProfile KFLDRQ2 override must beat Bosch-prefix KFLDRQ2 (32 -> 16)")
        assertEquals(22.0, profOverrideSnap.ldrq0dy!!.zAxis[0][0], 1e-4, "ConfigurationProfile LDRQ0DY override must beat Bosch-prefix LDRQ0DY (44 -> 22)")
        assertEquals(14.0, profOverrideSnap.ldrq1dy!!.zAxis[0][0], 1e-4, "ConfigurationProfile LDRQ1DY override must beat Bosch-prefix LDRQ1DY (28 -> 14)")
        assertEquals(9.0, profOverrideSnap.ldrq1st!!.zAxis[0][0], 1e-4, "ConfigurationProfile LDRQ1ST override must beat Bosch-prefix LDRQ1ST (18 -> 9)")
        assertEquals(3.4, assertNotNull(profOverrideSnap.kfldhbnAt(3500.0, 20.0)), 1e-4, "ConfigurationProfile KFLDHBN (16bit) override must beat 8-bit KFLDHBN")
        assertTrue(assertNotNull(profOverrideSnap.ldrxnAt(4250.0)) in 160.0..180.0, "findLdrxn must ignore 'LDRXN RPM Axis'/'LDRXN addr'/'LDRXN x/y nmot_w' and return ~170%, got ${profOverrideSnap.ldrxnAt(4250.0)}")
        assertEquals(1.03, assertNotNull(profOverrideSnap.kfpbrk).zAxis[0][0], 1e-4, "byName2dPair must reject 'Axis: KFPBRK' via isAxisView and pick real KFPBRK")

        // M71 reverse direction: default ME7 MBox profile ("KFLDIMX" -> "KFLDIMX") MUST still let resolveKfldimx
        // disambiguate dual-view same-name "KFLDIMX" tables (5120 2000 hPa first, stock 1000 hPa second) in stock mode!
        val sameName5120ImxDef = TableDefinition(
            "KFLDIMX", "5120 view",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.078125 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val sameNameStockImxDef = TableDefinition(
            "KFLDIMX", "Stock view",
            AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
        )
        val defaultProfDualSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(
                sameName5120ImxDef to Map3d(arrayOf(800.0, 2000.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0))),
                sameNameStockImxDef to Map3d(arrayOf(400.0, 1000.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 80.0), arrayOf(45.0, 85.0)))
            ),
            EcuPlatform.ME7, label = "DefaultProfDualImx", hack5120 = false
        )
        assertEquals(1000.0, defaultProfDualSnap.kfldimx!!.xAxis.last(), 1e-4, "Default MBox profile must still let resolveKfldimx pick native 1000 hPa in stock mode")

        // Test-Auditor #4: Me7MapCatalog.resolveSnapshotExtras must honor selectedMaps (Setup slots) for KFURL, KFPRG, KFLDIMX, KFLDRQ0/1/2!
        val slotOverrideSnap = EcuCalibrationSnapshot.fromMapList(
            profOverrideMaps,
            EcuPlatform.ME7,
            label = "SetupSlotSnap",
            profile = null,
            hack5120 = true,
            selectedMaps = mapOf(
                CalibrationMapSlot.KFURL.storageKey to MapAssignment("CUSTOM_PROF_KFURL", "Profile mapped factor", "%/hPa"),
                CalibrationMapSlot.KFPRG.storageKey to MapAssignment("CUSTOM_PROF_KFPRG", "Profile mapped kfprg", "hPa"),
                CalibrationMapSlot.KFLDIMX.storageKey to MapAssignment("CUSTOM_PROF_IMX", "Custom I-Limit", "%"),
                CalibrationMapSlot.KFLDRQ0.storageKey to MapAssignment("CUSTOM_PROF_Q0", "Profile mapped Q0", "%/hPa"),
                CalibrationMapSlot.KFLDRQ1.storageKey to MapAssignment("CUSTOM_PROF_Q1", "Profile mapped Q1", "%/hPa"),
                CalibrationMapSlot.KFLDRQ2.storageKey to MapAssignment("CUSTOM_PROF_Q2", "Profile mapped Q2", "%/hPa"),
            )
        )
        assertEquals(0.12, slotOverrideSnap.kfurl!!.zAxis[0][0], 1e-4, "selectedMaps[KFURL] must override snapshot KFURL")
        assertEquals(170.0, slotOverrideSnap.kfprg!!.zAxis[0][0], 1e-4, "selectedMaps[KFPRG] must override snapshot KFPRG")
        assertEquals(85.0, slotOverrideSnap.kfldimx!!.zAxis[0][0], 1e-4, "selectedMaps[KFLDIMX] must override snapshot KFLDIMX")
        assertEquals(19.0, slotOverrideSnap.kfldrq0!!.zAxis[0][0], 1e-4, "selectedMaps[KFLDRQ0] must override snapshot KFLDRQ0")
        assertEquals(13.0, slotOverrideSnap.kfldrq1!!.zAxis[0][0], 1e-4, "selectedMaps[KFLDRQ1] must override snapshot KFLDRQ1")
        assertEquals(16.0, slotOverrideSnap.kfldrq2!!.zAxis[0][0], 1e-4, "selectedMaps[KFLDRQ2] must override snapshot KFLDRQ2")

        // Pin all 7 snapshot helper guards directly on maps without ME7 catalog interception (KFMIRL, KFPBRK, KFLDRL, KFZWOP, TVUB):
        val dec2x2 = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(999.0, 999.0), arrayOf(999.0, 999.0)))
        val real180 = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(180.0, 180.0), arrayOf(180.0, 180.0)))
        val real102 = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.02, 1.02), arrayOf(1.02, 1.02)))
        val real45 = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(45.0, 45.0), arrayOf(45.0, 45.0)))
        val real25 = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(25.0, 25.0), arrayOf(25.0, 25.0)))
        val z16 = AxisDefinition("z", 0x02, 0x50, 4, 16, 2, 2, "%", "0.01 * X", "X", emptyList())
        val guardProfSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(
                // M8: byProfilePair exact codeword rejection ("CW_KFMIRL") -> falls back to real "KFMIRL"
                TableDefinition("CW_KFMIRL", "Exact desc", null, null, z16) to dec2x2,
                TableDefinition("KFMIRL", "Real load", null, null, z16) to real180,
                // M10a: byProfilePair case-insensitive fallback codeword rejection ("cw_kfpbrk") -> falls back to real "KFPBRK"
                TableDefinition("cw_kfpbrk", "Different desc", null, null, z16.copy(unit = "-")) to dec2x2,
                TableDefinition("KFPBRK", "Real kfpbrk", null, null, z16.copy(unit = "-")) to real102,
                // M9: byProfilePair exact axis-view rejection ("KFZWOP" with empty profile desc) -> skips "X axis"
                TableDefinition("KFZWOP", "X axis", null, null, z16) to dec2x2,
                TableDefinition("KFZWOP", "Real kfzwop", null, null, z16) to real25,
                // M10b: byProfilePair fallback axis-view rejection ("kfldrl" case/desc mismatch) -> skips "Y axis"
                TableDefinition("kfldrl", "Y axis", null, null, z16) to dec2x2,
                TableDefinition("kfldrl", "Other desc", null, null, z16) to real45,
            ),
            EcuPlatform.ME7,
            label = "ProfileGuardSnap",
            profile = ConfigurationProfile(
                name = "GuardProf",
                mapDefinitions = mapOf(
                    "KFMIRL" to MapDefinitionRef("CW_KFMIRL", "Exact desc", "%"),
                    "KFPBRK" to MapDefinitionRef("CW_KFPBRK", "Wanted desc", "-"),
                    "KFZWOP" to MapDefinitionRef("KFZWOP", "", "%"),
                    "KFLDRL" to MapDefinitionRef("KFLDRL", "Wanted desc", "%"),
                )
            )
        )
        assertEquals(180.0, guardProfSnap.kfmirl!!.zAxis[0][0], 1e-4, "byProfilePair exact must reject CW_KFMIRL codeword decoy")
        assertEquals(1.02, guardProfSnap.kfpbrk!!.zAxis[0][0], 1e-4, "byProfilePair fallback must reject cw_kfpbrk codeword decoy")
        assertEquals(25.0, guardProfSnap.kfzwop!!.zAxis[0][0], 1e-4, "byProfilePair exact must reject KFZWOP 'X axis' decoy")
        assertEquals(45.0, guardProfSnap.kfldrl!!.zAxis[0][0], 1e-4, "byProfilePair fallback must reject kfldrl 'Y axis' decoy")

        // M11a (byName2dPair exact), M11b (byName2dPair contains), M12a (byNameAnyPair exact) axis-view rejection:
        val guardNameSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(
                TableDefinition("KFMIRL", "X axis", null, null, z16) to dec2x2,
                TableDefinition("KFMIRL", "Real exact", null, null, z16) to real180,
                TableDefinition("MY_KFPBRK_AXIS", "Y axis", null, null, z16.copy(unit = "-")) to dec2x2,
                TableDefinition("MY_KFPBRK_MAP", "Real contains", null, null, z16.copy(unit = "-")) to real102,
                TableDefinition("TVUB", "X axis", null, null, z16.copy(unit = "ms", rowCount = 1)) to Map3d(arrayOf(8.0, 14.0), arrayOf(0.0), arrayOf(arrayOf(99.0, 99.0))),
                TableDefinition("TVUB", "Real exact TVUB", null, null, z16.copy(unit = "ms", rowCount = 1)) to Map3d(arrayOf(8.0, 14.0), arrayOf(0.0), arrayOf(arrayOf(1.25, 0.85))),
            ),
            EcuPlatform.ME7, label = "NameGuardSnap", profile = null
        )
        assertEquals(180.0, guardNameSnap.kfmirl!!.zAxis[0][0], 1e-4, "byName2dPair exact must reject 'X axis' decoy")
        assertEquals(1.02, guardNameSnap.kfpbrk!!.zAxis[0][0], 1e-4, "byName2dPair contains must reject 'Y axis' decoy")
        assertEquals(1.25, guardNameSnap.tvub!!.zAxis[0][0], 1e-4, "byNameAnyPair exact must reject 'X axis' decoy")

        // M19 (Spec 3h): transposed 5120 KFLDRQ2 with already-physical 20.0*X yAxis slope must NOT double Y-axis!
        val physTransposedQ2Def = TableDefinition(
            "KFLDRQ2", "Transposed physical 20*X lde Y-axis",
            AxisDefinition("x", 0x02, 0x32, 2, 16, 1, 2, "rpm", "40.0 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x34, 2, 16, 2, 1, "hPa", "20.0 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x36, 4, 16, 2, 2, "%/hPa", "0.025 * X", "X", emptyList())
        )
        val physTransposedQ2Snap = EcuCalibrationSnapshot.fromMapList(
            listOf(physTransposedQ2Def to Map3d(arrayOf(2000.0, 5000.0), arrayOf(100.0, 350.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))),
            EcuPlatform.ME7, label = "PhysTransposedQ2", profile = null, hack5120 = true
        )
        assertEquals(350.0, physTransposedQ2Snap.kfldrq2!!.yAxis.last(), 1e-4, "Transposed 20.0*X physical KFLDRQ2 Y-axis must not double to 700 hPa")

        val physSlopeQ2Def = TableDefinition(
            "KFLDRQ2", "Already-physical 20*X lde axis",
            AxisDefinition("x", 0x02, 0x32, 2, 16, 1, 2, "hPa", "20.0 * X", "X", emptyList()),
            AxisDefinition("y", 0x02, 0x34, 2, 16, 2, 1, "rpm", "40.0 * X", "X", emptyList()),
            AxisDefinition("z", 0x02, 0x36, 4, 16, 2, 2, "%/hPa", "0.025 * X", "X", emptyList())
        )
        val physSlopeQ2Snap = EcuCalibrationSnapshot.fromMapList(
            listOf(physSlopeQ2Def to Map3d(arrayOf(100.0, 400.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))),
            EcuPlatform.ME7, label = "PhysSlopeQ2", profile = null, hack5120 = true
        )
        assertEquals(400.0, physSlopeQ2Snap.kfldrq2!!.xAxis.last(), 1e-4, "20.0*X physical KFLDRQ2 X-axis must not double to 800 hPa")
        val nonRpmXAxisQ2Def = TableDefinition(
            "KFLDRQ2", "Non-RPM X-axis guard", null, null,
            AxisDefinition("z", 0x02, 0x38, 4, 16, 2, 2, "%/hPa", "0.025 * X", "X", emptyList())
        )
        val nonRpmXAxisQ2Snap = EcuCalibrationSnapshot.fromMapList(
            listOf(nonRpmXAxisQ2Def to Map3d(arrayOf(200.0, 800.0), arrayOf(100.0, 350.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))),
            EcuPlatform.ME7, label = "NonRpmXQ2", profile = null, hack5120 = true
        )
        assertEquals(350.0, nonRpmXAxisQ2Snap.kfldrq2!!.yAxis.last(), 1e-4, "KFLDRQ2 with xMax<=1000 must not double Y-axis")

        // Stock-only 5120 XDF with annotated names ([KFURL], [KFPRG], KFLDRQ2 (AR ...)): auto-detects 5120,
        // halves KFURL Z, doubles KFPRG Z, halves stock-slope KFLDRQ2 Z, and doubles halved KFLDRQ2 X-axis!
        val annotated5120List = listOf(
            TableDefinition(
                "[KFURL] Conversion factor", "Native slope KFURL", null, null,
                AxisDefinition("z", 0x02, 0x40, 4, 16, 2, 2, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
            ) to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(0.212, 0.212), arrayOf(0.212, 0.212))),
            TableDefinition(
                "[KFPRG] Residual gas", "Native slope KFPRG", null, null,
                AxisDefinition("z", 0x02, 0x48, 4, 16, 2, 2, "hPa", "0.0390625 * X", "X", emptyList())
            ) to Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0, 20.0), arrayOf(arrayOf(70.0, 70.0), arrayOf(70.0, 70.0))),
            TableDefinition(
                "KFLDRQ2 (AR 27C02)", "Stock-slope 5120 KFLDRQ2", null, null,
                AxisDefinition("z", 0x02, 0x50, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
            ) to Map3d(arrayOf(100.0, 350.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(25.0, 25.0), arrayOf(25.0, 25.0)))
        )
        val annotated5120Snap = EcuCalibrationSnapshot.fromMapList(
            annotated5120List, EcuPlatform.ME7, label = "Annotated-5120", profile = null
        )
        assertEquals(0.106, annotated5120Snap.kfurl!!.zAxis[0][0], 1e-4, "[KFURL] must halve to physical 0.106 %/hPa")
        assertEquals(140.0, annotated5120Snap.kfprg!!.zAxis[0][0], 1e-4, "[KFPRG] must double to physical 140 hPa")
        assertEquals(12.5, annotated5120Snap.kfldrq2!!.zAxis[0][0], 1e-4, "Stock-slope 5120 KFLDRQ2 Z must halve to 12.5")
        assertEquals(700.0, annotated5120Snap.kfldrq2!!.xAxis.last(), 1e-4, "Halved 5120 KFLDRQ2 X-axis must double to 700 hPa")

        // RAM-pointer lamfa_w addr Lean before [LAMFA] via MxTAgentEngine & snapshot
        val lamfaPtrDef = TableDefinition(
            tableName = "lamfa_w addr Lean",
            tableDescription = "ASM RAM pointer",
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition(
                id = "z", type = 0x01, address = 0x10, indexCount = 2, sizeBits = 8,
                rowCount = 1, columnCount = 2, unit = "", equation = "X", varId = "X", axisValues = emptyList()
            )
        )
        val lamfaPtrMap = Map3d(arrayOf(0.0, 1.0), arrayOf(0.0), arrayOf(arrayOf(-52.0, 0.0)))
        MxTAgentEngine(File(dir, "lamfa-ptr-store")).use { ptrEng ->
            ptrEng.platform = EcuPlatform.ME7
            ptrEng.tableDefs = listOf(lamfaPtrDef, lamfaRealDef)
            ptrEng.mapList = listOf(lamfaPtrDef to lamfaPtrMap, lamfaRealDef to lamfaRealMap)
            val lamfaInsp = ptrEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "LAMFA") })
            assertEquals("[LAMFA] - Driver requested Lambda", lamfaInsp["name"]!!.jsonPrimitive.content)
        }
        val lamfaSnap = EcuCalibrationSnapshot.fromMapList(
            listOf(lamfaPtrDef to lamfaPtrMap, lamfaRealDef to lamfaRealMap),
            EcuPlatform.ME7, label = "PtrGuard", profile = null
        )
        assertEquals(0.85, lamfaSnap.lamfa!!.zAxis[1][1], 1e-6)
        verifyMe75120WdkugdnAndOptimizer(dir, xdf, stockBin, bin5120)
    }

    private fun verifyMe75120WdkugdnAndOptimizer(dir: File, xdf: File, stockBin: File, bin5120: File) {
        // Stock vs 5120 canonical map consistency via MxTAgentEngine: PID gains switch 0.05*X vs 0.025*X,
        // KFURL/KFPRG retain exact native Bosch scale, and WDKUGDN agrees across stock and 5120 BINs!
        fun inspectEq(eng: MxTAgentEngine, name: String): String =
            eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", name) })["equation"]!!.jsonPrimitive.content

        val stockWdk = MxTAgentEngine(File(dir, "wdk-stock")).use { eng ->
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", stockBin.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            for (pidName in listOf("KFLDRQ2", "LDRQ0DY", "LDRQ1DY", "LDRQ1ST", "LDRQ0S")) {
                assertTrue(inspectEq(eng, pidName).contains("0.05"), "Stock $pidName must resolve 0.05*X, got ${inspectEq(eng, pidName)}")
            }
            assertTrue(inspectEq(eng, "KFURL").contains("0.00000457"), "Stock KFURL must resolve native 0.00000457*X")
            assertTrue(inspectEq(eng, "KFPRG").contains("0.03906"), "Stock KFPRG must resolve native 0.03906*X")
            eng.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "wdkugdn") })
        }
        val hackWdk = MxTAgentEngine(File(dir, "wdk-5120")).use { eng ->
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin5120.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            for (pidName in listOf("KFLDRQ2", "LDRQ0DY", "LDRQ1DY", "LDRQ1ST", "LDRQ0S")) {
                assertTrue(inspectEq(eng, pidName).contains("0.025"), "5120 $pidName must resolve 0.025*X, got ${inspectEq(eng, pidName)}")
            }
            assertTrue(inspectEq(eng, "KFURL").contains("0.00000457"), "5120 KFURL must keep exact native slope rather than rounded 0.000003*X alias")
            assertTrue(inspectEq(eng, "KFPRG").contains("0.03906"), "5120 KFPRG must keep exact native slope matching KFURL")
            eng.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "wdkugdn") })
        }
        assertTrue(stockWdk["ok"]!!.jsonPrimitive.boolean && hackWdk["ok"]!!.jsonPrimitive.boolean)
        val sVals = stockWdk["suggested_wdkugdn"]!!.jsonArray.map { it.jsonPrimitive.double }
        val hVals = hackWdk["suggested_wdkugdn"]!!.jsonArray.map { it.jsonPrimitive.double }
        // Independent physical bounds on Bosch 551M WDKUGDN choked throttle angle vs RPM (low RPM small angle, high RPM large angle)
        assertTrue(sVals.size >= 8, "WDKUGDN curve must have >= 8 RPM points, got ${sVals.size}")
        assertTrue(sVals.first() in 1.0..15.0, "Low-RPM WDKUGDN throttle angle must be in 1..15 deg, got ${sVals.first()}")
        assertTrue(sVals.last() in 30.0..100.0, "High-RPM WDKUGDN throttle angle must be in 30..100 deg, got ${sVals.last()}")
        assertEquals(sVals.size, hVals.size)
        for (i in sVals.indices) {
            assertEquals(sVals[i], hVals[i], 0.5, "5120 WDKUGDN[$i] must match stock (${sVals[i]} vs ${hVals[i]}), not inflate +31%")
        }

        // 5120 mxt_optimize:
        // (1) Raw halved-pressure 5120 tracking log updates KFLDIMX col 5 (350 hPa ECU = 700 mbar phys) at literal BIN offsets
        //     while preserving native KFLDIMX X-axis bytes (0x12B26) and native pendingProposals["KFLDIMX"].
        // (2) Overshooting 5120 pull triggers real PidGainOptimizer KFLDRQ2 edits: verifies log-triggered switch to 0.025*X,
        //     single-view 0.05*X Z-halving + 2x write-back denormalization + physical maxEncodable scaling, AND transposed KFLDRQ2!
        fun write5120Log(file: File, pressureScale: Double, overshootMbar: Double = 0.0, wgdcPct: Double = 55.0) {
            val sb = StringBuilder()
            sb.appendLine("TimeStamp, nmot, wdkba, rl_w, rlsol_w, rlmax_w, pvdks_w, pssol_w, plsol, pus_w, ldtvm, tans, tmot, gangi, mshfm_w")
            sb.appendLine("sec, rpm, %, %, %, %, mbar, mbar, mbar, mbar, %, C, C, gear, g/s")
            sb.appendLine("\"TIME\",\"EngineSpeed\",\"ThrottlePlateAngle\",\"EngineLoad\",\"EngineLoadRequested\",\"EngineLoadCorrected\",\"BoostPressureActual\",\"BoostPressureDesired\",\"BoostPressureDesired\",\"BaroPressure\",\"WastegateDutyCycle\",\"IntakeAirTemperature\",\"CoolantTemperature\",\"SelectedGear\",\"MassAirFlow\"")
            val points = listOf(
                Triple(3600.0, 155.0, 1713.0),
                Triple(4200.0, 170.0, 1863.0),
                Triple(4800.0, 185.0, 2013.0)
            )
            var t = 0.0
            var idx = 0
            for ((rpmBase, load, physP) in points) {
                for (k in 0 until 8) {
                    val rpm = rpmBase + k * 25.0
                    val actualPhys = if (overshootMbar < 0.0 || idx >= 2) physP + overshootMbar else physP
                    val loggedReq = physP * pressureScale
                    val loggedAct = actualPhys * pressureScale
                    val loggedBaro = 1013.0 * pressureScale
                    val maf = 120.0 + t * 40.0
                    sb.appendLine(
                        "%.2f, %.1f, 100.0, %.2f, %.2f, %.2f, %.2f, %.2f, %.2f, %.2f, %.1f, 20.0, 90.0, 3, %.1f"
                            .format(java.util.Locale.ROOT, t, rpm, load, load, load, loggedAct, loggedReq, loggedReq, loggedBaro, wgdcPct, maf)
                    )
                    t += 0.1
                    idx++
                }
            }
            file.writeText(sb.toString())
        }
        val raw5120Log = File(dir, "raw_5120_pull.csv").also { write5120Log(it, 0.5) }
        val raw5120OvershootLog = File(dir, "raw_5120_overshoot.csv").also { write5120Log(it, 0.5, overshootMbar = 160.0) }
        val phys5120Log = File(dir, "phys_5120_pull.csv").also { write5120Log(it, 1.0) }
        val bin5120Copy = bin5120.copyTo(File(dir, "bin5120_opt_copy.bin"), overwrite = true)

        // Literal public 8D0907551M-20190711.xdf KFLDIMX offsets:
        // X-axis: 0x12B26, 8 x u16 LE = 16 bytes (0.039063 * X hPa)
        // Z-axis: 0x1D65C, 16x8 x u16 LE (0.005 * X %, col 5 at 0x1D65C + (r*8 + 5)*2)
        val imxXAddr = 0x12B26
        val imxXLen = 16
        val imxZAddr = 0x1D65C
        val rawImxResult = MxTAgentEngine(File(dir, "opt-raw-5120-imx")).use { eng ->
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin5120Copy.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            eng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            val draftBin = assertNotNull(eng.writableDraftBin())
            val bytesBefore = draftBin.readBytes()
            val imxXBytesBefore = bytesBefore.copyOfRange(imxXAddr, imxXAddr + imxXLen)
            val col5CountsBefore = IntArray(16) { r ->
                val off = imxZAddr + (r * 8 + 5) * 2
                (bytesBefore[off].toInt() and 0xFF) or ((bytesBefore[off + 1].toInt() and 0xFF) shl 8)
            }

            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120Log.absolutePath)) })
            })
            val res = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("boost_control_mode", "BOSCH")
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDIMX")) })
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Raw 5120 optimize failed: $res")
            assertTrue(res["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
            val bytesAfter = draftBin.readBytes()
            assertTrue(
                imxXBytesBefore.contentEquals(bytesAfter.copyOfRange(imxXAddr, imxXAddr + imxXLen)),
                "5120 KFLDIMX write-back must preserve native ECU X-axis bytes at 0x12B26 (not double breakpoints on disk)"
            )
            // Verify raw disk bytes in col 5 (350 hPa ECU = 700 mbar physical) changed (delta > 100 counts = 0.5%)
            val col5Changed = (0 until 16).any { r ->
                val off = imxZAddr + (r * 8 + 5) * 2
                val afterCnt = (bytesAfter[off].toInt() and 0xFF) or ((bytesAfter[off + 1].toInt() and 0xFF) shl 8)
                abs(afterCnt - col5CountsBefore[r]) > 100
            }
            assertTrue(col5Changed, "700 mbar physical tracking samples must update raw KFLDIMX col 5 bytes at 0x1D65C+(r*8+5)*2")
            // pendingProposals["KFLDIMX"] must also hold denormalized native ECU X-axis (<= 550 hPa, not doubled 1000 hPa)
            val imxProp = assertNotNull(eng.pendingProposals["KFLDIMX"])
            assertTrue(
                imxProp.second.xAxis.last() in 450.0..550.0,
                "pendingProposals['KFLDIMX'] must hold native ECU X-axis (~500 hPa), got ${imxProp.second.xAxis.last()}"
            )
            res
        }
        assertFalse(rawImxResult["dominant_error"]!!.jsonPrimitive.content.contains("PSSOL", ignoreCase = true))
        assertTrue(rawImxResult["mean_abs_boost_error_mbar"]!!.jsonPrimitive.double < 20.0)

        fun assertGainView(bin: File, log: File, binary: CalibrationPlatform, expectedEquation: String) =
            MxTAgentEngine(File(dir, "opt-${bin.nameWithoutExtension}-${log.nameWithoutExtension}")).use { eng ->
                eng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", bin.absolutePath)
                    put("definition_path", xdf.absolutePath)
                    put("platform", "ME7")
                })
                assertEquals(binary, eng.binaryPlatform)
                assertFalse(eng.hack5120, "This case has no saved 5120 override")
                eng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load")
                    put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
                })
                val res = eng.callTool("mxt_optimize", buildJsonObject {
                    put("kfldimx_from_steady_duty", true)
                    put("dry_run", true)
                })
                assertTrue(res["ok"]!!.jsonPrimitive.boolean, "$res")
                val q2Prop = assertNotNull(eng.pendingProposals["KFLDRQ2"], "The overshooting pull must produce a KFLDRQ2 proposal")
                assertTrue(
                    q2Prop.first.zAxis.equation.contains(expectedEquation),
                    "The KFLDRQ2 view must use $expectedEquation * X, got ${q2Prop.first.zAxis.equation}"
                )
            }

        // A conclusive stock BIN uses its own gain scale even with a half-pressure log.
        assertGainView(stockBin, raw5120OvershootLog, CalibrationPlatform.STOCK, "0.05")

        // A halved DSLGRAD on stock pressure maps makes the BIN inconclusive. The same overshoot
        // then selects between the two gain views based on the log's own barometer.
        val partialConversion = File(dir, "stock-with-halved-dslgrad.bin")
        partialConversion.writeBytes(stockBin.readBytes().apply {
            val offset = 0x13DEC
            val native = (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)
            val half = native / 2
            this[offset] = half.toByte()
            this[offset + 1] = (half ushr 8).toByte()
        })
        val fullPressureOvershoot = File(dir, "physical_overshoot.csv").also {
            write5120Log(it, 1.0, overshootMbar = 160.0)
        }
        assertGainView(partialConversion, raw5120OvershootLog, CalibrationPlatform.CANNOT_TELL, "0.025")
        assertGainView(partialConversion, fullPressureOvershoot, CalibrationPlatform.CANNOT_TELL, "0.05")

        // Single-view native 0.05*X KFLDRQ2 on 5120 BIN with overshooting pull:
        // (a) PID analysis halves Z-gain (25.000 max D-gain warning, not 50.000);
        // (b) Write-back denormalizer doubles suggested Z back to native 0.05*X scale (maxZ > 45.0, not halved ~25.0);
        // (c) Physical maxEncodable scaling (0.5x) prevents BinWriter overflow when an 8-bit 0.05*X ceiling is tight!
        val bin5120Q2Copy = bin5120.copyTo(File(dir, "bin5120_q2_copy.bin"), overwrite = true)
        MxTAgentEngine(File(dir, "opt-single-view-q2-5120")).use { eng ->
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin5120Q2Copy.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            eng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            val q2DraftBin = assertNotNull(eng.writableDraftBin())
            val stockSlopeQ2 = eng.mapList.first { (d, _) -> d.tableName == "KFLDRQ2" && d.zAxis.equation.contains("0.05") }
            // Literal public 8D0907551M-20190711.xdf KFLDRQ2 Z offset: 0x1D8EE, 8x4 x u16 LE = 64 bytes (0.05 * X)
            val q2ZAddr = 0x1D8EE
            val q2ByteLen = 64
            val q2BytesBefore = q2DraftBin.readBytes().copyOfRange(q2ZAddr, q2ZAddr + q2ByteLen)
            eng.mapList = eng.mapList.filterNot { (d, _) -> d.tableName == "KFLDRQ2" } + stockSlopeQ2
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120OvershootLog.absolutePath)) })
            })
            val res = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDRQ2")) })
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Single-view 0.05*X KFLDRQ2 apply must succeed: $res")
            assertTrue(res["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "Single-view 0.05*X KFLDRQ2 must actually write to draft BIN: $res")
            val q2BytesAfter = q2DraftBin.readBytes().copyOfRange(q2ZAddr, q2ZAddr + q2ByteLen)
            assertFalse(q2BytesBefore.contentEquals(q2BytesAfter), "Single-view 0.05*X KFLDRQ2 apply must mutate draft BIN bytes at 0x1D8EE")
            val peakWrittenRawCount = (0 until 32).maxOf { idx ->
                (q2BytesAfter[idx * 2].toInt() and 0xFF) or ((q2BytesAfter[idx * 2 + 1].toInt() and 0xFF) shl 8)
            }
            assertTrue(
                peakWrittenRawCount > 900,
                "Raw draft BIN KFLDRQ2 bytes at 0x1D8EE must be written at doubled 0.05*X scale (>900 counts = >45.0, not halved ~500), got $peakWrittenRawCount"
            )
            val warningsText = res["warnings"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
            assertTrue(warningsText.contains("max D-gain 25.000"), "Expected halved 25.000 D-gain warning: $warningsText")
            assertFalse(warningsText.contains("max D-gain 50.000"))
            val q2Prop = assertNotNull(eng.pendingProposals["KFLDRQ2"], "Overshooting pull must propose KFLDRQ2 edit")
            assertTrue(q2Prop.first.zAxis.equation.contains("0.05"))
            val propMaxZ = q2Prop.second.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
            assertTrue(
                propMaxZ > 45.0,
                "Denormalized single-view 0.05*X KFLDRQ2 must double back to native scale (>45, ~50..60), got $propMaxZ"
            )

            // Tight 8-bit 0.05*X KFLDRQ2 ceiling (max = 255 * 0.05 = 12.75 -> physical ceiling 6.375):
            // initial cell 11.5 (physical 5.75) * 1.26 = 7.245 physical -> MUST cap at 6.375 so 2x write rises to ~12.75 (not collapses < 12.0)!
            val tightQ2Def = TableDefinition(
                tableName = "KFLDRQ2",
                tableDescription = "Tight 8-bit 0.05*X KFLDRQ2",
                xAxis = stockSlopeQ2.first.xAxis,
                yAxis = stockSlopeQ2.first.yAxis,
                zAxis = stockSlopeQ2.first.zAxis.copy(sizeBits = 8, equation = "0.05 * X", rowCount = 4, columnCount = 4)
            )
            val tightQ2Map = Map3d(
                xAxis = arrayOf(20.0, 60.0, 150.0, 350.0),
                yAxis = arrayOf(2000.0, 3500.0, 4500.0, 6000.0),
                zAxis = Array(4) { Array(4) { 11.5 } }
            )
            eng.mapList = eng.mapList.filterNot { (d, _) -> d.tableName == "KFLDRQ2" } + (tightQ2Def to tightQ2Map)
            val tightRes = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDRQ2")) })
                put("dry_run", true)
            })
            assertTrue(tightRes["ok"]!!.jsonPrimitive.boolean, "Physical maxEncodable scaling must prevent 0.05*X 8-bit overflow: $tightRes")
            assertTrue(tightRes["write_result"]!!.jsonObject["round_trip_valid"]!!.jsonPrimitive.boolean)
            val tightPropMax = eng.pendingProposals["KFLDRQ2"]!!.second.zAxis.flatMap { it.asList() }.max()
            assertTrue(tightPropMax in 12.0..(12.75 + 1e-6), "Denormalized tight 8-bit KFLDRQ2 must rise to ~12.75 ceiling without exceeding it, got $tightPropMax")
            // M2a: canonical 5120 KFLDRQ2 writeDenormalize must un-halve doubled lde X-axis back to native 350.0 hPa (not 700.0)
            assertEquals(350.0, eng.pendingProposals["KFLDRQ2"]!!.second.xAxis.last(), 1e-4, "Canonical 5120 KFLDRQ2 staged proposal must hold native ECU X-axis 350.0 hPa")

            // Tight 8-bit 0.05*X KFLDRQ0 and KFLDRQ1 ceilings (max = 255 * 0.05 = 12.75 -> physical ceiling 6.375)
            // under a sluggish/undershooting 5120 pull (-160 mbar): PidGainOptimizer increases P & I gains;
            // physical maxEncodable scaling (0.5x) MUST cap BOTH Q0 and Q1 at <= 12.75 on 2x write-back!
            val raw5120UndershootLog = File(dir, "raw_5120_undershoot.csv").also { write5120Log(it, 0.5, overshootMbar = -160.0, wgdcPct = 25.0) }
            val origQ0Addr = 0xE0000
            val origQ1Addr = 0xE0040
            val origQ2Addr = 0xE0080
            val tightQ0Def = TableDefinition(
                "KFLDRQ0", "Tight 8-bit 0.05*X KFLDRQ0", null, null,
                stockSlopeQ2.first.zAxis.copy(address = origQ0Addr, sizeBits = 8, equation = "0.05 * X", rowCount = 4, columnCount = 4)
            )
            val tightQ1Def = TableDefinition(
                "KFLDRQ1", "Tight 8-bit 0.05*X KFLDRQ1", null, null,
                stockSlopeQ2.first.zAxis.copy(address = origQ1Addr, sizeBits = 8, equation = "0.05 * X", rowCount = 4, columnCount = 4)
            )
            val tightPidMap = Map3d(
                xAxis = arrayOf(20.0, 60.0, 150.0, 350.0),
                yAxis = arrayOf(2000.0, 3500.0, 4500.0, 6000.0),
                zAxis = Array(4) { Array(4) { 12.0 } }
            )
            eng.mapList = eng.mapList.filterNot { (d, _) -> d.tableName in setOf("KFLDRQ0", "KFLDRQ1") } +
                listOf(tightQ0Def to tightPidMap, tightQ1Def to tightPidMap)
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120UndershootLog.absolutePath)) })
            })
            val tightQ01Res = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDRQ0")); add(JsonPrimitive("KFLDRQ1")) })
                put("dry_run", true)
            })
            assertTrue(tightQ01Res["ok"]!!.jsonPrimitive.boolean, "Physical maxEncodable scaling must prevent 0.05*X 8-bit Q0/Q1 overflow: $tightQ01Res")
            assertTrue(tightQ01Res["write_result"]!!.jsonObject["round_trip_valid"]!!.jsonPrimitive.boolean)
            val tightQ0Max = eng.pendingProposals["KFLDRQ0"]!!.second.zAxis.flatMap { it.asList() }.max()
            val tightQ1Max = eng.pendingProposals["KFLDRQ1"]!!.second.zAxis.flatMap { it.asList() }.max()
            assertTrue(tightQ0Max in 12.2..(12.75 + 1e-6), "Denormalized tight 8-bit KFLDRQ0 must cap at <= 12.75, got $tightQ0Max")
            assertTrue(tightQ1Max in 12.2..(12.75 + 1e-6), "Denormalized tight 8-bit KFLDRQ1 must cap at <= 12.75, got $tightQ1Max")
            assertEquals(350.0, eng.pendingProposals["KFLDRQ0"]!!.second.xAxis.last(), 1e-4, "Canonical 5120 KFLDRQ0 staged proposal must hold native ECU X-axis 350.0 hPa")
            assertEquals(350.0, eng.pendingProposals["KFLDRQ1"]!!.second.xAxis.last(), 1e-4, "Canonical 5120 KFLDRQ1 staged proposal must hold native ECU X-axis 350.0 hPa")
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120OvershootLog.absolutePath)) })
            })

            // Transposed KFLDRQ0, KFLDRQ1, AND KFLDRQ2 (x=RPM, y=lde=[20, 60, 160] ECU -> [40, 120, 320] phys, 0.05*X native 5120):
            // With overshootMbar=160: doubled [40, 120, 320] bins 160 into ROW 1 (120, leaving row 2 untouched!);
            // un-doubled [20, 60, 160] would wrongly bin 160 into ROW 2 (160) — proving transposed lde doubling for Q0, Q1, AND Q2!
            // Also proves 0.6xP cap uses physical KFLDRQ0 at row 1 (6.0), NOT corner cell Q0[2][0] (40.0)!
            val trpQ0Def = TableDefinition(
                "KFLDRQ0", "Transposed 5120 KFLDRQ0", null, null,
                stockSlopeQ2.first.zAxis.copy(address = origQ0Addr, equation = "0.05 * X", rowCount = 3, columnCount = 4)
            )
            val trpQ1Def = TableDefinition(
                "KFLDRQ1", "Transposed 5120 KFLDRQ1", null, null,
                stockSlopeQ2.first.zAxis.copy(address = origQ1Addr, equation = "0.05 * X", rowCount = 3, columnCount = 4)
            )
            val trpQ2Def = TableDefinition(
                "KFLDRQ2", "Transposed 5120 KFLDRQ2", null, null,
                stockSlopeQ2.first.zAxis.copy(address = origQ2Addr, equation = "0.05 * X", rowCount = 3, columnCount = 4)
            )
            val trpRpms = arrayOf(2000.0, 3600.0, 4800.0, 6000.0)
            val trpLdes = arrayOf(20.0, 60.0, 160.0)
            // Corner [2][0] (lde=160 ECU, rpm=2000) is huge (40.0), while active overshoot cells at cols 1..2 are 6.0
            val trpQ0Map = Map3d(
                trpRpms, trpLdes,
                arrayOf(
                    arrayOf(10.0, 6.0, 6.0, 6.0),
                    arrayOf(12.0, 6.0, 6.0, 6.0),
                    arrayOf(40.0, 6.0, 6.0, 6.0)
                )
            )
            val trpQ1Map = Map3d(
                trpRpms, trpLdes,
                arrayOf(
                    arrayOf(4.0, 4.0, 4.0, 4.0),
                    arrayOf(4.0, 4.0, 4.0, 4.0),
                    arrayOf(4.0, 4.0, 4.0, 4.0)
                )
            )
            val trpQ2Map = Map3d(
                trpRpms, trpLdes,
                arrayOf(
                    arrayOf(2.0, 2.5, 2.5, 2.0),
                    arrayOf(2.0, 2.5, 2.5, 2.0),
                    arrayOf(2.0, 2.5, 2.5, 2.0)
                )
            )
            eng.pendingProposals.clear()
            eng.mapList = eng.mapList.filterNot { (d, _) ->
                d.tableName in setOf("KFLDRQ0", "KFLDRQ1", "KFLDRQ2")
            } + listOf(trpQ0Def to trpQ0Map, trpQ1Def to trpQ1Map, trpQ2Def to trpQ2Map)
            val trpRes = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("targets", buildJsonArray {
                    add(JsonPrimitive("KFLDRQ0")); add(JsonPrimitive("KFLDRQ1")); add(JsonPrimitive("KFLDRQ2"))
                })
                put("dry_run", true)
            })
            assertTrue(trpRes["ok"]!!.jsonPrimitive.boolean, "Transposed 5120 KFLDRQ0/1/2 dry_run failed: $trpRes")
            assertTrue(trpRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertTrue(trpRes["write_result"]!!.jsonObject["round_trip_valid"]!!.jsonPrimitive.boolean)
            val trpQ0Prop = assertNotNull(eng.pendingProposals["KFLDRQ0"])
            val trpQ1Prop = assertNotNull(eng.pendingProposals["KFLDRQ1"])
            val trpQ2Prop = assertNotNull(eng.pendingProposals["KFLDRQ2"])
            for ((lbl, prop) in listOf("KFLDRQ0" to trpQ0Prop, "KFLDRQ1" to trpQ1Prop, "KFLDRQ2" to trpQ2Prop)) {
                assertEquals(3, prop.second.zAxis.size, "$lbl write-back must preserve 3-row (lde) layout")
                assertEquals(4, prop.second.zAxis[0].size, "$lbl write-back must preserve 4-col (RPM) layout")
                // Bug-Hunter #2: writeDenormalize must un-double 5120 lde axis back to native ECU hPa (160, NOT 320!) and preserve RPM on X
                assertEquals(6000.0, prop.second.xAxis.last(), 1e-4, "$lbl denormalized X-axis must remain native RPM 6000")
                assertEquals(160.0, prop.second.yAxis.last(), 1e-4, "$lbl denormalized Y-axis must un-double 5120 lde back to native 160 hPa")
            }
            // Col 0 (2000 RPM) untouched on Q0/Q1/Q2; row 2 (160 ECU = 320 phys) untouched proving lde doubling on Q0, Q1, AND Q2!
            assertEquals(40.0, trpQ0Prop.second.zAxis[2][0], 1e-6)
            assertEquals(6.0, trpQ0Prop.second.zAxis[2][1], 1e-6, "5120 KFLDRQ0 row 2 (320 mbar phys) must stay untouched at 6.0")
            assertEquals(4.0, trpQ1Prop.second.zAxis[2][0], 1e-6)
            assertEquals(4.0, trpQ1Prop.second.zAxis[2][1], 1e-6, "5120 KFLDRQ1 row 2 (320 mbar phys) must stay untouched at 4.0")
            assertEquals(2.0, trpQ2Prop.second.zAxis[1][0], 1e-6)
            assertEquals(2.5, trpQ2Prop.second.zAxis[2][1], 1e-6, "5120 KFLDRQ2 row 2 (320 mbar phys) must stay untouched at 2.5")
            // Active overshoot cell (row 1: 60 ECU = 120 phys -> nearest to 160 mbar, cols 1..2 = 3600..4800 RPM) updates on Q0, Q1, AND Q2!
            assertTrue(
                trpQ0Prop.second.zAxis[1][1] < 6.0 || trpQ0Prop.second.zAxis[1][2] < 6.0,
                "Transposed 5120 KFLDRQ0 row 1 overshoot cols must decrease from 6.0, got ${trpQ0Prop.second.zAxis[1].toList()}"
            )
            assertTrue(
                trpQ1Prop.second.zAxis[1][1] < 4.0 || trpQ1Prop.second.zAxis[1][2] < 4.0,
                "Transposed 5120 KFLDRQ1 row 1 overshoot cols must decrease from 4.0, got ${trpQ1Prop.second.zAxis[1].toList()}"
            )
            assertTrue(
                trpQ2Prop.second.zAxis[1][1] in 2.7..3.65 || trpQ2Prop.second.zAxis[1][2] in 2.7..3.65,
                "Transposed 5120 KFLDRQ2 must rise above 2.5 and respect 0.6xP cap, got row1=${trpQ2Prop.second.zAxis[1].toList()}"
            )
            assertTrue(
                trpQ2Prop.second.zAxis[1][1] <= 0.6 * trpQ0Prop.second.zAxis[1][1] + 0.05 &&
                    trpQ2Prop.second.zAxis[1][2] <= 0.6 * trpQ0Prop.second.zAxis[1][2] + 0.05,
                "Transposed 5120 KFLDRQ2 must enforce 0.6xP cap from canonicalized KFLDRQ0, not 40.0 corner cell: q2=${trpQ2Prop.second.zAxis[1].toList()} q0=${trpQ0Prop.second.zAxis[1].toList()}"
            )

            // Stock-mode (hack5120=false) transposed KFLDRQ2 canonicalization & transpose-back (clear pendingProposals first!)
            val stockOvershootLog = File(dir, "stock_overshoot.csv").also { write5120Log(it, 1.0, overshootMbar = 160.0) }
            eng.hack5120 = false
            eng.pendingProposals.clear()
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(stockOvershootLog.absolutePath)) })
            })
            val stockTrpQ2Map = Map3d(
                trpRpms, arrayOf(40.0, 160.0, 1200.0),
                arrayOf(
                    arrayOf(2.0, 2.0, 2.0, 2.0),
                    arrayOf(2.0, 2.0, 2.0, 2.0),
                    arrayOf(2.0, 2.0, 2.0, 2.0)
                )
            )
            eng.mapList = eng.mapList.filterNot { (d, _) -> d.tableName in setOf("KFLDRQ0", "KFLDRQ1", "KFLDRQ2") } + (trpQ2Def to stockTrpQ2Map)
            val stockTrpRes = eng.callTool("mxt_optimize", buildJsonObject { put("kfldimx_from_steady_duty", true); put("dry_run", true) })
            assertTrue(stockTrpRes["ok"]!!.jsonPrimitive.boolean)
            val stockTrpProp = assertNotNull(eng.pendingProposals["KFLDRQ2"], "Stock-mode transposed KFLDRQ2 must produce a fresh proposal after clear()")
            assertEquals(3, stockTrpProp.second.zAxis.size)
            assertEquals(4, stockTrpProp.second.zAxis[0].size)
            assertEquals(2.0, stockTrpProp.second.zAxis[1][0], 1e-6, "Stock transposed KFLDRQ2 col 0 (2000 RPM) must stay 2.0")
            assertTrue(
                stockTrpProp.second.zAxis[1][1] > 2.1 || stockTrpProp.second.zAxis[1][2] > 2.1,
                "Stock transposed KFLDRQ2 overshoot cols 1..2 must increase above 2.0, got ${stockTrpProp.second.zAxis[1].toList()}"
            )
            eng.hack5120 = true
        }

        // High-boost (>650 hPa) native 5120 KFLDIMX (0.039063*X, max 900 hPa ECU = 1800 hPa phys) vs
        // already-physical 5120 KFLDIMX (0.078125*X, max 900 hPa phys) in normalizeOptimizerMaps / mxt_optimize:
        // Use INTERIOR 1000 mbar physical boost deviation (pssol=2013, baro=1013):
        //  - Native 0.039063*X doubled to [200..1800] bins 1000 mbar into interior COL 3 (500 hPa ECU), leaving col 7 at 60.0!
        //  - Physical 0.078125*X NOT doubled [100..900] clamps 1000 mbar into COL 7 (900 hPa), leaving col 3 at 60.0!
        // PLUS Setup slot overrides (KFLDIMX, KFURL, KFLDRQ0/1/2) in BOTH 5120 and stock modes!
        MxTAgentEngine(File(dir, "opt-imx-slots-guard")).use { eng ->
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin5120.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            val origImx = eng.mapList.first { (d, _) -> d.tableName.equals("KFLDIMX", ignoreCase = true) }
            val highNativeImxDef = origImx.first.copy(
                xAxis = origImx.first.xAxis!!.copy(equation = "0.039063 * X")
            )
            val highNativeImxMap = Map3d(
                xAxis = arrayOf(100.0, 200.0, 350.0, 500.0, 650.0, 750.0, 825.0, 900.0),
                yAxis = origImx.second.yAxis.copyOf(),
                zAxis = Array(origImx.second.zAxis.size) { Array(8) { 60.0 } }
            )
            val interior1000Mbar5120Log = File(dir, "interior_1000mbar_5120.csv").apply {
                // 1000 mbar physical boost deviation (pssol = 2013 phys = 1006.5 raw, baro = 1013 phys = 506.5 raw)
                val sb = StringBuilder()
                sb.appendLine("TimeStamp, nmot, wdkba, rl_w, rlsol_w, rlmax_w, pvdks_w, pssol_w, plsol, pus_w, ldtvm, tans, tmot, gangi, mshfm_w")
                sb.appendLine("sec, rpm, %, %, %, %, mbar, mbar, mbar, mbar, %, C, C, gear, g/s")
                sb.appendLine("\"TIME\",\"EngineSpeed\",\"ThrottlePlateAngle\",\"EngineLoad\",\"EngineLoadRequested\",\"EngineLoadCorrected\",\"BoostPressureActual\",\"BoostPressureDesired\",\"BoostPressureDesired\",\"BaroPressure\",\"WastegateDutyCycle\",\"IntakeAirTemperature\",\"CoolantTemperature\",\"SelectedGear\",\"MassAirFlow\"")
                for (i in 0..30) {
                    val t = i * 0.1
                    val rpm = 2800.0 + i * 100.0
                    val pssol = 2013.0
                    sb.appendLine(
                        "%.2f, %.1f, 100.0, 185.0, 185.0, 185.0, %.2f, %.2f, %.2f, 506.50, 82.0, 20.0, 90.0, 3, 210.0"
                            .format(java.util.Locale.ROOT, t, rpm, pssol * 0.5, pssol * 0.5, pssol * 0.5)
                    )
                }
                writeText(sb.toString())
            }
            eng.mapList = eng.mapList.filterNot { (d, _) -> d.tableName.equals("KFLDIMX", ignoreCase = true) } +
                (highNativeImxDef to highNativeImxMap)
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(interior1000Mbar5120Log.absolutePath)) })
            })
            val highNatRes = eng.callTool("mxt_optimize", buildJsonObject { put("kfldimx_from_steady_duty", true); put("boost_control_mode", "BOSCH") })
            assertTrue(highNatRes["ok"]!!.jsonPrimitive.boolean)
            val highNatImxProp = assertNotNull(eng.pendingProposals["KFLDIMX"])
            assertEquals(900.0, highNatImxProp.second.xAxis.last(), 1e-4, "Native 0.039063*X 900 hPa 5120 KFLDIMX must denormalize X-axis back to 900 hPa")
            assertTrue(
                highNatImxProp.second.zAxis.any { row -> row[3] > 75.0 },
                "1000 mbar physical tracking samples must bin into interior col 3 (500 hPa ECU = 1000 mbar phys) when 900 hPa KFLDIMX is doubled"
            )
            assertTrue(
                highNatImxProp.second.zAxis.all { row -> abs(row[7] - 60.0) < 1e-6 },
                "Native 900 hPa KFLDIMX doubled to 1800 hPa must leave col 7 untouched at 60.0 for 1000 mbar samples"
            )

            // Already-physical 0.078125*X KFLDIMX (xMax = 900 hPa physical) must NOT double: 1000 mbar clamps into col 7 and leaves col 3 at 60.0!
            val alreadyPhysImxDef = origImx.first.copy(
                xAxis = origImx.first.xAxis!!.copy(equation = "0.078125 * X")
            )
            eng.mapList = eng.mapList.filterNot { (d, _) -> d.tableName.equals("KFLDIMX", ignoreCase = true) } +
                (alreadyPhysImxDef to highNativeImxMap)
            eng.pendingProposals.clear()
            val alreadyPhysRes = eng.callTool("mxt_optimize", buildJsonObject { put("kfldimx_from_steady_duty", true); put("boost_control_mode", "BOSCH") })
            assertTrue(alreadyPhysRes["ok"]!!.jsonPrimitive.boolean)
            val alreadyPhysProp = assertNotNull(eng.pendingProposals["KFLDIMX"])
            assertEquals(900.0, alreadyPhysProp.second.xAxis.last(), 1e-4)
            assertTrue(
                alreadyPhysProp.second.zAxis.any { row -> row[7] > 75.0 },
                "Already-physical 0.078125*X KFLDIMX (max 900 hPa) must bin 1000 mbar into col 7 (not double axis to 1800 hPa)"
            )
            assertTrue(
                alreadyPhysProp.second.zAxis.all { row -> abs(row[3] - 60.0) < 1e-6 },
                "Already-physical 0.078125*X KFLDIMX must leave col 3 (500 hPa) untouched at 60.0 for 1000 mbar samples"
            )

            // Setup slot overrides (selectedMaps) for KFLDIMX, KFURL, KFLDRQ0, KFLDRQ1, KFLDRQ2 in BOTH 5120 AND stock modes!
            val slotCust = eng.store.addCustomer("SlotTest")
            val slotCar = eng.store.createCar(
                customerId = slotCust.id,
                name = "ME7-5120-Slots",
                family = EcuPlatform.ME7,
                stockBin = bin5120,
                definitions = CarDefinitions(xdf = xdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            assertTrue(eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", slotCar.id)
            })["ok"]!!.jsonPrimitive.boolean)
            val carId = assertNotNull(eng.activeCarId)
            // First verify baseline on raw5120Log WITHOUT KFURL slot override has NO PLSOL error!
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120Log.absolutePath)) })
            })
            fun parseAvgPlsolErrorMbar(recs: String): Double? =
                Regex("""avg\s+([+-]?\d+)\s+mbar""").find(recs)?.groupValues?.get(1)?.toDoubleOrNull()

            val baseSlotRes = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("boost_control_mode", "BOSCH"); put("ldrxn_target", 150.0)
            })
            val baseSlotRecs = baseSlotRes["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
            val basePlsolErr = parseAvgPlsolErrorMbar(baseSlotRecs) ?: 0.0
            assertTrue(basePlsolErr > -250.0, "Baseline raw5120Log PLSOL error must be small/positive (~+141 mbar), got $basePlsolErr ($baseSlotRecs)")

            val slotImxDef = TableDefinition("ALT_SLOT_KFLDIMX", "User Setup IMX", origImx.first.xAxis, origImx.first.yAxis, origImx.first.zAxis)
            val slotQ0Def = TableDefinition("ALT_SLOT_Q0", "User Setup Q0", null, null, origImx.first.zAxis.copy(equation = "0.025 * X", rowCount = 2, columnCount = 2))
            val slotQ1Def = TableDefinition("ALT_SLOT_Q1", "User Setup Q1", null, null, origImx.first.zAxis.copy(equation = "0.025 * X", rowCount = 2, columnCount = 2))
            val slotQ2Def = TableDefinition("ALT_SLOT_Q2", "User Setup Q2", null, null, origImx.first.zAxis.copy(equation = "0.025 * X", rowCount = 2, columnCount = 2))
            val slotKfurlDef = TableDefinition("ALT_SLOT_KFURL", "User Setup KFURL", null, null, AxisDefinition("z", 0x02, 0x30, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList()))
            val slotPidMap = Map3d(arrayOf(80.0, 500.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
            // Extreme KFURL=0.40 -> halved to 0.20 in 5120 mode (vs 0.106) triggers PLSOL error on clean tracking log!
            val slotKfurlMap = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.40)))
            eng.mapList = eng.mapList + listOf(
                slotImxDef to origImx.second, slotQ0Def to slotPidMap, slotQ1Def to slotPidMap, slotQ2Def to slotPidMap, slotKfurlDef to slotKfurlMap
            )
            eng.store.updateCar(carId) { car ->
                car.copy(
                    setup = car.setup.copy(
                        maps = car.setup.maps + mapOf(
                            CalibrationMapSlot.KFLDIMX.storageKey to MapAssignment(slotImxDef.tableName, slotImxDef.tableDescription, slotImxDef.zAxis.unit),
                            CalibrationMapSlot.KFLDRQ0.storageKey to MapAssignment(slotQ0Def.tableName, slotQ0Def.tableDescription, slotQ0Def.zAxis.unit),
                            CalibrationMapSlot.KFLDRQ1.storageKey to MapAssignment(slotQ1Def.tableName, slotQ1Def.tableDescription, slotQ1Def.zAxis.unit),
                            CalibrationMapSlot.KFLDRQ2.storageKey to MapAssignment(slotQ2Def.tableName, slotQ2Def.tableDescription, slotQ2Def.zAxis.unit),
                            CalibrationMapSlot.KFURL.storageKey to MapAssignment(slotKfurlDef.tableName, slotKfurlDef.tableDescription, slotKfurlDef.zAxis.unit),
                        )
                    )
                )
            }
            // Check KFURL & KFLDIMX slot overrides on clean tracking raw5120Log (5120 mode)
            eng.pendingProposals.clear()
            val slotTrackRes = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("boost_control_mode", "BOSCH"); put("ldrxn_target", 150.0)
            })
            assertEquals("ALT_SLOT_KFLDIMX", eng.pendingProposals["KFLDIMX"]?.first?.tableName, "5120 Setup slot KFLDIMX override must take precedence")
            val slotTrackRecs = slotTrackRes["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
            val slotPlsolErr = assertNotNull(parseAvgPlsolErrorMbar(slotTrackRecs), "Expected PLSOL avg mbar error in: $slotTrackRecs")
            assertTrue(
                slotPlsolErr < -500.0,
                "5120 Setup slot KFURL=0.40 (halved 0.20) must shift PLSOL error below -500 mbar (baseline was $basePlsolErr), got $slotPlsolErr ($slotTrackRecs)"
            )
            // Check KFLDRQ0/1/2 slot overrides on overshoot log (5120 mode)
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120OvershootLog.absolutePath)) })
            })
            val slotRes = eng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("boost_control_mode", "BOSCH"); put("ldrxn_target", 150.0)
            })
            assertTrue(slotRes["ok"]!!.jsonPrimitive.boolean)
            assertEquals("ALT_SLOT_Q0", eng.pendingProposals["KFLDRQ0"]?.first?.tableName, "Setup slot KFLDRQ0 override must take precedence")
            assertEquals("ALT_SLOT_Q1", eng.pendingProposals["KFLDRQ1"]?.first?.tableName, "Setup slot KFLDRQ1 override must take precedence")
            assertEquals("ALT_SLOT_Q2", eng.pendingProposals["KFLDRQ2"]?.first?.tableName, "Setup slot KFLDRQ2 override must take precedence")

            // Stock mode (!hack5120) on a stock BIN must ALSO honor Setup slot overrides for KFLDIMX, KFURL, and KFLDRQ0/1/2!
            MxTAgentEngine(File(dir, "opt-stock-setup-slots")).use { stockSlotEng ->
                val stockSlotCust = stockSlotEng.store.addCustomer("StockSlotTest")
                val stockSlotCar = stockSlotEng.store.createCar(
                    customerId = stockSlotCust.id,
                    name = "ME7-Stock-Slots",
                    family = EcuPlatform.ME7,
                    stockBin = stockBin,
                    definitions = CarDefinitions(xdf = xdf.absolutePath),
                    profileName = null,
                    partNumber = null,
                )
                assertTrue(stockSlotEng.callTool("mxt_project", buildJsonObject {
                    put("action", "open_car"); put("car_id", stockSlotCar.id)
                })["ok"]!!.jsonPrimitive.boolean)
                val stockCarId = assertNotNull(stockSlotEng.activeCarId)
                stockSlotEng.mapList = stockSlotEng.mapList + listOf(
                    slotImxDef to origImx.second, slotQ0Def to slotPidMap, slotQ1Def to slotPidMap, slotQ2Def to slotPidMap, slotKfurlDef to slotKfurlMap
                )
                stockSlotEng.store.updateCar(stockCarId) { car ->
                    car.copy(
                        setup = car.setup.copy(
                            maps = car.setup.maps + mapOf(
                                CalibrationMapSlot.KFLDIMX.storageKey to MapAssignment(slotImxDef.tableName, slotImxDef.tableDescription, slotImxDef.zAxis.unit),
                                CalibrationMapSlot.KFLDRQ0.storageKey to MapAssignment(slotQ0Def.tableName, slotQ0Def.tableDescription, slotQ0Def.zAxis.unit),
                                CalibrationMapSlot.KFLDRQ1.storageKey to MapAssignment(slotQ1Def.tableName, slotQ1Def.tableDescription, slotQ1Def.zAxis.unit),
                                CalibrationMapSlot.KFLDRQ2.storageKey to MapAssignment(slotQ2Def.tableName, slotQ2Def.tableDescription, slotQ2Def.zAxis.unit),
                                CalibrationMapSlot.KFURL.storageKey to MapAssignment(slotKfurlDef.tableName, slotKfurlDef.tableDescription, slotKfurlDef.zAxis.unit),
                            )
                        )
                    )
                }
                stockSlotEng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(phys5120Log.absolutePath)) })
                })
                val stockSlotRes = stockSlotEng.callTool("mxt_optimize", buildJsonObject {
                    put("kfldimx_from_steady_duty", true)
                    put("boost_control_mode", "BOSCH"); put("ldrxn_target", 150.0)
                })
                assertEquals("ALT_SLOT_KFLDIMX", stockSlotEng.pendingProposals["KFLDIMX"]?.first?.tableName, "Stock Setup slot KFLDIMX override must take precedence")
                val stockSlotRecs = stockSlotRes["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
                val stockSlotPlsolErr = assertNotNull(parseAvgPlsolErrorMbar(stockSlotRecs), "Expected stock PLSOL avg mbar error in: $stockSlotRecs")
                assertTrue(
                    stockSlotPlsolErr < -900.0,
                    "Stock Setup slot KFURL=0.40 (unhalved) must shift PLSOL error below -900 mbar, got $stockSlotPlsolErr ($stockSlotRecs)"
                )
                // Stock mode (!hack5120) must ALSO honor Setup slot overrides for KFLDRQ0, KFLDRQ1, and KFLDRQ2!
                val stockSlotOvershootLog = File(dir, "stock_slot_overshoot.csv").also { write5120Log(it, 1.0, overshootMbar = 160.0) }
                stockSlotEng.pendingProposals.clear()
                stockSlotEng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(stockSlotOvershootLog.absolutePath)) })
                })
                val stockPidSlotRes = stockSlotEng.callTool("mxt_optimize", buildJsonObject {
                    put("kfldimx_from_steady_duty", true)
                    put("boost_control_mode", "BOSCH"); put("ldrxn_target", 150.0)
                })
                assertTrue(stockPidSlotRes["ok"]!!.jsonPrimitive.boolean)
                assertEquals("ALT_SLOT_Q0", stockSlotEng.pendingProposals["KFLDRQ0"]?.first?.tableName, "Stock Setup slot KFLDRQ0 override must take precedence")
                assertEquals("ALT_SLOT_Q1", stockSlotEng.pendingProposals["KFLDRQ1"]?.first?.tableName, "Stock Setup slot KFLDRQ1 override must take precedence")
                assertEquals("ALT_SLOT_Q2", stockSlotEng.pendingProposals["KFLDRQ2"]?.first?.tableName, "Stock Setup slot KFLDRQ2 override must take precedence")
            }
        }

        // Spec 3g + M21: Dual-view KFLDIMX inside normalizeOptimizerMaps (stock listed BEFORE 5120 view, log-triggered 5120)
        // AND canonical KFLDRQ2 with physical lde X-axis > 1000 hPa (xMax=1200 < yMax=5500) must NOT be falsely transposed!
        MxTAgentEngine(File(dir, "opt-dual-imx-and-high-lde")).use { optDualEng ->
            optDualEng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", stockBin.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            val stockImx = optDualEng.mapList.first { (d, _) -> d.tableName.equals("KFLDIMX", ignoreCase = true) }
            val phys5120ImxDef = stockImx.first.copy(
                tableName = "[KFLDIMX] (5120)",
                xAxis = stockImx.first.xAxis?.copy(equation = "(X*0.0390630000)*2")
            )
            val phys5120ImxMap = Map3d(
                xAxis = Array(stockImx.second.xAxis.size) { i -> stockImx.second.xAxis[i] * 2.0 },
                yAxis = stockImx.second.yAxis.copyOf(),
                zAxis = Array(stockImx.second.zAxis.size) { r -> stockImx.second.zAxis[r].copyOf() }
            )
            // Canonical KFLDRQ2 with x = lde up to 1200 hPa (> 1000) and y = RPM up to 5500 (> xMax), 2x3 shape so wrong transpose breaks dimensions!
            val highLdeQ2Def = TableDefinition(
                "KFLDRQ2", "Canonical high-lde KFLDRQ2",
                AxisDefinition("x", 0x02, 0x30, 3, 16, 1, 3, "hPa", "20.0 * X", "X", emptyList()),
                AxisDefinition("y", 0x02, 0x38, 2, 16, 2, 1, "rpm", "40.0 * X", "X", emptyList()),
                AxisDefinition("z", 0x02, 0x40, 6, 16, 2, 3, "%/hPa", "0.025 * X", "X", emptyList())
            )
            val highLdeQ2Map = Map3d(
                xAxis = arrayOf(100.0, 500.0, 1200.0),
                yAxis = arrayOf(2500.0, 5500.0),
                zAxis = arrayOf(arrayOf(10.0, 10.0, 10.0), arrayOf(10.0, 10.0, 10.0))
            )
            fun trackWithBothImxViews() {
                // Keep the stock definition first so file order cannot stand in for platform selection.
                optDualEng.mapList = optDualEng.mapList
                    .filterNot { (d, _) -> d.tableName.equals("KFLDIMX", true) || d.tableName.startsWith("KFLDRQ2", true) } +
                    listOf(stockImx, phys5120ImxDef to phys5120ImxMap, highLdeQ2Def to highLdeQ2Map)
                optDualEng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load")
                    put("paths", buildJsonArray { add(JsonPrimitive(raw5120Log.absolutePath)) })
                })
                val result = optDualEng.callTool("mxt_optimize", buildJsonObject {
                    put("kfldimx_from_steady_duty", true)
                    put("boost_control_mode", "BOSCH")
                    put("ldrxn_target", 150.0)
                })
                assertTrue(result["ok"]!!.jsonPrimitive.boolean, "Dual-view KFLDIMX optimize must succeed: $result")
            }

            assertEquals(CalibrationPlatform.STOCK, optDualEng.binaryPlatform)
            trackWithBothImxViews()
            assertEquals("KFLDIMX", optDualEng.pendingProposals["KFLDIMX"]?.first?.tableName, "The stock BIN keeps its KFLDIMX view with a half-scale log")

            optDualEng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", partialConversion.absolutePath)
                put("definition_path", xdf.absolutePath)
                put("platform", "ME7")
            })
            assertEquals(CalibrationPlatform.CANNOT_TELL, optDualEng.binaryPlatform)
            assertFalse(optDualEng.hack5120)
            trackWithBothImxViews()
            assertEquals(
                "[KFLDIMX] (5120)",
                optDualEng.pendingProposals["KFLDIMX"]?.first?.tableName,
                "Log-triggered 5120 normalizeOptimizerMaps must select [KFLDIMX] (5120) via resolveKfldimx even when stock precedes it"
            )
            // Next load overshoot log -> produces KFLDRQ2 suggestion (pins M21: canonical xMax=1200 < yMax=5500 must NOT transpose!)
            optDualEng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120OvershootLog.absolutePath)) })
            })
            val optDualRes = optDualEng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("boost_control_mode", "BOSCH"); put("ldrxn_target", 150.0)
            })
            assertTrue(optDualRes["ok"]!!.jsonPrimitive.boolean, "High-lde canonical KFLDRQ2 optimize must succeed: $optDualRes")
            val q2Prop = assertNotNull(optDualEng.pendingProposals["KFLDRQ2"], "Overshoot log must produce KFLDRQ2 proposal")
            assertEquals(2, q2Prop.second.zAxis.size, "Canonical high-lde KFLDRQ2 (xMax=1200 < yMax=5500) must preserve 2 RPM rows")
            assertEquals(3, q2Prop.second.zAxis[0].size, "Canonical high-lde KFLDRQ2 (xMax=1200 < yMax=5500) must preserve 3 lde cols")
            // M31 + Test-Auditor #3: already-physical 20.0*X KFLDRQ2 (doubledLdeAxis == false) MUST keep xAxis=[100,500,1200] unhalved!
            assertEquals(1200.0, q2Prop.second.xAxis.last(), 1e-4, "Already-physical 20.0*X KFLDRQ2 must NOT halve xAxis on writeDenormalize")
            assertEquals(5500.0, q2Prop.second.yAxis.last(), 1e-4)
            assertTrue(
                q2Prop.second.zAxis.any { row -> row[0] > 10.0 },
                "Canonical high-lde KFLDRQ2 must update col 0 (lde ~160 mbar) rather than transposing RPM into lde: ${q2Prop.second.zAxis.map { it.toList() }}"
            )
        }

        // Non-throwing refusal (apply_to_draft=true with no open draft) must preserve existing pendingProposals in mxt_optimize!
        MxTAgentEngine(File(dir, "opt-no-draft-guard")).use { noDraftEng ->
            noDraftEng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin5120.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            val imxDef = noDraftEng.mapList.first { (d, _) -> d.tableName.equals("KFLDIMX", ignoreCase = true) }.first
            val q2Def = noDraftEng.mapList.first { (d, _) -> d.tableName.equals("KFLDRQ2", ignoreCase = true) }.first
            val imxSentinel = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(77.0)))
            val q2Sentinel = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(88.0)))
            val deltaSentinel = MapDelta("KFLDIMX", imxSentinel, imxSentinel, imxSentinel, imxSentinel, arrayOf(intArrayOf(1)), 1, 1, 1.0)
            noDraftEng.pendingProposals["KFLDIMX"] = imxDef to imxSentinel
            noDraftEng.pendingProposals["KFLDRQ2"] = q2Def to q2Sentinel
            noDraftEng.latestDeltas["KFLDIMX"] = imxDef to deltaSentinel
            noDraftEng.latestDeltas["STALE_MAP"] = q2Def to deltaSentinel
            noDraftEng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120OvershootLog.absolutePath)) })
            })
            val noDraftOpt = noDraftEng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDIMX")); add(JsonPrimitive("KFLDRQ2")) })
                put("apply_to_draft", true)
            })
            assertFalse(noDraftOpt["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertTrue(noDraftEng.pendingProposals["KFLDIMX"]!!.second === imxSentinel, "Refused mxt_optimize must preserve pendingProposals['KFLDIMX']")
            assertTrue(noDraftEng.pendingProposals["KFLDRQ2"]!!.second === q2Sentinel, "Refused mxt_optimize must preserve pendingProposals['KFLDRQ2']")
            assertSame(deltaSentinel, noDraftEng.latestDeltas["KFLDIMX"]?.second, "Refused mxt_optimize must preserve latestDeltas['KFLDIMX']")
            assertSame(deltaSentinel, noDraftEng.latestDeltas["STALE_MAP"]?.second, "Refused mxt_optimize must preserve unrelated latestDeltas entries")
            // Round-14 Bug-Hunter #2: suggested_maps in the refused response MUST reflect THIS run's stagedDeltas (not stale engine.latestDeltas!)
            val refusedSuggestedNames = noDraftOpt["suggested_maps"]!!.jsonArray.map { it.jsonObject["map"]!!.jsonPrimitive.content }
            assertFalse("STALE_MAP" in refusedSuggestedNames, "Refused mxt_optimize suggested_maps must NOT return stale engine.latestDeltas: $refusedSuggestedNames")
            assertTrue("KFLDIMX" in refusedSuggestedNames || "KFPBRK" in refusedSuggestedNames, "Refused mxt_optimize must still report current run's stagedDeltas: $refusedSuggestedNames")
            // Test-Auditor #4: preview-only mxt_optimize (writeRes == null) MUST clear STALE_MAP and replace latestDeltas!
            val previewOpt = noDraftEng.callTool("mxt_optimize", buildJsonObject {
                put("kfldimx_from_steady_duty", true)
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDIMX")); add(JsonPrimitive("KFLDRQ2")) })
            })
            assertTrue(previewOpt["ok"]!!.jsonPrimitive.boolean)
            assertNull(noDraftEng.latestDeltas["STALE_MAP"], "Successful preview mxt_optimize must clear stale engine.latestDeltas entries (Test-Auditor #4)")
            assertTrue(noDraftEng.latestDeltas.isNotEmpty(), "Successful preview mxt_optimize (writeRes == null) must populate engine.latestDeltas")
            assertTrue(noDraftEng.latestDeltas["KFLDIMX"]?.second !== deltaSentinel, "Successful preview mxt_optimize must replace stale KFLDIMX delta")
        }

        // Default EcuMapCatalog.normalizeOptimizerMaps passthrough on non-ME7 platforms:
        // (a) MED17 forwards KFLDIMX AND KFLDRQ0/1/2 (overshooting pull produces proposals for all 4!);
        // (b) MED9 forwards KFURL (extreme KFURL=0.30 triggers PLSOL mismatch vs default 0.106!).
        MxTAgentEngine(File(dir, "opt-med17-default-norm")).use { medEng ->
            medEng.platform = EcuPlatform.MED17
            val medImxDef = TableDefinition(
                "KFLDIMX", "MED17 IMX", null, null,
                AxisDefinition("z", 0x02, 0x10, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
            )
            val medQ0Def = TableDefinition("KFLDRQ0", "MED17 Q0", null, null, AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "-", "0.05 * X", "X", emptyList()))
            val medQ1Def = TableDefinition("KFLDRQ1", "MED17 Q1", null, null, AxisDefinition("z", 0x02, 0x30, 4, 16, 2, 2, "-", "0.05 * X", "X", emptyList()))
            val medQ2Def = TableDefinition("KFLDRQ2", "MED17 Q2", null, null, AxisDefinition("z", 0x02, 0x40, 4, 16, 2, 2, "-", "0.05 * X", "X", emptyList()))
            val medImxMap = Map3d(arrayOf(400.0, 1400.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(40.0, 70.0), arrayOf(45.0, 75.0)))
            val medPidMap = Map3d(arrayOf(80.0, 400.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(5.0, 5.0), arrayOf(5.0, 5.0)))
            // Boost Control, whose KFLDIMX this is, reads the car's KFLDRL too.
            val medDrlDef = TableDefinition(
                "KFLDRL", "MED17 DRL", null, null,
                AxisDefinition("z", 0x02, 0x50, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
            )
            val medDrlMap = Map3d(arrayOf(0.0, 95.0), arrayOf(2500.0, 5500.0), arrayOf(arrayOf(0.0, 95.0), arrayOf(0.0, 95.0)))
            medEng.mapList = listOf(medDrlDef to medDrlMap, medImxDef to medImxMap, medQ0Def to medPidMap, medQ1Def to medPidMap, medQ2Def to medPidMap)
            medEng.tableDefs = medEng.mapList.map { it.first }
            val medLog = File(dir, "med17_opt_log.csv").apply {
                val sb = StringBuilder()
                sb.appendLine("TIME,nmot_w,wdkba,pu_w,pvdg1_w,pvds_w,rl_w,tvldste_w,rlsol_w")
                for (i in 0..25) {
                    val t = i * 0.1
                    val rpm = 2800.0 + i * 100.0
                    val actualP = if (i in 3..15) 2360.0 else 2200.0
                    sb.appendLine("%.2f,%.1f,100.0,1000.0,%.1f,2200.0,180.0,72.0,180.0".format(java.util.Locale.ROOT, t, rpm, actualP))
                }
                writeText(sb.toString())
            }
            medEng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(medLog.absolutePath)) })
            })
            val medOpt = medEng.callTool("mxt_optimize", buildJsonObject { put("kfldimx_from_steady_duty", true); put("boost_control_mode", "BOSCH") })
            assertTrue(medOpt["ok"]!!.jsonPrimitive.boolean, "MED17 default normalizeOptimizerMaps failed: $medOpt")
            assertNotNull(medEng.pendingProposals["KFLDIMX"], "Default normalizeOptimizerMaps must pass KFLDIMX through")
            assertNotNull(medEng.pendingProposals["KFLDRQ0"], "Default normalizeOptimizerMaps must pass KFLDRQ0 through")
            assertNotNull(medEng.pendingProposals["KFLDRQ1"], "Default normalizeOptimizerMaps must pass KFLDRQ1 through")
            assertNotNull(medEng.pendingProposals["KFLDRQ2"], "Default normalizeOptimizerMaps must pass KFLDRQ2 through")
        }
        MxTAgentEngine(File(dir, "opt-med9-default-kfurl")).use { med9Eng ->
            med9Eng.platform = EcuPlatform.MED9
            val med9KfurlDef = TableDefinition(
                "KFURL", "MED9 KFURL", null, null,
                AxisDefinition("z", 0x02, 0x10, 1, 16, 1, 1, "%/hPa", "0.00000457763671875 * X", "X", emptyList())
            )
            med9Eng.mapList = listOf(med9KfurlDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(0.30))))
            med9Eng.tableDefs = listOf(med9KfurlDef)
            med9Eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(phys5120Log.absolutePath)) })
            })
            val med9Opt = med9Eng.callTool("mxt_optimize", buildJsonObject { put("kfldimx_from_steady_duty", true); put("ldrxn_target", 150.0) })
            assertTrue(med9Opt["ok"]!!.jsonPrimitive.boolean)
            val med9Recs = med9Opt["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
            val med9PlsolErr = Regex("""avg\s+([+-]?\d+)\s+mbar""").find(med9Recs)?.groupValues?.get(1)?.toDoubleOrNull()
            assertTrue(
                med9PlsolErr != null && med9PlsolErr < -700.0,
                "Default normalizeOptimizerMaps must pass KFURL=0.30 through on MED9 (shifting PLSOL below -700 mbar vs default +141 mbar), got $med9PlsolErr ($med9Recs)"
            )
        }

        // Physical-pressure log on 5120 BIN must also agree (no false PSSOL_WRONG), and invalid CSV triggers fatalError
        fun runOpt(binFile: File, logFile: File, storeTag: String) = MxTAgentEngine(File(dir, storeTag)).use { eng ->
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", binFile.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(logFile.absolutePath)) })
            })
            eng.callTool("mxt_optimize", buildJsonObject { put("kfldimx_from_steady_duty", true); put("dry_run", true) })
        }
        val optPhys5120 = runOpt(bin5120, phys5120Log, "opt-phys-5120")
        assertTrue(optPhys5120["ok"]!!.jsonPrimitive.boolean)
        assertFalse(optPhys5120["dominant_error"]!!.jsonPrimitive.content.contains("PSSOL", ignoreCase = true))
        assertTrue(optPhys5120["mean_abs_boost_error_mbar"]!!.jsonPrimitive.double < 20.0)

        val badCsv = File(dir, "bad_opt.csv").apply { writeText("col_a,col_b\n1,2\n") }
        val optBad = runOpt(bin5120, badCsv, "opt-bad-csv")
        assertFalse(optBad["ok"]!!.jsonPrimitive.boolean, "Unusable optimizer CSV must surface parseOptimizerLogs fatalError")

        // Real ME7 log: stock and 5120 BIN must agree on non-PSSOL dominant_error
        val optLog = File("example/me7/logs/me7/log_typical_20180722_131032.csv")
        assertTrue(optLog.exists(), "Required public ME7 log not found: ${optLog.path}")
        val optStock = runOpt(stockBin, optLog, "opt-stock")
        val opt5120 = runOpt(bin5120, optLog, "opt-5120")
        assertTrue(optStock["ok"]!!.jsonPrimitive.boolean && opt5120["ok"]!!.jsonPrimitive.boolean)
        val stockDom = optStock["dominant_error"]!!.jsonPrimitive.content
        assertFalse(stockDom.contains("PSSOL", ignoreCase = true), "Real 551M log should not diagnose PSSOL_WRONG, got $stockDom")
        assertEquals(stockDom, opt5120["dominant_error"]!!.jsonPrimitive.content, "5120 mxt_optimize must agree with stock diagnosis")
    }

    // ── Bug 3: Me7Simulator.CalibrationSet.kfpbrkAt & kfprgAt canonical, transposed, cam-0, and empty-axis guards ──

    @Test
    fun `Bug 3 - Me7Simulator kfpbrkAt and kfprgAt handle canonical, transposed, cam-0, and empty-axis inputs`() {
        val loads = arrayOf(50.0, 100.0, 150.0, 200.0)
        val rpms = arrayOf(1000.0, 3000.0, 5000.0, 6500.0)
        val cams = arrayOf(0.0, 20.0)

        val kfpCanonical = Map3d(
            xAxis = loads,
            yAxis = rpms,
            zAxis = Array(rpms.size) { r -> Array(loads.size) { c -> 0.95 + loads[c] * 0.0005 + rpms[r] * 0.00001 } }
        )
        val kfpTransposed = Map3d(
            xAxis = rpms,
            yAxis = loads,
            zAxis = Array(loads.size) { r -> Array(rpms.size) { c -> 0.95 + loads[r] * 0.0005 + rpms[c] * 0.00001 } }
        )
        // Distinct cam=0 vs cam=20 (+40 hPa offset on cam=20) so picking wrong cam column/row fails immediately!
        val kfprgCanonical = Map3d(
            xAxis = rpms,
            yAxis = cams,
            zAxis = Array(cams.size) { cIdx -> Array(rpms.size) { rIdx -> 50.0 + rpms[rIdx] * 0.01 + cIdx * 40.0 } }
        )
        val kfprgTransposed = Map3d(
            xAxis = cams,
            yAxis = rpms,
            zAxis = Array(rpms.size) { rIdx -> Array(cams.size) { cIdx -> 50.0 + rpms[rIdx] * 0.01 + cIdx * 40.0 } }
        )

        val calCan = Me7Simulator.CalibrationSet(kfpbrk = kfpCanonical, kfprgMap = kfprgCanonical)
        val calTrp = Me7Simulator.CalibrationSet(kfpbrk = kfpTransposed, kfprgMap = kfprgTransposed)

        // Interior interpolated point (load = 125.0, rpm = 4000.0): 0.95 + 0.0625 + 0.040 = 1.0525
        val expectedKfp = 0.95 + 125.0 * 0.0005 + 4000.0 * 0.00001
        assertEquals(expectedKfp, calCan.kfpbrkAt(load = 125.0, rpm = 4000.0), 1e-6)
        assertEquals(expectedKfp, calTrp.kfpbrkAt(load = 125.0, rpm = 4000.0), 1e-6, "Transposed KFPBRK must match canonical")
        // Interior interpolated RPM=4000 at cam=0 -> 50 + 40 = 90.0 (not 130.0 from cam=20!)
        assertEquals(90.0, calCan.kfprgAt(4000.0), 1e-6, "Canonical KFPRG must interpolate along RPM X-axis at first cam row")
        assertEquals(90.0, calTrp.kfprgAt(4000.0), 1e-6, "Transposed KFPRG must interpolate along RPM Y-axis at first cam col")

        // Empty-axis fallback guards for both KFPBRK and KFPRG (including single-empty-axis cases for || vs &&)
        val calEmptyBoth = Me7Simulator.CalibrationSet(
            kfpbrk = Map3d(emptyArray(), emptyArray(), emptyArray()),
            kfprgMap = Map3d(emptyArray(), emptyArray(), emptyArray())
        )
        val calEmptyX = Me7Simulator.CalibrationSet(
            kfpbrk = Map3d(emptyArray(), arrayOf(2000.0), arrayOf(arrayOf(0.5))),
            kfprgMap = Map3d(emptyArray(), arrayOf(2000.0), arrayOf(arrayOf(10.0)))
        )
        val calEmptyY = Me7Simulator.CalibrationSet(
            kfpbrk = Map3d(arrayOf(100.0), emptyArray(), arrayOf(arrayOf(0.5))),
            kfprgMap = Map3d(arrayOf(100.0), emptyArray(), arrayOf(arrayOf(10.0)))
        )
        for (cal in listOf(calEmptyBoth, calEmptyX, calEmptyY)) {
            assertEquals(1.016, cal.kfpbrkAt(125.0, 4000.0), 1e-9)
            assertEquals(70.0, cal.kfprgAt(4000.0), 1e-9)
        }

        // High-X + high-Y guard: when BOTH xMax > 1000 AND yMax > 600, kfpbrkAt must stay canonical (x=load, y=rpm)
        val kfpHighBoth = Map3d(
            xAxis = arrayOf(800.0, 1200.0),
            yAxis = arrayOf(2000.0, 6000.0),
            zAxis = arrayOf(
                arrayOf(0.90, 1.10),
                arrayOf(1.20, 1.40)
            )
        )
        assertEquals(
            1.20,
            Me7Simulator.CalibrationSet(kfpbrk = kfpHighBoth).kfpbrkAt(load = 800.0, rpm = 6000.0),
            1e-6,
            "KFPBRK with both xMax>1000 and yMax>600 must stay in canonical (load, rpm) orientation"
        )
        // Low-X + low-Y guard: when BOTH xMax <= 1000 AND yMax <= 600, kfpbrkAt must also stay canonical (x=load, y=rpm)
        val kfpLowBoth = Map3d(
            xAxis = arrayOf(50.0, 200.0),
            yAxis = arrayOf(300.0, 550.0),
            zAxis = arrayOf(
                arrayOf(0.90, 1.15),
                arrayOf(1.30, 1.45)
            )
        )
        assertEquals(
            1.15,
            Me7Simulator.CalibrationSet(kfpbrk = kfpLowBoth).kfpbrkAt(load = 200.0, rpm = 300.0),
            1e-6,
            "KFPBRK with both xMax<=1000 and yMax<=600 must stay in canonical (load, rpm) orientation"
        )
    }

    // ── Bug 4 & Bug 7: ME7 Agent canonical findMap, axis-view guard, static sim, and MLHFM MLOFS/layout/override ──

    @Test
    fun `Bug 4 and Bug 7 - ME7 Agent resolves canonical LDRXN, LAMFA, MLHFM, static sim, axis views, and MLOFS safely`(@TempDir dir: File) {
        val xdfSrc = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBinFile = File("example/me7/bin/8D0907551M-0002.bin")
        val bin5120Src = File("example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin")
        val log = File("example/me7/logs/me7/me7logger.csv")
        assertTrue(
            xdfSrc.exists() && stockBinFile.exists() && bin5120Src.exists() && log.exists(),
            "Required public ME7 fixtures not found under example/me7/"
        )
        val xdf = xdfSrc.copyTo(File(dir, "s4.xdf"), overwrite = true)
        val bin = stockBinFile.copyTo(File(dir, "s4.bin"), overwrite = true)
        val bin5120File = bin5120Src.copyTo(File(dir, "s4_5120.bin"), overwrite = true)

        val stockPssolMbar = MxTAgentEngine(File(dir, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin.absolutePath)
                put("definition_path", xdf.absolutePath)
                put("platform", "ME7")
            })["ok"]!!.jsonPrimitive.boolean)

            val ldrxnInspect = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "LDRXN") })
            assertEquals("LDRXN_1_A", ldrxnInspect["name"]!!.jsonPrimitive.content)
            assertFalse(ldrxnInspect["description"]!!.jsonPrimitive.content.contains("PSI", ignoreCase = true))

            val lamfaInspect = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "LAMFA") })
            assertFalse(lamfaInspect["description"]!!.jsonPrimitive.content.contains("AFR", ignoreCase = true))

            val kflbtsInspect = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFLBTS") })
            assertTrue(
                kflbtsInspect["equation"]!!.jsonPrimitive.content.contains("0.0078"),
                "Stock KFLBTS must resolve Lambda view (0.0078*X), not AFR, got ${kflbtsInspect["equation"]}"
            )

            val kfdlulsInspect = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFDLULS") })
            assertTrue(
                kfdlulsInspect["equation"]!!.jsonPrimitive.content.contains("5.0"),
                "Stock KFDLULS must resolve stock 5.0*X view, not 5120 10.0*X, got ${kfdlulsInspect["equation"]}"
            )

            val mlhfmInspect = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "MLHFM") })
            assertFalse(mlhfmInspect["description"]!!.jsonPrimitive.content.contains("g/sec", ignoreCase = true))

            // Static sim must use snapshot's LDRXN_1_A (~135% at 5000 RPM) AND native KFURL/KFPRG (~2110 mbar at 200%, NOT ~3570 mbar from 5120 alias!)
            val staticSim = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "static")
                put("rpm", 5000.0)
                put("load", 200.0)
            })
            assertTrue(staticSim["ok"]!!.jsonPrimitive.boolean)
            val ldrxnTarget = staticSim["ldrxn_target"]!!.jsonPrimitive.double
            assertTrue(ldrxnTarget in 130.0..145.0, "ME7 static sim ldrxn_target at 5000 RPM must be ~135%, got $ldrxnTarget")
            // Non-5000 RPM static sim must look up ldrxnAt(rpm) dynamically rather than defaulting to 5000 RPM!
            val staticSim2500 = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "static"); put("rpm", 2500.0); put("load", 200.0)
            })
            val ldrxn2500 = staticSim2500["ldrxn_target"]!!.jsonPrimitive.double
            assertTrue(
                abs(ldrxn2500 - ldrxnTarget) > 3.0,
                "Static sim ldrxn_target at 2500 RPM ($ldrxn2500) must follow LDRXN curve rather than reusing 5000 RPM ($ldrxnTarget)"
            )
            val pssolMbar = staticSim["pssol_mbar"]!!.jsonPrimitive.double
            assertTrue(pssolMbar in 1950.0..2350.0, "ME7 static sim pssol_mbar at 200% load must use native KFURL/KFPRG (~2110 mbar), not 5120 alias (~3570), got $pssolMbar")

            // Explicit engine.hack5120 = true on stock BIN (no auto-detect triggers) must forward hack5120 into static sim snapshot:
            // doubles 5000-RPM KFPRG (~50 -> ~100 hPa, +50 mbar) WITHOUT halving stock-range KFURL <= 0.17 (which would jump +1800 mbar!)
            engine.hack5120 = true
            val staticSimForced5120 = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "static"); put("rpm", 5000.0); put("load", 200.0)
            })
            engine.hack5120 = false
            val forcedPssol = staticSimForced5120["pssol_mbar"]!!.jsonPrimitive.double
            assertTrue(
                forcedPssol in (pssolMbar + 35.0)..(pssolMbar + 120.0),
                "Static sim with hack5120=true on stock BIN must raise pssol by KFPRG (+50 mbar) without halving stock KFURL (<=0.17): stock=$pssolMbar forced5120=$forcedPssol"
            )

            // Bug 7: MLOFS=200 in BIN with a `-200` XDF equation (e.g. `0.1*X - 200`) -> auto-detect mlofs=0.0
            // (no double subtraction!), while explicit mlofs_kgh override alters calculation!
            val mlofsDef = engine.tableDefs.first { it.tableName.equals("MLOFS", ignoreCase = true) }
            BinWriter.writeBatch(bin, listOf(mlofsDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(200.0)))), knownDefinitions = engine.tableDefs)
            engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin.absolutePath); put("definition_path", xdf.absolutePath); put("platform", "ME7")
            })
            // Simulate a `-200` XDF equation (like Motronic/ME7 HFM5 XDFs `0.1 * X - 200`) alongside BIN MLOFS=200.0
            engine.mapList = engine.mapList.map { (d, m) ->
                if (d.tableName.equals("MLHFM", ignoreCase = true) && !d.tableDescription.contains("g/sec", ignoreCase = true)) {
                    d.copy(zAxis = d.zAxis.copy(equation = "0.100000 * X - 200")) to m
                } else d to m
            }
            engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
            })
            engine.pendingProposals.remove("MLHFM")
            val mlhfmRes = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "mlhfm"); put("mode", "closed")
            })
            assertTrue(mlhfmRes["ok"]!!.jsonPrimitive.boolean)
            assertNull(mlhfmRes["write_result"])
            assertNotNull(engine.pendingProposals["MLHFM"], "Preview-only me7.mlhfm (writeRes == null) must populate pendingProposals['MLHFM']")
            assertEquals(0.0, mlhfmRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6, "`-200` XDF equation must yield mlofs=0.0 even when BIN MLOFS=200")
            assertTrue(mlhfmRes["changed_rows"]!!.jsonPrimitive.int > 50)
            assertTrue(mlhfmRes["top_flow_before_kgh"]!!.jsonPrimitive.double > 1000.0)

            val explicitMlofs = engine.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "mlhfm"); put("mode", "closed"); put("mlofs_kgh", 150.0)
            })
            assertTrue(explicitMlofs["ok"]!!.jsonPrimitive.boolean)
            assertEquals(150.0, explicitMlofs["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6)
            assertTrue(
                abs(explicitMlofs["top_flow_after_kgh"]!!.jsonPrimitive.double - mlhfmRes["top_flow_after_kgh"]!!.jsonPrimitive.double) > 0.5 ||
                    explicitMlofs["changed_rows"]!!.jsonPrimitive.int != mlhfmRes["changed_rows"]!!.jsonPrimitive.int,
                "Explicit mlofs_kgh=150 must change MLHFM correction output vs auto mlofs=0"
            )
            pssolMbar
        }

        // Static sim on 5120 BIN must pass hack5120 to snapshot so pssol_mbar matches stock physical pressure (~2110 mbar, not ~1100 mbar)
        MxTAgentEngine(File(dir, "store-5120-static")).use { eng5120 ->
            assertTrue(eng5120.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin5120File.absolutePath)
                put("definition_path", xdf.absolutePath)
                put("platform", "ME7")
            })["ok"]!!.jsonPrimitive.boolean)
            val sim5120 = eng5120.callTool("mxt_simulate", buildJsonObject {
                put("mode", "static"); put("rpm", 5000.0); put("load", 200.0)
            })
            assertTrue(sim5120["ok"]!!.jsonPrimitive.boolean)
            assertEquals(
                stockPssolMbar,
                sim5120["pssol_mbar"]!!.jsonPrimitive.double,
                25.0,
                "5120 static sim pssol_mbar must match stock physical pressure"
            )
            // Bug-Hunter #1 + M60/M60b + Test-Auditor #1: mxt_simulate(mode="pid") in 5120 mode MUST normalize KFLDIMX
            // and KFLDRQ0/1/2 (including transposing transposed KFLDRQ2!) via normalizeOptimizerMaps — verified with
            // hand-derived map-dependent outputs (windup_detected/windup_duration_ms + validatePidDMap warnings), NOT avg_abs_lde_mbar!
            MxTAgentEngine(File(dir, "store-5120-pid-physics")).use { pidEng ->
                pidEng.platform = EcuPlatform.ME7
                val imxNativeDef = TableDefinition(
                    "KFLDIMX", "Native 5120 IMX",
                    AxisDefinition("x", 0x02, 0x10, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
                    AxisDefinition("y", 0x02, 0x14, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
                    AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
                )
                val imxNativeMap = Map3d(arrayOf(200.0, 600.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(20.0, 90.0), arrayOf(20.0, 90.0)))
                val q0Def = TableDefinition(
                    "KFLDRQ0", "Low P-gain",
                    AxisDefinition("x", 0x02, 0x30, 2, 16, 1, 2, "hPa", "10.0 * X", "X", emptyList()),
                    AxisDefinition("y", 0x02, 0x34, 2, 16, 2, 1, "rpm", "40.0 * X", "X", emptyList()),
                    AxisDefinition("z", 0x02, 0x38, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
                )
                val q0Map = Map3d(arrayOf(50.0, 300.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(4.0, 4.0), arrayOf(4.0, 4.0)))
                // Test-Auditor #2: transposed 0.05*X KFLDRQ1 (x=RPM [2000,5000], y=lde [50,300] ECU):
                // 0.0 at 2000 RPM, 3.3 at 5000 RPM -> normalized 5120 is 0.0 at 2000 RPM, 1.65 at 5000 RPM -> 1.1 at 4000 RPM!
                // If raw untransposed KFLDRQ1 were passed, lookup(lde=200, rpm=4000) clamps x=200 to 2000 RPM -> q1=0.0 -> NO windup!
                val q1Def = TableDefinition(
                    "KFLDRQ1", "Transposed 5120 I-gain",
                    AxisDefinition("x", 0x02, 0x40, 2, 16, 1, 2, "rpm", "40.0 * X", "X", emptyList()),
                    AxisDefinition("y", 0x02, 0x44, 2, 16, 2, 1, "hPa", "10.0 * X", "X", emptyList()),
                    AxisDefinition("z", 0x02, 0x48, 4, 16, 2, 2, "%/hPa", "0.05 * X", "X", emptyList())
                )
                val q1Map = Map3d(
                    arrayOf(2000.0, 5000.0),
                    arrayOf(50.0, 300.0),
                    arrayOf(arrayOf(0.0, 3.3), arrayOf(0.0, 3.3))
                )
                val altHighImxDef = TableDefinition(
                    "ALT_PID_IMX", "High ceiling IMX",
                    AxisDefinition("x", 0x02, 0x70, 2, 16, 1, 2, "hPa", "0.039063 * X", "X", emptyList()),
                    AxisDefinition("y", 0x02, 0x74, 2, 16, 2, 1, "rpm", "0.25 * X", "X", emptyList()),
                    AxisDefinition("z", 0x02, 0x78, 4, 16, 2, 2, "%", "0.005 * X", "X", emptyList())
                )
                val altHighImxMap = Map3d(arrayOf(200.0, 600.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(95.0, 95.0), arrayOf(95.0, 95.0)))
                val q2TransposedDef = TableDefinition(
                    "KFLDRQ2", "Transposed 5120 KFLDRQ2",
                    AxisDefinition("x", 0x02, 0x50, 3, 16, 1, 3, "rpm", "40.0 * X", "X", emptyList()),
                    AxisDefinition("y", 0x02, 0x56, 3, 16, 3, 1, "hPa", "10.0 * X", "X", emptyList()),
                    AxisDefinition("z", 0x02, 0x60, 9, 16, 3, 3, "%/hPa", "0.05 * X", "X", emptyList())
                )
                // Transposed x=RPM [2000, 3500, 5000], y=lde [0, 150, 350] ECU: 0.0 at 2000 RPM, 20.0 (10.0 phys > 2.0 phys P!) at 3500..5000 RPM
                val q2TransposedMap = Map3d(
                    arrayOf(2000.0, 3500.0, 5000.0),
                    arrayOf(0.0, 150.0, 350.0),
                    arrayOf(
                        arrayOf(0.0, 20.0, 20.0),
                        arrayOf(0.0, 20.0, 20.0),
                        arrayOf(0.0, 20.0, 20.0)
                    )
                )
                val pidList = listOf(imxNativeDef to imxNativeMap, altHighImxDef to altHighImxMap, q0Def to q0Map, q1Def to q1Map, q2TransposedDef to q2TransposedMap)
                pidEng.tableDefs = pidList.map { it.first }
                pidEng.mapList = pidList
                pidEng.hack5120 = true
                val pid5120Res = pidEng.callTool("mxt_simulate", buildJsonObject {
                    put("mode", "pid"); put("rpm", 4000.0); put("start_mbar", 1200.0); put("target_mbar", 1600.0); put("duration_sec", 2.0)
                })
                assertTrue(pid5120Res["ok"]!!.jsonPrimitive.boolean, "5120 PID sim failed: $pid5120Res")
                assertTrue(
                    pid5120Res["windup_detected"]!!.jsonPrimitive.boolean && pid5120Res["windup_duration_ms"]!!.jsonPrimitive.double > 200.0,
                    "Normalized 5120 KFLDIMX (imax ~36.4% at 587 mbar) + transposed 0.05*X KFLDRQ1 must detect windup, got $pid5120Res"
                )
                val pid5120Recs = pid5120Res["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
                assertFalse(
                    pid5120Recs.contains("below 2500 RPM", ignoreCase = true),
                    "Transposed KFLDRQ2 (0.0 at 2000 RPM) must be canonicalized before validatePidDMap — no bogus <2500 RPM warnings: $pid5120Recs"
                )
                assertTrue(
                    pid5120Recs.contains("10.000") && pid5120Recs.contains("LDRQ0DY (2.000)"),
                    "Normalized KFLDRQ0 (2.000) + KFLDRQ2 (10.000) must trigger D>P warning (proving kfldrq0 & kfldrq2 passed & halved): $pid5120Recs"
                )
                // Contrast hack5120=false on identical maps: KFLDIMX un-halved (87.7%) vs KFLDRQ1 un-halved (2.2 -> 110% still hits 87.7% later, shorter duration!)
                pidEng.hack5120 = false
                val pidStockRes = pidEng.callTool("mxt_simulate", buildJsonObject {
                    put("mode", "pid"); put("rpm", 4000.0); put("start_mbar", 1200.0); put("target_mbar", 1600.0); put("duration_sec", 2.0)
                })
                val pidStockRecs = pidStockRes["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
                assertTrue(
                    pidStockRecs.contains("20.000") && pidStockRecs.contains("LDRQ0DY (4.000)"),
                    "hack5120=false must keep stock unhalved gains (20.000 / 4.000) vs 5120 (10.000 / 2.000): $pidStockRecs"
                )
                // Test-Auditor #2: verify activeCar().setup.maps (selectedMaps) is honored by mode="pid"!
                val pidCust = pidEng.store.addCustomer("PidSlotCust")
                val pidCar = pidEng.store.createCar(
                    customerId = pidCust.id, name = "ME7-PID-Slot", family = EcuPlatform.ME7,
                    stockBin = bin5120File, definitions = CarDefinitions(xdf = xdf.absolutePath), profileName = null, partNumber = null
                )
                pidEng.activeCarId = pidCar.id
                pidEng.store.updateCar(pidCar.id) { car ->
                    car.copy(setup = car.setup.copy(maps = car.setup.maps + (CalibrationMapSlot.KFLDIMX.storageKey to MapAssignment("ALT_PID_IMX", "High ceiling IMX", "%"))))
                }
                pidEng.hack5120 = true
                val pidSlotRes = pidEng.callTool("mxt_simulate", buildJsonObject {
                    put("mode", "pid"); put("rpm", 4000.0); put("start_mbar", 1200.0); put("target_mbar", 1600.0); put("duration_sec", 2.0)
                })
                assertFalse(
                    pidSlotRes["windup_detected"]!!.jsonPrimitive.boolean,
                    "selectedMaps[KFLDIMX]=ALT_PID_IMX (95% ceiling) must eliminate windup in mode='pid': $pidSlotRes"
                )
            }
            // Round-11 Bug-Hunter Non-Blocking #2: mode="pid" on a 5120 BIN with engine.hack5120=false (e.g., after in-session conversion)
            // MUST auto-detect 5120 via Me7MapCatalog.normalizeOptimizerMaps so single-view 0.05*X KFLDRQ2 halves 50.0 -> 25.0!
            val stockSlope5120Q2 = eng5120.mapList.first { (d, _) -> d.tableName == "KFLDRQ2" && d.zAxis.equation.contains("0.05") }
            eng5120.mapList = eng5120.mapList.filterNot { (d, _) -> d.tableName == "KFLDRQ2" } + stockSlope5120Q2
            eng5120.hack5120 = false
            val autoDetectPidRes = eng5120.callTool("mxt_simulate", buildJsonObject {
                put("mode", "pid"); put("rpm", 4000.0); put("start_mbar", 1200.0); put("target_mbar", 1800.0); put("duration_sec", 2.0)
            })
            assertTrue(autoDetectPidRes["ok"]!!.jsonPrimitive.boolean, "Auto-detected 5120 PID sim failed: $autoDetectPidRes")
            val autoDetectPidRecs = autoDetectPidRes["recommendations"]!!.jsonArray.joinToString("\n") { it.jsonPrimitive.content }
            assertTrue(
                autoDetectPidRecs.contains("max D-gain 25.000"),
                "mode='pid' on 5120 BIN with hack5120=false must auto-detect 5120 and halve 0.05*X KFLDRQ2 to 25.000: $autoDetectPidRecs"
            )
            assertFalse(
                autoDetectPidRecs.contains("max D-gain 50.000"),
                "mode='pid' on 5120 BIN with hack5120=false must NOT report unhalved max D-gain 50.000: $autoDetectPidRecs"
            )
            eng5120.hack5120 = true
        }

        // Bug-Hunter #1: 5120 me7.ldrpid MUST parse logs via ecuModule.logs.parseLdrpidLogs (passing kfldimxXSlope + carIs5120)
        // so dual-view 5120 [KFLDIMX] (5120) ((X*0.039063)*2) + raw 5120 logs does NOT collapse X-axis 2x or drop kept-row duty limits,
        // native-slope 5120 KFLDIMX + physical logs scales 0.5x cleanly, AND failed write refuses to poison pendingProposals!
        val ldrpidDualXdf = File(dir, "ldrpid_dual_5120.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER><deftitle>Ldrpid5120Dual</deftitle></XDFHEADER>
                  <XDFTABLE uniqueid="0x1">
                    <title>KFLDRL</title>
                    <description>Linearization</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x00" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.005 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x06" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>RPM</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x0A" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="3" />
                      <units>%</units><MATH equation="0.005 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>KFLDIMX</title>
                    <description>Stock native IMX</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>hPa</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.039063 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x26" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>RPM</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x2A" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="3" />
                      <units>%</units><MATH equation="0.005 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3">
                    <title>[KFLDIMX] (5120)</title>
                    <description>5120 physical IMX</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>hPa</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="(X*0.039063)*2"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x26" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>RPM</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x2A" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="3" />
                      <units>%</units><MATH equation="0.005 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val ldrpidBin = File(dir, "ldrpid_5120.bin").apply {
            val buf = ByteArray(0x80)
            fun putU16(off: Int, v: Int) {
                buf[off] = (v and 0xFF).toByte()
                buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            // KFLDRL X: 0, 50, 100 % (0, 10000, 20000)
            putU16(0x00, 0); putU16(0x02, 10000); putU16(0x04, 20000)
            // KFLDRL Y: 3000, 5000 RPM (12000, 20000)
            putU16(0x06, 12000); putU16(0x08, 20000)
            // KFLDRL Z: identity 0, 50, 100%
            for (r in 0..1) {
                putU16(0x0A + (r * 3 + 0) * 2, 0)
                putU16(0x0A + (r * 3 + 1) * 2, 10000)
                putU16(0x0A + (r * 3 + 2) * 2, 20000)
            }
            // KFLDIMX X: raw 400, 600, 800 hPa ECU (= 800, 1200, 1600 hPa phys under (X*0.039063)*2): 10240, 15360, 20480
            putU16(0x20, 10240); putU16(0x22, 15360); putU16(0x24, 20480)
            // KFLDIMX Y: 3000, 5000 RPM
            putU16(0x26, 12000); putU16(0x28, 20000)
            // KFLDIMX Z: 30%, 60%, 90% (6000, 12000, 18000)
            for (r in 0..1) {
                putU16(0x2A + (r * 3 + 0) * 2, 6000)
                putU16(0x2A + (r * 3 + 1) * 2, 12000)
                putU16(0x2A + (r * 3 + 2) * 2, 18000)
            }
            writeBytes(buf)
        }
        fun writeLdrpidCsv(f: File, pScale: Double) {
            val sb = StringBuilder()
            sb.appendLine("TimeStamp, nmot, wdkba, ldtvm, pus_w, pvdks_w, plsol, gangi")
            sb.appendLine("sec, rpm, %, %, mbar, mbar, mbar, gear")
            sb.appendLine("\"TIME\",\"EngineSpeed\",\"ThrottlePlateAngle\",\"WastegateDutyCycle\",\"BaroPressure\",\"BoostPressureActual\",\"BoostPressureDesired\",\"SelectedGear\"")
            var t = 0.0
            for (duty in listOf(30.0, 60.0, 90.0)) {
                val relBoostPhys = 800.0 + (duty - 30.0) * (800.0 / 60.0) // 800, 1200, 1600 phys hPa
                repeat(15) {
                    val baro = 1013.0 * pScale
                    val act = (1013.0 + relBoostPhys) * pScale
                    sb.appendLine(String.format(Locale.ROOT, "%.2f, 3000.0, 99.0, %.1f, %.2f, %.2f, %.2f, 3", t, duty, baro, act, act))
                    t += 0.05
                }
            }
            f.writeText(sb.toString())
        }
        val raw5120LdrpidCsv = File(dir, "ldrpid_raw_5120.csv").also { writeLdrpidCsv(it, 0.5) }
        val phys5120LdrpidCsv = File(dir, "ldrpid_phys_5120.csv").also { writeLdrpidCsv(it, 1.0) }
        MxTAgentEngine(File(dir, "store-ldrpid-dual-5120")).use { ldrEng ->
            assertTrue(ldrEng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", ldrpidBin.absolutePath); put("definition_path", ldrpidDualXdf.absolutePath); put("platform", "ME7")
            })["ok"]!!.jsonPrimitive.boolean)
            ldrEng.hack5120 = true
            ldrEng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(raw5120LdrpidCsv.absolutePath)) })
            })
            // Refused write (no open draft) must NOT overwrite existing pendingProposals["KFLDRL"] or ["KFLDIMX"]!
            val sentinelRlDef = ldrEng.mapList.first { (d, _) -> d.tableName == "KFLDRL" }.first
            val sentinelDef = ldrEng.mapList.first { (d, _) -> d.tableName == "[KFLDIMX] (5120)" }.first
            val sentinelRlMap = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(24.0)))
            val sentinelMap = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(42.0)))
            ldrEng.pendingProposals["KFLDRL"] = sentinelRlDef to sentinelRlMap
            ldrEng.pendingProposals["KFLDIMX"] = sentinelDef to sentinelMap
            val noDraftLdr = ldrEng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid"); put("apply_to_draft", true)
            })
            assertFalse(noDraftLdr["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertSame(sentinelRlMap, ldrEng.pendingProposals["KFLDRL"]?.second, "Failed me7.ldrpid write must preserve pendingProposals['KFLDRL']")
            assertSame(sentinelMap, ldrEng.pendingProposals["KFLDIMX"]?.second, "Failed me7.ldrpid write must preserve pendingProposals['KFLDIMX']")

            assertTrue(ldrEng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["ok"]!!.jsonPrimitive.boolean)
            val ldrRes = ldrEng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "ldrpid")
                put("targets", buildJsonArray { add(JsonPrimitive("KFLDIMX")) })
                put("apply_to_draft", true)
            })
            assertTrue(ldrRes["ok"]!!.jsonPrimitive.boolean && ldrRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "5120 me7.ldrpid write must succeed: $ldrRes")
            val xAxisAfter = ldrRes["kfldimx_x_axis"]!!.jsonArray.map { it.jsonPrimitive.double }
            assertTrue(
                xAxisAfter.last() in 1400.0..1700.0,
                "5120 dual-view me7.ldrpid must preserve physical ~1600 hPa KFLDIMX X-axis (not collapse to ~900 hPa), got $xAxisAfter"
            )
            // Verify raw disk u16 counts at 0x20..0x25 stay ~10240..20480 (NOT collapsed to ~10240..11519)!
            val ldrDraftBytes = assertNotNull(ldrEng.writableDraftBin()).readBytes()
            val topXCount = (ldrDraftBytes[0x24].toInt() and 0xFF) or ((ldrDraftBytes[0x25].toInt() and 0xFF) shl 8)
            assertTrue(topXCount in 18000..22000, "Raw 16-bit KFLDIMX top X-axis count must stay ~20480 (not collapse to ~11519), got $topXCount")
            // Verify unmeasured kept row (5000 RPM, row 1) keeps ~90% duty limit at top column rather than collapsing to ~37%!
            val imxAfter = assertNotNull(ldrEng.pendingProposals["KFLDIMX"]?.second)
            assertTrue(
                imxAfter.zAxis[1][2] in 80.0..95.0,
                "Unmeasured 5000 RPM row top-column duty must remain ~90%, got ${imxAfter.zAxis[1][2]}"
            )
            // Also verify native-slope KFLDIMX (0.039063*X) with hack5120=true + physical-unit log scales log 0.5x
            // (pins M54: carIs5120 = engine.hack5120) AND preview-only (writeRes == null) populates BOTH KFLDRL & KFLDIMX!
            ldrEng.mapList = ldrEng.mapList.filterNot { (d, _) -> d.tableName == "[KFLDIMX] (5120)" }
            ldrEng.tableDefs = ldrEng.tableDefs.filterNot { it.tableName == "[KFLDIMX] (5120)" }
            ldrEng.pendingProposals.clear()
            ldrEng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(phys5120LdrpidCsv.absolutePath)) })
            })
            val nativeLdrRes = ldrEng.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "ldrpid") })
            assertNull(nativeLdrRes["write_result"])
            assertNotNull(ldrEng.pendingProposals["KFLDRL"], "Preview-only me7.ldrpid must populate pendingProposals['KFLDRL']")
            val nativeImxProp = assertNotNull(ldrEng.pendingProposals["KFLDIMX"], "Preview-only me7.ldrpid must populate pendingProposals['KFLDIMX']")
            val nativeXAxis = nativeLdrRes["kfldimx_x_axis"]!!.jsonArray.map { it.jsonPrimitive.double }
            assertTrue(
                nativeXAxis.last() in 700.0..900.0,
                "Native-slope 5120 KFLDIMX with physical log must stay at ~800 ECU hPa (not double to 1600), got $nativeXAxis"
            )
            assertTrue(
                nativeImxProp.second.zAxis[0][2] in 80.0..95.0,
                "Native-slope 5120 KFLDIMX measured 3000 RPM row top-col duty must stay ~90% (carIs5120=true scales log 0.5x; false collapses to 30%!), got ${nativeImxProp.second.zAxis[0].toList()}"
            )
        }

        // Bug 7b + MxTAgentEngine.findMap axis-view filter (non-canonical table preceded by "X axis" view)
        val horizXdf = File(dir, "horiz_mlhfm.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER><deftitle>HorizMLHFM</deftitle></XDFHEADER>
                  <XDFTABLE uniqueid="0x1">
                    <title>MLHFM</title>
                    <description>Horizontal raw MLHFM</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x04" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>V</units><indexcount>6</indexcount><embedinfo type="1" /><MATH equation="0.001 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="6" />
                      <units>kg/h</units><MATH equation="0.1 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>CUSTOM_MAP</title>
                    <description>X axis</description>
                    <XDFAXIS id="x">
                      <units>-</units><indexcount>2</indexcount><LABEL index="0" value="0" /><LABEL index="1" value="1" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="2" />
                      <units>%</units><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3">
                    <title>CUSTOM_MAP</title>
                    <description>Zebra custom calibration table</description>
                    <XDFAXIS id="x">
                      <units>-</units><indexcount>2</indexcount><LABEL index="0" value="0" /><LABEL index="1" value="1" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x50" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="2" />
                      <units>%</units><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x4">
                    <title>CUSTOM_Y_MAP</title>
                    <description>Y axis</description>
                    <XDFAXIS id="x">
                      <units>-</units><indexcount>2</indexcount><LABEL index="0" value="0" /><LABEL index="1" value="1" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x60" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="2" />
                      <units>%</units><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x5">
                    <title>CUSTOM_Y_MAP</title>
                    <description>Zebra Y custom table</description>
                    <XDFAXIS id="x">
                      <units>-</units><indexcount>2</indexcount><LABEL index="0" value="0" /><LABEL index="1" value="1" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x70" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="2" />
                      <units>%</units><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x6">
                    <title>Axis: hPa (KFLDIMX)</title>
                    <description></description>
                    <XDFAXIS id="x">
                      <units>-</units><indexcount>2</indexcount><LABEL index="0" value="0" /><LABEL index="1" value="1" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" /><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x78" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="2" />
                      <units>hPa</units><MATH equation="X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val horizBin = File(dir, "horiz_mlhfm.bin").apply { writeBytes(ByteArray(128)) }
        val horizDefs = parseXdf(horizXdf)
        val horizDef = horizDefs.first { it.tableName == "MLHFM" }
        val horizInit = Map3d(
            xAxis = arrayOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0),
            yAxis = arrayOf(0.0),
            zAxis = arrayOf(arrayOf(200.0, 220.0, 280.0, 400.0, 620.0, 950.0))
        )
        BinWriter.writeBatch(horizBin, listOf(horizDef to horizInit), knownDefinitions = horizDefs)
        MxTAgentEngine(File(dir, "horiz-store")).use { hEng ->
            assertTrue(hEng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", horizBin.absolutePath); put("definition_path", horizXdf.absolutePath); put("platform", "ME7")
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(hEng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["ok"]!!.jsonPrimitive.boolean)

            // Non-canonical findMap must skip "X axis", "Y axis", and "Axis: hPa (KFLDIMX)" views (never returning an axis vector for KFLDIMX),
            // while still allowing explicit exact-name lookup of "Axis: hPa (KFLDIMX)"!
            val customInsp = hEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_MAP") })
            assertEquals("Zebra custom calibration table", customInsp["description"]!!.jsonPrimitive.content)
            val customYInsp = hEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_Y_MAP") })
            assertEquals("Zebra Y custom table", customYInsp["description"]!!.jsonPrimitive.content)
            val axisOnlyImx = hEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFLDIMX") })
            assertFalse(axisOnlyImx["ok"]!!.jsonPrimitive.boolean, "findMap('KFLDIMX') must not match 'Axis: hPa (KFLDIMX)'")
            val explicitAxis = hEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "Axis: hPa (KFLDIMX)") })
            assertTrue(explicitAxis["ok"]!!.jsonPrimitive.boolean, "Explicit exact-name lookup of 'Axis: hPa (KFLDIMX)' must still succeed")

            // Non-canonical findMap must also skip `endsWith(" axis")` and `contains(" addr")` decoys while keeping exact fallback;
            // ME7 static sim must resolve bracketed `[LDRXN]`, and MLHFM must ignore 1x1 `MLHFM_MAX_LIMIT` scalars!
            val nonCanAxisDecoy = TableDefinition(
                "CUSTOM_AXIS_MAP Axis", "", null, null,
                AxisDefinition("z", 0x02, 0x40, 2, 16, 1, 2, "rpm", "X", "X", emptyList())
            )
            val nonCanAxisReal = TableDefinition(
                "CUSTOM_AXIS_MAP", "Real calibration", null, null,
                AxisDefinition("z", 0x02, 0x50, 2, 16, 1, 2, "%", "X", "X", emptyList())
            )
            val nonCanAddrDecoy = TableDefinition(
                "CUSTOM_ADDR_MAP addr", "", null, null,
                AxisDefinition("z", 0x02, 0x60, 1, 16, 1, 1, "", "X", "X", emptyList())
            )
            val nonCanAddrReal = TableDefinition(
                "CUSTOM_ADDR_MAP", "Real addr calibration", null, null,
                AxisDefinition("z", 0x02, 0x70, 2, 16, 1, 2, "%", "X", "X", emptyList())
            )
            val bracketLdrxnDef = TableDefinition(
                "[LDRXN] - Max specified load", "Target load", null, null,
                AxisDefinition("z", 0x02, 0x74, 2, 16, 1, 2, "%", "0.0234375 * X", "X", emptyList())
            )
            val mlhfmScalarDecoy = TableDefinition(
                "MLHFM_MAX_LIMIT", "Scalar max limit", null, null,
                AxisDefinition("z", 0x02, 0x78, 1, 16, 1, 1, "kg/h", "X", "X", emptyList())
            )
            MxTAgentEngine(File(dir, "non-can-axis-addr-ldrxn")).use { e2 ->
                e2.platform = EcuPlatform.ME7
                val m2 = Map3d(arrayOf(1000.0, 5000.0), arrayOf(0.0), arrayOf(arrayOf(150.0, 150.0)))
                val m1 = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2500.0)))
                val mlhfmCurve = horizInit
                e2.mapList = listOf(
                    nonCanAxisDecoy to m2, nonCanAxisReal to m2,
                    nonCanAddrDecoy to m1, nonCanAddrReal to m2,
                    TableDefinition("CUSTOM_ONLY_AXIS Axis", "", null, null, AxisDefinition("z", 0x02, 0x72, 2, 16, 1, 2, "rpm", "X", "X", emptyList())) to m2,
                    TableDefinition("CUSTOM_ONLY_ADDR addr", "", null, null, AxisDefinition("z", 0x02, 0x73, 1, 16, 1, 1, "", "X", "X", emptyList())) to m1,
                    bracketLdrxnDef to m2,
                    mlhfmScalarDecoy to m1, horizDef to mlhfmCurve
                )
                e2.tableDefs = e2.mapList.map { it.first }
                assertEquals("Real calibration", e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_AXIS_MAP") })["description"]!!.jsonPrimitive.content)
                assertTrue(e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_AXIS_MAP Axis") })["ok"]!!.jsonPrimitive.boolean)
                assertEquals("Real addr calibration", e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_ADDR_MAP") })["description"]!!.jsonPrimitive.content)
                // Non-exact lookups when ONLY an `endsWith(" axis")` or `contains(" addr")` table exists MUST fail (not match decoy!),
                // while exact-name lookup still succeeds via fallback!
                assertFalse(e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_ONLY_AXIS") })["ok"]!!.jsonPrimitive.boolean, "findMap must reject sole 'CUSTOM_ONLY_AXIS Axis' decoy")
                assertTrue(e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_ONLY_AXIS Axis") })["ok"]!!.jsonPrimitive.boolean)
                assertFalse(e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_ONLY_ADDR") })["ok"]!!.jsonPrimitive.boolean, "findMap must reject sole 'CUSTOM_ONLY_ADDR addr' decoy")
                assertTrue(e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "CUSTOM_ONLY_ADDR addr") })["ok"]!!.jsonPrimitive.boolean)
                assertEquals("MLHFM", e2.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "MLHFM") })["name"]!!.jsonPrimitive.content)
                // Test-Auditor #3: also verify vertical Nx1 MLHFM (zAxis.size > 1, colCount == 1) beats 1x1 MLHFM_MAX_LIMIT scalar (value 2500 > 1000)
                val vertMlhfmDef = TableDefinition(
                    "MLHFM", "Vertical 6x1 MAF", null, null,
                    AxisDefinition("z", 0x02, 0x7A, 6, 16, 6, 1, "kg/h", "0.1 * X", "X", emptyList())
                )
                val vertMlhfmMap = Map3d(arrayOf(0.0), arrayOf(0.0, 1.0, 2.0, 3.0, 4.0, 5.0), arrayOf(arrayOf(0.0), arrayOf(15.0), arrayOf(60.0), arrayOf(220.0), arrayOf(550.0), arrayOf(1000.0)))
                assertEquals(
                    "MLHFM",
                    MxTAgentEngine(File(dir, "vert-mlhfm-vs-scalar")).use { ve ->
                        ve.platform = EcuPlatform.ME7
                        ve.mapList = listOf(mlhfmScalarDecoy to m1, vertMlhfmDef to vertMlhfmMap)
                        ve.tableDefs = ve.mapList.map { it.first }
                        ve.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "MLHFM") })["name"]!!.jsonPrimitive.content
                    },
                    "Vertical Nx1 MLHFM curve must beat 1x1 MLHFM_MAX_LIMIT scalar decoy (Test-Auditor #3)"
                )
                val brkSim = e2.callTool("mxt_simulate", buildJsonObject { put("mode", "static"); put("rpm", 5000.0); put("load", 160.0) })
                assertEquals(150.0, brkSim["ldrxn_target"]!!.jsonPrimitive.double, 1e-4, "Static sim must resolve bracketed [LDRXN] target")

                // me7.mlhfm non-throwing refusal (no open draft) must preserve pendingProposals["MLHFM"]
                val mlhfmSentinel = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(99.0)))
                e2.pendingProposals["MLHFM"] = horizDef to mlhfmSentinel
                e2.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
                })
                val mlhfmNoDraft = e2.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed"); put("apply_to_draft", true)
                })
                assertFalse(mlhfmNoDraft["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
                assertTrue(e2.pendingProposals["MLHFM"]!!.second === mlhfmSentinel, "Refused me7.mlhfm write must preserve pendingProposals['MLHFM']")
            }

            assertTrue(hEng.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
            })["ok"]!!.jsonPrimitive.boolean)
            val hRes = hEng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "mlhfm"); put("mode", "closed"); put("apply_to_draft", true)
            })
            assertTrue(hRes["ok"]!!.jsonPrimitive.boolean, "Horizontal 1x6 MLHFM apply must succeed: $hRes")
            assertEquals(200.0, hRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6)
            assertEquals(6, hRes["total_rows"]!!.jsonPrimitive.int)
            assertTrue(hRes["changed_rows"]!!.jsonPrimitive.int > 0, "Horizontal MLHFM closed-loop fit must adjust rows")
            assertEquals(950.0, hRes["top_flow_before_kgh"]!!.jsonPrimitive.double, 0.5)
            assertTrue(hRes["top_flow_after_kgh"]!!.jsonPrimitive.double > 500.0)
            assertTrue(hRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
            // pendingProposals["MLHFM"] must preserve the horizontal 1x6 writeMap shape (not 6x1 column vector)
            val mlhfmProp = assertNotNull(hEng.pendingProposals["MLHFM"])
            assertEquals(1, mlhfmProp.second.zAxis.size)
            assertEquals(6, mlhfmProp.second.zAxis[0].size)

            // Raw disk byte verification at 0x20..0x2B (6 little-endian u16 values with scale 0.1 kg/h):
            // initial raw u16 counts were [2000, 2200, 2800, 4000, 6200, 9500]
            val draftBytes = assertNotNull(hEng.writableDraftBin()).readBytes()
            val expectedInitCounts = intArrayOf(2000, 2200, 2800, 4000, 6200, 9500)
            val writtenCounts = IntArray(6) { c ->
                val off = 0x20 + c * 2
                (draftBytes[off].toInt() and 0xFF) or ((draftBytes[off + 1].toInt() and 0xFF) shl 8)
            }
            assertTrue(
                writtenCounts.indices.any { c -> abs(writtenCounts[c] - expectedInitCounts[c]) > 5 },
                "Horizontal MLHFM write must persist modified raw u16 counts at 0x20..0x2B, got ${writtenCounts.toList()}"
            )

            // Bug-Hunter #1: Bosch HFM5 reverse-flow MLHFM with raw `0.1 * X` equation (no `- 200` in XDF) + BIN MLOFS = 200.0
            // and reverse-flow cells < 180 kg/h (e.g., 120.0 kg/h at 0V) MUST read MLOFS = 200.0 from BIN (NOT 0.0!)
            // so reverse-flow cells stay untouched and idle (212 kg/h = 12 net) scales around 200.0!
            val hfm5MlhfmDef = TableDefinition(
                "MLHFM", "HFM5 raw 0.1*X MAF",
                null,
                AxisDefinition("y", 0x02, 0x04, 6, 16, 6, 1, "V", "0.001 * X", "X", emptyList()),
                AxisDefinition("z", 0x02, 0x20, 6, 16, 6, 1, "kg/h", "0.1 * X", "X", emptyList())
            )
            val hfm5MlofsDef = TableDefinition(
                "MLOFS", "MAF offset kg/h", null, null,
                AxisDefinition("z", 0x02, 0x40, 1, 16, 1, 1, "kg/h", "0.1 * X", "X", emptyList())
            )
            val hfm5Map = Map3d(
                xAxis = arrayOf(0.0),
                yAxis = arrayOf(0.0, 1.0, 1.5, 2.5, 3.5, 4.8),
                zAxis = arrayOf(arrayOf(120.0), arrayOf(200.0), arrayOf(212.0), arrayOf(320.0), arrayOf(580.0), arrayOf(1000.0))
            )
            val hfm5MlofsMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(200.0)))
            MxTAgentEngine(File(dir, "hfm5-reverse-flow-store")).use { hfm5Eng ->
                hfm5Eng.platform = EcuPlatform.ME7
                hfm5Eng.tableDefs = listOf(hfm5MlhfmDef, hfm5MlofsDef)
                hfm5Eng.mapList = listOf(hfm5MlhfmDef to hfm5Map, hfm5MlofsDef to hfm5MlofsMap)
                hfm5Eng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
                })
                val hfm5Res = hfm5Eng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed")
                })
                assertTrue(hfm5Res["ok"]!!.jsonPrimitive.boolean, "HFM5 reverse-flow MLHFM calc failed: $hfm5Res")
                assertEquals(200.0, hfm5Res["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6, "HFM5 raw 0.1*X with BIN MLOFS=200 must use 200.0 (not 0.0!)")
                val propHfm5 = assertNotNull(hfm5Eng.pendingProposals["MLHFM"]?.second)
                assertEquals(120.0, propHfm5.zAxis[0][0], 1e-4, "Reverse-flow cell below MLOFS (120 kg/h) must stay untouched")
                assertEquals(200.0, propHfm5.zAxis[1][0], 1e-4, "Zero-net-flow cell at MLOFS (200 kg/h) must stay untouched")
                assertTrue(
                    propHfm5.zAxis[2][0] in 205.0..218.0,
                    "Idle 212 kg/h (12 net) must scale around MLOFS=200 (not jump to ~226 kg/h!), got ${propHfm5.zAxis[2][0]}"
                )
                // Also verify poly_degree=3 preserves reverse-flow cells (<=200) and floors forward cells >= 200.0!
                val hfm5PolyRes = hfm5Eng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed"); put("poly_degree", 3)
                })
                assertTrue(hfm5PolyRes["ok"]!!.jsonPrimitive.boolean, "HFM5 raw 0.1*X poly fit failed: $hfm5PolyRes")
                val propHfm5Poly = assertNotNull(hfm5Eng.pendingProposals["MLHFM"]?.second)
                assertEquals(120.0, propHfm5Poly.zAxis[0][0], 1e-4, "Raw 0.1*X poly fit must preserve reverse-flow cell (120 kg/h)")
                assertEquals(200.0, propHfm5Poly.zAxis[1][0], 1e-4, "Raw 0.1*X poly fit must preserve zero-net cell (200 kg/h)")
                assertTrue(propHfm5Poly.zAxis[2][0] >= 200.0, "Raw 0.1*X poly fit forward cell must stay >= MLOFS (200), got ${propHfm5Poly.zAxis[2][0]}")

                // Mutation M12: XDF without `- 200` + NO MLOFS table + zero-based Hitachi curve (z[0]=0.0) -> detectMlofsKgH must yield 0.0 (not hardcoded 200.0)!
                val hitachiMap = Map3d(
                    xAxis = arrayOf(0.0),
                    yAxis = arrayOf(0.0, 1.0, 1.5, 2.5, 3.5, 4.8),
                    zAxis = arrayOf(arrayOf(0.0), arrayOf(5.0), arrayOf(18.0), arrayOf(120.0), arrayOf(380.0), arrayOf(800.0))
                )
                hfm5Eng.tableDefs = listOf(hfm5MlhfmDef)
                hfm5Eng.mapList = listOf(hfm5MlhfmDef to hitachiMap)
                val hitachiNoMlofsRes = hfm5Eng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed")
                })
                assertTrue(hitachiNoMlofsRes["ok"]!!.jsonPrimitive.boolean)
                assertEquals(0.0, hitachiNoMlofsRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6, "Zero-based MLHFM without MLOFS table must auto-detect mlofs=0.0 (M12)")

                // Mutation M41: raw Bosch curve (z[0]=200.0) with negative corrupted BIN MLOFS (-50.0) -> must reject < 0.0 and fall back to detectMlofsKgH (200.0)!
                val rawBosch200Map = Map3d(
                    xAxis = arrayOf(0.0),
                    yAxis = arrayOf(0.0, 1.0, 1.5, 2.5, 3.5, 4.8),
                    zAxis = arrayOf(arrayOf(200.0), arrayOf(205.0), arrayOf(220.0), arrayOf(320.0), arrayOf(580.0), arrayOf(1000.0))
                )
                hfm5Eng.tableDefs = listOf(hfm5MlhfmDef, hfm5MlofsDef)
                hfm5Eng.mapList = listOf(hfm5MlhfmDef to rawBosch200Map, hfm5MlofsDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(-50.0))))
                val negMlofsRes = hfm5Eng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed")
                })
                assertTrue(negMlofsRes["ok"]!!.jsonPrimitive.boolean)
                assertEquals(200.0, negMlofsRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6, "Negative BIN MLOFS (-50.0) must be rejected in favor of detectMlofsKgH=200.0 (M41)")

                // Exact MLOFS == 0.0 boundary (it >= 0.0 vs it > 0.0): explicit BIN MLOFS=0.0 must be honored even when z[0]=200.0!
                hfm5Eng.mapList = listOf(hfm5MlhfmDef to rawBosch200Map, hfm5MlofsDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))))
                val zeroMlofsRes = hfm5Eng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed")
                })
                assertTrue(zeroMlofsRes["ok"]!!.jsonPrimitive.boolean)
                assertEquals(0.0, zeroMlofsRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6, "Exact BIN MLOFS=0.0 must be accepted (it >= 0.0, not falling back to 200.0)")
            }

            // Round-12 Bug-Hunter #2: Signed 16-bit net-airflow MLHFM (`mmedtypeflags="0x03"`, `equation="X*0.1"`, matching 2350WRHJ.xdf)
            // alongside BIN MLOFS=200.0 MUST detect xdfAlreadyNetAirflow -> mlofsVal=0.0 so cells in (0, 200] kg/h actually scale
            // instead of freezing at old values while reverse-flow cells (< 0) stay untouched!
            val signedMlhfmXdf = File(dir, "hfm5_signed.xdf").apply {
                writeText(
                    """
                    <XDFFORMAT version="1.60">
                      <XDFHEADER><flags>0x1</flags><fileversion>1.0</fileversion><deftitle>HFM5 Signed Net</deftitle>
                        <BASEOFFSET offset="0" subtract="0" />
                        <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                      </XDFHEADER>
                      <XDFTABLE uniqueid="0x3011" flags="0x0">
                        <title>MLHFM</title>
                        <description>Signed net-airflow MAF (X*0.1)</description>
                        <XDFAXIS id="x" uniqueid="0x0">
                          <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x00" mmedelementsizebits="16" mmedcolcount="1" />
                          <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" />
                          <MATH equation="X"><VAR id="X" /></MATH>
                        </XDFAXIS>
                        <XDFAXIS id="y" uniqueid="0x0">
                          <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x04" mmedelementsizebits="16" mmedrowcount="6" />
                          <units>V</units><indexcount>6</indexcount>
                          <MATH equation="0.001 * X"><VAR id="X" /></MATH>
                        </XDFAXIS>
                        <XDFAXIS id="z">
                          <EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0x20" mmedelementsizebits="16" mmedrowcount="6" mmedcolcount="1" />
                          <units>kg/h</units><decimalpl>1</decimalpl><min>-3276.8</min><max>3276.7</max>
                          <MATH equation="X * 0.1"><VAR id="X" /></MATH>
                        </XDFAXIS>
                      </XDFTABLE>
                      <XDFCONSTANT uniqueid="0x3012">
                        <title>MLOFS</title>
                        <description>MAF offset</description>
                        <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" />
                        <units>kg/h</units>
                        <MATH equation="0.1 * X"><VAR id="X" /></MATH>
                      </XDFCONSTANT>
                    </XDFFORMAT>
                    """.trimIndent()
                )
            }
            val signedMlhfmBin = File(dir, "hfm5_signed.bin").apply {
                val b = ByteArray(0x60)
                val mv = intArrayOf(0, 500, 1000, 1500, 2500, 4800)
                for (i in mv.indices) {
                    b[0x04 + i * 2] = (mv[i] and 0xFF).toByte()
                    b[0x04 + i * 2 + 1] = ((mv[i] ushr 8) and 0xFF).toByte()
                }
                // Signed i16 counts: [-800, -300, 0, 120, 1200, 8000] -> [-80.0, -30.0, 0.0, 12.0, 120.0, 800.0] kg/h
                val zSigned = intArrayOf(-800, -300, 0, 120, 1200, 8000)
                for (i in zSigned.indices) {
                    val v = zSigned[i] and 0xFFFF
                    b[0x20 + i * 2] = (v and 0xFF).toByte()
                    b[0x20 + i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
                }
                b[0x40] = (2000 and 0xFF).toByte()
                b[0x41] = ((2000 ushr 8) and 0xFF).toByte()
                writeBytes(b)
            }
            MxTAgentEngine(File(dir, "hfm5-signed-cl")).use { signedEng ->
                assertTrue(signedEng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", signedMlhfmBin.absolutePath); put("definition_path", signedMlhfmXdf.absolutePath); put("platform", "ME7")
                })["ok"]!!.jsonPrimitive.boolean)
                signedEng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
                signedEng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
                })
                val signedRes = signedEng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed"); put("apply_to_draft", true)
                })
                assertTrue(signedRes["ok"]!!.jsonPrimitive.boolean, "Signed 0x03 MLHFM calc failed: $signedRes")
                assertEquals(0.0, signedRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6, "Signed 0x03 net-airflow MLHFM must yield mlofs=0.0 even when BIN MLOFS=200")
                assertTrue(signedRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
                val signedBytes = assertNotNull(signedEng.writableDraftBin()).readBytes()
                val rawI16 = (0 until 6).map { i ->
                    ((signedBytes[0x20 + i * 2].toInt() and 0xFF) or ((signedBytes[0x20 + i * 2 + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
                }
                assertEquals(listOf(-800, -300, 0), rawI16.take(3), "Signed MLHFM must preserve reverse-flow raw i16 counts [-800, -300, 0], got $rawI16")
                assertTrue(rawI16[3] != 120 || rawI16[4] != 1200, "Signed MLHFM forward cells in (0, 200] kg/h must scale (not stay frozen by false MLOFS=200), got $rawI16")
            }

            // Direct MlhfmFitter, ClosedLoopFuelingCorrectionManager, and OpenLoopMlhfmCorrectionManager boundary pins
            // (kills M3b, M3d, M1c, M1d, M2c, M2d, M2e):
            val fitterUndershootIn = Map3d(
                emptyArray(),
                arrayOf(0.0, 1.0, 1.5, 2.5, 3.5, 4.8),
                arrayOf(arrayOf(120.0), arrayOf(200.0), arrayOf(201.0), arrayOf(210.0), arrayOf(580.0), arrayOf(1000.0))
            )
            val fittedUndershoot = MlhfmFitter.fitMlhfm(fitterUndershootIn, degree = 3, enforceMonotone = true, mlofsKgH = 200.0)
            assertEquals(120.0, fittedUndershoot.zAxis[0][0], 1e-4)
            assertEquals(200.0, fittedUndershoot.zAxis[1][0], 1e-4, "Forward-cell undershoot must not pull z[1]=200 down under PAVA (M3d)")
            assertTrue(fittedUndershoot.zAxis[2][0] >= 200.0, "Forward-cell fit undershoot (~187.8) must floor at mlofsKgH=200.0, got ${fittedUndershoot.zAxis[2][0]} (M3d)")

            val fitterOvershootEqIn = Map3d(
                emptyArray(),
                arrayOf(0.0, 1.0, 1.5, 2.5, 3.5, 4.8),
                arrayOf(arrayOf(180.0), arrayOf(200.0), arrayOf(290.0), arrayOf(420.0), arrayOf(620.0), arrayOf(800.0))
            )
            val fittedOvershootEq = MlhfmFitter.fitMlhfm(fitterOvershootEqIn, degree = 3, enforceMonotone = false, mlofsKgH = 200.0)
            assertEquals(200.0, fittedOvershootEq.zAxis[1][0], 1e-4, "Exact z[1]==mlofsKgH (200.0) must stay untouched even when polynomial fit overshoots >200 (M3b)")

            // ClosedLoopFuelingCorrectionManager floor at mlofsKgH (0.0 and 200.0) when factor < 0.0 (kills M1c, M1d)
            val clNegLog = mapOf(
                Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to (0..12).map { it * 0.1 },
                Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to List(13) { 2.9 },
                Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(13) { 0.5 },
                Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(13) { 1.0 },
                Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(13) { 1.0 },
                Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(13) { 25.0 },
                Me7LogFileContract.Header.RPM_COLUMN_HEADER to List(13) { 2500.0 },
            )
            val clFloorZeroMap = Map3d(emptyArray(), arrayOf(0.0, 1.0, 5.0), arrayOf(arrayOf(-10.0), arrayOf(100.0), arrayOf(800.0)))
            val clFloorZeroMgr = ClosedLoopFuelingCorrectionManager(0.0, 0.0, 50.0, mlofsKgH = 0.0, useRobustEstimator = false)
            clFloorZeroMgr.correct(clNegLog, clFloorZeroMap)
            assertEquals(-10.0, clFloorZeroMgr.closedLoopMlhfmCorrection!!.correctedMlhfm.zAxis[0][0], 1e-4)
            assertEquals(0.0, clFloorZeroMgr.closedLoopMlhfmCorrection!!.correctedMlhfm.zAxis[1][0], 1e-4, "Negative closed-loop factor must floor forward cell at 0.0 (M1c)")

            val clFloor200Map = Map3d(emptyArray(), arrayOf(0.0, 1.0, 5.0), arrayOf(arrayOf(150.0), arrayOf(250.0), arrayOf(1000.0)))
            val clFloor200Mgr = ClosedLoopFuelingCorrectionManager(0.0, 0.0, 50.0, mlofsKgH = 200.0, useRobustEstimator = false)
            clFloor200Mgr.correct(clNegLog, clFloor200Map)
            assertEquals(150.0, clFloor200Mgr.closedLoopMlhfmCorrection!!.correctedMlhfm.zAxis[0][0], 1e-4)
            assertEquals(200.0, clFloor200Mgr.closedLoopMlhfmCorrection!!.correctedMlhfm.zAxis[1][0], 1e-4, "Negative closed-loop factor must floor forward cell at mlofsKgH=200.0 (M1d)")

            // OpenLoopMlhfmCorrectionManager net scaling around mlofsKgH=200 (M2e) AND floor at mlofsKgH=0/200 when factor < 0 (M2c, M2d)
            fun synthOlLogs(stftVal: Double): Pair<Map<Me7LogFileContract.Header, List<Double>>, Map<String, List<Double>>> {
                val n = 20
                val rpms = (0 until n).map { 2500.0 + it * 150.0 }
                val volts = (0 until n).map { 1.5 + it * 0.15 }
                val me7 = mapOf(
                    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to (0 until n).map { it * 0.05 },
                    Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
                    Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to List(n) { 0.0 },
                    Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to volts,
                    Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to List(n) { 0.80 },
                    Me7LogFileContract.Header.STFT_COLUMN_HEADER to List(n) { stftVal },
                    Me7LogFileContract.Header.LTFT_COLUMN_HEADER to List(n) { 1.0 },
                    Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to List(n) { 12.0 },
                    Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to List(n) { 120.0 },
                )
                val afr = mapOf(
                    AfrLogFileContract.TIMESTAMP to (0 until n).map { it * 0.05 },
                    AfrLogFileContract.RPM_HEADER to rpms,
                    AfrLogFileContract.TPS_HEADER to List(n) { 100.0 },
                    AfrLogFileContract.AFR_HEADER to List(n) { 0.80 * 14.7 },
                    AfrLogFileContract.BOOST_HEADER to List(n) { 15.0 },
                )
                return me7 to afr
            }
            val (olPosMe7, olPosAfr) = synthOlLogs(stftVal = 1.20)
            val olNetMap = Map3d(
                emptyArray(),
                arrayOf(0.5, 1.0, 2.0, 3.0, 4.0, 4.8),
                arrayOf(arrayOf(120.0), arrayOf(200.0), arrayOf(212.0), arrayOf(320.0), arrayOf(600.0), arrayOf(1000.0))
            )
            val olNetMgr = OpenLoopMlhfmCorrectionManager(80.0, 2000.0, 5, 5, 16.0, mlofsKgH = 200.0)
            olNetMgr.correct(listOf(AlignedLogs(olPosMe7, olPosAfr, 0.0)), olNetMap)
            val olNetOut = olNetMgr.openLoopCorrection!!.correctedMlhfm
            assertEquals(120.0, olNetOut.zAxis[0][0], 1e-4)
            assertEquals(200.0, olNetOut.zAxis[1][0], 1e-4)
            assertTrue(
                olNetOut.zAxis[2][0] in 212.5..216.0,
                "Open-loop mlofsKgH=200 must scale net (212-200)*1.20+200=214.4 (not gross 212*1.20=254.4!), got ${olNetOut.zAxis[2][0]} (M2e)"
            )

            val (olNegMe7, olNegAfr) = synthOlLogs(stftVal = -2.0)
            val olFloorZeroMap = Map3d(
                emptyArray(),
                arrayOf(0.5, 1.0, 2.0, 3.0, 4.0, 4.8),
                arrayOf(arrayOf(-10.0), arrayOf(0.0), arrayOf(100.0), arrayOf(250.0), arrayOf(500.0), arrayOf(800.0))
            )
            val olFloorZeroMgr = OpenLoopMlhfmCorrectionManager(80.0, 2000.0, 5, 5, 16.0, mlofsKgH = 0.0)
            olFloorZeroMgr.correct(listOf(AlignedLogs(olNegMe7, olNegAfr, 0.0)), olFloorZeroMap)
            assertEquals(-10.0, olFloorZeroMgr.openLoopCorrection!!.correctedMlhfm.zAxis[0][0], 1e-4)
            assertEquals(0.0, olFloorZeroMgr.openLoopCorrection!!.correctedMlhfm.zAxis[2][0], 1e-4, "Negative open-loop factor must floor forward cell at 0.0 (M2c)")

            val olFloor200Mgr = OpenLoopMlhfmCorrectionManager(80.0, 2000.0, 5, 5, 16.0, mlofsKgH = 200.0)
            olFloor200Mgr.correct(listOf(AlignedLogs(olNegMe7, olNegAfr, 0.0)), olNetMap)
            assertEquals(120.0, olFloor200Mgr.openLoopCorrection!!.correctedMlhfm.zAxis[0][0], 1e-4)
            assertEquals(200.0, olFloor200Mgr.openLoopCorrection!!.correctedMlhfm.zAxis[2][0], 1e-4, "Negative open-loop factor must floor forward cell at mlofsKgH=200.0 (M2d)")

            // Round-11 Bug-Hunter Blocking #1: Bosch HFM5 with `- 200` XDF equation (`0.1 * X - 200`, so reverse-flow raw counts
            // [1200, 1700, 2000] decode to [-80.0, -30.0, 0.0] kg/h while BIN MLOFS = 200.0 -> mlofsVal = 0.0) MUST preserve
            // negative reverse-flow cells untouched in mode="closed", mode="open", AND poly_degree=3 (never clamp to 0.0 / raw 2000)!
            val hfm5SubXdf = File(dir, "hfm5_sub200.xdf").apply {
                writeText(
                    """
                    <XDFFORMAT version="1.60">
                      <XDFHEADER><flags>0x1</flags><fileversion>1.0</fileversion><deftitle>HFM5 Sub200</deftitle>
                        <BASEOFFSET offset="0" subtract="0" />
                        <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="0" lsbfirst="1" float="0" />
                      </XDFHEADER>
                      <XDFTABLE uniqueid="0x3001" flags="0x0">
                        <title>MLHFM</title>
                        <description>HFM5 MAF (0.1*X - 200)</description>
                        <XDFAXIS id="x" uniqueid="0x0">
                          <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x00" mmedelementsizebits="16" mmedcolcount="1" />
                          <units>-</units><indexcount>1</indexcount><LABEL index="0" value="0" />
                          <MATH equation="X"><VAR id="X" /></MATH>
                        </XDFAXIS>
                        <XDFAXIS id="y" uniqueid="0x0">
                          <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x04" mmedelementsizebits="16" mmedrowcount="6" />
                          <units>V</units><indexcount>6</indexcount>
                          <MATH equation="0.001 * X"><VAR id="X" /></MATH>
                        </XDFAXIS>
                        <XDFAXIS id="z">
                          <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16" mmedrowcount="6" mmedcolcount="1" />
                          <units>kg/h</units><decimalpl>1</decimalpl><min>-200</min><max>6353.5</max>
                          <MATH equation="0.1 * X - 200"><VAR id="X" /></MATH>
                        </XDFAXIS>
                      </XDFTABLE>
                      <XDFCONSTANT uniqueid="0x3002">
                        <title>MLOFS</title>
                        <description>MAF offset</description>
                        <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x40" mmedelementsizebits="16" />
                        <units>kg/h</units>
                        <MATH equation="0.1 * X"><VAR id="X" /></MATH>
                      </XDFCONSTANT>
                    </XDFFORMAT>
                    """.trimIndent()
                )
            }
            val hfm5SubBin = File(dir, "hfm5_sub200.bin").apply {
                val b = ByteArray(0x60)
                val mv = intArrayOf(0, 500, 1000, 1500, 2500, 4800)
                for (i in mv.indices) {
                    b[0x04 + i * 2] = (mv[i] and 0xFF).toByte()
                    b[0x04 + i * 2 + 1] = ((mv[i] ushr 8) and 0xFF).toByte()
                }
                // Raw uint16 counts [1200, 1700, 2000, 2120, 3200, 10000] -> [-80, -30, 0, 12, 120, 800] kg/h
                val zRaw = intArrayOf(1200, 1700, 2000, 2120, 3200, 10000)
                for (i in zRaw.indices) {
                    b[0x20 + i * 2] = (zRaw[i] and 0xFF).toByte()
                    b[0x20 + i * 2 + 1] = ((zRaw[i] ushr 8) and 0xFF).toByte()
                }
                // MLOFS @ 0x40 = 2000 -> 200.0 kg/h
                b[0x40] = (2000 and 0xFF).toByte()
                b[0x41] = ((2000 ushr 8) and 0xFF).toByte()
                writeBytes(b)
            }
            val olLogSrc = OpenLoopPair.ME7_LOG
            val olAfrSrc = OpenLoopPair.WIDEBAND_LOG
            assertTrue(olLogSrc.exists() && olAfrSrc.exists(), "Required public open-loop ME7/Zeitronix fixtures must exist")
            val openLoopLog = olLogSrc.copyTo(File(dir, "hfm5_ol.csv"), overwrite = true)
            val openLoopAfr = olAfrSrc.copyTo(File(dir, "hfm5_afr.csv"), overwrite = true)
            fun readRawU16Row(binFile: File): List<Int> {
                val bytes = binFile.readBytes()
                return (0 until 6).map { i ->
                    (bytes[0x20 + i * 2].toInt() and 0xFF) or ((bytes[0x20 + i * 2 + 1].toInt() and 0xFF) shl 8)
                }
            }
            // (a) mode="closed" with apply_to_draft=true
            MxTAgentEngine(File(dir, "hfm5-sub200-cl")).use { subEng ->
                assertTrue(subEng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", hfm5SubBin.absolutePath); put("definition_path", hfm5SubXdf.absolutePath); put("platform", "ME7")
                })["ok"]!!.jsonPrimitive.boolean)
                subEng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
                subEng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(log.absolutePath)) })
                })
                val clRes = subEng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed"); put("apply_to_draft", true)
                })
                assertTrue(clRes["ok"]!!.jsonPrimitive.boolean, "HFM5 -200 closed-loop failed: $clRes")
                assertTrue(clRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "Closed-loop -200 apply must actually write draft BIN")
                assertEquals(0.0, clRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6)
                val rawCl = readRawU16Row(assertNotNull(subEng.writableDraftBin()))
                assertEquals(listOf(1200, 1700, 2000), rawCl.take(3), "Closed-loop -200 XDF must preserve reverse-flow raw counts [1200, 1700, 2000], got $rawCl")
                assertTrue(rawCl.drop(3) != listOf(2120, 3200, 10000), "Closed-loop -200 XDF must actually modify forward-flow cells on disk, got $rawCl")
                // (b) mode="closed" with poly_degree=3 and apply_to_draft=true
                val polyRes = subEng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "closed"); put("poly_degree", 3); put("apply_to_draft", true)
                })
                assertTrue(polyRes["ok"]!!.jsonPrimitive.boolean, "HFM5 -200 poly_degree=3 failed: $polyRes")
                assertTrue(polyRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "Poly-fit -200 apply must actually write draft BIN")
                val rawPoly = readRawU16Row(assertNotNull(subEng.writableDraftBin()))
                assertEquals(listOf(1200, 1700, 2000), rawPoly.take(3), "Poly-fit -200 XDF must preserve reverse-flow raw counts [1200, 1700, 2000], got $rawPoly")
                assertTrue(rawPoly.drop(3) != rawCl.drop(3), "Poly-fit -200 XDF must write smoothed forward-flow cells on disk, got $rawPoly")
            }
            // (c) mode="open" with apply_to_draft=true
            MxTAgentEngine(File(dir, "hfm5-sub200-ol")).use { subOlEng ->
                assertTrue(subOlEng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", hfm5SubBin.absolutePath); put("definition_path", hfm5SubXdf.absolutePath); put("platform", "ME7")
                })["ok"]!!.jsonPrimitive.boolean)
                subOlEng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
                subOlEng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load")
                    put("paths", buildJsonArray { add(JsonPrimitive(openLoopLog.absolutePath)) })
                    put("afr_path", openLoopAfr.absolutePath)
                })
                val olRes = subOlEng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "mlhfm"); put("mode", "open"); put("apply_to_draft", true)
                })
                assertTrue(olRes["ok"]!!.jsonPrimitive.boolean, "HFM5 -200 open-loop failed: $olRes")
                assertTrue(olRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "Open-loop -200 apply must actually write draft BIN")
                assertEquals(0.0, olRes["mlofs_kgh"]!!.jsonPrimitive.double, 1e-6)
                val rawOl = readRawU16Row(assertNotNull(subOlEng.writableDraftBin()))
                assertEquals(listOf(1200, 1700, 2000), rawOl.take(3), "Open-loop -200 XDF must preserve reverse-flow raw counts [1200, 1700, 2000], got $rawOl")
            }
        }
    }

    // ── Bug 4, 5, 6 (Public synthetic MED17 XDF — runs without private fixtures) ──

    @Test
    fun `Bug 4, 5, 6 - synthetic MED17 tests canonical aliases, 16-bit 100pct notice, RPM rescale, Z-only KFZW, and per-fuel reverse PFI`(@TempDir dir: File) {
        val synthXdf = File(dir, "synth_med17.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER><deftitle>SynthMED17</deftitle></XDFHEADER>
                  <XDFTABLE uniqueid="0x1">
                    <title>Opt eng tq</title>
                    <description>KFMIOP rlmdzs_w(%) vs nmot_w(1/min) = %</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x04" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>4</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x10" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>4</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16" mmedrowcount="4" mmedcolcount="4" />
                      <units>%</units><MATH equation="0.00152587890625 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x1B">
                    <title>Tgt filling</title>
                    <description>KFMIRL milsol_w(%) vs nmot_w(1/min) = %</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x42" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.00152587890625 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x48" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x50" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2" />
                      <units>%</units><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>Delta ignition during warm-up if CHDT_SY == 0</title>
                    <description>KFZWWLRLCH rl(%) vs tmotzwwl_w(deg C) = Grad KW</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedaddress="0x60" mmedelementsizebits="8" mmedmajorstridebits="8" />
                      <units>%</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedaddress="0x64" mmedelementsizebits="8" mmedmajorstridebits="8" />
                      <units>C</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x68" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2" />
                      <units>deg</units><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2B">
                    <title>Correcting the opt model ref ignition in HSP exh cam in the calibration pos</title>
                    <description>KFDZWOHSPA</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x70" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x74" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x78" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2" />
                      <units>deg</units><MATH equation="0.0029296875 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2C">
                    <title>Opt model ref ignition</title>
                    <description>ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOpt_GM</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x70" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x74" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x80" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2" />
                      <units>deg</units><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3">
                    <title>Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0</title>
                    <description>IgCtl_agGDIout_GM_0_ Gasoline 0</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x90" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x98" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0xA0" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="3" />
                      <units>deg</units><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3B">
                    <title>Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0</title>
                    <description>IgCtl_agGDIout_GM_0_ Ethanol 0</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x90" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x98" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0xB0" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="3" />
                      <units>deg</units><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3C">
                    <title>Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1</title>
                    <description>IgCtl_agGDIout_GM_0_ Gasoline 1</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x90" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x98" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x01" mmedaddress="0x120" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="3" />
                      <units>deg</units><MATH equation="0.75 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFCONSTANT uniqueid="0x4">
                    <title>Conv rel fuel mass rk into effective inj time te Ethanol 0</title>
                    <description>KRKATE Ethanol 0 ms/%</description>
                    <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xC0" mmedelementsizebits="16" />
                    <units>ms/%</units><MATH equation="0.0001 * X"><VAR id="X" /></MATH>
                  </XDFCONSTANT>
                  <XDFCONSTANT uniqueid="0x5">
                    <title>Conv rel fuel mass rk into effective inj time te Gasoline 0</title>
                    <description>KRKATE Gasoline 0 ms/%</description>
                    <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xC4" mmedelementsizebits="16" />
                    <units>ms/%</units><MATH equation="0.0001 * X"><VAR id="X" /></MATH>
                  </XDFCONSTANT>
                  <XDFCONSTANT uniqueid="0x6">
                    <title>Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0</title>
                    <description>KRKATEPFI Ethanol 0 ms/%</description>
                    <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xC8" mmedelementsizebits="16" />
                    <units>ms/%</units><MATH equation="0.0001 * X"><VAR id="X" /></MATH>
                  </XDFCONSTANT>
                  <XDFCONSTANT uniqueid="0x7">
                    <title>Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0</title>
                    <description>KRKATEPFI Gasoline 0 ms/%</description>
                    <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xCC" mmedelementsizebits="16" />
                    <units>ms/%</units><MATH equation="0.0001 * X"><VAR id="X" /></MATH>
                  </XDFCONSTANT>
                  <XDFTABLE uniqueid="0x8">
                    <title>PFI share normal op HOM warm Gasoline 0</title>
                    <description>InjSys_facPrtnPfiGdiHomNrmWrm_GM Gasoline 0</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xD0" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xD8" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0xE0" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="3" />
                      <units>-</units><MATH equation="0.00390625 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x9">
                    <title>PFI share normal op HOM warm Ethanol 0</title>
                    <description>InjSys_facPrtnPfiGdiHomNrmWrm_GM Ethanol 0</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xD0" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0xD8" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>3</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedaddress="0xF0" mmedelementsizebits="8" mmedrowcount="3" mmedcolcount="3" />
                      <units>-</units><MATH equation="0.00390625 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0xA">
                    <title>Fuel mass rel correction HO0 Gasoline 0</title>
                    <description>rk_w HO0 Gasoline 0 InjSys_RelMCorHom0_MAP</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x104" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x108" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2" />
                      <units>-</units><MATH equation="0.000030517578125 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0xB">
                    <title>Fuel mass rel correction HO1 Gasoline 0</title>
                    <description>rk_w HO1 Gasoline 0 InjSys_RelMCorHom1_MAP</description>
                    <XDFAXIS id="x">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>%</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.0234375 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x104" mmedelementsizebits="16" mmedmajorstridebits="16" />
                      <units>1/min</units><indexcount>2</indexcount><embedinfo type="1" /><MATH equation="0.25 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x110" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2" />
                      <units>-</units><MATH equation="0.000030517578125 * X"><VAR id="X" /></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val synthBin = File(dir, "synth_med17.bin").apply { writeBytes(ByteArray(512)) }
        val synthDefs = parseXdf(synthXdf)
        fun defBy(pred: (TableDefinition) -> Boolean) = synthDefs.first(pred)
        val initIop = Map3d(
            xAxis = arrayOf(50.0, 120.0, 200.0, 260.0),
            yAxis = arrayOf(1500.0, 3500.0, 5500.0, 7000.0),
            zAxis = arrayOf(
                arrayOf(15.0, 35.0, 60.0, 75.0),
                arrayOf(18.0, 45.0, 78.0, 95.0),
                arrayOf(16.0, 42.0, 72.0, 88.0),
                arrayOf(12.0, 32.0, 56.0, 70.0)
            )
        )
        val initZwGas = Map3d(
            xAxis = arrayOf(50.0, 150.0, 250.0),
            yAxis = arrayOf(2000.0, 4500.0, 7000.0),
            zAxis = arrayOf(
                arrayOf(24.0, 14.25, 6.0),
                arrayOf(27.0, 16.5, 8.25),
                arrayOf(30.0, 19.5, 11.25)
            )
        )
        val initZwEth = Map3d(
            xAxis = arrayOf(50.0, 150.0, 250.0),
            yAxis = arrayOf(2000.0, 4500.0, 7000.0),
            zAxis = arrayOf(
                arrayOf(27.0, 18.0, 12.0),
                arrayOf(30.0, 21.0, 15.0),
                arrayOf(33.0, 24.0, 18.0)
            )
        )
        val initPfi = Map3d(
            xAxis = arrayOf(80.0, 160.0, 240.0),
            yAxis = arrayOf(2500.0, 5000.0, 7000.0),
            zAxis = Array(3) { Array(3) { 0.25 } }
        )
        val pfiGasDef = defBy { it.tableName == "PFI share normal op HOM warm Gasoline 0" }
        val pfiEthDef = defBy { it.tableName == "PFI share normal op HOM warm Ethanol 0" }
        BinWriter.writeBatch(
            synthBin,
            listOf(
                defBy { it.tableName == "Opt eng tq" } to initIop,
                defBy { it.tableName == "Tgt filling" } to Map3d(arrayOf(20.0, 95.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(40.0, 250.0), arrayOf(40.0, 250.0))),
                defBy { it.tableDescription == "KFDZWOHSPA" } to Map3d(arrayOf(50.0, 250.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))),
                defBy { it.tableName == "Opt model ref ignition" } to Map3d(arrayOf(50.0, 250.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(35.25, 24.0), arrayOf(42.0, 33.0))),
                defBy { it.tableName.contains("(MAIN) Gasoline 0") } to initZwGas,
                defBy { it.tableName.contains("(MAIN) Ethanol 0") } to initZwEth,
                defBy { it.tableName.contains("(MAIN) Gasoline 1") } to initZwGas,
                defBy { it.tableName.contains("Ethanol 0") && !it.tableName.contains("PFI") && it.tableDescription.contains("KRKATE") } to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0490))),
                defBy { it.tableName.contains("Gasoline 0") && !it.tableName.contains("PFI") && it.tableDescription.contains("KRKATE") } to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0320))),
                defBy { it.tableName.contains("PFI Ethanol 0") } to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0627))),
                defBy { it.tableName.contains("PFI Gasoline 0") } to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0410))),
                pfiGasDef to initPfi,
                pfiEthDef to initPfi,
                defBy { it.tableName.contains("HO0 Gasoline 0") } to Map3d(arrayOf(50.0, 200.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0))),
                defBy { it.tableName.contains("HO1 Gasoline 0") } to Map3d(arrayOf(50.0, 200.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
            ),
            knownDefinitions = synthDefs
        )

        MxTAgentEngine(File(dir, "synth-med17-store")).use { eng ->
            assertTrue(eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", synthBin.absolutePath); put("definition_path", synthXdf.absolutePath); put("platform", "MED17")
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["ok"]!!.jsonPrimitive.boolean)

            // 1. Canonical MED17 aliases: exact KFZW (skipping KFZWWLRLCH), KFZWOP (skipping KFDZWOHSPA),
            // KFLMIOP, KFLMIRL, GDI vs PFI KRKATE, HO1 RKW, warm PFI!
            assertEquals(
                "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0",
                eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZW") })["name"]!!.jsonPrimitive.content
            )
            assertEquals("Opt model ref ignition", eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZWOP") })["name"]!!.jsonPrimitive.content)
            assertEquals("Opt eng tq", eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFLMIOP") })["name"]!!.jsonPrimitive.content)
            assertEquals("Tgt filling", eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFLMIRL") })["name"]!!.jsonPrimitive.content)
            val krkGdi = eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KRKATE") })["name"]!!.jsonPrimitive.content
            val krkPfi = eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KRKATEPFI") })["name"]!!.jsonPrimitive.content
            assertTrue(krkGdi.contains("Gasoline 0") && !krkGdi.contains("PFI"), "KRKATE must resolve GDI Gasoline 0, got $krkGdi")
            assertTrue(krkPfi.contains("Gasoline 0") && krkPfi.contains("PFI"), "KRKATEPFI must resolve PFI Gasoline 0, got $krkPfi")
            val rkwName = eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "RKW") })["name"]!!.jsonPrimitive.content
            assertTrue(rkwName.contains("HO1") && rkwName.contains("Gasoline 0"), "RKW must prefer HO1 Gasoline 0 over HO0, got $rkwName")
            val pfiName = eng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "PFI_SPLIT_WARM") })["name"]!!.jsonPrimitive.content
            assertTrue(pfiName.contains("warm", ignoreCase = true) && pfiName.contains("Gasoline 0"))

            // 2. Bug 5a + 5b: preview-only calcKfmiop populates pendingProposals["KFMIOP"];
            // apply calcKfmiop(5200, 5200) WITHOUT target_max_rpm hits 100.0% at (3500 RPM, col 3),
            // keeps pendingProposals & display JSON unclamped at 100.0%, caps only the BIN write payload within
            // 16-bit TORQUE_COUNT_PERCENT, emits at_maximum_notice, and uses Med17PhysicsModel!
            eng.pendingProposals.clear()
            val iopPreview = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 5200.0)
                put("target_boost_mbar", 5200.0)
            })
            assertTrue(iopPreview["ok"]!!.jsonPrimitive.boolean)
            assertNull(iopPreview["write_result"])
            assertNotNull(eng.pendingProposals["KFMIOP"], "Preview-only calcKfmiop (writeRes == null) must populate pendingProposals['KFMIOP']")

            // Clear preview proposal first so iopFlat (apply_to_draft=true) directly proves writeRes["ok"]==true stages pendingProposals["KFMIOP"] (Test-Auditor #1)
            eng.pendingProposals.remove("KFMIOP")
            val iopFlat = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 5200.0)
                put("target_boost_mbar", 5200.0)
                put("include_map", true)
                put("apply_to_draft", true)
            })
            assertTrue(iopFlat["ok"]!!.jsonPrimitive.boolean, "5200/5200 KFLMIOP must succeed with 1-count cap: $iopFlat")
            assertTrue(iopFlat["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
            val atMaxNotice = assertNotNull(iopFlat["at_maximum_notice"]?.jsonPrimitive?.content, "100% cell written as 99.998% must emit at_maximum_notice")
            assertTrue(atMaxNotice.contains("1 cell(s) at 100%") && atMaxNotice.contains("99.998%") && atMaxNotice.contains("16-bit"), "Unexpected notice: $atMaxNotice")
            assertEquals(100.0, iopFlat["z_values"]!!.jsonArray[1].jsonArray[3].jsonPrimitive.double, 1e-3)
            assertEquals(100.0, eng.pendingProposals["KFMIOP"]!!.second.zAxis[1][3], 1e-6)
            val draftBin = assertNotNull(eng.writableDraftBin())
            // Raw disk byte verification (T3): Opt eng tq Z starts at 0x20, 4x4 u16 -> cell (row=1, col=3) is at 0x20 + 7*2 = 0x2E,
            // where 16-bit max 65535 (99.99847%) encodes as little-endian 0xFF 0xFF.
            val iopBytes = draftBin.readBytes()
            assertEquals(0xFF, iopBytes[0x2E].toInt() and 0xFF, "16-bit top torque cell low byte at 0x2E must be 0xFF")
            assertEquals(0xFF, iopBytes[0x2F].toInt() and 0xFF, "16-bit top torque cell high byte at 0x2F must be 0xFF")
            // Hand-derived MED17 BGRLSOL: topLoad=260%, maxTorque=95% -> currentMaxLoad = 260/0.95 = 273.684%;
            // psrs_w = 273.684 / 0.1037 = 2639.2 mbar (vs ME7 Plsol ~2763 mbar)
            assertEquals((260.0 / 0.95) / 0.1037, iopFlat["current_max_map_mbar"]!!.jsonPrimitive.double, 5.0)
            assertEquals(260.0 / 0.1037, iopFlat["current_max_boost_mbar"]!!.jsonPrimitive.double, 5.0)

            // 2b. Exact 1-count boundary pin (Spec 5a): peak Z = 100.0 * (5000.025 / 5000.0) = 100.0005% = zMax + 1.33 counts
            // (strictly > 1 count + 1e-6 yet < 1.5 counts) MUST be refused by BinWriter (not silently clamped)!
            MxTAgentEngine(File(dir, "synth-narrow-overflow")).use { narrowEng ->
                narrowEng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", synthBin.absolutePath); put("definition_path", synthXdf.absolutePath); put("platform", "MED17")
                })
                narrowEng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
                val narrowOverflow = narrowEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfmiop")
                    put("target_map_mbar", 5000.0)
                    put("target_boost_mbar", 5000.025)
                    put("apply_to_draft", true)
                })
                assertFalse(narrowOverflow["ok"]!!.jsonPrimitive.boolean, "100.0005% (1.33 counts > zMax + 1 count + 1e-6) must be refused, not clamped: $narrowOverflow")
                assertTrue(narrowOverflow["error"]!!.jsonPrimitive.content.contains("outside", ignoreCase = true))
                // Bug-Hunter #6: preview-only genuine overflow (>1 count) must NOT emit at_maximum_notice, MUST emit
                // encodable_overflow_warning, and MUST NOT overwrite pendingProposals["KFMIOP"]!
                val iopSentinelDef = narrowEng.mapList.first { (d, _) -> d.tableName == "Opt eng tq" }.first
                val iopSentinelMap = Map3d(arrayOf(50.0, 260.0), arrayOf(1500.0, 3500.0), arrayOf(arrayOf(10.0, 50.0), arrayOf(10.0, 50.0)))
                narrowEng.pendingProposals["KFMIOP"] = iopSentinelDef to iopSentinelMap
                val overflowPreview = narrowEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfmiop"); put("target_map_mbar", 2500.0); put("target_boost_mbar", 2550.0)
                })
                assertTrue(overflowPreview["ok"]!!.jsonPrimitive.boolean)
                assertNull(overflowPreview["at_maximum_notice"], "Genuine overflow preview (>1 count) must not emit at_maximum_notice")
                val ovWarn = assertNotNull(overflowPreview["encodable_overflow_warning"]?.jsonPrimitive?.content, "Genuine overflow preview must emit encodable_overflow_warning")
                assertTrue(
                    ovWarn.contains("102%") && ovWarn.contains("16-bit") && ovWarn.contains("99.998%"),
                    "encodable_overflow_warning must state peak %, bit width, and zMax: $ovWarn"
                )
                assertNull(narrowEng.pendingProposals["KFMIOP"], "Unencodable KFMIOP preview must clear stale pendingProposals['KFMIOP'] and never stage unencodable output")

                // Round-13 Bug-Hunter Non-Blocking #5: target_boost_mbar below xAxis.first() produces NaN in Kfmiop;
                // capSingleCountAtMaximum must mark withinSingleCount=false so all-NaN KFMIOP is NEVER staged!
                narrowEng.pendingProposals["KFMIOP"] = iopSentinelDef to iopSentinelMap
                val nanPreview = narrowEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfmiop"); put("target_map_mbar", 2500.0); put("target_boost_mbar", 150.0)
                })
                assertTrue(nanPreview["ok"]!!.jsonPrimitive.boolean)
                val nanWarn = assertNotNull(nanPreview["encodable_overflow_warning"]?.jsonPrimitive?.content, "All-NaN KFMIOP preview must emit encodable_overflow_warning")
                assertTrue(nanWarn.contains("non-finite", ignoreCase = true), "All-NaN warning should mention non-finite values: $nanWarn")
                assertNull(narrowEng.pendingProposals["KFMIOP"], "All-NaN KFMIOP preview must clear stale pendingProposals['KFMIOP'] and never stage NaNs")

                // Multi-cell capSingleCountAtMaximum boundary: row 0 hits exact zMax (99.998474%, must NOT count!),
                // row 1 hits 100.0% (larger above-max cell FIRST!) and row 2 hits 99.999% (smaller above-max cell AFTER!) ->
                // descending order kills last-cell-wins mutation (maxAbove = v) and must report 2 cell(s) at 100%!
                val iopDef = narrowEng.mapList.first { (d, _) -> d.tableName == "Opt eng tq" }.first
                val multiCapMap = Map3d(
                    xAxis = arrayOf(50.0, 260.0),
                    yAxis = arrayOf(1500.0, 3500.0, 5500.0),
                    zAxis = arrayOf(
                        arrayOf(15.0, 95.0 * (99.99847412109375 / 100.0)),
                        arrayOf(15.0, 95.0),
                        arrayOf(15.0, 95.0 * (99.999 / 100.0))
                    )
                )
                narrowEng.mapList = narrowEng.mapList.filterNot { (d, _) -> d.tableName == "Opt eng tq" } + (iopDef to multiCapMap)
                val multiCapPreview = narrowEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfmiop"); put("target_map_mbar", 5200.0); put("target_boost_mbar", 5200.0)
                })
                val multiNotice = assertNotNull(multiCapPreview["at_maximum_notice"]?.jsonPrimitive?.content)
                assertTrue(
                    multiNotice.contains("2 cell(s) at 100%"),
                    "capSingleCountAtMaximum must ignore exact zMax cell and track max above-max value (100%, not 99.999%): $multiNotice"
                )
                // Spec 5c: sub-100 fractional peak (99.999%) pins %.3f formatting in at_maximum_notice (%.2f would round to 100%!)
                val fracCapPreview = narrowEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfmiop"); put("target_map_mbar", 5200.0); put("target_boost_mbar", 5199.948)
                })
                val fracNotice = assertNotNull(fracCapPreview["at_maximum_notice"]?.jsonPrimitive?.content)
                assertTrue(
                    fracNotice.contains("1 cell(s) at 99.999%"),
                    "Sub-100 fractional peak must format with %.3f ('99.999%', not '100%'): $fracNotice"
                )
            }

            // 2c. Real MED9 fixture (example/med9/1K090711S.xdf, truncated slope X*0.001525878906 -> zMax=99.99847410471)
            // MUST succeed with 1-count cap + at_maximum_notice instead of failing on 1.54e-8 XDF truncation noise!
            val med9XdfSrc = File("example/med9/1K090711S.xdf")
            val med9BinSrc = File("example/med9/MED9_STOCK.bin")
            assertTrue(med9XdfSrc.exists() && med9BinSrc.exists(), "Required public MED9 fixtures not found")
            val med9XdfCopy = med9XdfSrc.copyTo(File(dir, "med9_kfmiop.xdf"), overwrite = true)
            val med9BinCopy = med9BinSrc.copyTo(File(dir, "med9_kfmiop.bin"), overwrite = true)
            MxTAgentEngine(File(dir, "med9-kfmiop-store")).use { med9Eng ->
                assertTrue(med9Eng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", med9BinCopy.absolutePath)
                    put("definition_path", med9XdfCopy.absolutePath)
                    put("platform", "MED9")
                })["ok"]!!.jsonPrimitive.boolean)
                assertTrue(med9Eng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["ok"]!!.jsonPrimitive.boolean)
                val med9Iop = med9Eng.callTool("mxt_calibrate_me7", buildJsonObject {
                    put("calculator", "kfmiop")
                    put("target_map_mbar", 2600.0)
                    put("target_boost_mbar", 2600.0)
                    put("apply_to_draft", true)
                })
                assertTrue(med9Iop["ok"]!!.jsonPrimitive.boolean, "MED9 1K090711S.xdf 100% KFMIOP must succeed with 1-count cap: $med9Iop")
                assertTrue(med9Iop["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
                val med9Notice = assertNotNull(med9Iop["at_maximum_notice"]?.jsonPrimitive?.content, "MED9 1K090711S.xdf capped 100% cells must emit at_maximum_notice")
                assertTrue(med9Notice.contains("at 100%") && med9Notice.contains("99.998%"), "Unexpected MED9 notice: $med9Notice")
            }

            // 3. Bug 5c: target_max_rpm=8500 re-interpolates Z via AxisRescaler (row 1 shifts from 3500 -> ~4045 RPM, Z drops < 99%, no notice)
            val iopRpm = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 5200.0)
                put("target_boost_mbar", 5200.0)
                put("target_max_rpm", 8500.0)
                put("include_map", true)
                put("apply_to_draft", true)
            })
            assertTrue(iopRpm["ok"]!!.jsonPrimitive.boolean)
            assertNull(iopRpm["at_maximum_notice"], "RPM-rescaled KFMIOP with Z < 99% must not emit at_maximum_notice")
            val zRows = iopRpm["z_values"]!!.jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.double } }
            val rpmRow1 = iopRpm["rpm_axis"]!!.jsonArray[1].jsonPrimitive.double
            assertTrue(rpmRow1 in 3800.0..4400.0)
            assertTrue(zRows[1][3] in 96.5..99.0, "RPM rescale must re-interpolate Z into 96.5..99.0% (got ${zRows[1][3]})")

            // 4. Genuine torque overflow refusal (apply_to_draft=true AND dry_run=true) MUST clear stale pendingProposals["KFMIOP"]
            // consistently with preview overflow, while non-overflowing writeRes["ok"]==false refusal (draft_required)
            // MUST preserve pendingProposals in kfmiop, kfzw, and reverse_pfi_split!
            val validProposalBeforeOverflow = assertNotNull(eng.pendingProposals["KFMIOP"])
            val overflowIop = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 2500.0)
                put("target_boost_mbar", 2550.0)
                put("apply_to_draft", true)
            })
            assertFalse(overflowIop["ok"]!!.jsonPrimitive.boolean)
            assertTrue(overflowIop["error"]!!.jsonPrimitive.content.contains("outside", ignoreCase = true))
            assertNull(
                eng.pendingProposals["KFMIOP"],
                "Overflowing KFMIOP apply_to_draft=true must clear stale pendingProposals['KFMIOP'] (Round-12 Bug-Hunter #3)"
            )
            // Re-stage valid proposal and verify dry_run=true overflow also clears stale pendingProposals['KFMIOP']
            eng.pendingProposals["KFMIOP"] = validProposalBeforeOverflow
            val overflowDryRun = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 2500.0)
                put("target_boost_mbar", 2550.0)
                put("dry_run", true)
            })
            assertFalse(overflowDryRun["ok"]!!.jsonPrimitive.boolean)
            assertNull(
                eng.pendingProposals["KFMIOP"],
                "Overflowing KFMIOP dry_run=true must clear stale pendingProposals['KFMIOP'] (Round-12 Bug-Hunter #3)"
            )
            // Non-throwing structured refusal (no open draft -> write_result.ok == false, code == draft_required)
            MxTAgentEngine(File(dir, "synth-no-draft-guard")).use { noDraftEng ->
                noDraftEng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", synthBin.absolutePath); put("definition_path", synthXdf.absolutePath); put("platform", "MED17")
                })
                val sentinelMap = Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(42.0)))
                val iopDef = defBy { it.tableName == "Opt eng tq" }
                val zwDef = defBy { it.tableName.contains("(MAIN) Gasoline 0") }
                noDraftEng.pendingProposals["KFMIOP"] = iopDef to sentinelMap
                noDraftEng.pendingProposals["KFZW"] = zwDef to sentinelMap
                noDraftEng.pendingProposals["PFI_SPLIT_WARM"] = pfiGasDef to sentinelMap

                val iopNoDraft = noDraftEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfmiop"); put("target_map_mbar", 5200.0); put("target_boost_mbar", 5200.0); put("apply_to_draft", true)
                })
                assertFalse(iopNoDraft["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
                assertTrue(noDraftEng.pendingProposals["KFMIOP"]!!.second === sentinelMap, "Non-throwing KFMIOP refusal must preserve pendingProposals")

                val zwNoDraft = noDraftEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "kfzw"); put("map_switch", 0); put("fuel_type", "GASOLINE"); put("apply_to_draft", true)
                })
                assertFalse(zwNoDraft["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
                assertTrue(noDraftEng.pendingProposals["KFZW"]!!.second === sentinelMap, "Non-throwing KFZW refusal must preserve pendingProposals")

                val pfiNoDraft = noDraftEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("apply_to_draft", true)
                })
                assertFalse(pfiNoDraft["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
                assertTrue(noDraftEng.pendingProposals["PFI_SPLIT_WARM"]!!.second === sentinelMap, "Non-throwing PFI refusal must preserve pendingProposals")
            }

            // 5. Bug 6a: calcKfzw with axesChanged == false writes Z-only (sentinel bytes at shared axis addresses 0x90..0x9D
            // remain untouched for BOTH single-target and multi-target writes; rescaling target_max_load updates shared X-axis & BOTH targets on disk!)
            val origAxisBytes = draftBin.readBytes().copyOfRange(0x90, 0x9E)
            val sentinelBytes = draftBin.readBytes().also { bytes ->
                bytes[0x90] = (bytes[0x90].toInt() xor 0x01).toByte()
            }
            draftBin.writeBytes(sentinelBytes)
            val expectedSentinelAxis = draftBin.readBytes().copyOfRange(0x90, 0x9E)

            eng.pendingProposals.remove("KFZW")
            val zwZOnlySingle = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("map_switch", 0)
                put("fuel_type", "GASOLINE")
                put("apply_to_draft", true)
            })
            assertTrue(zwZOnlySingle["ok"]!!.jsonPrimitive.boolean, "Z-only single KFZW apply failed: $zwZOnlySingle")
            assertTrue(zwZOnlySingle["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
            assertNotNull(eng.pendingProposals["KFZW"], "Successful calcKfzw apply (writeRes['ok']==true) must populate pendingProposals['KFZW']")
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"), zwZOnlySingle["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertTrue(expectedSentinelAxis.contentEquals(draftBin.readBytes().copyOfRange(0x90, 0x9E)), "Z-only single KFZW must not rewrite axis bytes")

            // Re-install sentinel byte after reparse and verify dual-target Z-only write also leaves shared axis untouched!
            draftBin.writeBytes(draftBin.readBytes().also { bytes -> bytes[0x90] = (origAxisBytes[0].toInt() xor 0x02).toByte() })
            val expectedDualSentinel = draftBin.readBytes().copyOfRange(0x90, 0x9E)
            val zwZOnlyDual = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("map_switch", 0)
                put("apply_to_draft", true)
            })
            assertTrue(zwZOnlyDual["ok"]!!.jsonPrimitive.boolean)
            assertEquals(2, zwZOnlyDual["write_result"]!!.jsonObject["tables_written"]!!.jsonPrimitive.int)
            assertTrue(expectedDualSentinel.contentEquals(draftBin.readBytes().copyOfRange(0x90, 0x9E)), "Z-only dual KFZW must not rewrite shared axis bytes")

            // Restore clean shared axis bytes, verify map_switch=1, fuel_type=ETHANOL, ethanol_pct=0.0 targeting,
            // dual-target knock-retard write (verifying BOTH Gasoline 0 and Ethanol 0 raw bytes), and dual-target axis rescale!
            draftBin.writeBytes(draftBin.readBytes().also { bytes -> origAxisBytes.copyInto(bytes, 0x90) })
            eng.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", draftBin.absolutePath); put("definition_path", synthXdf.absolutePath); put("platform", "MED17")
            })
            eng.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            val activeDraftBin = assertNotNull(eng.writableDraftBin())

            val zwSw1 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 1); put("fuel_type", "GASOLINE")
            })
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"), zwSw1["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            val zwEth0 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 0); put("fuel_type", "ETHANOL")
            })
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0"), zwEth0["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            // Round-13 Bug-Hunter #3: passing canonical map_name="KFZW" or "KFZW_MAIN" with fuel_type/ethanol_pct/map_switch
            // MUST route through resolveActiveTargets (targeting Ethanol 0 / Gasoline 1), NOT silently overwrite Gasoline 0!
            val zwCanonEth = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_name", "KFZW"); put("map_switch", 0); put("fuel_type", "ETHANOL")
            })
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0"), zwCanonEth["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })
            val zwCanonMainGas1 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_name", "KFZW_MAIN"); put("map_switch", 1); put("ethanol_pct", 0.0)
            })
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"), zwCanonMainGas1["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            val zwEthPct0 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 0); put("ethanol_pct", 0.0)
            })
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"), zwEthPct0["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            // Verify !isKfzwop (calculator="kfzwop") and explicit map_name guards bypass DS1 KFZW_MAIN multi-target routing
            val zwopCalc = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzwop"); put("target_max_load", 300.0); put("dry_run", true)
            })
            assertTrue(zwopCalc["ok"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("Opt model ref ignition"), zwopCalc["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            val zwExplicit = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("map_name", "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1")
                put("dry_run", true)
            })
            assertTrue(zwExplicit["ok"]!!.jsonPrimitive.boolean)
            assertEquals(listOf("Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"), zwExplicit["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            // Single-target axis rescale with apply_to_draft=true MUST persist rescaled X-axis on disk (0x94..0x95 -> 310%)
            val zwSingleRescale = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 0); put("fuel_type", "GASOLINE")
                put("target_max_load", 310.0); put("apply_to_draft", true)
            })
            assertTrue(zwSingleRescale["ok"]!!.jsonPrimitive.boolean)
            val singleRescaledBytes = activeDraftBin.readBytes()
            val singleTopLoadU16 = (singleRescaledBytes[0x94].toInt() and 0xFF) or ((singleRescaledBytes[0x95].toInt() and 0xFF) shl 8)
            assertEquals(310.0, singleTopLoadU16 * 0.0234375, 1.0, "Single-target axis-rescaled KFZW must persist new top load axis at 0x94..0x95")

            // Y-axis-only (RPM) rescale with apply_to_draft=true MUST set axesChanged=true and persist new top RPM at 0x9C..0x9D (7500/0.25=30000)!
            val zwYOnlyRescale = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 0); put("fuel_type", "GASOLINE")
                put("target_max_rpm", 7500.0); put("apply_to_draft", true)
            })
            assertTrue(zwYOnlyRescale["ok"]!!.jsonPrimitive.boolean)
            assertTrue(zwYOnlyRescale["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
            val yRescaledBytes = activeDraftBin.readBytes()
            val topRpmU16 = (yRescaledBytes[0x9C].toInt() and 0xFF) or ((yRescaledBytes[0x9D].toInt() and 0xFF) shl 8)
            assertEquals(7500.0, topRpmU16 * 0.25, 1.0, "Y-axis-only KFZW rescale must persist new top RPM axis at 0x9C..0x9D")

            // Multi-target knock retard with apply_to_draft=true: primary count not double-counted AND BOTH Gasoline 0 (0xA0)
            // and Ethanol 0 (0xB0) raw signed bytes decrease on disk at cell (row=1, col=1 -> offset +4)!
            val knockCsv = File(dir, "synth_ds1_knock.csv").apply {
                writeText(
                    """
                    Time(s),Eng spd(nmot_w)(1/min),Rel air chg(rl_w)(%),Thr(wdkba)(%),Knock cyl 1(wkrv_1)(deg)
                    0.00,4500.0,150.0,100.0,-3.0
                    0.10,4500.0,150.0,100.0,-3.0
                    0.20,7000.0,250.0,100.0,-3.75
                    """.trimIndent()
                )
            }
            eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load"); put("paths", buildJsonArray { add(JsonPrimitive(knockCsv.absolutePath)) })
            })
            val bytesBeforeKnock = activeDraftBin.readBytes()
            val gasCellBefore = bytesBeforeKnock[0xA4].toInt()
            val ethCellBefore = bytesBeforeKnock[0xB4].toInt()
            val zwKnockDual = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 0); put("apply_knock_retard", true); put("apply_to_draft", true)
            })
            assertTrue(zwKnockDual["ok"]!!.jsonPrimitive.boolean)
            assertEquals(2, zwKnockDual["kfzw_targets"]!!.jsonArray.size)
            val pulled = zwKnockDual["knock_cells_pulled"]!!.jsonPrimitive.int
            val changed = zwKnockDual["changed_cells"]!!.jsonPrimitive.int
            assertTrue(pulled > 0, "Synthetic knock log must pull at least one KFZW cell")
            assertEquals(changed, pulled, "Dual-target knock_cells_pulled must match primary changed_cells (not double-counted)")
            val bytesAfterKnock = activeDraftBin.readBytes()
            assertTrue(bytesAfterKnock[0xA4].toInt() < gasCellBefore, "Gasoline 0 knock cell at 0xA4 must retard on disk")
            assertTrue(bytesAfterKnock[0xB4].toInt() < ethCellBefore, "Ethanol 0 target #2 knock cell at 0xB4 must retard on disk")

            // Multi-target axis rescale with apply_to_draft=true MUST update shared X-axis at 0x94..0x95 to 320%
            // AND update BOTH Gasoline 0 (0xA0..0xA8) and Ethanol 0 (0xB0..0xB8) Z bytes on disk!
            val zwEthBytesBeforeRescale = activeDraftBin.readBytes().copyOfRange(0xB0, 0xB9)
            val zwRescale = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw"); put("map_switch", 0)
                put("target_max_load", 320.0); put("apply_to_draft", true)
            })
            assertTrue(zwRescale["ok"]!!.jsonPrimitive.boolean)
            assertEquals(2, zwRescale["kfzw_targets"]!!.jsonArray.size)
            assertEquals(3, zwRescale["write_result"]!!.jsonObject["tables_written"]!!.jsonPrimitive.int, "2 active targets + shared-axis Gasoline 1 sibling must be written atomically")
            val rescaledBytes = activeDraftBin.readBytes()
            // Shared X-axis u16 col 2 at 0x94..0x95 with literal scale 0.0234375 %/count -> 320 / 0.0234375 = 13653
            val rawTopLoadU16 = (rescaledBytes[0x94].toInt() and 0xFF) or ((rescaledBytes[0x95].toInt() and 0xFF) shl 8)
            assertEquals(320.0, rawTopLoadU16 * 0.0234375, 1.0, "Dual-target axis-rescaled KFZW must persist new top load axis at 0x94..0x95")
            assertFalse(
                zwEthBytesBeforeRescale.contentEquals(rescaledBytes.copyOfRange(0xB0, 0xB9)),
                "Dual-target axis rescale must also re-interpolate and write Ethanol 0 Z bytes at 0xB0..0xB8"
            )

            // 6. Bug 6b: default reverse_pfi_split (no fuel_type/ethanol_pct) must write distinct
            // fuel-specific curves to Gasoline 0 (0xE5: 47.9% at 240% load from 0.032 GDI) vs Ethanol 0 (0xF5: 66.0% from 0.049 GDI)!
            val revDual = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("target_di_ms", 5.0)
                put("target_lambda", 0.80)
                put("map_switch", 0)
                put("apply_to_draft", true)
            })
            assertTrue(revDual["ok"]!!.jsonPrimitive.boolean, "Dual reverse_pfi_split failed: $revDual")
            assertEquals(2, revDual["write_result"]!!.jsonObject["tables_written"]!!.jsonPrimitive.int)
            assertNotNull(eng.pendingProposals["PFI_SPLIT_WARM"], "Successful reverse_pfi_split write must populate pendingProposals['PFI_SPLIT_WARM']")
            // Raw disk byte verification (T3): 3x3 u8 Z with literal scale 1/256 (0.00390625), cell (row=1, col=2) at offset +5
            // Gasoline 0 (0xE5): di_only = 240/0.80 * 0.032 = 9.60 ms -> PFI share = 1 - 5.0/9.60 = 0.4792 (~123 counts)
            // Ethanol 0  (0xF5): di_only = 240/0.80 * 0.049 = 14.70 ms -> PFI share = 1 - 5.0/14.70 = 0.6599 (~169 counts)
            val pfiDiskBytes = activeDraftBin.readBytes()
            val gasPfiShare = (pfiDiskBytes[0xE5].toInt() and 0xFF) * 0.00390625
            val ethPfiShare = (pfiDiskBytes[0xF5].toInt() and 0xFF) * 0.00390625
            assertEquals(1.0 - 5.0 / (240.0 / 0.80 * 0.032), gasPfiShare, 0.02, "Gasoline 0 raw byte at 0xE5 must match Gasoline KRKATE (~47.9%)")
            assertEquals(1.0 - 5.0 / (240.0 / 0.80 * 0.049), ethPfiShare, 0.02, "Ethanol 0 raw byte at 0xF5 must match Ethanol KRKATE (~66.0%)")

            // DS1 mid-blend ethanol_pct=40.0 with distinct target_di_ms=4.5 (forcing fresh bytes on disk!):
            // preview KRKATE AND preview matrix required_pfi_pct reflect E40 blend while apply_to_draft writes
            // pure Gasoline 0 curve to 0xE5 and pure Ethanol 0 curve to 0xF5!
            val revDs1E40 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("target_di_ms", 4.5)
                put("target_lambda", 0.80)
                put("map_switch", 0)
                put("ethanol_pct", 40.0)
                put("apply_to_draft", true)
            })
            assertTrue(revDs1E40["ok"]!!.jsonPrimitive.boolean)
            assertTrue(revDs1E40["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "DS1 E40 reverse_pfi_split must write fresh bytes")
            val expectedE40PfiKrkte = 0.0410 + (0.0627 - 0.0410) * 0.40
            val expectedE40GdiKrkte = 0.0320 + (0.0490 - 0.0320) * 0.40
            assertEquals(expectedE40PfiKrkte, revDs1E40["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(expectedE40GdiKrkte, revDs1E40["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(2, revDs1E40["pfi_warm_targets"]!!.jsonArray.size)
            // Verify preview matrix required_pfi_pct matches hand-derived E40 blended share at load=240%
            val loadBinsArr = revDs1E40["load_bins"]!!.jsonArray.map { it.jsonPrimitive.double }
            val load240Idx = loadBinsArr.indexOfFirst { abs(it - 240.0) < 1.0 }
            assertTrue(load240Idx >= 0, "Expected 240% load bin in $loadBinsArr")
            val previewE40SharePct = revDs1E40["required_pfi_pct"]!!.jsonArray[0].jsonArray[load240Idx].jsonPrimitive.double
            val expectedE40SharePct = 100.0 * (1.0 - 4.5 / (240.0 / 0.80 * expectedE40GdiKrkte))
            assertEquals(expectedE40SharePct, previewE40SharePct, 1.5, "E40 preview matrix required_pfi_pct must match blended E40 GDI KRKATE")
            val pfiDiskAfterE40 = activeDraftBin.readBytes()
            assertEquals(1.0 - 4.5 / (240.0 / 0.80 * 0.032), (pfiDiskAfterE40[0xE5].toInt() and 0xFF) * 0.00390625, 0.02)
            assertEquals(1.0 - 4.5 / (240.0 / 0.80 * 0.049), (pfiDiskAfterE40[0xF5].toInt() and 0xFF) * 0.00390625, 0.02)

            // Precedence check: explicit ethanol_pct=40.0 + fuel_type="GASOLINE" must stay consistent (ethanol_pct wins
            // in BOTH target selection AND preview KRKATE blend, never returning pure Gasoline 0 preview for dual targets!)
            val revPrec = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                put("map_switch", 0); put("fuel_type", "GASOLINE"); put("ethanol_pct", 40.0)
            })
            assertEquals(2, revPrec["pfi_warm_targets"]!!.jsonArray.size)
            assertEquals(expectedE40PfiKrkte, revPrec["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "ethanol_pct=40.0 must take precedence over fuel_type='GASOLINE'")
            assertEquals(expectedE40GdiKrkte, revPrec["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            // Out-of-range map_switch=10 under mid-blend ethanol_pct=50.0 must fall back to slot 0 in BOTH target
            // resolution AND preview KRKATE blend (never leaking native/fallback KRKATE in preview while writing slot 0!)
            val revOutOfRangeSw = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                put("map_switch", 10); put("ethanol_pct", 50.0)
            })
            assertEquals(2, revOutOfRangeSw["pfi_warm_targets"]!!.jsonArray.size)
            assertEquals((0.0410 + 0.0627) * 0.5, revOutOfRangeSw["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "Out-of-range map_switch=10 must fall back to slot 0 E50 KRKATE_PFI")
            assertEquals((0.0320 + 0.0490) * 0.5, revOutOfRangeSw["krkte_gdi"]!!.jsonPrimitive.double, 1e-4, "Out-of-range map_switch=10 must fall back to slot 0 E50 KRKATE_GDI")

            // Project-car Setup slot overrides (selectedMaps[KRKATE_PFI / KRKATE_GDI]) inside reverse_pfi_split snapshotFor
            MxTAgentEngine(File(dir, "synth-med17-krkte-slots")).use { slotEng ->
                val medCust = slotEng.store.addCustomer("Med17SlotCust")
                val medCar = slotEng.store.createCar(
                    customerId = medCust.id, name = "MED17-Slots", family = EcuPlatform.MED17,
                    stockBin = synthBin, definitions = CarDefinitions(xdf = synthXdf.absolutePath),
                    profileName = null, partNumber = null
                )
                assertTrue(slotEng.callTool("mxt_project", buildJsonObject { put("action", "open_car"); put("car_id", medCar.id) })["ok"]!!.jsonPrimitive.boolean)
                val customPfiKrkDef = TableDefinition("ALT_KRKATE_PFI", "Setup PFI KRKATE", null, null, AxisDefinition("z", 0x02, 0x138, 1, 16, 1, 1, "ms/%", "0.0001 * X", "X", emptyList()))
                val customGdiKrkDef = TableDefinition("ALT_KRKATE_GDI", "Setup GDI KRKATE", null, null, AxisDefinition("z", 0x02, 0x13A, 1, 16, 1, 1, "ms/%", "0.0001 * X", "X", emptyList()))
                slotEng.mapList = slotEng.mapList.filterNot { (d, _) ->
                    d.tableName.contains("PFI share normal op HOM warm", ignoreCase = true) ||
                        d.tableDescription.contains("KRKATE", ignoreCase = true)
                } + listOf(
                    TableDefinition("PFI_SPLIT_WARM", "InjSys_facPrtnPfiGdiHomNrmWrm_GM", null, null, AxisDefinition("z", 0, 0x30, 4, 8, 2, 2, "-", "0.00390625 * X", "X", emptyList())) to
                        Map3d(arrayOf(100.0, 240.0), arrayOf(3000.0, 6000.0), arrayOf(arrayOf(0.2, 0.2), arrayOf(0.2, 0.2))),
                    customPfiKrkDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0555))),
                    customGdiKrkDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0388)))
                )
                slotEng.store.updateCar(medCar.id) { c ->
                    c.copy(
                        setup = c.setup.copy(
                            maps = c.setup.maps + mapOf(
                                CalibrationMapSlot.KRKTE_PFI.storageKey to MapAssignment(customPfiKrkDef.tableName, customPfiKrkDef.tableDescription, customPfiKrkDef.zAxis.unit),
                                CalibrationMapSlot.KRKTE_GDI.storageKey to MapAssignment(customGdiKrkDef.tableName, customGdiKrkDef.tableDescription, customGdiKrkDef.zAxis.unit)
                            )
                        )
                    )
                }
                val revSlotKrk = slotEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                })
                assertEquals(0.0555, revSlotKrk["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "reverse_pfi_split must forward activeCar selectedMaps[KRKTE_PFI]")
                assertEquals(0.0388, revSlotKrk["krkte_gdi"]!!.jsonPrimitive.double, 1e-4, "reverse_pfi_split must forward activeCar selectedMaps[KRKTE_GDI]")
            }

            // Exact DS1 switched boundary pins for Ds1MapWriteTargetPolicy.resolveActiveTargets:
            // ethanol_pct=60.0 -> ONLY Ethanol 0 (size 1); ethanol_pct=20.0 -> ONLY Gasoline 0 (size 1)!
            val revDs1E60 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                put("map_switch", 0); put("ethanol_pct", 60.0)
            })
            assertEquals(listOf("PFI share normal op HOM warm Ethanol 0"), revDs1E60["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content })
            val revDs1E20 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                put("map_switch", 0); put("ethanol_pct", 20.0)
            })
            assertEquals(listOf("PFI share normal op HOM warm Gasoline 0"), revDs1E20["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content })

            // Partial explicit KRKATE override during mid-blend (ethanol_pct=40.0): providing ONLY krkte_pfi must still
            // interpolate krkte_gdi (not fall back to pure Gasoline), and providing ONLY krkte_gdi must still interpolate krkte_pfi!
            val revPartialPfi = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                put("map_switch", 0); put("ethanol_pct", 40.0); put("krkte_pfi", 0.055)
            })
            assertEquals(0.055, revPartialPfi["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(expectedE40GdiKrkte, revPartialPfi["krkte_gdi"]!!.jsonPrimitive.double, 1e-4, "Partial krkte_pfi override must still blend krkte_gdi")
            val revPartialGdi = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                put("map_switch", 0); put("ethanol_pct", 40.0); put("krkte_gdi", 0.040)
            })
            assertEquals(expectedE40PfiKrkte, revPartialGdi["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "Partial krkte_gdi override must still blend krkte_pfi")
            assertEquals(0.040, revPartialGdi["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            // Explicit fuel_type="ETHANOL" and fuel_type="GASOLINE" on DS1 target only their respective slot
            val revEth = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("map_switch", 0)
                put("fuel_type", "ETHANOL")
            })
            assertEquals(0.0627, revEth["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(0.0490, revEth["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(1, revEth["pfi_warm_targets"]!!.jsonArray.size)

            val revGas = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("map_switch", 0)
                put("fuel_type", "GASOLINE")
            })
            assertEquals(0.0410, revGas["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(0.0320, revGas["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(1, revGas["pfi_warm_targets"]!!.jsonArray.size)

            // Native-only (non-DS1) MED17: RKW prefers HO1 over HO0; KFZW non-DS1 fallback resolves BOTH IgCtl_agGDIout_GM_0_
            // (not matching generic "KFZW" fallback!) AND 2D descStartsWithToken("KFZW") while skipping 1D "KFZW" & KFZWWLRLCH decoys!
            val nativeHo0Def = TableDefinition(
                "Fuel mass rel correction HO0", "rk_w HO0 InjSys_RelMCorHom0_MAP", null, null,
                AxisDefinition("z", 0x02, 0x10, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
            )
            val nativeHo1Def = TableDefinition(
                "Fuel mass rel correction HO1", "rk_w HO1 InjSys_RelMCorHom1_MAP", null, null,
                AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
            )
            val nativeKfzwDecoy = defBy { it.tableDescription.contains("KFZWWLRLCH") }
            val nativeKfzw1dDecoy = TableDefinition(
                "Spark scalar", "KFZW 1D trim", null, null,
                AxisDefinition("z", 0x01, 0x28, 2, 8, 1, 2, "deg", "0.75 * X", "X", emptyList())
            )
            val nativeKfzwIgCtl = TableDefinition(
                "Main Spark Output", "IgCtl_agGDIout_GM_0_ primary", null, null,
                AxisDefinition("z", 0x01, 0x30, 4, 8, 2, 2, "deg", "0.75 * X", "X", emptyList())
            )
            val nativeKfzwToken = TableDefinition(
                "Base Spark Map", "KFZW rl(%) vs nmot_w(1/min) = deg", null, null,
                AxisDefinition("z", 0x01, 0x38, 4, 8, 2, 2, "deg", "0.75 * X", "X", emptyList())
            )
            val unit1x2 = Map3d(arrayOf(50.0, 200.0), arrayOf(0.0), arrayOf(arrayOf(1.0, 1.0)))
            val unit2x2 = Map3d(arrayOf(50.0, 200.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
            MxTAgentEngine(File(dir, "native-med17-store")).use { natEng ->
                natEng.platform = EcuPlatform.MED17
                natEng.tableDefs = listOf(nativeHo0Def, nativeHo1Def, nativeKfzwDecoy, nativeKfzw1dDecoy, nativeKfzwIgCtl)
                natEng.mapList = listOf(
                    nativeHo0Def to unit2x2,
                    nativeHo1Def to unit2x2,
                    nativeKfzwDecoy to unit2x2,
                    nativeKfzw1dDecoy to unit1x2,
                    nativeKfzwIgCtl to unit2x2
                )
                assertEquals("Fuel mass rel correction HO1", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "RKW") })["name"]!!.jsonPrimitive.content)
                assertEquals("Main Spark Output", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZW") })["name"]!!.jsonPrimitive.content)

                // Now test descStartsWithToken("KFZW") skipping 1D "KFZW 1D trim" & KFZWWLRLCH decoys,
                // AND verify exact 2D "Opt model ref ignition" beats a 1D primary-pass decoy (Spec-Auditor Row 6b)
                // AND takes precedence over a secondary "KFZWOP ..." description decoy!
                val primaryKfzwop1dDecoy = TableDefinition(
                    "Opt model ref ignition", "KFZWOP 1D primary decoy", null, null,
                    AxisDefinition("z", 0x01, 0x3C, 2, 8, 1, 2, "deg", "0.75 * X", "X", emptyList())
                )
                val secondaryKfzwop = TableDefinition(
                    "Secondary KFZWOP trim", "KFZWOP secondary variant", null, null,
                    AxisDefinition("z", 0x01, 0x40, 4, 8, 2, 2, "deg", "0.75 * X", "X", emptyList())
                )
                val primaryKfzwop = defBy { it.tableName == "Opt model ref ignition" }
                natEng.tableDefs = listOf(nativeKfzwDecoy, nativeKfzw1dDecoy, nativeKfzwToken, primaryKfzwop1dDecoy, secondaryKfzwop, primaryKfzwop)
                natEng.mapList = listOf(
                    nativeKfzwDecoy to unit2x2, nativeKfzw1dDecoy to unit1x2, nativeKfzwToken to unit2x2,
                    primaryKfzwop1dDecoy to unit1x2, secondaryKfzwop to unit2x2, primaryKfzwop to unit2x2
                )
                assertEquals("Base Spark Map", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZW") })["name"]!!.jsonPrimitive.content)
                val inspectedPrimaryOp = natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZWOP") })
                assertEquals("Opt model ref ignition", inspectedPrimaryOp["name"]!!.jsonPrimitive.content)
                assertEquals(2, inspectedPrimaryOp["rows"]!!.jsonPrimitive.int, "Primary KFZWOP pass must reject 1D 'Opt model ref ignition' decoy via is2d(m)")

                // Verify second-pass KFZWOP fallback (descStartsWithToken("KFZWOP") when primary Opt model ref ignition is absent),
                // non-DS1 KFZW fallback IgCtl_agGDIPFIOut_GM_0_, AND DS1 KFLBTS preference for Gasoline 0 ahead of Ethanol 0!
                val gdiPfiSpark = TableDefinition(
                    "Combined Spark Output", "IgCtl_agGDIPFIOut_GM_0_ main", null, null,
                    AxisDefinition("z", 0x01, 0x44, 4, 8, 2, 2, "deg", "0.75 * X", "X", emptyList())
                )
                val btsEth0 = TableDefinition(
                    "Lambda tgt for comp prot Ethanol 0", "KFLBTS Ethanol 0", null, null,
                    AxisDefinition("z", 0x02, 0x48, 4, 16, 2, 2, "-", "0.007813 * X", "X", emptyList())
                )
                val btsGas0 = TableDefinition(
                    "Lambda tgt for comp prot Gasoline 0", "KFLBTS Gasoline 0", null, null,
                    AxisDefinition("z", 0x02, 0x4C, 4, 16, 2, 2, "-", "0.007813 * X", "X", emptyList())
                )
                val btsEth0Map = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(0.78, 0.78), arrayOf(0.78, 0.78)))
                val btsGas0Map = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(0.82, 0.82), arrayOf(0.82, 0.82)))
                val secondaryKfzwop1dDecoy = TableDefinition(
                    "KFZWOP 1D scalar", "KFZWOP 1D decoy", null, null,
                    AxisDefinition("z", 0x01, 0x3E, 2, 8, 1, 2, "deg", "0.75 * X", "X", emptyList())
                )
                natEng.tableDefs = listOf(nativeKfzwDecoy, gdiPfiSpark, secondaryKfzwop1dDecoy, secondaryKfzwop, btsEth0, btsGas0)
                natEng.mapList = listOf(
                    nativeKfzwDecoy to unit2x2, gdiPfiSpark to unit2x2, secondaryKfzwop1dDecoy to unit1x2, secondaryKfzwop to unit2x2,
                    btsEth0 to btsEth0Map, btsGas0 to btsGas0Map
                )
                assertEquals("Combined Spark Output", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZW") })["name"]!!.jsonPrimitive.content)
                assertEquals("Secondary KFZWOP trim", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZWOP") })["name"]!!.jsonPrimitive.content)
                assertEquals("Lambda tgt for comp prot Gasoline 0", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFLBTS") })["name"]!!.jsonPrimitive.content)

                // Round-11 Bug-Hunter Non-Blocking #3 + Test-Auditor:
                // (a) DS1 mapList with native table + switch slots lacking Gasoline 0 (Ethanol 0 / Gasoline 1 only) MUST resolve
                //     a switch slot (and prefer HO1 for RKW_TRIM), NEVER fall back to the runtime-overwritten native table!
                val ds1NativeKfzw = TableDefinition(
                    "Ignition GDI ex cam control/std valve lift (MAIN)", "IgCtl_agGDIout_GM_0_ native", null, null,
                    AxisDefinition("z", 0x01, 0x60, 4, 8, 2, 2, "deg", "0.75 * X", "X", emptyList())
                )
                val ds1Eth0Kfzw = TableDefinition(
                    "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0", "IgCtl_agGDIout_GM_0_ Ethanol 0", null, null,
                    AxisDefinition("z", 0x01, 0x64, 4, 8, 2, 2, "deg", "0.75 * X", "X", emptyList())
                )
                val ds1NativeRkw = TableDefinition(
                    "Fuel mass rel correction HO1", "rk_w HO1 InjSys_RelMCorHom1_MAP", null, null,
                    AxisDefinition("z", 0x02, 0x68, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
                )
                val ds1Eth0RkwHo0 = TableDefinition(
                    "Fuel mass rel correction HO0 Ethanol 0", "rk_w HO0 InjSys_RelMCorHom0_MAP Ethanol 0", null, null,
                    AxisDefinition("z", 0x02, 0x6C, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
                )
                val ds1Eth0RkwHo1 = TableDefinition(
                    "Fuel mass rel correction HO1 Ethanol 0", "rk_w HO1 InjSys_RelMCorHom1_MAP Ethanol 0", null, null,
                    AxisDefinition("z", 0x02, 0x70, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
                )
                val ds1NativeKrkate = TableDefinition(
                    "Conversion rel fuel mass to inj time", "KRKATE native", null, null,
                    AxisDefinition("z", 0x02, 0x74, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())
                )
                val ds1Eth0Krkate = TableDefinition(
                    "KRKATE Ethanol 0", "KRKATE Ethanol 0", null, null,
                    AxisDefinition("z", 0x02, 0x75, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())
                )
                val ds1Gas1Krkate = TableDefinition(
                    "KRKATE Gasoline 1", "KRKATE Gasoline 1", null, null,
                    AxisDefinition("z", 0x02, 0x76, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList())
                )
                val scalarOne = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.032)))
                // Test-Auditor #4: put Ethanol 0 BEFORE Gasoline 1 (no Gasoline 0) -> KRKATE must pick Gasoline 1 (gasolineSlots over ethanolSlots)!
                natEng.tableDefs = listOf(ds1NativeKfzw, ds1Eth0Kfzw, ds1NativeRkw, ds1Eth0RkwHo0, ds1Eth0RkwHo1, ds1NativeKrkate, ds1Eth0Krkate, ds1Gas1Krkate)
                natEng.mapList = listOf(
                    ds1NativeKfzw to unit2x2, ds1Eth0Kfzw to unit2x2,
                    ds1NativeRkw to unit2x2, ds1Eth0RkwHo0 to unit2x2, ds1Eth0RkwHo1 to unit2x2,
                    ds1NativeKrkate to scalarOne, ds1Eth0Krkate to scalarOne, ds1Gas1Krkate to scalarOne
                )
                assertEquals("Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZW") })["name"]!!.jsonPrimitive.content)
                assertEquals("Fuel mass rel correction HO1 Ethanol 0", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "RKW") })["name"]!!.jsonPrimitive.content)
                assertEquals("KRKATE Gasoline 1", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KRKATE") })["name"]!!.jsonPrimitive.content)

                // Round-13 Bug-Hunter Non-Blocking #6: asymmetric DS1 slot indices (Gasoline 1 + Ethanol 0) with out-of-range
                // map_switch=99 must resolve per-bank fallback ("Ethanol 0" for E85, "Gasoline 1" + "Ethanol 0" for E40),
                // NOT look up non-existent "Ethanol 1"!
                val asymPfiGas1Def = TableDefinition("PFI share normal op HOM warm Gasoline 1", "PFI Gas 1", null, null, AxisDefinition("z", 0x02, 0x80, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList()))
                val asymPfiEth0Def = TableDefinition("PFI share normal op HOM warm Ethanol 0", "PFI Eth 0", null, null, AxisDefinition("z", 0x02, 0x84, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList()))
                val asymKrPfiGas1 = TableDefinition("KRKATEPFI Gasoline 1", "KRKATEPFI Gasoline 1", null, null, AxisDefinition("z", 0x02, 0x88, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList()))
                val asymKrPfiEth0 = TableDefinition("KRKATEPFI Ethanol 0", "KRKATEPFI Ethanol 0", null, null, AxisDefinition("z", 0x02, 0x8A, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList()))
                val asymKrGdiGas1 = TableDefinition("KRKATE Gasoline 1", "KRKATE Gasoline 1", null, null, AxisDefinition("z", 0x02, 0x8C, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList()))
                val asymKrGdiEth0 = TableDefinition("KRKATE Ethanol 0", "KRKATE Ethanol 0", null, null, AxisDefinition("z", 0x02, 0x8E, 1, 16, 1, 1, "ms/%", "0.000111 * X", "X", emptyList()))
                natEng.tableDefs = listOf(asymPfiGas1Def, asymPfiEth0Def, asymKrPfiGas1, asymKrPfiEth0, asymKrGdiGas1, asymKrGdiEth0)
                natEng.mapList = listOf(
                    asymPfiGas1Def to unit2x2, asymPfiEth0Def to unit2x2,
                    asymKrPfiGas1 to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.020))),
                    asymKrPfiEth0 to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.040))),
                    asymKrGdiGas1 to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.030))),
                    asymKrGdiEth0 to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.050))),
                )
                val asymE85 = natEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                    put("map_switch", 99); put("ethanol_pct", 85.0)
                })
                assertTrue(asymE85["ok"]!!.jsonPrimitive.boolean, "Asymmetric E85 reverse_pfi_split failed: $asymE85")
                assertEquals(0.040, asymE85["krkte_pfi"]!!.jsonPrimitive.double, 1e-5, "Asymmetric E85 map_switch=99 must resolve Ethanol 0 KRKATEPFI (0.040)")
                assertEquals(0.050, asymE85["krkte_gdi"]!!.jsonPrimitive.double, 1e-5, "Asymmetric E85 map_switch=99 must resolve Ethanol 0 KRKATE (0.050)")
                val asymE40 = natEng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split")
                    put("map_switch", 99); put("ethanol_pct", 40.0)
                })
                assertTrue(asymE40["ok"]!!.jsonPrimitive.boolean)
                assertEquals(0.020 * 0.6 + 0.040 * 0.4, asymE40["krkte_pfi"]!!.jsonPrimitive.double, 1e-5, "Asymmetric E40 map_switch=99 must blend Gasoline 1 (0.020) and Ethanol 0 (0.040)")
                assertEquals(0.030 * 0.6 + 0.050 * 0.4, asymE40["krkte_gdi"]!!.jsonPrimitive.double, 1e-5, "Asymmetric E40 map_switch=99 must blend Gasoline 1 (0.030) and Ethanol 0 (0.050)")
                // (b) Native-only MED17 (no switch slots) must resolve via catalog.nativeTables.firstOrNull()
                // Using PFI_SPLIT_WARM ("PFI share normal op HOM warm", whose title/desc do NOT contain "PFI_SPLIT_WARM")
                // ensures MxTAgentEngine.findMap's description-contains fallback cannot mask Med17MapCatalog.kt:214 (M6e)!
                val nativeOnlyPfiWarm = TableDefinition(
                    "PFI share normal op HOM warm", "Port fuel split warm", null, null,
                    AxisDefinition("z", 0x02, 0x78, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
                )
                natEng.tableDefs = listOf(ds1NativeKrkate, nativeOnlyPfiWarm)
                natEng.mapList = listOf(ds1NativeKrkate to scalarOne, nativeOnlyPfiWarm to unit2x2)
                assertEquals("Conversion rel fuel mass to inj time", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KRKATE") })["name"]!!.jsonPrimitive.content)
                assertEquals("PFI share normal op HOM warm", natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "PFI_SPLIT_WARM") })["name"]!!.jsonPrimitive.content)

                // M45, M89, M106, M107 + Test-Auditor #4: resolveMed17KflbtsPair must reject codeword (matching switchLabel!),
                // axis, and AFR decoys, match tableName.startsWith("KFLBTS") even when description omits "KFLBTS", and honor "Ethanol 0"!
                val btsCwDecoy = TableDefinition("CW_KFLBTS Gasoline 0", "KFLBTS switch", null, null, AxisDefinition("z", 0x02, 0x50, 4, 16, 2, 2, "-", "0.007813 * X", "X", emptyList()))
                val btsAxisDecoy = TableDefinition("KFLBTS Gasoline 0", "X axis", null, null, AxisDefinition("z", 0x02, 0x52, 4, 16, 2, 2, "-", "0.007813 * X", "X", emptyList()))
                val btsAfrDecoy = TableDefinition("KFLBTS AFR Gasoline 0", "AFR view", null, null, AxisDefinition("z", 0x02, 0x54, 4, 16, 2, 2, "AFR", "0.1148 * X", "X", emptyList()))
                val btsNamedOnly = TableDefinition("KFLBTS Gasoline 0", "Component protection target", null, null, AxisDefinition("z", 0x02, 0x56, 4, 16, 2, 2, "-", "0.007813 * X", "X", emptyList()))
                val btsAfrMap = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(12.5, 12.5), arrayOf(12.5, 12.5)))
                val btsNamedMap = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 5000.0), arrayOf(arrayOf(0.81, 0.81), arrayOf(0.81, 0.81)))
                natEng.tableDefs = listOf(btsCwDecoy, btsAxisDecoy, btsAfrDecoy, btsNamedOnly)
                natEng.mapList = listOf(
                    btsCwDecoy to btsGas0Map, btsAxisDecoy to btsGas0Map, btsAfrDecoy to btsAfrMap, btsNamedOnly to btsNamedMap
                )
                assertEquals(
                    "KFLBTS Gasoline 0",
                    natEng.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFLBTS") })["name"]!!.jsonPrimitive.content
                )
                assertEquals(
                    0.81,
                    EcuCalibrationSnapshot.fromMapList(natEng.mapList, EcuPlatform.MED17, label = "BtsGuards", profile = null, ds1MapSwitchLabel = "Gasoline 0")
                        .kflbts!!.zAxis[0][0],
                    1e-4,
                    "MED17 KFLBTS must reject CW/axis/AFR decoys and match tableName.startsWith('KFLBTS')"
                )
                assertEquals(
                    0.78,
                    EcuCalibrationSnapshot.fromMapList(listOf(btsGas0 to btsGas0Map, btsEth0 to btsEth0Map), EcuPlatform.MED17, label = "BtsEth0", profile = null, ds1MapSwitchLabel = "Ethanol 0")
                        .kflbts!!.zAxis[0][0],
                    1e-4,
                    "MED17 snapshot with ds1MapSwitchLabel='Ethanol 0' must select Ethanol 0 KFLBTS"
                )
            }

            // Test-Auditor #2: Multi-switch DS1 PFI_SHARE_WARM (slots 0 AND 1) pins allSlots.any { it.mapSwitchIndex == requestedIdx }
            // on non-first slot 1! Mid-blend reverse_pfi_split(map_switch=1, ethanol_pct=40) must preview slot 1 KRKATE (NOT slot 0!).
            val pfiGas1Def = TableDefinition(
                "PFI share normal op HOM warm Gasoline 1", "InjSys_facPrtnPfiGdiHomNrmWrm_GM Gasoline 1", null, null,
                AxisDefinition("z", 0, 0x110, 4, 8, 2, 2, "-", "0.00390625 * X", "X", emptyList())
            )
            val pfiEth1Def = TableDefinition(
                "PFI share normal op HOM warm Ethanol 1", "InjSys_facPrtnPfiGdiHomNrmWrm_GM Ethanol 1", null, null,
                AxisDefinition("z", 0, 0x118, 4, 8, 2, 2, "-", "0.00390625 * X", "X", emptyList())
            )
            val krkGdiGas1Def = TableDefinition(
                "Conv rel fuel mass rk into effective inj time te Gasoline 1", "KRKATE Gasoline 1 ms/%", null, null,
                AxisDefinition("z", 0x02, 0x130, 1, 16, 1, 1, "ms/%", "0.0001 * X", "X", emptyList())
            )
            val krkPfiGas1Def = TableDefinition(
                "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 1", "KRKATEPFI Gasoline 1 ms/%", null, null,
                AxisDefinition("z", 0x02, 0x134, 1, 16, 1, 1, "ms/%", "0.0001 * X", "X", emptyList())
            )
            val krkGdiEth1Def = TableDefinition(
                "Conv rel fuel mass rk into effective inj time te Ethanol 1", "KRKATE Ethanol 1 ms/%", null, null,
                AxisDefinition("z", 0x02, 0x138, 1, 16, 1, 1, "ms/%", "0.0001 * X", "X", emptyList())
            )
            val krkPfiEth1Def = TableDefinition(
                "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 1", "KRKATEPFI Ethanol 1 ms/%", null, null,
                AxisDefinition("z", 0x02, 0x13C, 1, 16, 1, 1, "ms/%", "0.0001 * X", "X", emptyList())
            )
            val pfi2x2 = Map3d(arrayOf(100.0, 240.0), arrayOf(3000.0, 6000.0), arrayOf(arrayOf(0.2, 0.2), arrayOf(0.2, 0.2)))
            val multiSlotMaps = eng.mapList + listOf(
                pfiGas1Def to pfi2x2,
                pfiEth1Def to pfi2x2,
                krkGdiGas1Def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0355))),
                krkPfiGas1Def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0445))),
                krkGdiEth1Def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0535))),
                krkPfiEth1Def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0685)))
            )
            eng.mapList = multiSlotMaps
            val revDs1Sw1Blend = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 1); put("ethanol_pct", 40.0)
            })
            assertTrue(revDs1Sw1Blend["ok"]!!.jsonPrimitive.boolean)
            assertEquals(
                0.0445 + (0.0685 - 0.0445) * 0.40,
                revDs1Sw1Blend["krkte_pfi"]!!.jsonPrimitive.double,
                1e-4,
                "DS1 multi-slot map_switch=1 mid-blend must preview slot 1 KRKATEPFI (NOT slot 0!)"
            )
            assertEquals(
                0.0355 + (0.0535 - 0.0355) * 0.40,
                revDs1Sw1Blend["krkte_gdi"]!!.jsonPrimitive.double,
                1e-4,
                "DS1 multi-slot map_switch=1 mid-blend must preview slot 1 KRKATE GDI (NOT slot 0!)"
            )
            // Test-Auditor #1 & #5: single-fuel DS1 map_switch=1 exercises slot != null with mapSwitchIndex == 1
            // (kills hardcoding "${slot.fuelType} 0" at Ds1MapWriteTargetPolicy.kt:100) AND single-target dry_run (`writes.size == 1`)!
            val revDs1Sw1Gas = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 1); put("fuel_type", "GASOLINE")
            })
            assertEquals(0.0445, revDs1Sw1Gas["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "Single-fuel DS1 map_switch=1 GASOLINE must resolve Gasoline 1 KRKATEPFI (not Gasoline 0!)")
            assertEquals(0.0355, revDs1Sw1Gas["krkte_gdi"]!!.jsonPrimitive.double, 1e-4, "Single-fuel DS1 map_switch=1 GASOLINE must resolve Gasoline 1 KRKATE GDI (not Gasoline 0!)")
            val revDs1Sw1Eth = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 1); put("fuel_type", "ETHANOL")
            })
            assertEquals(0.0685, revDs1Sw1Eth["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "Single-fuel DS1 map_switch=1 ETHANOL must resolve Ethanol 1 KRKATEPFI")
            assertEquals(0.0535, revDs1Sw1Eth["krkte_gdi"]!!.jsonPrimitive.double, 1e-4, "Single-fuel DS1 map_switch=1 ETHANOL must resolve Ethanol 1 KRKATE GDI")
            val revDs1SingleDryRun = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("fuel_type", "GASOLINE"); put("dry_run", true)
            })
            assertTrue(revDs1SingleDryRun["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Single-target reverse_pfi_split dry_run (writes.size == 1) must succeed: $revDs1SingleDryRun")

            val nativePfiDef = TableDefinition(
                "PFI_SPLIT_WARM", "InjSys_facPrtnPfiGdiHomNrmWrm_GM", null, null,
                AxisDefinition("z", 0, 0x30, 4, 8, 2, 2, "-", "0.00390625 * X", "X", emptyList())
            )
            val nonSwitchedMaps = multiSlotMaps.filterNot { (d, _) ->
                d.tableName.contains("PFI share normal op HOM warm", ignoreCase = true)
            } + (nativePfiDef to pfi2x2)
            eng.mapList = nonSwitchedMaps
            val revNativeEth = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("fuel_type", "ETHANOL")
            })
            assertEquals(0.0627, revNativeEth["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(0.0490, revNativeEth["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            // Exact Ds1MapWriteTargetPolicy threshold boundaries: 60.0 -> Ethanol, 59.0 -> mid-blend, 20.0 -> Gasoline, 21.0 -> mid-blend
            val revNativeE60 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("ethanol_pct", 60.0)
            })
            assertEquals(0.0627, revNativeE60["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "Native PFI ethanol_pct=60.0 must select full Ethanol 0 KRKATE")
            assertEquals(0.0490, revNativeE60["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            val revNativeE59 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("ethanol_pct", 59.0)
            })
            assertEquals(0.0410 + (0.0627 - 0.0410) * 0.59, revNativeE59["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "ethanol_pct=59.0 must blend")

            val revNativeE20 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("ethanol_pct", 20.0)
            })
            assertEquals(0.0410, revNativeE20["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "Native PFI ethanol_pct=20.0 must select full Gasoline 0 KRKATE")
            assertEquals(0.0320, revNativeE20["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            val revNativeE21 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("ethanol_pct", 21.0)
            })
            assertEquals(0.0410 + (0.0627 - 0.0410) * 0.21, revNativeE21["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "ethanol_pct=21.0 must blend")

            val revNativeGas = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("fuel_type", "GASOLINE")
            })
            assertEquals(0.0410, revNativeGas["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(0.0320, revNativeGas["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            val revE40 = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 0); put("ethanol_pct", 40.0)
            })
            assertTrue(revE40["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0.0410 + (0.0627 - 0.0410) * 0.40, revE40["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(0.0320 + (0.0490 - 0.0320) * 0.40, revE40["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)

            // Native PFI with non-zero map_switch=1 and default else branch (no fuel_type / no ethanol_pct) must select Gasoline 1 KRKATE!
            val revNativeSw1Default = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection"); put("sub_action", "reverse_pfi_split"); put("map_switch", 1)
            })
            assertTrue(revNativeSw1Default["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0.0445, revNativeSw1Default["krkte_pfi"]!!.jsonPrimitive.double, 1e-4, "map_switch=1 default must select Gasoline 1 KRKATEPFI")
            assertEquals(0.0355, revNativeSw1Default["krkte_gdi"]!!.jsonPrimitive.double, 1e-4, "map_switch=1 default must select Gasoline 1 KRKATE")
        }
    }

    // ── Bug 4, 5, 6 on Real MED17 XDF/BIN (Private Fixture Corpus) ──

    @Test
    @RequiresPrivateTestData
    fun `Bug 4, 5, 6 - MED17 Agent resolves canonical maps, writes 5200 mbar KFLMIOP with RPM rescale, targets DS1 KFZW, and reads raw BIN KRKATE`(@TempDir dir: File) {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(dir, "404E.xdf"))
        val bin = PrivateTestData.file("example/med17/404E/ots/ots-stage-2x-980cc.bin").copyTo(File(dir, "ots.bin"))
        val rawBytes = bin.readBytes()

        // Independent XML DOM + raw little-endian u16 oracle (no XdfParser or BinWriter calls)
        val xmlDoc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xdf)
        val baseOffsetEl = xmlDoc.getElementsByTagName("BASEOFFSET").item(0) as? Element
        val baseOffset = baseOffsetEl?.getAttribute("offset")?.takeIf { it.isNotBlank() }?.let { Integer.decode(it) } ?: 0
        val subtractBase = baseOffsetEl?.getAttribute("subtract") == "1"
        val constantNodes = xmlDoc.getElementsByTagName("XDFCONSTANT")
        fun decodeConstantFromXml(descMatch: (String) -> Boolean): Double {
            for (i in 0 until constantNodes.length) {
                val el = constantNodes.item(i) as Element
                val desc = el.getElementsByTagName("description").item(0)?.textContent.orEmpty()
                if (!descMatch(desc)) continue
                val embedded = el.getElementsByTagName("EMBEDDEDDATA").item(0) as Element
                val rawAddr = Integer.decode(embedded.getAttribute("mmedaddress"))
                val addr = if (subtractBase) rawAddr - baseOffset else rawAddr + baseOffset
                val math = el.getElementsByTagName("MATH").item(0) as Element
                val eq = math.getAttribute("equation").trim()
                val rawU16 = (rawBytes[addr].toInt() and 0xFF) or ((rawBytes[addr + 1].toInt() and 0xFF) shl 8)
                val numPat = """([0-9]+(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)"""
                val optOff = """(?:\s*([+-])\s*$numPat)?"""
                val mulLeft = Regex("""^\s*$numPat\s*\*\s*X$optOff\s*$""").matchEntire(eq)
                val mulRight = Regex("""^\s*X\s*\*\s*$numPat$optOff\s*$""").matchEntire(eq)
                val m = mulLeft ?: mulRight ?: error("Unexpected linear equation '$eq' for '$desc'")
                val slope = m.groupValues[1].toDouble()
                val offset = if (m.groupValues[2].isNotEmpty()) {
                    val mag = m.groupValues[3].toDouble()
                    if (m.groupValues[2] == "-") -mag else mag
                } else 0.0
                return rawU16 * slope + offset
            }
            error("No matching XDFCONSTANT found")
        }
        val expectedPfiG0 = decodeConstantFromXml { it.contains("KRKATEPFI Gasoline 0", ignoreCase = true) }
        val expectedGdiG0 = decodeConstantFromXml {
            it.contains("KRKATE Gasoline 0", ignoreCase = true) && !it.contains("KRKATEPFI", ignoreCase = true)
        }

        MxTAgentEngine(File(dir, "store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin.absolutePath)
                put("definition_path", xdf.absolutePath)
                put("platform", "MED17")
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["ok"]!!.jsonPrimitive.boolean)

            // Canonical MED17 map lookup must match exact primary tables (never KFDZWOHSPA, KFZWWLRLCH, Ethanol 0, or HO0!)
            val kfzwInsp = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZW") })
            assertTrue(kfzwInsp["name"]!!.jsonPrimitive.content.contains("(MAIN) Gasoline 0", ignoreCase = true))

            val kfzwopInsp = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KFZWOP") })
            assertEquals("Opt model ref ignition", kfzwopInsp["name"]!!.jsonPrimitive.content)

            val krkateInsp = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KRKATE") })
            assertTrue(krkateInsp["name"]!!.jsonPrimitive.content.contains("Gasoline 0") && !krkateInsp["name"]!!.jsonPrimitive.content.contains("PFI"))

            val krkatePfiInsp = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "KRKATEPFI") })
            assertTrue(krkatePfiInsp["name"]!!.jsonPrimitive.content.contains("Gasoline 0") && krkatePfiInsp["name"]!!.jsonPrimitive.content.contains("PFI"))

            val rkwInsp = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "RKW") })
            assertTrue(rkwInsp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(rkwInsp["name"]!!.jsonPrimitive.content.contains("HO1") && rkwInsp["name"]!!.jsonPrimitive.content.contains("Gasoline 0"))

            val pfiWarmInsp = engine.callTool("mxt_inspect_map", buildJsonObject { put("map_name", "PFI_SPLIT_WARM") })
            assertTrue(pfiWarmInsp["ok"]!!.jsonPrimitive.boolean)
            assertTrue(pfiWarmInsp["name"]!!.jsonPrimitive.content.contains("warm", ignoreCase = true) && pfiWarmInsp["name"]!!.jsonPrimitive.content.contains("Gasoline 0"))

            // 5200/5200 mbar KFLMIOP + 8800 RPM rescale writes cleanly to draft BIN
            val iopRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 5200.0)
                put("target_boost_mbar", 5200.0)
                put("target_max_rpm", 8800.0)
                put("include_map", true)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "5200/5200 MED17 KFLMIOP apply must succeed: $iopRes")
            assertTrue(iopRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
            val rpmAxis = iopRes["rpm_axis"]!!.jsonArray.map { it.jsonPrimitive.double }
            assertEquals(8800.0, rpmAxis.last(), 1.0)
            val zMatrix = iopRes["z_values"]!!.jsonArray
            assertEquals(rpmAxis.size, zMatrix.size)

            // DS1 KFZW dual-fuel dry-run and single-fuel apply
            val kfzwDualDry = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("target_max_load", 320.0)
                put("map_switch", 0)
                put("dry_run", true)
            })
            assertTrue(kfzwDualDry["ok"]!!.jsonPrimitive.boolean)
            assertTrue(kfzwDualDry["write_result"]!!.jsonObject["tables_checked"]!!.jsonPrimitive.int >= 2)
            val kfzwTargets = kfzwDualDry["kfzw_targets"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(kfzwTargets.any { it.contains("Gasoline 0") } && kfzwTargets.any { it.contains("Ethanol 0") })

            val kfzwRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("target_max_load", 320.0)
                put("map_switch", 0)
                put("ethanol_pct", 0.0)
                put("apply_to_draft", true)
            })
            assertTrue(kfzwRes["ok"]!!.jsonPrimitive.boolean)
            assertEquals(1, kfzwRes["kfzw_targets"]!!.jsonArray.size, "ethanol_pct=0.0 must target Gasoline 0 only (excluding Ethanol 0)")
            assertTrue(kfzwRes["map"]!!.jsonPrimitive.content.contains("(MAIN) Gasoline 0", ignoreCase = true))
            assertTrue(kfzwRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)

            // Default reverse_pfi_split matches independent raw-byte BIN scalars and validates dry-run write
            val revPfi = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("map_switch", 0)
                put("ethanol_pct", 0.0)
                put("dry_run", true)
            })
            assertTrue(revPfi["ok"]!!.jsonPrimitive.boolean)
            assertEquals(expectedPfiG0, revPfi["krkte_pfi"]!!.jsonPrimitive.double, 1e-4)
            assertEquals(expectedGdiG0, revPfi["krkte_gdi"]!!.jsonPrimitive.double, 1e-4)
            val revTargets = revPfi["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(1, revTargets.size, "ethanol_pct=0.0 must target Gasoline 0 PFI warm slot only")
            assertTrue(revTargets.single().contains("Gasoline 0"))
            assertTrue(revPfi["write_result"]!!.jsonObject["round_trip_valid"]!!.jsonPrimitive.boolean)
        }
    }

    // ── End-to-End Real Workflow Directional Simulator Verification (ME7) ──

    @Test
    fun `E2E ME7 real BIN mutations (Stage 3 boost faster-slower, timing, KRKTE, LAMFA, CL-OL MLHFM) verify cleanly in simulator`(@TempDir dir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(xdf.exists() && stockBin.exists(), "Required public ME7 fixtures must exist")
        val defs = parseXdf(xdf)
        val stockMaps = parseBin(stockBin, defs)
        val me7Mod = EcuModules.forPlatform(EcuPlatform.ME7)

        val me7Logs = listOf(
            "example/me7/logs/me7/log_typical_20180722_131032.csv",
            "example/me7/logs/me7/log_typical_20190105_094614.csv",
            "example/me7/logs/me7/log_typical_20190623_172212.csv",
            "example/me7/logs/me7/log_typical_20200922_105012.csv"
        ).map { File(it) }
        me7Logs.forEach { assertTrue(it.exists(), "Required public ME7 log not found: ${it.path}") }
        val samples = PlantLogLoader.loadFiles(me7Logs, EcuPlatform.ME7)

        val stage3Bin = File(dir, "s4_stage3_base.bin").also { stockBin.copyTo(it, overwrite = true) }
        val kfmiopPair = stockMaps.first { it.first.tableName == "KFMIOP" }
        val kfmirlPair = stockMaps.first { it.first.tableName == "KFMIRL" }
        val ldrxnPair = stockMaps.first { it.first.tableName == "LDRXN_1_A" && !it.first.tableDescription.contains("PSI", true) }
        val kfldhbnPair = stockMaps.first { it.first.tableName == "KFLDHBN" && it.second.zAxis.size >= 2 }
        val kfldimxPair = stockMaps.first { it.first.tableName == "KFLDIMX" && it.second.zAxis.size >= 2 }
        val kfzwPair = stockMaps.first { it.first.tableName == "KFZW" && it.second.zAxis.size >= 2 }
        val krktePair = stockMaps.first { it.first.tableName == "KRKTE" }
        val lamfaPair = stockMaps.first { it.first.tableName == "LAMFA" && !it.first.tableDescription.contains("AFR", true) }
        val mlhfmPair = stockMaps.first { it.first.tableName == "MLHFM" && !it.first.tableDescription.contains("g/sec", true) }

        val iopRes = Kfmiop.calculateKfmiop(
            kfmiopPair.second,
            maxMapSensorLoad = me7Mod.physics.pressureToLoad(3450.0),
            maxBoostPressureLoad = me7Mod.physics.pressureToLoad(3400.0)
        )!!
        val irlRes = KfmirlInverse.calculate(iopRes.outputKfmiop, kfmirlPair.second)
        val iopBatch = buildSharedAxisBatch(kfmiopPair.first, iopRes.outputKfmiop, kfmiopPair.second, defs, stockMaps)
        val st3Edits = iopBatch + listOf(
            kfmirlPair.first to irlRes,
            ldrxnPair.first to Map3d(ldrxnPair.second.xAxis.copyOf(), ldrxnPair.second.yAxis.copyOf(),
                Array(ldrxnPair.second.zAxis.size) { r -> Array(ldrxnPair.second.zAxis[r].size) { c -> maxOf(ldrxnPair.second.zAxis[r][c], 255.0) } }),
            kfldhbnPair.first to Map3d(kfldhbnPair.second.xAxis.copyOf(), kfldhbnPair.second.yAxis.copyOf(),
                Array(kfldhbnPair.second.zAxis.size) { r -> Array(kfldhbnPair.second.zAxis[r].size) { 3.8 } }),
            kfldimxPair.first to Map3d(kfldimxPair.second.xAxis.copyOf(), kfldimxPair.second.yAxis.copyOf(),
                Array(kfldimxPair.second.zAxis.size) { r -> Array(kfldimxPair.second.zAxis[r].size) { 92.0 } })
        )
        BinWriter.writeBatch(stage3Bin, st3Edits, knownDefinitions = defs)

        val st3Maps = parseBin(stage3Bin, defs)
        val st3Snap = EcuCalibrationSnapshot.fromBin(stage3Bin, defs, EcuPlatform.ME7, label = "S4-Stage3")
        val st3Plant = EnginePlantCalibrator.calibrate(samples, st3Snap)
        val st3Ldrxn = st3Maps.first { it.first.zAxis.address == ldrxnPair.first.zAxis.address && it.first.tableDescription == ldrxnPair.first.tableDescription }
        val st3Imx = st3Maps.first { it.first.zAxis.address == kfldimxPair.first.zAxis.address && it.first.tableName == "KFLDIMX" }
        val st3Kfzw = st3Maps.first { it.first.zAxis.address == kfzwPair.first.zAxis.address && it.first.tableName == "KFZW" }
        val st3Krkte = st3Maps.first { it.first.zAxis.address == krktePair.first.zAxis.address && it.first.tableName == "KRKTE" }
        // These logs run the intake cam switched up to about 5500 rpm (fnwue 1), where the ECU reads KFZW2.
        val st3Kfzw2 = st3Maps.first { it.first.tableName == "KFZW2" && it.second.zAxis.size >= 2 }
        val st3Lamfa = st3Maps.first { it.first.zAxis.address == lamfaPair.first.zAxis.address && it.first.tableDescription == lamfaPair.first.tableDescription }
        val st3Mlhfm = st3Maps.first { it.first.zAxis.address == mlhfmPair.first.zAxis.address && it.first.tableDescription == mlhfmPair.first.tableDescription }

        fun editAndCompare(tag: String, edits: List<Pair<TableDefinition, Map3d>>, cond: SimulationConditions = ClosedLoopEngineSimulator.defaultConditionsFor(st3Plant)): BinComparisonResult {
            val copy = File(dir, "$tag.bin").also { stage3Bin.copyTo(it, overwrite = true) }
            BinWriter.writeBatch(copy, edits, knownDefinitions = defs)
            val cand = EcuCalibrationSnapshot.fromBin(copy, defs, EcuPlatform.ME7, label = tag)
            return ClosedLoopEngineSimulator.compareBins(st3Plant, st3Snap, cand, cond)
        }

        // 1. Faster (+15% LDRXN) vs Slower (-25% LDRXN) vs Slower IMX (40%)
        val fasterBoost = editAndCompare("faster_ldrxn", listOf(st3Ldrxn.first to scaleMap(st3Ldrxn.second, 1.15)))
        val slowerBoost = editAndCompare("slower_ldrxn", listOf(st3Ldrxn.first to scaleMap(st3Ldrxn.second, 0.75)))
        val slowerImx = editAndCompare("slower_imx", listOf(st3Imx.first to scaleMap(st3Imx.second, 0.40)))
        assertTrue(fasterBoost.candidateResult.metrics.peakBoostMbar > fasterBoost.baseResult.metrics.peakBoostMbar + 50.0)
        assertTrue(fasterBoost.candidateResult.metrics.peakPowerHp > fasterBoost.baseResult.metrics.peakPowerHp + 10.0)
        assertTrue(slowerBoost.candidateResult.metrics.peakBoostMbar < slowerBoost.baseResult.metrics.peakBoostMbar - 100.0)
        assertTrue(slowerImx.candidateResult.metrics.peakBoostMbar < slowerImx.baseResult.metrics.peakBoostMbar - 100.0)

        // 2. Timing faster (+3 deg) vs slower (-6 deg) at high load
        fun bothCamMaps(add: Double) = listOf(st3Kfzw, st3Kfzw2).map { it.first to scaleMap(it.second, 1.0, add = add) }
        val fasterZw = editAndCompare("faster_zw", bothCamMaps(3.0))
        val slowerZw = editAndCompare("slower_zw", bothCamMaps(-6.0))
        assertTrue(fasterZw.candidateResult.metrics.peakPowerHp > fasterZw.baseResult.metrics.peakPowerHp + 8.0)
        assertTrue(slowerZw.candidateResult.metrics.peakPowerHp < slowerZw.baseResult.metrics.peakPowerHp - 15.0)

        // 3. Fueling: KRKTE -18% lean -> matched injector neutralizes; LAMFA richer -> negative Lambda diff & richer simulated lambda
        val leanKrkte = editAndCompare("lean_krkte", listOf(st3Krkte.first to scaleMap(st3Krkte.second, 0.82)))
        assertTrue(leanKrkte.candidateResult.metrics.meanStftPct > leanKrkte.baseResult.metrics.meanStftPct + 15.0)
        val matchedInj = editAndCompare(
            "matched_inj",
            listOf(st3Krkte.first to scaleMap(st3Krkte.second, 0.82)),
            cond = ClosedLoopEngineSimulator.defaultConditionsFor(st3Plant).copy(hardwareInjectorFlowRatio = 1.0 / 0.82)
        )
        assertTrue(abs(matchedInj.candidateResult.metrics.meanStftPct - leanKrkte.baseResult.metrics.meanStftPct) < 1.0)
        val richerLamfa = editAndCompare("richer_lamfa", listOf(st3Lamfa.first to scaleMap(st3Lamfa.second, 0.90)))
        val lamfaDiff = richerLamfa.mapChanges.first { it.mapName == "LAMFA" }
        assertTrue(lamfaDiff.maxSignedDelta in -0.15..-0.05, "LAMFA diff must be negative Lambda (~-0.10), got ${lamfaDiff.maxSignedDelta}")
        val baseLam = richerLamfa.baseResult.steps.map { it.predictedLambda }.average()
        val candLam = richerLamfa.candidateResult.steps.map { it.predictedLambda }.average()
        assertTrue(candLam < baseLam - 0.02, "Richer LAMFA must lower simulated lambda: $baseLam -> $candLam")

        // 4. MAF / MLHFM real closed-loop + open-loop fits -> write via MlhfmCurve.forWrite -> simulator
        val mlhfmRich = editAndCompare("mlhfm_plus15", listOf(st3Mlhfm.first to scaleMap(st3Mlhfm.second, 1.15)))
        assertTrue(mlhfmRich.candidateResult.metrics.meanStftPct < mlhfmRich.baseResult.metrics.meanStftPct - 8.0)
        val me7LogFile = File("example/me7/logs/me7/me7logger.csv")
        assertTrue(me7LogFile.exists(), "Required public ME7 log not found: ${me7LogFile.path}")
        val me7Parser = Me7LogParser()
        val clLog = me7Parser.parseLogFile(Me7LogParser.LogType.CLOSED_LOOP, me7LogFile)
        val clMgr = ClosedLoopFuelingCorrectionManager(0.0, 0.0, 50.0, mlofsKgH = MlhfmCurve.detectMlofsKgH(st3Mlhfm.second))
        clMgr.correct(clLog, st3Mlhfm.second)
        val clWrite = MlhfmCurve.forWrite(clMgr.closedLoopMlhfmCorrection!!.correctedMlhfm, st3Mlhfm.second)
        val clCmp = editAndCompare("mlhfm_cl_fit", listOf(st3Mlhfm.first to clWrite))
        val clDiff = clCmp.mapChanges.first { it.mapName == "MLHFM" }
        assertTrue(abs(clDiff.maxSignedDelta) > 1.0, "Closed-loop MLHFM fit must materially change MLHFM")

        val olMgr = OpenLoopMlhfmCorrectionManager(80.0, 2000.0, 25, 25, 16.0, mlofsKgH = MlhfmCurve.detectMlofsKgH(st3Mlhfm.second))
        olMgr.correct(listOf(OpenLoopPair.read()), st3Mlhfm.second)
        val olWrite = MlhfmCurve.forWrite(olMgr.openLoopCorrection!!.correctedMlhfm, st3Mlhfm.second)
        val olCmp = editAndCompare("mlhfm_ol_fit", listOf(st3Mlhfm.first to olWrite))
        val olDiff = olCmp.mapChanges.first { it.mapName == "MLHFM" }
        val stftDeltaOl = olCmp.candidateResult.metrics.meanStftPct - olCmp.baseResult.metrics.meanStftPct
        // The committed ME7 + Zeitronix pair runs a little leaner than its target: 0.4 to 2.1 % per pull but one, which is
        // on it (open_loop_pairing.py). So the OL MLHFM moves up, which raises the reported airflow and the simulated
        // fuel, and lowers the simulated STFT.
        assertTrue(olDiff.meanSignedDelta > 1.0, "Expected positive OL MLHFM delta for the committed lean WOT log, got ${olDiff.meanSignedDelta}")
        assertTrue(stftDeltaOl < -0.2, "Higher OL MLHFM must shift simulated STFT negative, got $stftDeltaOl")
    }

    // ── End-to-End Real Workflow Directional Simulator Verification (MED17 DAZA & DNWA) ──

    @Test
    @RequiresPrivateTestData
    fun `E2E MED17 DAZA and DNWA real BIN mutations (KFZW retard, RKW 63-63 and 3-3, KRKATE_PFI G0-E0, autoTunePfi) verify cleanly in simulator`(@TempDir dir: File) {
        val med17Mod = EcuModules.forPlatform(EcuPlatform.MED17)
        val policy = med17Mod.writeTargetPolicy
        val modLogs = listOf(
            PrivateTestData.file("example/med17/logs/stock-moderate/2023-05-19_21.31.12_log.csv"),
            PrivateTestData.file("example/med17/logs/stock-moderate/2024-10-25_17.50.39_log.csv")
        )
        val modSamples = PlantLogLoader.loadFiles(modLogs, EcuPlatform.MED17)

        // 1. DAZA (404E): KFZW -5 deg must reduce peak HP & torque
        val defs404E = parseXdf(PrivateTestData.file("example/med17/404E/404E_normal.xdf"))
        val bin404E = PrivateTestData.file("example/med17/404E/ots/ots-stage-2x-980cc.bin")
        val maps404E = parseBin(bin404E, defs404E)
        val snap404E = EcuCalibrationSnapshot.fromBin(bin404E, defs404E, EcuPlatform.MED17, label = "404E-Base", ds1MapSwitchLabel = "Gasoline 0")
        val plant404E = EnginePlantCalibrator.calibrate(modSamples, snap404E)
        val kfzwG0 = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, maps404E).gasolineSlots.first { it.mapSwitchIndex == 0 }

        val retardedBin = File(dir, "404e_kfzw_minus5.bin").also { bin404E.copyTo(it, overwrite = true) }
        BinWriter.writeBatch(retardedBin, listOf(kfzwG0.definition to scaleMap(kfzwG0.map, 1.0, add = -5.0)), knownDefinitions = defs404E)
        val retardedCmp = ClosedLoopEngineSimulator.compareBins(
            plant404E, snap404E,
            EcuCalibrationSnapshot.fromBin(retardedBin, defs404E, EcuPlatform.MED17, label = "404E-Retarded", ds1MapSwitchLabel = "Gasoline 0")
        )
        assertTrue(retardedCmp.candidateResult.metrics.peakPowerHp < retardedCmp.baseResult.metrics.peakPowerHp - 15.0)
        assertTrue(retardedCmp.candidateResult.metrics.peakTorqueNm < retardedCmp.baseResult.metrics.peakTorqueNm - 15.0)

        // 2. DAZA 63/63 rk_w Fuel Trim bulk apply (with WOT wideband enabled) -> simulator detects RKW diff & shifts WOT STFT
        val rkwTables404E = FuelTrimBulkApply.enumerateRkwTables(maps404E)
        assertEquals(63, rkwTables404E.size)
        val ftLog = Med17LogParser().parseLogFiles(Med17LogParser.LogType.FUEL_TRIM, modLogs) { _, _ -> }
        val ftRes = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            ftLog,
            rkwTables404E.first().map.yAxis.toDoubleArray(),
            rkwTables404E.first().map.xAxis.toDoubleArray(),
            FuelTrimSettings(includeWotWideband = true)
        )
        val ftBin = File(dir, "404e_ft63.bin").also { bin404E.copyTo(it, overwrite = true) }
        val ftEdits = rkwTables404E.map { t ->
            val corr = FuelTrimBulkApply.applyCorrections(t.map, ftRes.corrections, ftRes.rpmBins, ftRes.loadBins)
            t.tableDefinition to Map3d(emptyArray(), emptyArray(), corr.zAxis)
        }
        BinWriter.writeBatch(ftBin, ftEdits, knownDefinitions = defs404E)
        val ftCmp = ClosedLoopEngineSimulator.compareBins(
            plant404E, snap404E,
            EcuCalibrationSnapshot.fromBin(ftBin, defs404E, EcuPlatform.MED17, label = "404E-FT63", ds1MapSwitchLabel = "Gasoline 0")
        )
        val rkwDiff = ftCmp.mapChanges.first { it.mapName == "RKW" }
        val stftDeltaRkw = ftCmp.candidateResult.metrics.meanStftPct - ftCmp.baseResult.metrics.meanStftPct
        // Pinned direction for the hash-pinned 404E + stock-moderate log fixture (no sign-flipping if/else)
        assertTrue(rkwDiff.meanSignedDelta < -0.001, "Expected negative RKW adjustment on 404E moderate logs, got ${rkwDiff.meanSignedDelta}")
        assertTrue(stftDeltaRkw > 0.1, "Negative RKW adjustment must shift simulated STFT positive, got $stftDeltaRkw")

        // 3. KRKATE_PFI Gasoline 0 shift vs Ethanol 0 isolation
        val pfiCatalog = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI, maps404E)
        val pfiG0 = pfiCatalog.gasolineSlots.first { it.mapSwitchIndex == 0 }
        val pfiE0 = pfiCatalog.ethanolSlots.first { it.mapSwitchIndex == 0 }
        val pfiG0Bin = File(dir, "404e_pfi_g0.bin").also { bin404E.copyTo(it, overwrite = true) }
        BinWriter.writeBatch(pfiG0Bin, listOf(pfiG0.definition to scaleMap(pfiG0.map, 0.80)), knownDefinitions = defs404E)
        val pfiG0Cmp = ClosedLoopEngineSimulator.compareBins(
            plant404E, snap404E,
            EcuCalibrationSnapshot.fromBin(pfiG0Bin, defs404E, EcuPlatform.MED17, label = "404E-PfiG0", ds1MapSwitchLabel = "Gasoline 0")
        )
        assertTrue(pfiG0Cmp.candidateResult.metrics.meanStftPct > pfiG0Cmp.baseResult.metrics.meanStftPct + 1.5)
        val pfiE0Bin = File(dir, "404e_pfi_e0.bin").also { bin404E.copyTo(it, overwrite = true) }
        BinWriter.writeBatch(pfiE0Bin, listOf(pfiE0.definition to scaleMap(pfiE0.map, 0.80)), knownDefinitions = defs404E)
        val pfiE0Cmp = ClosedLoopEngineSimulator.compareBins(
            plant404E, snap404E,
            EcuCalibrationSnapshot.fromBin(pfiE0Bin, defs404E, EcuPlatform.MED17, label = "404E-PfiE0", ds1MapSwitchLabel = "Gasoline 0")
        )
        assertTrue(pfiE0Cmp.mapChanges.isEmpty(), "Editing Ethanol 0 KRKATE_PFI must not affect Gasoline 0 simulation")

        // 4. DNWA (404H): KFZW -4 deg reduces HP AND 3/3 rk_w +10% shifts STFT rich
        val defs404H = parseXdf(PrivateTestData.file("example/med17/404H/404H_normal.xdf"))
        val bin404H = PrivateTestData.file("example/med17/404H/ots/ots-stage-2x-980cc.bin")
        val maps404H = parseBin(bin404H, defs404H)
        val snap404H = EcuCalibrationSnapshot.fromBin(bin404H, defs404H, EcuPlatform.MED17, label = "404H-Base", ds1MapSwitchLabel = "Gasoline 0")
        val plant404H = EnginePlantCalibrator.calibrate(modSamples, snap404H)
        val dnwaKfzw = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.KFZW_MAIN, maps404H).gasolineSlots.first { it.mapSwitchIndex == 0 }

        val dnwaRetarded = File(dir, "404h_kfzw_minus4.bin").also { bin404H.copyTo(it, overwrite = true) }
        BinWriter.writeBatch(dnwaRetarded, listOf(dnwaKfzw.definition to scaleMap(dnwaKfzw.map, 1.0, add = -4.0)), knownDefinitions = defs404H)
        val dnwaRetCmp = ClosedLoopEngineSimulator.compareBins(
            plant404H, snap404H,
            EcuCalibrationSnapshot.fromBin(dnwaRetarded, defs404H, EcuPlatform.MED17, label = "404H-Retarded", ds1MapSwitchLabel = "Gasoline 0")
        )
        assertTrue(dnwaRetCmp.candidateResult.metrics.peakPowerHp < dnwaRetCmp.baseResult.metrics.peakPowerHp - 10.0)

        val dnwaRkwTables = FuelTrimBulkApply.enumerateRkwTables(maps404H)
        assertEquals(3, dnwaRkwTables.size)
        val dnwaRkwBin = File(dir, "404h_rkw_plus10.bin").also { bin404H.copyTo(it, overwrite = true) }
        BinWriter.writeBatch(
            dnwaRkwBin,
            dnwaRkwTables.map { t -> t.tableDefinition to Map3d(emptyArray(), emptyArray(), scaleMap(t.map, 1.10).zAxis) },
            knownDefinitions = defs404H
        )
        val dnwaRkwCmp = ClosedLoopEngineSimulator.compareBins(
            plant404H, snap404H,
            EcuCalibrationSnapshot.fromBin(dnwaRkwBin, defs404H, EcuPlatform.MED17, label = "404H-RkwRich", ds1MapSwitchLabel = "Gasoline 0")
        )
        assertTrue(dnwaRkwCmp.candidateResult.metrics.meanStftPct < dnwaRkwCmp.baseResult.metrics.meanStftPct - 5.0)

        // 5. Dual Injection autoTunePfiFromLog -> Z-only write to active DS1 PFI_SHARE_WARM -> simulator detects PFI_SPLIT_WARM diff
        val pfiLog = Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, PrivateTestData.file("example/med17/logs/2025-01-21_16.24.32_log(1).csv"))
        val pfiSplitG0 = policy.discoverTargets(MapWriteTargetPolicy.CalibrationMapFamily.PFI_SHARE_WARM, maps404E).gasolineSlots.first { it.mapSwitchIndex == 0 }
        val autoPfi = PfiShareCalculator.autoTunePfiFromLog(
            logData = pfiLog,
            targetDiOnTimeMs = 5.5,
            rpmBins = pfiSplitG0.map.yAxis.toDoubleArray(),
            loadBins = pfiSplitG0.map.xAxis.toDoubleArray(),
            portKrkte = snap404E.krktePfi!!,
            directKrkte = snap404E.krkteGdi!!
        )
        assertTrue(autoPfi.measuredCells > 20 && autoPfi.overTargetCells > 0)
        val pfiWrite = PfiShareCalculator.resampleForPfiSplitMap(autoPfi.reverseResult, pfiSplitG0.map, zOnly = true)
        val pfiBin = File(dir, "404e_pfi_autotune.bin").also { bin404E.copyTo(it, overwrite = true) }
        BinWriter.writeBatch(pfiBin, listOf(pfiSplitG0.definition to pfiWrite), knownDefinitions = defs404E)
        val pfiCmp = ClosedLoopEngineSimulator.compareBins(
            plant404E, snap404E,
            EcuCalibrationSnapshot.fromBin(pfiBin, defs404E, EcuPlatform.MED17, label = "404E-PfiAuto", ds1MapSwitchLabel = "Gasoline 0")
        )
        val pfiDiff = pfiCmp.mapChanges.first { it.mapName == "PFI_SPLIT_WARM" }
        assertTrue(abs(pfiDiff.maxSignedDelta) > 0.05, "Auto-tuned PFI share must materially change PFI_SPLIT_WARM, got ${pfiDiff.maxSignedDelta}")
    }
}
