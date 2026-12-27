package domain.model.range

import domain.model.range.RangeSyntheticBin.Companion.kindByName
import domain.model.range.RangeSyntheticBin.Companion.row
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RangeAxesTest {

    private val bin = RangeSyntheticBin()
    private val load = bin.axis("x", 0x100, listOf(10, 20, 30, 40))
    private val otherLoad = bin.axis("x", 0x200, listOf(10, 20, 30, 35))
    private val rpm = bin.axis("y", 0x300, listOf(1000, 2000))
    private val cells = listOf(listOf(1, 2, 3, 4), listOf(5, 6, 7, 8))

    init {
        bin.map("FUEL a", 0x1000, load, rpm, cells)
        bin.map("FUEL b", 0x1100, load, rpm, cells)
        bin.map("IGN on the same load", 0x1200, load, rpm, cells)
        bin.map("FUEL c", 0x1300, otherLoad, rpm, cells)
    }

    private fun find(vararg rows: RangeAxisSpec) =
        RangeAxes.find(RangeSpec(rows.toList(), ::kindByName), bin.definitions, bin.tables())

    @Test
    fun `a row has one storage per stored axis of its anchors and counts every map on them`() {
        val axis = find(row("load", RangeAnchorAxis.X, "FUEL a", "FUEL b", "FUEL c")).single()

        assertEquals(listOf(0x100, 0x200), axis.storages.map { it.axis.address })
        assertEquals(listOf(10.0, 20.0, 30.0, 40.0), axis.storages[0].breakpoints)
        assertEquals("FUEL a", axis.storages[0].owner.first.tableName)
        // FUEL a, FUEL b and the ignition map read the first storage; FUEL c the second.
        assertEquals(
            listOf("FUEL a", "FUEL b", "IGN on the same load"),
            axis.storages[0].readers.map { it.definition.tableName }.sorted()
        )
        assertEquals(RangeMapKind.IGNITION, axis.storages[0].readers.single { it.definition.tableName.startsWith("IGN") }.kind)
        assertEquals(4, axis.mapsOnAxis)
        assertEquals(35.0, axis.fileTop, "the lowest of the storages' tops")
    }

    @Test
    fun `an rpm row reads the maps along their rows`() {
        val axis = find(row("rpm", RangeAnchorAxis.Y, "FUEL a")).single()

        assertEquals(listOf(1000.0, 2000.0), axis.storages.single().breakpoints)
        assertEquals(4, axis.mapsOnAxis)
        assertTrue(axis.storages.single().readers.all { it.along == RangeAnchorAxis.Y })
    }

    @Test
    fun `a row whose anchors the definition does not have is missing`() {
        val axis = find(row("lambda", RangeAnchorAxis.X, "KFLBTS")).single()

        assertTrue(axis.isMissing)
        assertEquals(0, axis.mapsOnAxis)
        assertEquals(null, axis.fileTop)
    }
}
