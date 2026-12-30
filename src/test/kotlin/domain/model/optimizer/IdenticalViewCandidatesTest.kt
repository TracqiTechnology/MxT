package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Me7ProtectionMaps
import domain.model.wdkugdn.WdkugdnInputs
import domain.model.wdkugdn.WdkugdnSetup
import ecu.registry.EcuModules
import org.junit.jupiter.api.io.TempDir
import replay.ReplayFixtures
import support.PrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IdenticalViewCandidatesTest {

    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val bin5120 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")

    private fun axis(address: Int, equation: String, unit: String, sizeBits: Int = 16) = AxisDefinition(
        id = "z", type = 0, address = address, indexCount = 0, sizeBits = sizeBits,
        rowCount = 1, columnCount = 1, unit = unit, equation = equation, varId = "X",
        axisValues = emptyList()
    )

    private fun tableDef(name: String, desc: String, unit: String, address: Int, eq: String) =
        TableDefinition(name, desc, null, null, axis(address, eq, unit))

    private fun singleCell(v: Double) = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(v)))

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun me7Catalog() = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog

    @Test
    fun `identical same-address pairs count once in KFURL, KFPRG, WdkugdnSetup, and Setup picker`() {
        val urlStock = tableDef("KFURL", "Conversion constant", "%/hPa", 0x1BDCA, "0.000005 * X")
        val url5120 = tableDef("KFURL", "Conversion constant", "%/hPa", 0x1BDCA, "0.000003 * X")
        val prgStock = tableDef("KFPRG", "Internal exhaust", "hPa", 0x1BD2E, "0.039063 * X")
        val prg5120 = tableDef("KFPRG", "Internal exhaust", "hPa", 0x1BD2E, "0.078126 * X")
        val tables = listOf(
            urlStock to singleCell(0.212),
            url5120 to singleCell(0.127),
            prgStock to singleCell(35.0),
            prg5120 to singleCell(70.0)
        )

        assertEquals(1, KfurlSolver.kfurlCandidates(tables).size)
        assertEquals(1, KfprgSolver.kfprgCandidates(tables).size)
        assertEquals(1, WdkugdnInputs.kfprgCandidates(tables).size)
        val setup = WdkugdnSetup.resolve(tables, assignedKfurl = null, assignedKfprg = null)
        assertIs<KfurlSelection.Single<*>>(setup.kfurl)
        assertIs<KfurlSelection.Single<*>>(setup.kfprg)
        assertEquals(1, setup.kfurlCandidates.size)
        assertEquals(1, setup.kfprgCandidates.size)
        assertEquals(2, KfurlSelection.distinctIdenticalDefinitions(tables.map { it.first }).size)

        // Different description still counts as two and asks (as on 20190711).
        val urlDescDiff = tableDef("KFURL", "Conversion constant\n2x value", "%/hPa", 0x1BDCA, "0.000003 * X")
        val prgDescDiff = tableDef("KFPRG", "Internal exhaust\n2x value", "hPa", 0x1BD2E, "0.078126 * X")
        val diffTables = listOf(
            urlStock to singleCell(0.212),
            urlDescDiff to singleCell(0.127),
            prgStock to singleCell(35.0),
            prgDescDiff to singleCell(70.0)
        )
        assertEquals(2, KfurlSolver.kfurlCandidates(diffTables).size)
        assertEquals(2, KfprgSolver.kfprgCandidates(diffTables).size)
        assertEquals(2, WdkugdnInputs.kfprgCandidates(diffTables).size)
        assertIs<KfurlSelection.DefinedTwice>(KfurlSolver.selectKfurl(diffTables, null))
        assertIs<KfurlSelection.DefinedTwice>(KfprgSolver.selectKfprg(diffTables, null))
        assertEquals(4, KfurlSelection.distinctIdenticalDefinitions(diffTables.map { it.first }).size)
    }

    @Test
    fun `20190711 XDF still counts both KFURL views and asks`() {
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(bin5120)
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf2019))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        val tables = bin5120.inputStream().use { BinParser.parseToList(it, merged) }
        val urlCandidates = KfurlSolver.kfurlCandidates(tables)
        assertEquals(2, urlCandidates.size)
        assertIs<KfurlSelection.DefinedTwice>(KfurlSolver.selectKfurl(tables, null))
    }

    @Test
    fun `synthetic identical pair on 5120 BIN writes correct KFURL and KFPRG raw counts via VeModel scales`(@TempDir dir: File) {
        ReplayFixtures.require(bin5120)
        val tmp = File(dir, "5120.bin")
        bin5120.copyTo(tmp, overwrite = true)
        val urlStock = tableDef("KFURL", "Conversion constant", "%/hPa", 0x1BDCA, "0.000005 * X")
        val url5120 = tableDef("KFURL", "Conversion constant", "%/hPa", 0x1BDCA, "0.000003 * X")
        val prgStock = tableDef("KFPRG", "Internal exhaust", "hPa", 0x1BD2E, "0.039063 * X")
        val prg5120 = tableDef("KFPRG", "Internal exhaust", "hPa", 0x1BD2E, "0.078126 * X")
        val tables = listOf(
            urlStock to singleCell(0.212),
            url5120 to singleCell(0.127),
            prgStock to singleCell(35.0),
            prg5120 to singleCell(70.0)
        )
        val urlPair = KfurlSolver.selectKfurl(tables, null).table!!
        val prgPair = KfprgSolver.selectKfprg(tables, null).table!!
        val norm = me7Catalog().normalizeOptimizerMaps(
            mapList = tables,
            kfldimxPair = null,
            kfurlPair = urlPair,
            hack5120 = true,
            preferExplicitPairs = true
        )
        // Stock view (0.000005) on a 5120 BIN displays 0.212 (> 0.17) -> kfurlZScale = 0.5 -> writing 0.106
        // physical stores 0.212 table units -> 0.212 / 0.000005 = 42400 counts (twice stock's 21200).
        assertEquals(0.5, norm.kfurlZScale, 1e-9)
        val urlWrite = KfurlSolver.buildSuggestedMap(urlPair.second, optimalKfurl = 0.106, kfurlZScale = norm.kfurlZScale)
        // Stock view (0.039063) on a 5120 BIN gives physicalToTableScale = 0.5 -> writing 70 hPa physical
        // stores 35 hPa table units -> 35 / 0.039063 = 895.9885 -> rounds to 896 counts (half stock's 1792).
        val prgScale = KfprgSolver.physicalToTableScale(prgPair.first, urlPair, hack5120 = true)
        assertEquals(0.5, prgScale, 1e-9)
        val prgSuggested = assertIs<KfprgSolver.Suggestion.Built>(
            KfprgSolver.buildSuggestedMap(
                prgPair.second,
                KfprgSolver.SolverResult(70.0, 0.0, 0.0, emptyList(), null),
                kfprgZScale = prgScale
            )
        )
        BinWriter.writeBatch(tmp, listOf(urlPair.first to urlWrite, prgPair.first to prgSuggested.map), tables.map { it.first })
        val bytes = tmp.readBytes()
        assertEquals(42400, readU16Le(bytes, 0x1BDCA))
        assertEquals(896, readU16Le(bytes, 0x1BD2E))
    }

    @Test
    fun `private 20170411 XDF counts identical KFURL and KFPRG pairs once and keeps 5120 raw counts accurate`(@TempDir dir: File) {
        val xdf = PrivateTestData.file("example/me7/s4/8D0907551M-20170411.xdf")
        ReplayFixtures.require(bin5120)
        val tmp = File(dir, "5120-2017.bin")
        bin5120.copyTo(tmp, overwrite = true)
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        val tables = tmp.inputStream().use { BinParser.parseToList(it, merged) }

        assertEquals(1, KfurlSolver.kfurlCandidates(tables).size, "20170411 KFURL identical pair must count once")
        assertEquals(1, KfprgSolver.kfprgCandidates(tables).size, "20170411 KFPRG identical pair must count once")
        assertEquals(1, WdkugdnInputs.kfprgCandidates(tables).size, "20170411 Wdkugdn KFPRG must count once")
        val setup = WdkugdnSetup.resolve(tables, null, null)
        assertIs<KfurlSelection.Single<*>>(setup.kfurl)
        assertIs<KfurlSelection.Single<*>>(setup.kfprg)

        val urlPair = setup.kfurl.table!!
        val prgPair = setup.kfprg.table!!
        val norm = me7Catalog().normalizeOptimizerMaps(
            mapList = tables,
            kfldimxPair = null,
            kfurlPair = urlPair,
            hack5120 = true,
            preferExplicitPairs = true
        )
        assertEquals(0.5, norm.kfurlZScale, 1e-9)
        val prgScale = KfprgSolver.physicalToTableScale(prgPair.first, urlPair, hack5120 = true)
        assertEquals(0.5, prgScale, 1e-9)
        val beforeBytes = tmp.readBytes()
        val beforeUrlRaw = readU16Le(beforeBytes, urlPair.first.zAxis.address)
        val beforePrgRaw = readU16Le(beforeBytes, prgPair.first.zAxis.address)

        val physicalUrl = urlPair.second.zAxis[0][0] * norm.kfurlZScale
        val rewrittenUrl = KfurlSolver.buildSuggestedMap(urlPair.second, optimalKfurl = physicalUrl, kfurlZScale = norm.kfurlZScale)
        val physicalPrg = prgPair.second.zAxis[0][0] / prgScale
        val rewrittenPrg = assertIs<KfprgSolver.Suggestion.Built>(
            KfprgSolver.buildSuggestedMap(
                prgPair.second,
                KfprgSolver.SolverResult(physicalPrg, 0.0, 0.0, emptyList(), null),
                kfprgZScale = prgScale
            )
        )
        BinWriter.writeBatch(tmp, listOf(urlPair.first to rewrittenUrl, prgPair.first to rewrittenPrg.map), merged)
        val afterBytes = tmp.readBytes()
        assertEquals(beforeUrlRaw, readU16Le(afterBytes, urlPair.first.zAxis.address), "KFURL round-trip raw count must match original 5120 BIN")
        assertEquals(beforePrgRaw, readU16Le(afterBytes, prgPair.first.zAxis.address), "KFPRG round-trip raw count must match original 5120 BIN")

        // KFDLULS picks the 5120 10.0*X view when hack5120 = true (raw write tested in Kfdluls5120ScaleTest).
        val kfdluls = Me7ProtectionMaps.resolve(tables, Me7ProtectionMaps.Me7MapSpec.KFDLULS, hack5120 = true)!!
        assertTrue(kfdluls.first.zAxis.equation.contains("10.0"), "Expected 5120 KFDLULS 10*X view, got ${kfdluls.first.zAxis.equation}")
    }

    @Test
    fun `DSLGRAD on 5120 BIN writes identical raw counts before and after parser change`(@TempDir dir: File) {
        val xdf16 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        ReplayFixtures.require(xdf16)
        ReplayFixtures.require(bin5120)
        val (_, rawDefs) = XdfParser.parseToList(FileInputStream(xdf16))
        val afterDefs = BinParser.mergeDefinitions(rawDefs, emptyList())
        // Before parser change, mergeDefinitions dropped the second (0.015625) DSLGRAD view, leaving only 0.03125.
        val beforeDefs = afterDefs.filterNot { it.tableName == "DSLGRAD" && it.zAxis.equation.contains("0.015625") }
        val sensor = domain.model.me7.MapSensorWizard.calculate(v1 = 0.5, p1Hpa = 100.0, v2 = 4.5, p2Hpa = 4000.0, hack5120 = true)

        val binBefore = File(dir, "dslgrad-before.bin").also { bin5120.copyTo(it, overwrite = true) }
        val binAfter = File(dir, "dslgrad-after.bin").also { bin5120.copyTo(it, overwrite = true) }
        val parsedBefore = binBefore.inputStream().use { BinParser.parseToList(it, beforeDefs) }
        val parsedAfter = binAfter.inputStream().use { BinParser.parseToList(it, afterDefs) }
        val (gradBefore, ofsBefore) = domain.model.me7.MapSensorWizard.resolveDslDefinitions(parsedBefore)
        val (gradAfter, ofsAfter) = domain.model.me7.MapSensorWizard.resolveDslDefinitions(parsedAfter)
        assertTrue(gradBefore!!.first.zAxis.equation.contains("0.03125"))
        assertTrue(gradAfter!!.first.zAxis.equation.contains("0.015625"))

        val (gValBefore, _) = domain.model.me7.MapSensorWizard.writeValuesForDefinitions(sensor, gradBefore.first, ofsBefore!!.first)
        val (gValAfter, _) = domain.model.me7.MapSensorWizard.writeValuesForDefinitions(sensor, gradAfter.first, ofsAfter!!.first)
        BinWriter.writeBatch(binBefore, listOf(gradBefore.first to singleCell(gValBefore)), beforeDefs)
        BinWriter.writeBatch(binAfter, listOf(gradAfter.first to singleCell(gValAfter)), afterDefs)
        val rawBefore = readU16Le(binBefore.readBytes(), gradBefore.first.zAxis.address)
        val rawAfter = readU16Le(binAfter.readBytes(), gradAfter.first.zAxis.address)
        assertEquals(rawBefore, rawAfter, "DSLGRAD raw counts must match before ($rawBefore) and after ($rawAfter) parser change")
    }

    @Test
    fun `KFURL selection uses an assignment, never guesses between two definitions`() {
        assertEquals(KfurlSelection.Assigned("b"), KfurlSelection.of(listOf("a", "b"), assigned = "b"))
        assertEquals(KfurlSelection.Single("a"), KfurlSelection.of(listOf("a"), assigned = null))
        assertEquals(KfurlSelection.NoneDefined, KfurlSelection.of(emptyList<String>(), assigned = null))
        assertEquals(KfurlSelection.DefinedTwice(2), KfurlSelection.of(listOf("a", "b"), assigned = null))
        // an assignment that is not one of the definitions (another definition file) counts as none
        assertEquals(KfurlSelection.DefinedTwice(2), KfurlSelection.of(listOf("a", "b"), assigned = "c"))
    }
}
