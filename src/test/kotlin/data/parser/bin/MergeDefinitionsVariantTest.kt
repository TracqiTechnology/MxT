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
 * the parsed calibration tables and could never be selected. Same-source variants that differ in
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

    @Test
    fun `same-source variants at the same z address with different equations survive while duplicates and other addresses drop`() {
        val xdf2017 = ReplayFixtures.file("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        ReplayFixtures.require(xdf2017)
        val (_, defs2017) = XdfParser.parseToList(FileInputStream(xdf2017))
        val merged2017 = BinParser.mergeDefinitions(defs2017, emptyList())
        val ldrq0s = merged2017.filter { it.tableName == "LDRQ0S" }
        assertEquals(
            setOf("0.025000 * X", "0.050000 * X"),
            ldrq0s.map { it.zAxis.equation.trim() }.toSet(),
            "Both stock and 5120 LDRQ0S views at 0x1D978 must survive mergeDefinitions"
        )
        assertEquals(
            setOf("DSLGRAD", "KFLDRQ2", "LDRQ0DY", "LDRQ0S", "LDRQ1DY", "LDRQ1ST"),
            merged2017.groupBy { it.tableName.lowercase() }.filterValues { it.size > 1 }
                .filterValues { list ->
                    list.map { Triple(it.tableName.lowercase(), it.tableDescription.lowercase(), it.zAxis.unit.lowercase()) }.distinct().size == 1
                }.keys.map { it.uppercase() }.toSet(),
            "2017 XDF must gain exactly DSLGRAD, KFLDRQ2, LDRQ0DY, LDRQ0S, LDRQ1DY, LDRQ1ST"
        )

        ReplayFixtures.require(xdf2019)
        val (_, defs2019) = XdfParser.parseToList(FileInputStream(xdf2019))
        val merged2019 = BinParser.mergeDefinitions(defs2019, emptyList())
        assertEquals(
            setOf("PUMX"),
            merged2019.groupBy { it.tableName.lowercase() }.filterValues { it.size > 1 }
                .filterValues { list ->
                    list.map { Triple(it.tableName.lowercase(), it.tableDescription.lowercase(), it.zAxis.unit.lowercase()) }.distinct().size == 1
                }.keys.map { it.uppercase() }.toSet(),
            "2019 XDF must gain exactly PUMX"
        )

        // Same triple, DIFFERENT z address, different equation -> still dropped!
        fun axisAt(addr: Int, eq: String) = AxisDefinition(
            id = "z", type = 0, address = addr, indexCount = 1, sizeBits = 8,
            rowCount = 1, columnCount = 1, unit = "u", equation = eq, varId = "X", axisValues = emptyList()
        )
        val otherAddr = listOf(
            TableDefinition("Axis: Load (timing)", "desc", null, null, axisAt(0x100, "X")),
            TableDefinition("Axis: Load (timing)", "desc", null, null, axisAt(0x200, "2 * X"))
        )
        assertEquals(1, BinParser.mergeDefinitions(otherAddr, emptyList()).size)

        // True duplicate (same triple, same address, same equation) -> still dropped!
        val exactDup = listOf(
            TableDefinition("DUP", "desc", null, null, axisAt(0x100, "0.5 * X")),
            TableDefinition("DUP", "desc", null, null, axisAt(0x100, "0.5 * X"))
        )
        assertEquals(1, BinParser.mergeDefinitions(exactDup, emptyList()).size)

        // BinWriter: writing one view with both views in knownDefinitions succeeds;
        // writing both views with conflicting bytes in one batch is refused.
        val tempBin = java.io.File.createTempFile("mxt-merge-writer-", ".bin")
        try {
            val stockBin = ReplayFixtures.file("binaries/me7/8D0907551M-0002.bin")
            stockBin.copyTo(tempBin, overwrite = true)
            val view025 = ldrq0s.first { it.zAxis.equation.contains("0.025") }
            val view050 = ldrq0s.first { it.zAxis.equation.contains("0.050") }
            val scalar10 = domain.math.map.Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(10.0)))
            // Single view succeeds even when both views are in knownDefinitions.
            data.writer.BinWriter.checkBatch(tempBin, listOf(view050 to scalar10), merged2017)
            // Conflicting bytes for the same address in one batch are refused.
            kotlin.test.assertFailsWith<IllegalArgumentException> {
                data.writer.BinWriter.checkBatch(
                    tempBin,
                    listOf(view050 to scalar10, view025 to scalar10),
                    merged2017
                )
            }
            // Scale resolver picks 0.050 on stock and 0.025 on 5120.
            val parsed = tempBin.inputStream().use { BinParser.parseToList(it, merged2017) }
            assertEquals(
                "0.050000 * X",
                domain.model.me7.Me7ProtectionMaps.resolve(parsed, domain.model.me7.Me7ProtectionMaps.Me7MapSpec.LDRQ0S, hack5120 = false)?.first?.zAxis?.equation?.trim()
            )
            assertEquals(
                "0.025000 * X",
                domain.model.me7.Me7ProtectionMaps.resolve(parsed, domain.model.me7.Me7ProtectionMaps.Me7MapSpec.LDRQ0S, hack5120 = true)?.first?.zAxis?.equation?.trim()
            )
        } finally {
            tempBin.delete()
        }
    }
}
