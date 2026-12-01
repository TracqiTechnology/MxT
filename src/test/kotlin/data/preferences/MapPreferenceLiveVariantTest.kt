package data.preferences

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import replay.ReplayFixtures
import support.GlobalTestStateSnapshot

/**
 * Review finding profile-before-bin: a selection that names one of the 2019 551M XDF's
 * two same-titled KFZW tables must show the one whose load axis is real in the parsed
 * BIN, and must not move anywhere else.
 *
 * Axis facts come from the BIN bytes: @0x100FF (8-bit KFZW) holds 0D..FF in both BINs;
 * @0x10032 (16-bit KFZW) holds 12 x 0xFFFF in the stock BIN and u16 LE 0x01A0..0x1FDF in
 * the (16Bit KFZW) BIN.
 */
class MapPreferenceLiveVariantTest {

    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val binStock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    private val bin16 = ReplayFixtures.file("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")

    private lateinit var state: GlobalTestStateSnapshot
    private val slot = MapPreference("live_variant_test_title", "live_variant_test_description", "live_variant_test_unit")

    @BeforeTest fun setUp() { state = GlobalTestStateSnapshot.capture() }
    @AfterTest fun tearDown() { slot.clear(); state.restore() }

    private fun parse(bin: java.io.File, extra: List<TableDefinition> = emptyList()): List<Pair<TableDefinition, Map3d>> {
        ReplayFixtures.require(xdf2019)
        ReplayFixtures.require(bin)
        val merged = BinParser.mergeDefinitions(XdfParser.parseToList(FileInputStream(xdf2019)).second, emptyList()) + extra
        return BinParser.parseToList(FileInputStream(bin), merged)
    }

    private fun List<Pair<TableDefinition, Map3d>>.kfzw(description: String) =
        first { it.first.tableName == "KFZW" && it.first.tableDescription == description }

    @Test
    fun `16-bit KFZW named on the stock BIN shows the 8-bit KFZW`() {
        val maps = parse(binStock)
        BinParser.setMapListForTesting(maps)
        slot.setSelectedMap(maps.kfzw("Ignition angle map, 16 bit load").first)
        val shown = assertNotNull(slot.getSelectedMap())
        assertEquals("Ignition angle map", shown.first.tableDescription)
        assertEquals(0x100FF, shown.first.xAxis?.address)
    }

    @Test
    fun `8-bit KFZW named on the 16Bit BIN stays the 8-bit KFZW (its axis is real there too)`() {
        val maps = parse(bin16)
        BinParser.setMapListForTesting(maps)
        slot.setSelectedMap(maps.kfzw("Ignition angle map").first)
        assertEquals(0x100FF, slot.getSelectedMap()?.first?.xAxis?.address)
    }

    @Test
    fun `a same-titled table with another unit is never shown instead`() {
        // A hypothetical third "KFZW" in ms over the 8-bit KFZW's storage: usable axes,
        // but another quantity — the slot keeps the table it names.
        val base = parse(binStock)
        val eightBit = base.kfzw("Ignition angle map").first
        val otherUnit = eightBit.copy(
            tableDescription = "Ignition angle map (ms)",
            zAxis = eightBit.zAxis.copy(unit = "ms")
        )
        val maps = parse(binStock, extra = listOf(otherUnit))
            .filterNot { it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map" }
        BinParser.setMapListForTesting(maps)
        val sixteen = maps.kfzw("Ignition angle map, 16 bit load")
        slot.setSelectedMap(sixteen.first)
        assertSame(sixteen.first, slot.getSelectedMap()?.first)
    }

    @Test
    fun `a named table with no live same-titled variant is shown as named`() {
        // 2019 XDF + stock BIN without the 8-bit KFZW: nothing to move to.
        val maps = parse(binStock).filterNot {
            it.first.tableName == "KFZW" && it.first.tableDescription == "Ignition angle map"
        }
        BinParser.setMapListForTesting(maps)
        val sixteen = maps.kfzw("Ignition angle map, 16 bit load")
        slot.setSelectedMap(sixteen.first)
        assertSame(sixteen.first, slot.getSelectedMap()?.first)
    }
}
