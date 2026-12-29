package data.fixtures

import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.CrossCorpusSmokeHarness
import ecu.CrossCorpusSmokeHarness.CorpusSpec
import ecu.registry.EcuModules
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Contributed-corpus extension of the cross-corpus smoke matrix (`2350WRHJ.xdf` + `VVT16.bin`,
 * Volvo ME7 with transposed `KFLDRQ0/1/2`, 1D `KFDLULS`, signed `MLHFM`, and `%MapSwitching`/`ADV`
 * flash tables).
 */
@Tag("contributed-fixture")
class ContributedCrossCorpusSmokeTest {

    @Test
    fun `contributed Volvo ME7 2350WRHJ and VVT16 pass cross-corpus smoke matrix`(@TempDir tmp: File) {
        val xdfFile = ContributedFixtures.file("2350WRHJ.xdf")
        val binFile = ContributedFixtures.file("VVT16.bin")

        CrossCorpusSmokeHarness.verify(
            CorpusSpec(
                label = "ME7-Volvo-2350WRHJ-VVT16",
                platform = EcuPlatform.ME7,
                xdfFile = xdfFile,
                binFile = binFile,
                // VVT16.bin is a big-turbo 5120 Volvo tune (doubled KFURL ~0.18..0.33, [KFLDIMX] 5120 = 1100..2500 hPa)
                expectHack5120 = true,
                requiredAgentMaps = listOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "KFURL"
                ),
                expectedSnapshotMaps = setOf(
                    "KFLDRL", "KFZW", "KFMIOP", "KFMIRL", "KFLDIMX",
                    "KFLDHBN", "LAMFA", "KFLBTS", "MLHFM", "KRKTE", "KFURL"
                ),
                sampleWriteMapName = "KFLDRL",
                // Native 0.039063*X max on VVT16 is 1250.02 hPa; physical 2x un-halved axis is 2500.03 hPa
                minExpectedKfldimxXMax = 2000.0,
            ),
            tmp
        )

        // Also verify transposed Volvo KFLDRQ0/1/2 normalize to canonical (x=lde, y=RPM) and denormalize back cleanly
        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        val mapList = FileInputStream(binFile).use { BinParser.parseToList(it, defs) }
        val me7Catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog
        val q0 = mapList.first { (d, m) ->
            (d.tableName.startsWith("KFLDRQ0", ignoreCase = true) || d.tableName.startsWith("[KFLDRQ0]", ignoreCase = true)) && m.zAxis.size >= 2
        }
        val q1 = mapList.first { (d, m) ->
            (d.tableName.startsWith("KFLDRQ1", ignoreCase = true) || d.tableName.startsWith("[KFLDRQ1]", ignoreCase = true)) && m.zAxis.size >= 2
        }
        val q2 = assertNotNull(me7Catalog.resolveCanonicalMap("KFLDRQ2", mapList, hack5120 = true))

        val norm = me7Catalog.normalizeOptimizerMaps(
            mapList = mapList,
            kfldimxPair = null,
            kfurlPair = null,
            kfldrq0Pair = q0,
            kfldrq1Pair = q1,
            kfldrq2Pair = q2,
            hack5120 = true,
            preferExplicitPairs = true,
        )
        for ((label, origPair, pidNorm) in listOf(
            Triple("KFLDRQ0", q0, norm.kfldrq0),
            Triple("KFLDRQ1", q1, norm.kfldrq1),
            Triple("KFLDRQ2", q2, norm.kfldrq2),
        )) {
            val analysisMap = assertNotNull(pidNorm.forAnalysis, "$label forAnalysis was null")
            assertTrue(pidNorm.transposed, "$label in 2350WRHJ.xdf is stored transposed (x=RPM, y=lde)")
            assertEquals(0.5, pidNorm.zScale, 1e-6, "$label in 5120 mode must halve native 0.05*X Z scale")
            assertTrue(
                (analysisMap.yAxis.maxOrNull() ?: 0.0) > (analysisMap.xAxis.maxOrNull() ?: 0.0),
                "$label forAnalysis must have RPM on Y and lde on X"
            )
            // Verify intermediate physical normalization directly (prevents paired scale cancellation hiding bugs)
            assertEquals(origPair.second.yAxis.size, analysisMap.xAxis.size, "$label transposed lde axis length")
            for (i in origPair.second.yAxis.indices) {
                assertEquals(
                    origPair.second.yAxis[i] * 2.0,
                    analysisMap.xAxis[i],
                    1e-6,
                    "$label forAnalysis lde X axis[$i] must be doubled (2.0x) from transposed native Y axis"
                )
            }
            for (r in origPair.second.zAxis.indices) {
                for (c in origPair.second.zAxis[r].indices) {
                    assertEquals(
                        origPair.second.zAxis[r][c] * 0.5,
                        analysisMap.zAxis[c][r],
                        1e-6,
                        "$label forAnalysis cell ($c,$r) must be transposed and halved (0.5x)"
                    )
                }
            }
            val roundTrip = pidNorm.writeDenormalize(analysisMap)
            assertEquals(origPair.second.xAxis.toList(), roundTrip.xAxis.toList(), "$label X axis round-trip")
            assertEquals(origPair.second.yAxis.toList(), roundTrip.yAxis.toList(), "$label Y axis round-trip")
            assertEquals(origPair.second.zAxis.size, roundTrip.zAxis.size, "$label Z row count round-trip")
            for (r in origPair.second.zAxis.indices) {
                assertEquals(origPair.second.zAxis[r].size, roundTrip.zAxis[r].size, "$label Z col count at row $r")
                for (c in origPair.second.zAxis[r].indices) {
                    assertEquals(
                        origPair.second.zAxis[r][c],
                        roundTrip.zAxis[r][c],
                        1e-6,
                        "$label Z cell ($r,$c) must round-trip exact after 5120 + transpose denormalization"
                    )
                }
            }
        }
    }

    @Test
    fun `contributed MED9 DAMOS A2L resolves LAMFA_0_A ahead of KFSZKLAMFA_0_A`() {
        val a2lFile = ContributedFixtures.file("med9/D915A_N43J050_Golf.V.2.0.GTI.TFSI.0261S02469.387445.Damos.A2L")
        val med9Bin = File("example/med9/MED9_STOCK.bin")
        assertTrue(med9Bin.exists(), "Public MED9 stock BIN fixture missing: ${med9Bin.path}")
        val a2lDefs = A2lParser.parse(a2lFile).toTableDefinitions()
        val kfszkIdx = a2lDefs.indexOfFirst { it.tableName == "KFSZKLAMFA_0_A" }
        val lamfaIdx = a2lDefs.indexOfFirst { it.tableName == "LAMFA_0_A" }
        assertTrue(kfszkIdx >= 0 && lamfaIdx > kfszkIdx, "Fixture precondition: KFSZKLAMFA_0_A ($kfszkIdx) must precede LAMFA_0_A ($lamfaIdx)")

        val a2lMaps = med9Bin.inputStream().use { BinParser.parseToList(it, a2lDefs) }
        val med9Catalog = EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog
        val resolvedLamfa = assertNotNull(med9Catalog.resolveCanonicalMap("LAMFA", a2lMaps))
        assertEquals(
            "LAMFA_0_A",
            resolvedLamfa.first.tableName,
            "MED9 A2L must resolve LAMFA_0_A, not ${resolvedLamfa.first.tableName}"
        )
        val a2lSnap = EcuCalibrationSnapshot.fromMapList(
            mapList = a2lMaps,
            platform = EcuPlatform.MED9,
            label = "MED9-A2L",
        )
        val snapLamfa = assertNotNull(a2lSnap.lamfa, "MED9 A2L snapshot.lamfa must not be null")
        assertEquals(resolvedLamfa.second.xAxis.toList(), snapLamfa.xAxis.toList(), "snapshot.lamfa X axis must match LAMFA_0_A")
        assertEquals(resolvedLamfa.second.yAxis.toList(), snapLamfa.yAxis.toList(), "snapshot.lamfa Y axis must match LAMFA_0_A")
        assertEquals(resolvedLamfa.second.zAxis.size, snapLamfa.zAxis.size, "snapshot.lamfa row count must match LAMFA_0_A")
        assertTrue(
            (snapLamfa.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) >= 0.90,
            "snapshot.lamfa must carry lambda scale (~1.0), not KFSZKLAMFA_0_A filter constant (~0.21)"
        )
    }

    @Test
    fun `contributed MED9 DAMOS A2L and Volvo VVT16 pass calculator write and BinParser disk readback`(
        @TempDir tmp: File
    ) {
        // 1. Real Bosch MED9 DAMOS A2L (0261S02469 / 387445) + MED9_STOCK.bin (0261S02509 / 391084):
        //    In MED9_STOCK.bin, KFFRKHP2K1 sits +4 bytes later (0x1D8586..0x1D85E2, z 0x1D85A2..0x1D85E2) and
        //    KRKATE sits at 0x1D85E2 (0x0D05). InlineLayout shifts KFFRKHP2K1 to its true BIN location, so the
        //    mismatched A2L's unshifted KRKATE address (0x1D85DE) lands inside KFFRKHP2K1's z-data. Rule W4 (#456)
        //    must refuse the write rather than corrupt KFFRKHP2K1.
        val a2lFile = ContributedFixtures.file("med9/D915A_N43J050_Golf.V.2.0.GTI.TFSI.0261S02469.387445.Damos.A2L")
            .copyTo(File(tmp, "med9_damos.a2l"), overwrite = true)
        val med9Bin = File("example/med9/MED9_STOCK.bin").copyTo(File(tmp, "med9_a2l.bin"), overwrite = true)
        val med9Draft = File(tmp, "med9_a2l.draft.bin")
        // Hand-derived MED9 KRKATE (Rule T3): (1.2929 * 0.496) / (100 * 1.6667e-5 * 14.7 * 1100 * 0.755) = 0.0315161 ms/%
        val handExpectedMed9Krkte1100 = 0.0315161

        agent.MxTAgentEngine(File(tmp, "store_med9_a2l_mismatch")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", kotlinx.serialization.json.buildJsonObject {
                put("definition_path", a2lFile.absolutePath)
                put("bin_path", med9Bin.absolutePath)
                put("platform", "MED9")
                put("create_draft", true)
                put("draft_path", med9Draft.absolutePath)
            })
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "MED9 DAMOS A2L load failed: $loadRes")

            for (canonical in listOf("KRKTE", "KFMIOP", "KFMIRL", "KFZW", "KFZWOP", "LDRXN", "KFLDRL", "KFLDIMX", "LAMFA")) {
                assertNotNull(engine.findMap(canonical), "MED9 DAMOS A2L must resolve canonical '$canonical'")
            }

            val beforeMismatch = med9Draft.readBytes()
            val refused = engine.callTool("mxt_calibrate_me7", kotlinx.serialization.json.buildJsonObject {
                put("calculator", "krkte")
                put("injector_cc", 1100.0)
                put("apply_to_draft", true)
            })
            assertFalse(refused["ok"]!!.jsonPrimitive.boolean, "Mismatched 387445 A2L KRKATE write into 391084 KFFRKHP2K1 z-data must be refused: $refused")
            val err = refused["error"]!!.jsonPrimitive.content
            assertTrue(err.contains("KFFRKHP2K1") && err.contains("overlap"), "Refusal must name overlapping KFFRKHP2K1 z-data: $err")
            assertContentEquals(beforeMismatch, med9Draft.readBytes(), "Refused write must leave mismatched BIN untouched")
        }

        // 1b. Matched-offset MED9 BIN (KFFRKHP2K1 at 0x1D8582..0x1D85DE and KRKATE at 0x1D85DE..0x1D85E0 as
        //     defined by D915A_N43J050): KRKATE write succeeds and BinParser reads back 0.0315161 without touching KFFRKHP2K1.
        val matchedMed9Bin = File(tmp, "med9_a2l_matched.bin").apply {
            val bytes = med9Bin.readBytes()
            bytes.copyOfRange(0x1D8586, 0x1D85E4).copyInto(bytes, destinationOffset = 0x1D8582)
            writeBytes(bytes)
        }
        val matchedMed9Draft = File(tmp, "med9_a2l_matched.draft.bin")
        val kffrkBefore = matchedMed9Bin.readBytes().copyOfRange(0x1D8582, 0x1D85DE)

        agent.MxTAgentEngine(File(tmp, "store_med9_a2l")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", kotlinx.serialization.json.buildJsonObject {
                put("definition_path", a2lFile.absolutePath)
                put("bin_path", matchedMed9Bin.absolutePath)
                put("platform", "MED9")
                put("create_draft", true)
                put("draft_path", matchedMed9Draft.absolutePath)
            })
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "Matched MED9 DAMOS A2L load failed: $loadRes")

            val krkteWrite = engine.callTool("mxt_calibrate_me7", kotlinx.serialization.json.buildJsonObject {
                put("calculator", "krkte")
                put("injector_cc", 1100.0)
                put("apply_to_draft", true)
            })
            assertTrue(krkteWrite["ok"]!!.jsonPrimitive.boolean, "MED9 A2L krkte failed: $krkteWrite")
            assertEquals(1984.0, krkteWrite["displacement_cc"]!!.jsonPrimitive.double, 0.5)
            assertEquals(4, krkteWrite["cylinders"]!!.jsonPrimitive.int)
            assertEquals(handExpectedMed9Krkte1100, krkteWrite["calculated_krkte"]!!.jsonPrimitive.double, 1e-5)
            assertTrue(krkteWrite["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "MED9 A2L KRKATE write failed: $krkteWrite")
        }
        assertContentEquals(kffrkBefore, matchedMed9Draft.readBytes().copyOfRange(0x1D8582, 0x1D85DE), "KRKATE write must leave adjacent KFFRKHP2K1 untouched")
        val med9A2lDefs = data.parser.a2l.A2lParser.parse(a2lFile).toTableDefinitions()
        val med9A2lMaps = FileInputStream(matchedMed9Draft).use { BinParser.parseToList(it, med9A2lDefs) }
        val med9KrkateDisk = assertNotNull(EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog.resolveCanonicalMap("KRKATE", med9A2lMaps, false)).second
        assertEquals(handExpectedMed9Krkte1100, med9KrkateDisk.zAxis[0][0], 2e-4, "MED9 DAMOS A2L disk readback KRKATE must match hand-derived 0.0315161")

        // 2. Contributed Volvo ME7 2350WRHJ.xdf + VVT16.bin: KRKTE + KFMIOP + KFMIRL write & BinParser readback
        val volvoXdf = ContributedFixtures.file("2350WRHJ.xdf").copyTo(File(tmp, "volvo.xdf"), overwrite = true)
        val volvoBin = ContributedFixtures.file("VVT16.bin").copyTo(File(tmp, "vvt16.bin"), overwrite = true)
        val volvoDraft = File(tmp, "vvt16.draft.bin")
        val volvoDefs = FileInputStream(volvoXdf).use { XdfParser.parseToList(it).second }
        val volvoStockMaps = FileInputStream(volvoBin).use { BinParser.parseToList(it, volvoDefs) }
        val me7Catalog = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog
        val volvoStockIopTop = assertNotNull(me7Catalog.resolveCanonicalMap("KFMIOP", volvoStockMaps, hack5120 = true)).second.xAxis.last()

        agent.MxTAgentEngine(File(tmp, "store_volvo")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", kotlinx.serialization.json.buildJsonObject {
                put("definition_path", volvoXdf.absolutePath)
                put("bin_path", volvoBin.absolutePath)
                put("platform", "ME7")
                put("hack_5120", true)
                put("create_draft", true)
                put("draft_path", volvoDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val iopRes = engine.callTool("mxt_calibrate_me7", kotlinx.serialization.json.buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 3900.0)
                put("target_boost_mbar", 3650.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean && iopRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Volvo KFMIOP write failed: $iopRes")

            val irlRes = engine.callTool("mxt_calibrate_me7", kotlinx.serialization.json.buildJsonObject {
                put("calculator", "kfmirl")
                put("apply_to_draft", true)
            })
            assertTrue(irlRes["ok"]!!.jsonPrimitive.boolean && irlRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Volvo KFMIRL write failed: $irlRes")
        }
        val volvoMaps = FileInputStream(volvoDraft).use { BinParser.parseToList(it, volvoDefs) }
        val volvoIop = assertNotNull(me7Catalog.resolveCanonicalMap("KFMIOP", volvoMaps, hack5120 = true))
        val volvoIrl = assertNotNull(me7Catalog.resolveCanonicalMap("KFMIRL", volvoMaps, hack5120 = true))
        assertTrue(volvoIop.second.xAxis.last() > volvoStockIopTop + 10.0, "Volvo KFMIOP load ceiling on disk must increase above stock ($volvoStockIopTop -> ${volvoIop.second.xAxis.last()})")
        assertTrue(volvoIop.second.xAxis.toList().zipWithNext().all { (a, b) -> b > a }, "Volvo KFMIOP load axis must stay strictly monotonic on disk")
        assertTrue(volvoIrl.second.zAxis.flatMap { it.asList() }.max() > 220.0, "Volvo KFMIRL on disk must reflect rescaled load (>220%)")
    }
}
