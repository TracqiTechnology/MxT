package data.parser.xdf

import data.model.EcuPlatform
import data.parser.bin.BinParser
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7Checksum
import domain.model.simulator.plant.EcuCalibrationSnapshot
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Verifies the canonical stock binaries and dedicated ECU definitions under `binaries/`:
 * - ME7 stock (`8D0907551M-0002.{bin,xdf}`) and ME7 5120 + 16-bit KFZW
 *   (`8D0907551M-0002-5120-16bit-kfzw.{bin,xdf}`) have valid 68/68 checksums, zero
 *   duplicate Bosch tuning-map collisions, exact 8-bit vs 16-bit KFZW axis routing, and
 *   identical physical engineering values through [EcuCalibrationSnapshot.fromBin]
 *   (no double-scaling in 5120 mode).
 * - MED9 (`1K0907115S_STOCK.bin` + `1K0907115S.xdf`) resolves all bundled MED9 profile maps.
 */
class CanonicalBinariesVerificationTest {

    private companion object {
        val ME7_STOCK_BIN = File("binaries/me7/8D0907551M-0002.bin")
        val ME7_STOCK_XDF = File("binaries/me7/8D0907551M-0002.xdf")
        val ME7_5120_BIN = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
        val ME7_5120_XDF = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")

        val MED9_BIN = File("binaries/med9/1K0907115S_STOCK.bin")
        val MED9_XDF = File("binaries/med9/1K0907115S.xdf")

        val UNIQUE_ME7_MAPS = listOf(
            "KFZW", "KFZW2", "KFURL", "KFPRG", "DSLGRAD", "DSLOFS",
            "KFLDIMX", "KFLDIOPU", "KFLDRQ2", "LDRQ0DY", "LDRQ1DY", "LDRQ1ST", "LDRQ0S",
            "KFDLULS", "DLUL", "EDLDRP", "UMDYLDR", "KFMDS", "KFDZK", "KFSWKFZK", "KLAF",
        )
    }

    private fun parseXdf(file: File): List<TableDefinition> =
        FileInputStream(file).use { XdfParser.parseToList(it).second }

    private fun parseBin(bin: File, defs: List<TableDefinition>) =
        FileInputStream(bin).use { BinParser.parseToList(it, defs) }

    @Test
    fun `canonical ME7 stock and 5120 16-bit KFZW pairs have valid checksums, unambiguous definitions, and physical parity`() {
        for (f in listOf(ME7_STOCK_BIN, ME7_STOCK_XDF, ME7_5120_BIN, ME7_5120_XDF)) {
            assertTrue(f.isFile, "Missing canonical ME7 file: ${f.path}")
        }

        // 1. Both ME7 binaries have 68/68 valid checksums
        val stockCs = Me7Checksum.verify(ME7_STOCK_BIN.readBytes())
        assertTrue(stockCs.allValid, "Stock 551M checksums must be valid: ${stockCs.formatSummary()}")
        val h5120Cs = Me7Checksum.verify(ME7_5120_BIN.readBytes())
        assertTrue(h5120Cs.allValid, "5120 16-bit KFZW 551M checksums must be valid: ${h5120Cs.formatSummary()}")

        // 2. Both XDFs define every core tuning map unambiguously (exactly once)
        val stockDefs = parseXdf(ME7_STOCK_XDF)
        val h5120Defs = parseXdf(ME7_5120_XDF)
        for (name in UNIQUE_ME7_MAPS) {
            assertEquals(1, stockDefs.count { it.tableName == name }, "Stock XDF must have exactly 1 $name")
            assertEquals(1, h5120Defs.count { it.tableName == name }, "5120 XDF must have exactly 1 $name")
        }

        // 3. Stock XDF routes KFZW/KFZW2 to 8-bit 0x100FF; 5120 XDF routes KFZW/KFZW2 to 16-bit 0x10032
        val stockMaps = parseBin(ME7_STOCK_BIN, stockDefs)
        val h5120Maps = parseBin(ME7_5120_BIN, h5120Defs)

        for (zwName in listOf("KFZW", "KFZW2")) {
            val (sDef, sMap) = stockMaps.single { it.first.tableName == zwName }
            assertEquals(0x100FF, sDef.xAxis!!.address, "Stock $zwName must use 8-bit load axis 0x100FF")
            assertEquals(8, sDef.xAxis!!.sizeBits)
            assertTrue(sMap.xAxis.first() in 5.0..20.0 && sMap.xAxis.last() in 140.0..195.0, "Stock $zwName axis=${sMap.xAxis.toList()}")

            val (hDef, hMap) = h5120Maps.single { it.first.tableName == zwName }
            assertEquals(0x10032, hDef.xAxis!!.address, "5120 16-bit $zwName must use 16-bit load axis 0x10032")
            assertEquals(16, hDef.xAxis!!.sizeBits)
            assertTrue(hMap.xAxis.first() in 5.0..20.0 && hMap.xAxis.last() in 140.0..220.0, "5120 $zwName axis=${hMap.xAxis.toList()}")
            assertTrue(hMap.xAxis.toList().zipWithNext().all { (a, b) -> b > a }, "5120 $zwName 16-bit load axis must be strictly increasing")
        }

        // 4. Raw parsed 5120 maps already read exact physical units (no half-pressure axes or 2x constants!)
        val stockDslgrad = stockMaps.single { it.first.tableName == "DSLGRAD" }
        val h5120Dslgrad = h5120Maps.single { it.first.tableName == "DSLGRAD" }
        assertEquals(541.0, stockDslgrad.second.zAxis[0][0], 0.05)
        assertEquals(541.0, h5120Dslgrad.second.zAxis[0][0], 0.05)
        assertTrue(!MapSensorWizard.is5120ScaledDslgrad(stockDslgrad.first))
        assertTrue(MapSensorWizard.is5120ScaledDslgrad(h5120Dslgrad.first))

        val stockDslofs = stockMaps.single { it.first.tableName == "DSLOFS" }
        val h5120Dslofs = h5120Maps.single { it.first.tableName == "DSLOFS" }
        assertEquals(stockDslofs.second.zAxis[0][0], h5120Dslofs.second.zAxis[0][0], 0.1)
        assertTrue(!MapSensorWizard.is5120ScaledDslofs(stockDslofs.first))
        assertTrue(MapSensorWizard.is5120ScaledDslofs(h5120Dslofs.first))

        // 5. Through EcuCalibrationSnapshot.fromBin (hack5120=false vs true), physical maps match with ZERO double-scaling
        val stockSnap = EcuCalibrationSnapshot.fromBin(ME7_STOCK_BIN, stockDefs, EcuPlatform.ME7, hack5120 = false)
        val h5120Snap = EcuCalibrationSnapshot.fromBin(ME7_5120_BIN, h5120Defs, EcuPlatform.ME7, hack5120 = true)

        assertNotNull(stockSnap.kfurl); assertNotNull(h5120Snap.kfurl)
        assertEquals(stockSnap.kfurl!!.zAxis[0][0], h5120Snap.kfurl!!.zAxis[0][0], 1e-4, "KFURL physical parity (no double-scaling)")
        assertEquals(0.1000, h5120Snap.kfurl!!.zAxis[0][0], 1e-3)

        assertNotNull(stockSnap.kfprg); assertNotNull(h5120Snap.kfprg)
        assertEquals(stockSnap.kfprg!!.zAxis[0][0], h5120Snap.kfprg!!.zAxis[0][0], 0.1, "KFPRG physical parity")

        assertNotNull(stockSnap.kfldimx); assertNotNull(h5120Snap.kfldimx)
        assertEquals(250.0, stockSnap.kfldimx!!.xAxis.first(), 0.5)
        assertEquals(1000.0, stockSnap.kfldimx!!.xAxis.last(), 0.5)
        assertEquals(250.0, h5120Snap.kfldimx!!.xAxis.first(), 0.5, "5120 KFLDIMX x-axis must read 250 mbar (no double-scaling)")
        assertEquals(1000.0, h5120Snap.kfldimx!!.xAxis.last(), 0.5, "5120 KFLDIMX x-axis must read 1000 mbar (no double-scaling)")

        assertNotNull(stockSnap.ldrq0dy); assertNotNull(h5120Snap.ldrq0dy)
        assertEquals(stockSnap.ldrq0dy!!.zAxis[0][0], h5120Snap.ldrq0dy!!.zAxis[0][0], 0.05, "LDRQ0DY physical parity")
        assertNotNull(stockSnap.ldrq1dy); assertNotNull(h5120Snap.ldrq1dy)
        assertEquals(stockSnap.ldrq1dy!!.zAxis[0][0], h5120Snap.ldrq1dy!!.zAxis[0][0], 0.05, "LDRQ1DY physical parity")
        assertNotNull(stockSnap.ldrq1st); assertNotNull(h5120Snap.ldrq1st)
        assertEquals(stockSnap.ldrq1st!!.zAxis[0][0], h5120Snap.ldrq1st!!.zAxis[0][0], 0.05, "LDRQ1ST physical parity")
        assertNotNull(stockSnap.ldrq0s); assertNotNull(h5120Snap.ldrq0s)
        assertEquals(stockSnap.ldrq0s!!, h5120Snap.ldrq0s!!, 0.05, "LDRQ0S physical parity")
        assertNotNull(stockSnap.kfldrq2); assertNotNull(h5120Snap.kfldrq2)
        assertEquals(stockSnap.kfldrq2!!.xAxis.last(), h5120Snap.kfldrq2!!.xAxis.last(), 1.0, "KFLDRQ2 x-axis physical parity")
        assertEquals(stockSnap.kfldrq2!!.zAxis.size, h5120Snap.kfldrq2!!.zAxis.size)
        for (r in stockSnap.kfldrq2!!.zAxis.indices) {
            for (c in stockSnap.kfldrq2!!.zAxis[r].indices) {
                assertEquals(stockSnap.kfldrq2!!.zAxis[r][c], h5120Snap.kfldrq2!!.zAxis[r][c], 0.1, "KFLDRQ2[$r][$c] physical parity")
            }
        }
        assertTrue(abs(stockSnap.krkte!! - h5120Snap.krkte!!) < 1e-6, "KRKTE parity")
    }

    @Test
    fun `canonical MED9 stock pair parses cleanly and resolves all MED9 profile map slots`() {
        assertTrue(MED9_BIN.isFile, "Missing canonical MED9 BIN")
        assertTrue(MED9_XDF.isFile, "Missing canonical MED9 XDF")

        val defs = parseXdf(MED9_XDF)
        assertEquals(81, defs.size, "Expected 81 tables in canonical MED9 1K0907115S.xdf")
        val maps = parseBin(MED9_BIN, defs)
        val byName = maps.associateBy { it.first.tableName }

        val profile = EcuCalibrationSnapshot.defaultProfileFor(EcuPlatform.MED9)
        assertNotNull(profile, "Bundled MED9 profile must load")
        for ((slot, ref) in profile.mapDefinitions) {
            assertNotNull(byName[ref.tableName], "Canonical MED9 XDF must resolve profile slot $slot (${ref.tableName})")
        }

        // Verify Bosch MED9 DAMOS axis addresses on KFZW_0_A..2_A / KFZW2_0_A..2_A (SNM16ZUUW @ 0x1CA924, SRL12ZUUW @ 0x1CA982)
        // and KFZWOP / KFZWOP2 (SNM16OPUW @ 0x1CA902, SRL11OPUW @ 0x1CDACA) — no truncated 18-pt SNM18ZWMUW @ 0x1C93E8!
        for (zwTitle in listOf(
            "Ignition Timing KFZW_0_A", "Ignition Timing KFZW_1_A", "Ignition Timing KFZW_2_A",
            "Ignition Timing KFZW2_0_A", "Ignition Timing KFZW2_1_A", "Ignition Timing KFZW2_2_A",
        )) {
            val (def, map) = assertNotNull(byName[zwTitle], "Missing $zwTitle")
            assertEquals(0x1CA982, def.xAxis?.address, "$zwTitle X-axis must point to 12-pt SRL12ZUUW @ 0x1CA982")
            assertEquals(0x1CA924, def.yAxis?.address, "$zwTitle Y-axis must point to 16-pt SNM16ZUUW @ 0x1CA924")
            assertEquals(12, map.xAxis.size)
            assertEquals(16, map.yAxis.size)
            assertEquals(6500.0, map.yAxis.last(), 1.0, "$zwTitle top RPM must reach 6500 RPM")
            assertEquals(170.0, map.xAxis.last(), 0.5, "$zwTitle top load must reach 170%")
        }
        for (opTitle in listOf("Optimal Ignition Angle (KFZWOP)", "Optimal Ignition Angle Variant 2 (KFZWOP2)")) {
            val (def, map) = assertNotNull(byName[opTitle], "Missing $opTitle")
            assertEquals(0x1CDACA, def.xAxis?.address, "$opTitle X-axis must point to 11-pt SRL11OPUW @ 0x1CDACA")
            assertEquals(0x1CA902, def.yAxis?.address, "$opTitle Y-axis must point to 16-pt SNM16OPUW @ 0x1CA902")
            assertEquals(11, map.xAxis.size)
            assertEquals(16, map.yAxis.size)
            assertEquals(6520.0, map.yAxis.last(), 1.0, "$opTitle top RPM must reach 6520 RPM")
            assertEquals(150.0, map.xAxis.last(), 0.5, "$opTitle top load must reach 150%")
        }

        // Verify KFLDIMX points to Bosch DAMOS 0x1CF544 (not colliding with KFMIRL @ 0x1CCF80)
        val (irlDef, _) = assertNotNull(byName["Specified Load (KFMIRL)"])
        val (imxDef, imxMap) = assertNotNull(byName["Boost I-Regulator Limit (KFLDIMX)"])
        assertEquals(0x1CCF80, irlDef.zAxis.address)
        assertEquals(0x1CF544, imxDef.zAxis.address, "MED9 KFLDIMX Z-axis must point to DAMOS 0x1CF544, never KFMIRL 0x1CCF80")
        assertEquals(8, imxMap.zAxis.size)
        assertEquals(16, imxMap.zAxis[0].size)
        assertTrue(imxMap.zAxis.all { row -> row.all { it in 0.0..100.0 } }, "Stock MED9 KFLDIMX duty values must lie in 0..100%")
    }

    /**
     * The example a tuner is pointed to (technical/med9/med9-tuning-workflow.md) is the same ECU's definition. When the
     * canonical file's addresses were corrected against the DAMOS, the example kept KFLDIMX on KFMIRL's bytes: writing
     * the boost limit there overwrote the load request.
     */
    @Test
    fun `the MED9 example definition is the canonical one`() {
        val canonical = File("binaries/med9/1K0907115S.xdf"); val example = File("example/med9/1K090711S.xdf")
        val differing = canonical.readLines().zip(example.readLines()).withIndex().filter { (_, lines) -> lines.first != lines.second }
        assertEquals(emptyList(), differing.map { (i, lines) -> "line ${i + 1}: ${lines.second.trim()}, canonical ${lines.first.trim()}" })
        assertTrue(canonical.readBytes().contentEquals(example.readBytes()), "$example must be $canonical, byte for byte")
    }
}
