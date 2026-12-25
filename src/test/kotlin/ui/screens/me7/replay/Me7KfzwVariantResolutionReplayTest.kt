package ui.screens.me7.replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.onNodeWithTag
import data.parser.xdf.XdfParser
import domain.port.CalibrationMapSlot
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import replay.ReplayFixtures
import ui.screens.torquetiming.TorqueTimingScreen
import replay.ReplayTestBase
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.STOCK_XDF
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.XDF_16BIT
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.STOCK_BIN
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.BIN_16BIT
import support.runReplayUiTest

/**
 * Reproduction (bug: the MBox profile's KFZW reference named "KFZW (16-bit load)",
 * a title that exists only in the 2017 XDF; against the 2019 XDF the prefix fallback
 * always picked the 8-bit KFZW, and the 16-bit variant was not even parsed into the
 * map list because mergeDefinitions deduped by name): with the real wiring running,
 * the profile must resolve the KFZW variant that is actually live in the loaded BIN.
 *
 * Expected axis values are hand-decoded from the BIN bytes:
 *  - 16Bit BIN @0x10032: u16 LE 0x01A0..0x1FDF → ×0.023438 = 9.750208..191.230642 %
 *  - stock BIN @0x10032: 12×0xFFFF (unused flash — not a usable axis)
 *
 * Changed for #132 (InlineLayout, AXIS_FROM_ALTERNATE): on the stock BIN the parse gives
 * the 16-bit entry the 8-bit load axis @0x100FF (count byte 0x0C at 0x100FE; 0x10032 has
 * no count word), so the stock-BIN cases assert the storage the KFZW slot reads (the
 * 8-bit KFZW's z storage and load axis) and the axis the screen shows, not which of the
 * two same-titled entries carries it.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7KfzwVariantResolutionReplayTest : ReplayTestBase() {

    private val workspace = Me7ReplayWorkspace()

    private companion object {
        /**
         * KFZW load axis as the KFZW screen's input table shows it ("#.##"), decoded by
         * hand from the BIN bytes (see the class comment for the raw values).
         *  - 8-bit axis @0x100FF (same bytes in both BINs): 0D 18 24 34 43 53 63 82 A1 C1 E0 FF × 0.75
         *  - 16-bit axis @0x10032 in the (16Bit KFZW) BIN: u16 LE 416, 768, 1152, 1664, 2144,
         *    2656, 3167, 4159, 5151, 6175, 7168, 8159 × 0.023438
         *  The stock BIN's 0x10032 is 12 × 0xFFFF → 65535 × 0.023438 = 1536.009 → "1536.01"
         *  in every header.
         */
        val AXIS_8BIT = listOf("9.75", "18", "27", "39", "50.25", "62.25", "74.25", "97.5", "120.75", "144.75", "168", "191.25")
        val AXIS_16BIT = listOf("9.75", "18", "27", "39", "50.25", "62.25", "74.23", "97.48", "120.73", "144.73", "168", "191.23")
    }

    private val scratchDirs = mutableListOf<File>()

    @AfterTest
    fun closeWorkspace() {
        workspace.close()
        scratchDirs.forEach { it.deleteRecursively() }
        scratchDirs.clear()
    }

    /** A private working copy of a fixture (originals are never written). */
    private fun privateCopy(relative: String): File {
        val source = ReplayFixtures.file(relative).also(ReplayFixtures::require)
        val dir = Files.createTempDirectory("mxt-kfzw-variant").toFile().also { scratchDirs += it }
        return File(dir, source.name).also { source.copyTo(it) }
    }

    /** Opens the KFZW pill and checks the load axis its calculated table shows. */
    private fun assertKfzwScreenShowsLoadAxis(expected: List<String>, what: String) = runReplayUiTest {
        setContent { workspace.fixture.ProvideKoin { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) } }
        waitForIdle()
        val shown: List<String?> = expected.indices.map { c ->
            onNodeWithTag("kfzw-calculated-x-$c").onChild().fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.Text)
                ?.joinToString("") { it.text }
        }
        assertEquals(expected, shown, "KFZW screen load axis ($what)")
        onNodeWithTag("kfzw-calculated-x-${expected.lastIndex}").onChild().assertTextEquals(expected.last())
    }

    /** The KFZW slot reads the 2019 XDF's 8-bit KFZW storage: its z and its load axis @0x100FF. */
    private fun assertKfzwReadsEightBitStorage(what: String) {
        val selected = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.KFZW), "KFZW selection ($what)")
        val eightBit = workspace.fixture.defs
            .first { it.tableName == "KFZW" && it.tableDescription == "Ignition angle map" }
        assertEquals("KFZW", selected.first.tableName, what)
        assertEquals(eightBit.zAxis.address, selected.first.zAxis.address, "KFZW z storage ($what)")
        assertEquals(0x100FF, selected.first.xAxis?.address, "KFZW x-axis address ($what)")
    }

    private fun assertKfzwSelection(description: String, xAddress: Int, what: String) {
        val selected = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.KFZW), "KFZW selection ($what)")
        assertEquals("KFZW", selected.first.tableName, what)
        assertEquals(description, selected.first.tableDescription, "KFZW selected ($what)")
        assertEquals(xAddress, selected.first.xAxis?.address, "KFZW x-axis address ($what)")
    }

    /**
     * The user picks the 2019 XDF and [binRelative] and applies the MBox profile before
     * StoreCalibrationRepository's parse of them has landed (Quick Setup is gated on a BIN *file*
     * being selected, not parsed; "Load Profile..." is not gated at all). The workspace starts on
     * the 2017 XDF (no 2019 KFZW variant), clears its files, loads the 2019 XDF alone so its
     * definitions parse without triggering a BIN parse, then holds the parse lock across BIN
     * selection and profile application so the order is deterministic and exactly one parse lands
     * afterwards.
     */
    private fun applyMBoxBeforeParseOf(binRelative: String) {
        workspace.load(XDF_16BIT, BIN_16BIT)
        workspace.awaitMapList(what = "2017 XDF parse (no 2019 KFZW variant in the map list)") { maps ->
            maps.any { it.first.tableName == "KFZW (16-bit load)" } &&
                maps.none { it.first.tableDescription == "Ignition angle map, 16 bit load" }
        }
        val activeFixture = workspace.fixture
        activeFixture.controller.resetActiveWorkspace()
        activeFixture.awaitCalibrationState(timeoutMs = 60_000) {
            it.tables.isEmpty() && it.xdfDefinitions.isEmpty()
        }

        val xdf = privateCopy(STOCK_XDF)
        val bin = privateCopy(binRelative)
        val expectedNames = XdfParser.parseToList(FileInputStream(xdf)).second.map { it.tableName }

        activeFixture.controller.switchDefinitionFile(xdf = xdf)
        activeFixture.awaitCalibrationState(timeoutMs = 60_000) {
            it.xdfDefinitions.map { d -> d.tableName } == expectedNames
        }

        val parseLock = activeFixture.storeCalibration.parseMutex
        runBlocking { parseLock.lock() }
        try {
            activeFixture.controller.setWorkingBin(bin)
            assertTrue(
                activeFixture.tables.none { it.first.tableDescription == "Ignition angle map, 16 bit load" },
                "the BIN's parse must not have landed before the profile is applied"
            )
            workspace.applyMBoxProfile()
        } finally {
            parseLock.unlock()
        }
    }

    /**
     * Waits for the app's parse of THIS BIN, gated on a signal that does not depend
     * on the fix: the axis-view table "Axis: Load (KFZW, 16bit)" (z @0x10032, title
     * unique up to its two equation variants) shows this BIN's bytes — 0x01A0 → 9.75 %
     * on the 16Bit BIN, 0xFFFF → 1536.009 on the stock BIN. The KFZW variants are then
     * asserted, so the pre-fix code fails on an assertion, not a timeout.
     */
    private fun awaitParseOfLoadedBin(sixteenBitAxisPopulated: Boolean) {
        workspace.awaitMapList(what = "2019 XDF parse of the loaded BIN") { maps ->
            maps.any { (def, map) ->
                def.tableName == "Axis: Load (KFZW, 16bit)" &&
                    map.zAxis.firstOrNull()?.firstOrNull()?.let {
                        if (sixteenBitAxisPopulated) abs(it - 9.75) < 0.01 else it > 1500.0
                    } == true
            }
        }
    }

    /** Both 2019 KFZW variants must reach the app's map list (Refinement A of the bug). */
    private fun assertBothKfzwVariantsParsed() {
        val variants = workspace.fixture.tables.filter { it.first.tableName == "KFZW" }
        assertEquals(
            setOf("Ignition angle map", "Ignition angle map, 16 bit load"),
            variants.map { it.first.tableDescription }.toSet(),
            "KFZW variants in the app's map list: " +
                variants.map { "${it.first.tableDescription} @0x${it.first.xAxis?.address?.toString(16)}" }
        )
    }

    @Test
    fun `2019 XDF + 16Bit BIN - profile selects the 16-bit KFZW with the real axis`() {
        workspace.load(STOCK_XDF, BIN_16BIT)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = true)
        assertBothKfzwVariantsParsed()
        workspace.applyMBoxProfile()
        val selected = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.KFZW), "KFZW selection")
        assertEquals("KFZW", selected.first.tableName)
        assertEquals("Ignition angle map, 16 bit load", selected.first.tableDescription)
        assertEquals(0x10032, selected.first.xAxis?.address)
        val x = selected.second.xAxis
        assertEquals(12, x.size)
        assertTrue(abs(x.first() - 9.750208) < 1e-6, "first breakpoint ${x.first()}")
        assertTrue(abs(x.last() - 191.230642) < 1e-6, "last breakpoint ${x.last()}")
        assertTrue((1 until x.size).all { x[it] > x[it - 1] }, "16-bit axis strictly increasing")
    }

    @Test
    fun `2019 XDF + stock BIN - profile keeps the 8-bit KFZW (16-bit axis is unused flash)`() {
        workspace.load(STOCK_XDF, STOCK_BIN)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = false)
        assertBothKfzwVariantsParsed()
        val stockBytes = workspace.tempBin.readBytes()
        assertTrue(
            (0 until 24).all { stockBytes[0x10032 + it] == 0xFF.toByte() },
            "stock BIN's 16-bit axis is unused flash (12 x 0xFFFF)"
        )
        workspace.applyMBoxProfile()
        assertKfzwReadsEightBitStorage("stock BIN")
        val x = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.KFZW)).second.xAxis
        assertEquals(AXIS_8BIT.map(String::toDouble), x.toList(), "KFZW load axis (stock BIN)")
    }

    @Test
    fun `2017 XDF + 16Bit BIN - profile still resolves KFZW (16-bit load)`() {
        workspace.load(XDF_16BIT, BIN_16BIT)
        workspace.awaitMapList(what = "2017 XDF parse") { maps ->
            maps.any {
                it.first.tableName == "KFZW (16-bit load)" &&
                    it.second.xAxis.size == 12 &&
                    abs(it.second.xAxis.first() - 9.750208) < 1e-6
            }
        }
        workspace.applyMBoxProfile()
        val selected = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.KFZW), "KFZW selection")
        assertEquals("KFZW (16-bit load)", selected.first.tableName)
    }

    // ── Review finding profile-before-bin: the KFZW variant must follow the BIN that is
    //    actually parsed, whatever order the profile and the parse happen in. ──────────

    @Test
    fun `MBox applied before the stock BIN is parsed - KFZW screen shows the 8-bit KFZW`() {
        applyMBoxBeforeParseOf(STOCK_BIN)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = false)
        assertKfzwScreenShowsLoadAxis(AXIS_8BIT, "stock BIN parsed after the profile")
        assertKfzwReadsEightBitStorage("stock BIN parsed after the profile")
    }

    @Test
    fun `MBox applied before the 16Bit BIN is parsed - KFZW screen shows the 16-bit KFZW`() {
        applyMBoxBeforeParseOf(BIN_16BIT)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = true)
        assertKfzwScreenShowsLoadAxis(AXIS_16BIT, "16Bit BIN parsed after the profile")
        assertKfzwSelection("Ignition angle map, 16 bit load", 0x10032, "16Bit BIN parsed after the profile")
    }

    @Test
    fun `BIN switch from the 16Bit BIN to the stock BIN - KFZW screen follows to the 8-bit KFZW`() {
        workspace.load(STOCK_XDF, BIN_16BIT)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = true)
        workspace.applyMBoxProfile()
        assertKfzwSelection("Ignition angle map, 16 bit load", 0x10032, "16Bit BIN, before the switch")
        assertKfzwScreenShowsLoadAxis(AXIS_16BIT, "16Bit BIN, before the switch")

        // The user opens the stock BIN (Configuration screen → AppProjectController.setWorkingBin).
        workspace.fixture.controller.setWorkingBin(privateCopy(STOCK_BIN))
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = false)
        assertKfzwScreenShowsLoadAxis(AXIS_8BIT, "after switching to the stock BIN")
        assertKfzwReadsEightBitStorage("after switching to the stock BIN")
    }

    @Test
    fun `BIN switch from the stock BIN to the 16Bit BIN - KFZW screen follows to the 16-bit KFZW`() {
        workspace.load(STOCK_XDF, STOCK_BIN)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = false)
        workspace.applyMBoxProfile()
        assertKfzwReadsEightBitStorage("stock BIN, before the switch")
        assertKfzwScreenShowsLoadAxis(AXIS_8BIT, "stock BIN, before the switch")

        workspace.fixture.controller.setWorkingBin(privateCopy(BIN_16BIT))
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = true)
        assertKfzwScreenShowsLoadAxis(AXIS_16BIT, "after switching to the 16Bit BIN")
        assertKfzwSelection("Ignition angle map, 16 bit load", 0x10032, "after switching to the 16Bit BIN")
    }
}
