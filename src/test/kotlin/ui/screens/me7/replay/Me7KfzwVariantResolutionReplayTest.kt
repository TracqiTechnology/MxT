package ui.screens.me7.replay

import data.parser.bin.BinParser
import data.preferences.kfzw.KfzwPreferences
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag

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
 */
@Tag("replay")
class Me7KfzwVariantResolutionReplayTest : Me7ReplayTestBase() {

    /**
     * Waits for the app's parse of THIS BIN, gated on a signal that does not depend
     * on the fix: the axis-view table "Axis: Load (KFZW, 16bit)" (z @0x10032, title
     * unique up to its two equation variants) shows this BIN's bytes — 0x01A0 → 9.75 %
     * on the 16Bit BIN, 0xFFFF → 1535.99 on the stock BIN. The KFZW variants are then
     * asserted, so the pre-fix code fails on an assertion, not a timeout.
     */
    private fun awaitParseOfLoadedBin(sixteenBitAxisPopulated: Boolean) {
        awaitMapList(what = "2019 XDF parse of the loaded BIN") { maps ->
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
        val variants = BinParser.mapList.value.filter { it.first.tableName == "KFZW" }
        assertEquals(
            setOf("Ignition angle map", "Ignition angle map, 16 bit load"),
            variants.map { it.first.tableDescription }.toSet(),
            "KFZW variants in the app's map list: " +
                variants.map { "${it.first.tableDescription} @0x${it.first.xAxis?.address?.toString(16)}" }
        )
    }

    @Test
    fun `2019 XDF + 16Bit BIN - profile selects the 16-bit KFZW with the real axis`() {
        loadWorkspace(STOCK_XDF, BIN_16BIT)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = true)
        assertBothKfzwVariantsParsed()
        applyMBoxProfile()
        val selected = assertNotNull(KfzwPreferences.getSelectedMap(), "KFZW selection")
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
        loadWorkspace(STOCK_XDF, STOCK_BIN)
        awaitParseOfLoadedBin(sixteenBitAxisPopulated = false)
        assertBothKfzwVariantsParsed()
        val sixteen = BinParser.mapList.value.first {
            it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map, 16 bit load"
        }
        assertTrue(
            sixteen.second.xAxis.all { abs(it - 65535 * 0.023438) < 1e-6 },
            "stock BIN's 16-bit axis is unused flash (12 x 0xFFFF)"
        )
        applyMBoxProfile()
        val selected = assertNotNull(KfzwPreferences.getSelectedMap(), "KFZW selection")
        assertEquals("KFZW", selected.first.tableName)
        assertEquals("Ignition angle map", selected.first.tableDescription)
        assertEquals(0x100FF, selected.first.xAxis?.address)
    }

    @Test
    fun `2017 XDF + 16Bit BIN - profile still resolves KFZW (16-bit load)`() {
        loadWorkspace(XDF_16BIT, BIN_16BIT)
        awaitMapList(what = "2017 XDF parse") { maps ->
            maps.any {
                it.first.tableName == "KFZW (16-bit load)" &&
                    it.second.xAxis.size == 12 &&
                    abs(it.second.xAxis.first() - 9.750208) < 1e-6
            }
        }
        applyMBoxProfile()
        val selected = assertNotNull(KfzwPreferences.getSelectedMap(), "KFZW selection")
        assertEquals("KFZW (16-bit load)", selected.first.tableName)
    }
}
