package data.parser.bin

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import java.io.FileInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import replay.ReplayFixtures

/**
 * Bug: the 2019 551M XDF defines an 8-bit and a 16-bit "KFZW" under the same title.
 * mergeDefinitions deduped by table name only, so the 16-bit variant never reached
 * BinParser.mapList and could never be selected. Same-source variants that differ in
 * (description, z-unit) must survive the merge; cross-source shadowing by name stays.
 */
class MergeDefinitionsVariantTest {

    private val xdf2019 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun axis(name: String) = AxisDefinition(
        id = name, type = 0, address = 0, indexCount = 0, sizeBits = 8,
        rowCount = 1, columnCount = 1, unit = "u", equation = "X", varId = "X",
        axisValues = emptyList()
    )

    private fun def(name: String, description: String) =
        TableDefinition(name, description, null, null, axis(name))

    @Test
    fun `2019 XDF keeps both the 8-bit and the 16-bit KFZW variants`() {
        ReplayFixtures.require(xdf2019)
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdf2019))
        val merged = BinParser.mergeDefinitions(defs, emptyList())
        val kfzw = merged.filter { it.tableName == "KFZW" }
        assertEquals(
            setOf("Ignition angle map", "Ignition angle map, 16 bit load"),
            kfzw.map { it.tableDescription }.toSet(),
            "Expected exactly the 8-bit and 16-bit KFZW variants to survive the merge, got: " +
                kfzw.map { "${it.tableDescription} @0x${it.xAxis?.address?.toString(16)}" }
        )
        assertEquals(2, kfzw.size)
        // The two XDF copies of the 16-bit variant differ only by category — they
        // must collapse to one definition.
        assertEquals(1, kfzw.count { it.tableDescription == "Ignition angle map, 16 bit load" })
    }

    @Test
    fun `a lower-priority source is still shadowed by name even with a different description`() {
        val xdfDefs = listOf(def("KFZW", "Ignition angle map"))
        val a2lDefs = listOf(def("KFZW", "Some A2L description"), def("ONLY_A2L", "unique"))
        val merged = BinParser.mergeDefinitions(xdfDefs, emptyList(), emptyList(), a2lDefs)
        assertEquals(listOf("KFZW", "ONLY_A2L"), merged.map { it.tableName })
        assertEquals("Ignition angle map", merged.first { it.tableName == "KFZW" }.tableDescription)
    }
}
