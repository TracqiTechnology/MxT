package data.parser.xdf

import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15: shared-axis lookup used by the write-confirmation dialogs.
 * Expected values are hand-constructed definitions, not parsed output.
 */
class SharedAxisQueryTest {

    private fun axis(id: String, address: Int, count: Int) = AxisDefinition(
        id = id, type = 0, address = address, indexCount = count,
        sizeBits = 16, rowCount = 0, columnCount = 0, unit = "-",
        equation = "X*0.0234375", varId = "X", axisValues = emptyList(),
        majorStrideBits = 0, minorStrideBits = 0, lsbFirst = true,
        isFloat = false, isColumnMajor = false, decimalPl = 2,
        min = Double.NaN, max = Double.NaN, categories = emptyList()
    )

    private fun zAxis(address: Int, rows: Int, cols: Int) = AxisDefinition(
        id = "z", type = 0, address = address, indexCount = 0,
        sizeBits = 16, rowCount = rows, columnCount = cols, unit = "%",
        equation = "X*0.00152587890625", varId = "X", axisValues = emptyList(),
        majorStrideBits = 0, minorStrideBits = 0, lsbFirst = true,
        isFloat = false, isColumnMajor = false, decimalPl = 2,
        min = Double.NaN, max = Double.NaN, categories = emptyList()
    )

    private fun table(name: String, xAddr: Int, zAddr: Int) = TableDefinition(
        name, "", axis("x", xAddr, 3), axis("y", 0x9000 + zAddr, 2), zAxis(zAddr, 2, 3)
    )

    private val written = table("KFZW", 0x100, 0x500)
    private val sharer1 = table("Other map A", 0x100, 0x600)
    private val sharer2 = table("Other map B", 0x100, 0x700)
    private val unrelated = table("Unrelated", 0x200, 0x800)

    // Pure axis-definition table: its z-data IS the shared axis storage.
    private val axisDefTable = TableDefinition("Axis: Load", "", null, null, zAxis(0x100, 1, 3))

    private val defs = listOf(written, sharer1, sharer2, unrelated, axisDefTable)

    private val currentMap = Map3d(
        arrayOf(10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0),
        arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0))
    )

    @Test
    fun changedSharedAxisListsOtherSharersOnly() {
        val requested = Map3d(
            arrayOf(10.0, 20.0, 40.0), // last breakpoint changed
            currentMap.yAxis, currentMap.zAxis
        )
        val impacts = SharedAxisQuery.affectedTables(defs, written, requested, currentMap)
        assertEquals(1, impacts.size)
        val impact = impacts.single()
        assertEquals("x", impact.axisLabel)
        assertEquals(0x100, impact.address)
        assertEquals(listOf("Other map A", "Other map B"), impact.affectedTables.sorted())
        assertTrue("KFZW" !in impact.affectedTables, "written table must be excluded")
        assertTrue("Axis: Load" !in impact.affectedTables, "axis-definition table must be excluded")
        assertTrue("Unrelated" !in impact.affectedTables)
    }

    @Test
    fun unchangedAxisProducesNoImpact() {
        val requested = Map3d(
            currentMap.xAxis.copyOf(), currentMap.yAxis.copyOf(), currentMap.zAxis
        )
        val impacts = SharedAxisQuery.affectedTables(defs, written, requested, currentMap)
        assertTrue(impacts.isEmpty(), "identity axis write must not prompt")
    }

    @Test
    fun changedUnsharedAxisProducesNoImpact() {
        val soleOwner = table("Solo", 0x300, 0x900)
        val requested = Map3d(
            arrayOf(11.0, 21.0, 31.0), currentMap.yAxis, currentMap.zAxis
        )
        val impacts = SharedAxisQuery.affectedTables(defs + soleOwner, soleOwner, requested, currentMap)
        assertTrue(impacts.isEmpty(), "no other sharers -> no prompt")
    }

    @Test
    fun sameAddressDifferentSizeIsNotShared() {
        // Admiral rule: sharing is keyed on address AND size. A table whose
        // axis sits at the same address with a different breakpoint count is
        // different storage layout, not a sharer.
        val differentCount = TableDefinition(
            "Different count", "", axis("x", 0x100, 5), axis("y", 0x1500, 2), zAxis(0xA00, 2, 5)
        )
        val requested = Map3d(
            arrayOf(10.0, 20.0, 40.0), currentMap.yAxis, currentMap.zAxis
        )
        val impacts = SharedAxisQuery.affectedTables(
            listOf(written, differentCount), written, requested, currentMap
        )
        assertTrue(impacts.isEmpty(), "size mismatch must not count as sharing")
    }

    // Same address as the shared x-axis (0x100) but a different storage
    // layout: 5 breakpoints, or 3 breakpoints of 8 bits. Not sharers.
    private val lookalikes = listOf(
        TableDefinition("Different count", "", axis("x", 0x100, 5), axis("y", 0x1500, 2), zAxis(0xA00, 2, 5)),
        TableDefinition("Different width", "", axis("x", 0x100, 3).copy(sizeBits = 8), axis("y", 0x1600, 2), zAxis(0xB00, 2, 3))
    )

    @Test
    fun sharingTablesIsKeyedOnAddressAndSize() {
        val sharers = SharedAxisQuery.sharingTables(defs + lookalikes, written.xAxis!!, written.tableName)
        assertEquals(listOf("Other map A", "Other map B"), sharers.sorted())
    }

    @Test
    fun binWriterSharedAxisSiblingsIsThePublicContract() {
        // Admiral contract: BinWriter.sharedAxisSiblings(tableDefinition,
        // definitions) returns the sibling TableDefinitions over both axes,
        // keyed on address AND size.
        val siblings = data.writer.BinWriter.sharedAxisSiblings(written, defs + lookalikes)
        assertEquals(
            listOf("Other map A", "Other map B"),
            siblings.map { it.tableName }.sorted()
        )
        assertTrue(siblings.none { it.tableName == written.tableName })
        assertTrue(siblings.none { it.tableName == "Axis: Load" })
    }

    @Test
    fun missingCurrentMapTreatsAxisAsChanged() {
        val requested = Map3d(
            arrayOf(10.0, 20.0, 40.0), currentMap.yAxis, currentMap.zAxis
        )
        val impacts = SharedAxisQuery.affectedTables(defs, written, requested, null)
        assertEquals(1, impacts.size)
    }
}
