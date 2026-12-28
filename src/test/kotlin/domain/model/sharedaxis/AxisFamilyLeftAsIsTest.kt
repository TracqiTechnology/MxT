package domain.model.sharedaxis

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.range.RangeSyntheticBin
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A load axis at 0x100 and an rpm axis at 0x300 with one map of the definition in use, and the tables of a definition
 * the file cannot judge. Every map is 2 rows of 8 16-bit cells.
 */
class AxisFamilyLeftAsIsTest {

    private val bin = RangeSyntheticBin()
    private val oneToEight = listOf(10, 20, 30, 40, 50, 60, 70, 80)
    private val load = bin.axis("x", 0x100, oneToEight)
    private val rpm = bin.axis("y", 0x300, listOf(1000, 2000))
    private val otherLoad = bin.axis("x", 0x500, oneToEight)
    private val cells = listOf(0, 2, 4, 6, 8, 10, 12, 14)

    private fun map(name: String, address: Int, x: data.parser.xdf.AxisDefinition = load) =
        bin.map(name, address, x, rpm, listOf(cells, cells))

    private val inUse = map("FUEL a", 0x1000)

    /** A table the definition in use does not list. */
    private fun unlisted(name: String, address: Int, x: data.parser.xdf.AxisDefinition = load): TableDefinition =
        map(name, address, x).also { bin.definitions.removeLast() }

    private val first = unlisted("Switch 0", 0x1400)
    private val second = unlisted("Switch 1", 0x1440)
    /** On the rpm axis alone. */
    private val elsewhere = unlisted("Switch 2", 0x1480, otherLoad)
    /** The cells the definition in use lists. */
    private val listed = unlisted("Switch 3", 0x1000)

    private val unjudged = LeftAsIs("3", "DS1", listOf(first, second, elsewhere, listed))

    private val families get() = AxisFamilies(inUse = bin.tables(), bytes = bin.file.readBytes(), unjudged = listOf(unjudged))

    private fun current() = bin.tables().single().second

    private fun plan(written: Map3d) = SharedAxisWritePlanner.planSingleWithSiblings(
        tableDefinitions = listOf(inUse),
        tables = bin.tables(),
        binFile = bin.file,
        primary = inUse to written,
        currentPrimary = current(),
        families = families,
        checkBatch = { _, _ -> },
    )

    private fun Map3d.moved(x: Boolean = false, y: Boolean = false) = Map3d(
        if (x) xAxis.map { it + 1 }.toTypedArray() else xAxis,
        if (y) yAxis.map { it + 1 }.toTypedArray() else yAxis,
        zAxis,
    )

    @Test
    fun `a family names the unjudged tables on its axis, without the cells a counted map has`() {
        assertEquals(listOf(LeftAsIs("3", "DS1", listOf(first, second))), families.on(load).leftAsIs)
        assertEquals(listOf(LeftAsIs("3", "DS1", listOf(first, second, elsewhere))), families.on(rpm).leftAsIs)
        assertEquals(listOf(LeftAsIs("3", "DS1", listOf(elsewhere))), families.on(otherLoad).leftAsIs)
    }

    @Test
    fun `an axis with none of the tables names no definition`() {
        val aside = bin.axis("x", 0x700, oneToEight)

        assertEquals(emptyList(), families.on(aside).leftAsIs)
    }

    /** No other counted map is on the axis, so the plan has no sharer to list. */
    @Test
    fun `a plan names them for a moved axis also when no listed map shares it`() {
        val plan = plan(current().moved(x = true))

        assertEquals(emptyList(), plan.listEntries)
        assertEquals(listOf(LeftAsIs("3", "DS1", listOf(first, second))), plan.leftAsIs)
        assertEquals(listOf("FUEL a"), plan.buildBatch().map { it.first.tableName })
    }

    @Test
    fun `a table on both moved axes is counted once`() {
        val plan = plan(current().moved(x = true, y = true))

        assertEquals(listOf(LeftAsIs("3", "DS1", listOf(first, second, elsewhere))), plan.leftAsIs)
    }

    @Test
    fun `a write that moves no axis leaves nothing to name`() {
        val edited = current().let { map ->
            Map3d(map.xAxis, map.yAxis, map.zAxis.map { row -> row.map { it + 1 }.toTypedArray() }.toTypedArray())
        }

        assertEquals(emptyList(), plan(edited).leftAsIs)
    }

    @Test
    fun `a batch plan names them too`() {
        val plan = SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = listOf(inUse),
            tables = bin.tables(),
            binFile = bin.file,
            writes = listOf(inUse to current().moved(x = true)),
            families = families,
            checkBatch = { _, _ -> },
        )

        assertEquals(listOf(LeftAsIs("3", "DS1", listOf(first, second))), plan.leftAsIs)
    }

    @Test
    fun `one line counts the tables of a definition`() {
        assertEquals("DS1: 4 tables left as they are", unjudged.line)
        assertEquals("DS1: 1 table left as it is", LeftAsIs("3", "DS1", listOf(first)).line)
    }
}
