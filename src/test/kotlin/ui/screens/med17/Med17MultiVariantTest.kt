package ui.screens.med17

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import data.project.MapAssignment
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import data.writer.SharedAxisWriteRefusedException
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.kfzw.Kfzw
import domain.model.krkte.KrkteCalculator
import domain.port.CalibrationMapSlot
import java.io.File
import java.io.FileInputStream
import kotlin.test.*
import support.RequiresPrivateTestData
import support.TestCarFixture

/**
 * Multi-variant end-to-end write tests for all MED17 XDF/BIN pairs.
 *
 * For each XDF/BIN pair:
 * 1. Parse XDF + BIN
 * 2. Resolve the MED17 profile via [ProfileCatalog] + [MapSlotResolver]
 * 3. Verify all map slots resolve
 * 4. For each writable map: compute output → write → binary diff
 *
 * Binary diff asserts that ONLY the expected address range was modified.
 */
@RequiresPrivateTestData
class Med17MultiVariantTest {

    data class Variant(
        val name: String,
        val xdfPath: String,
        val binPath: String
    )

    private data class LoadedVariant(
        val defs: List<TableDefinition>,
        val allMaps: List<Pair<TableDefinition, Map3d>>,
        val resolvedMaps: Map<String, MapAssignment>,
    ) {
        fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
            MapSlotResolver.resolve(resolvedMaps[slot.storageKey], allMaps)
    }

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))

        /** XDFs without the profile's "Ignition GDI ... (MAIN) Gasoline 0" table. */
        private val NO_GDI_MAIN = setOf("404H", "404L")

        val VARIANTS = listOf(
            Variant("404A", "example/med17/404A/404A_normal.xdf", "example/med17/404A/MED17_1_62_STOCK.bin"),
            Variant("404E", "example/med17/404E/404E_normal.xdf", "example/med17/404E/MED17_1_62_STOCK.bin"),
            Variant("404G", "example/med17/404G/404G_normal.xdf", "example/med17/404G/MED17_1_62_STOCK.bin"),
            Variant("404H", "example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin"),
            Variant("404J", "example/med17/404J/404J_normal.xdf", "example/med17/404J/MED17_1_62_STOCK.bin"),
            Variant("404L", "example/med17/404L/404L_normal.xdf", "example/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin")
        )

        private fun loadProfile(): ConfigurationProfile =
            TestCarFixture.loadProfileResource("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
    }

    private lateinit var tempBinFile: File
    private lateinit var stockBinCopy: File

    @AfterTest
    fun tearDown() {
        if (::tempBinFile.isInitialized && tempBinFile.exists()) tempBinFile.delete()
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
    }

    /**
     * Load XDF + BIN, resolve MED17 profile map slots, and
     * create temp BIN for writing and stock copy for diffing.
     */
    private fun loadVariant(variant: Variant): LoadedVariant {
        val xdfFile = File(PROJECT_ROOT, variant.xdfPath)
        val binFile = File(PROJECT_ROOT, variant.binPath)
        assertTrue(xdfFile.exists(), "${variant.name}: XDF not found: ${xdfFile.absolutePath}")
        assertTrue(binFile.exists(), "${variant.name}: BIN not found: ${binFile.absolutePath}")

        val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
        assertTrue(defs.isNotEmpty(), "${variant.name}: XDF produced no table definitions")

        val allMaps = FileInputStream(binFile).use { BinParser.parseToList(it, defs) }

        tempBinFile = File.createTempFile("med17_mv_", ".bin")
        binFile.copyTo(tempBinFile, overwrite = true)

        stockBinCopy = File.createTempFile("med17_stock_", ".bin")
        binFile.copyTo(stockBinCopy, overwrite = true)

        val resolved = ProfileCatalog.resolveProfileMaps(loadProfile(), defs)
        return LoadedVariant(defs, allMaps, resolved.resolvedMaps)
    }

    // ── Profile Resolution Tests ─────────────────────────────────────

    @Test fun `404A - profile resolves all preferences`() = verifyProfileResolution(VARIANTS[0])
    @Test fun `404E - profile resolves all preferences`() = verifyProfileResolution(VARIANTS[1])
    @Test fun `404G - profile resolves all preferences`() = verifyProfileResolution(VARIANTS[2])
    @Test fun `404H - profile resolves all preferences`() = verifyProfileResolution(VARIANTS[3])
    @Test fun `404J - profile resolves all preferences`() = verifyProfileResolution(VARIANTS[4])
    @Test fun `404L - profile resolves all preferences`() = verifyProfileResolution(VARIANTS[5])

    private fun verifyProfileResolution(variant: Variant) {
        val loaded = loadVariant(variant)

        val kfmiop = loaded.findMap(CalibrationMapSlot.KFMIOP)
        val kfmirl = loaded.findMap(CalibrationMapSlot.KFMIRL)
        val kfzwop = loaded.findMap(CalibrationMapSlot.KFZWOP)
        val kfzw = loaded.findMap(CalibrationMapSlot.KFZW)
        val krktePfi = loaded.findMap(CalibrationMapSlot.KRKTE_PFI)
        val kfldrl = loaded.findMap(CalibrationMapSlot.KFLDRL)
        val kfldimx = loaded.findMap(CalibrationMapSlot.KFLDIMX)

        assertNotNull(kfmiop, "${variant.name}: KFMIOP should resolve")
        assertNotNull(kfmirl, "${variant.name}: KFMIRL should resolve")
        assertNotNull(kfzwop, "${variant.name}: KFZWOP should resolve")
        // Changed by the fix for the name-prefix match: this used to expect KFZW on 404H and 404L too, where it
        // was another table than the profile's "(MAIN)" one, which their XDFs do not have.
        if (variant.name in NO_GDI_MAIN) assertNull(kfzw, "${variant.name}: KFZW has no table to resolve to")
        else assertNotNull(kfzw, "${variant.name}: KFZW should resolve")
        assertNotNull(krktePfi, "${variant.name}: KRKTE PFI should resolve")
        assertNotNull(kfldrl, "${variant.name}: KFLDRL should resolve")
        assertNotNull(kfldimx, "${variant.name}: KFLDIMX should resolve")

        // Bug 1 regression: KFMIOP must not be scalar across ANY variant
        assertFalse(
            kfmiop.second.xAxis.isEmpty() && kfmiop.second.yAxis.isEmpty(),
            "${variant.name}: KFMIOP must not be scalar (false DS1 detection)"
        )
        assertTrue(kfmiop.second.xAxis.size >= 10,
            "${variant.name}: KFMIOP needs >=10 load columns, got ${kfmiop.second.xAxis.size}")
        assertTrue(kfmiop.second.yAxis.size >= 10,
            "${variant.name}: KFMIOP needs >=10 RPM rows, got ${kfmiop.second.yAxis.size}")

        // Verify all 2D maps have axes
        assertTrue(kfmirl.second.xAxis.size > 1, "${variant.name}: KFMIRL should be 2D (x)")
        assertTrue(kfmirl.second.yAxis.size > 1, "${variant.name}: KFMIRL should be 2D (y)")
        assertTrue(kfzwop.second.xAxis.size > 1, "${variant.name}: KFZWOP should be 2D (x)")
        assertTrue(kfzwop.second.yAxis.size > 1, "${variant.name}: KFZWOP should be 2D (y)")
        assertTrue(kfldrl.second.xAxis.size > 1, "${variant.name}: KFLDRL should be 2D (x)")
        assertTrue(kfldrl.second.yAxis.size > 1, "${variant.name}: KFLDRL should be 2D (y)")
        assertTrue(kfldimx.second.xAxis.size > 1, "${variant.name}: KFLDIMX should be 2D (x)")
        assertTrue(kfldimx.second.yAxis.size > 1, "${variant.name}: KFLDIMX should be 2D (y)")
    }

    // ── KRKTE PFI Write + Diff ───────────────────────────────────────

    @Test fun `404A - KRKTE PFI write only modifies expected bytes`() = verifyKrktePfiWrite(VARIANTS[0])
    @Test fun `404E - KRKTE PFI write only modifies expected bytes`() = verifyKrktePfiWrite(VARIANTS[1])
    @Test fun `404G - KRKTE PFI write only modifies expected bytes`() = verifyKrktePfiWrite(VARIANTS[2])
    @Test fun `404H - KRKTE PFI write only modifies expected bytes`() = verifyKrktePfiWrite(VARIANTS[3])
    @Test fun `404J - KRKTE PFI write only modifies expected bytes`() = verifyKrktePfiWrite(VARIANTS[4])
    @Test fun `404L - KRKTE PFI write only modifies expected bytes`() = verifyKrktePfiWrite(VARIANTS[5])

    private fun verifyKrktePfiWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val pair = loaded.findMap(CalibrationMapSlot.KRKTE_PFI) ?: fail("${variant.name}: KRKTE PFI not resolved")
        val tableDef = pair.first

        // Compute KRKTE from profile parameters
        val krkte = KrkteCalculator.calculateKrkte(1.2929, 0.496, 220.0, 0.75, 14.7)
        val outputMap = Map3d(
            pair.second.xAxis.copyOf(),
            pair.second.yAxis.copyOf(),
            pair.second.zAxis.map { row -> row.map { krkte }.toTypedArray() }.toTypedArray()
        )

        BinWriter.write(tempBinFile, tableDef, outputMap, knownDefinitions = loaded.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, tableDef)
    }

    // ── KFMIOP Write + Diff ──────────────────────────────────────────

    @Test fun `404A - KFMIOP write only modifies expected bytes`() = verifyKfmiopWrite(VARIANTS[0])
    @Test fun `404E - KFMIOP write only modifies expected bytes`() = verifyKfmiopWrite(VARIANTS[1])
    @Test fun `404G - KFMIOP write only modifies expected bytes`() = verifyKfmiopWrite(VARIANTS[2])
    @Test fun `404H - KFMIOP write only modifies expected bytes`() = verifyKfmiopWrite(VARIANTS[3])
    @Test fun `404J - KFMIOP write only modifies expected bytes`() = verifyKfmiopWrite(VARIANTS[4])
    @Test fun `404L - KFMIOP write only modifies expected bytes`() = verifyKfmiopWrite(VARIANTS[5])

    private fun verifyKfmiopWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val pair = loaded.findMap(CalibrationMapSlot.KFMIOP) ?: fail("${variant.name}: KFMIOP not resolved")
        val tableDef = pair.first
        val inputMap = pair.second

        // Profile sets maxMapPressure=3500, maxBoostPressure=2800
        // Loads from the FR relation rl = (p * 1.016 - 70 * 1030 / 1013) * 0.106 * ftbr(tans 0, tmot 96 = 0.914386),
        // derived by hand (me7-raw.txt l.54322, l.130334-130343; vpsspls 1, #299), not computed by Rlsol.
        val maxMapLoad = 337.767   // 3500 mbar: (3500 * 1.016 - 70 * 1030 / 1013) * 0.096925
        val maxBoostLoad = 268.834 // 2800 mbar
        val result = Kfmiop.calculateKfmiop(inputMap, maxMapLoad, maxBoostLoad)
        assertNotNull(result, "${variant.name}: KFMIOP calculator returned null")

        BinWriter.write(tempBinFile, tableDef, result.outputKfmiop, knownDefinitions = loaded.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, tableDef)
    }

    // ── KFMIRL Write + Diff ──────────────────────────────────────────

    @Test fun `404A - KFMIRL write only modifies expected bytes`() = verifyKfmirlWrite(VARIANTS[0])
    @Test fun `404E - KFMIRL write only modifies expected bytes`() = verifyKfmirlWrite(VARIANTS[1])
    @Test fun `404G - KFMIRL write only modifies expected bytes`() = verifyKfmirlWrite(VARIANTS[2])
    @Test fun `404H - KFMIRL write only modifies expected bytes`() = verifyKfmirlWrite(VARIANTS[3])
    @Test fun `404J - KFMIRL write only modifies expected bytes`() = verifyKfmirlWrite(VARIANTS[4])
    @Test fun `404L - KFMIRL write only modifies expected bytes`() = verifyKfmirlWrite(VARIANTS[5])

    private fun verifyKfmirlWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val kfmiopPair = loaded.findMap(CalibrationMapSlot.KFMIOP) ?: fail("${variant.name}: KFMIOP not resolved")
        val kfmirlPair = loaded.findMap(CalibrationMapSlot.KFMIRL) ?: fail("${variant.name}: KFMIRL not resolved")
        val tableDef = kfmirlPair.first

        // Bug: KFMIRL used the cubic, index-paired Inverse plus a manual col-0 copy;
        // the screen now uses the ECU-style KfmirlInverse (col 0 preserved inside).
        val inverse = KfmirlInverse.calculate(kfmiopPair.second, kfmirlPair.second)

        BinWriter.write(tempBinFile, tableDef, inverse, knownDefinitions = loaded.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, tableDef)
    }

    // ── KFZWOP Write + Diff ──────────────────────────────────────────

    @Test fun `404A - KFZWOP write only modifies expected bytes`() = verifyKfzwopWrite(VARIANTS[0])
    @Test fun `404E - KFZWOP write only modifies expected bytes`() = verifyKfzwopWrite(VARIANTS[1])
    @Test fun `404G - KFZWOP write only modifies expected bytes`() = verifyKfzwopWrite(VARIANTS[2])
    @Test fun `404H - KFZWOP write only modifies expected bytes`() = verifyKfzwopWrite(VARIANTS[3])
    @Test fun `404J - KFZWOP write only modifies expected bytes`() = verifyKfzwopWrite(VARIANTS[4])
    @Test fun `404L - KFZWOP write only modifies expected bytes`() = verifyKfzwopWrite(VARIANTS[5])

    private fun verifyKfzwopWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val pair = loaded.findMap(CalibrationMapSlot.KFZWOP) ?: fail("${variant.name}: KFZWOP not resolved")
        val tableDef = pair.first
        val input = pair.second

        // Rescale to a target max load of 300% (turbo)
        val rescaledXAxis = RescaleAxis.rescaleAxis(input.xAxis, 300.0)
        val newZAxis = Kfzw.generateKfzw(input.xAxis, input.zAxis, rescaledXAxis)
        val output = Map3d(rescaledXAxis, input.yAxis, newZAxis)

        // Shared-axis resample fix (ME7 KFZWOP/KFZWOP2): the confirmed batch now
        // resamples the siblings' z onto the new breakpoints, so their regions may
        // change too.
        val written = writeWithSharedAxisBatch(loaded, tableDef, output)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, written)
    }

    /**
     * Bug #15: KFZWOP/KFZW sit on load axes shared by many other maps, so a
     * single-table write that changes the axis is now refused; the supported
     * path writes the full sibling batch. Changed for the shared-axis resample
     * fix: siblings are resampled onto the new breakpoints, so the tables the
     * batch wrote are returned for the on-disk diff.
     */
    private fun writeWithSharedAxisBatch(
        loaded: LoadedVariant,
        tableDef: TableDefinition,
        output: Map3d
    ): List<TableDefinition> =
        try {
            BinWriter.write(tempBinFile, tableDef, output, knownDefinitions = loaded.defs)
            listOf(tableDef)
        } catch (e: SharedAxisWriteRefusedException) {
            assertTrue(e.missing.isNotEmpty(), "refusal must name the missing sibling tables")
            // Resolve each missing map by definition: same-title maps (e.g. the two
            // 'Ignition closed charge flap/exh cam control' maps) are separate maps.
            val siblings = e.missing.mapNotNull { def ->
                loaded.allMaps.find { it.first == def }
            }
            assertEquals(e.missing.size, siblings.size, "every missing sibling must be parsed")
            val batch = SharedAxisBatch.build(tableDef to output, siblings)
            BinWriter.writeBatch(tempBinFile, batch, knownDefinitions = loaded.defs)
            batch.map { it.first }
        }

    // ── KFZW Write + Diff ────────────────────────────────────────────

    @Test fun `404A - KFZW write only modifies expected bytes`() = verifyKfzwWrite(VARIANTS[0])
    @Test fun `404E - KFZW write only modifies expected bytes`() = verifyKfzwWrite(VARIANTS[1])
    @Test fun `404G - KFZW write only modifies expected bytes`() = verifyKfzwWrite(VARIANTS[2])
    @Test fun `404H - KFZW write only modifies expected bytes`() = verifyKfzwWrite(VARIANTS[3])
    @Test fun `404J - KFZW write only modifies expected bytes`() = verifyKfzwWrite(VARIANTS[4])
    @Test fun `404L - KFZW write only modifies expected bytes`() = verifyKfzwWrite(VARIANTS[5])

    private fun verifyKfzwWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val pair = loaded.findMap(CalibrationMapSlot.KFZW)
        if (variant.name in NO_GDI_MAIN) {
            // These XDFs name their MAIN map "GDI+-PFI", which the profile does not name: the user picks it, and
            // ConfigurationW6ReplayTest writes it. Changed by the fix for the name-prefix match, which used to
            // leave another table here for this test to write.
            assertNull(pair, "${variant.name}: KFZW has no table to resolve to")
            return
        }
        assertNotNull(pair, "${variant.name}: KFZW should resolve")
        val tableDef = pair.first
        val input = pair.second

        val rescaledXAxis = RescaleAxis.rescaleAxis(input.xAxis, 300.0)
        val newZAxis = Kfzw.generateKfzw(input.xAxis, input.zAxis, rescaledXAxis)
        val output = Map3d(rescaledXAxis, input.yAxis, newZAxis)

        // Bug #15: shared-axis change requires the sibling batch (see
        // writeWithSharedAxisBatch); the resampled siblings' regions may change.
        val written = writeWithSharedAxisBatch(loaded, tableDef, output)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, written)
    }

    // ── KFLDRL Write + Diff ──────────────────────────────────────────

    @Test fun `404A - KFLDRL write only modifies expected bytes`() = verifyKfldrlWrite(VARIANTS[0])
    @Test fun `404E - KFLDRL write only modifies expected bytes`() = verifyKfldrlWrite(VARIANTS[1])
    @Test fun `404G - KFLDRL write only modifies expected bytes`() = verifyKfldrlWrite(VARIANTS[2])
    @Test fun `404H - KFLDRL write only modifies expected bytes`() = verifyKfldrlWrite(VARIANTS[3])
    @Test fun `404J - KFLDRL write only modifies expected bytes`() = verifyKfldrlWrite(VARIANTS[4])
    @Test fun `404L - KFLDRL write only modifies expected bytes`() = verifyKfldrlWrite(VARIANTS[5])

    private fun verifyKfldrlWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val pair = loaded.findMap(CalibrationMapSlot.KFLDRL) ?: fail("${variant.name}: KFLDRL not resolved")
        val tableDef = pair.first
        // Write the identity (existing map data back) to verify address range
        BinWriter.write(tempBinFile, tableDef, pair.second, knownDefinitions = loaded.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, tableDef, requireChanges = false)
    }

    // ── KFLDIMX Write + Diff ─────────────────────────────────────────

    @Test fun `404A - KFLDIMX write only modifies expected bytes`() = verifyKfldimxWrite(VARIANTS[0])
    @Test fun `404E - KFLDIMX write only modifies expected bytes`() = verifyKfldimxWrite(VARIANTS[1])
    @Test fun `404G - KFLDIMX write only modifies expected bytes`() = verifyKfldimxWrite(VARIANTS[2])
    @Test fun `404H - KFLDIMX write only modifies expected bytes`() = verifyKfldimxWrite(VARIANTS[3])
    @Test fun `404J - KFLDIMX write only modifies expected bytes`() = verifyKfldimxWrite(VARIANTS[4])
    @Test fun `404L - KFLDIMX write only modifies expected bytes`() = verifyKfldimxWrite(VARIANTS[5])

    private fun verifyKfldimxWrite(variant: Variant) {
        val loaded = loadVariant(variant)
        val pair = loaded.findMap(CalibrationMapSlot.KFLDIMX) ?: fail("${variant.name}: KFLDIMX not resolved")
        val tableDef = pair.first
        BinWriter.write(tempBinFile, tableDef, pair.second, knownDefinitions = loaded.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinCopy, tempBinFile, tableDef, requireChanges = false)
    }
}
