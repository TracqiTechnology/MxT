package domain.model.range

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RangeChangeTest {

    private val oldAxis = arrayOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0)
    private val newAxis = arrayOf(10.0, 20.0, 30.0, 40.0, 55.0, 70.0, 80.0, 100.0)

    private fun definition(name: String, unit: String, perCount: Double = 1.0) = TableDefinition(
        name, name, null, null,
        AxisDefinition(
            id = "z", type = 1, address = name.hashCode(), indexCount = 8, sizeBits = 16, rowCount = 1,
            columnCount = 8, unit = unit, equation = "$perCount * X", varId = "X", axisValues = emptyList()
        )
    )

    /** A one-row map stretched from [oldAxis] to [newAxis], holding [after] there. */
    private fun rewrite(
        name: String,
        kind: RangeMapKind,
        before: List<Double>,
        after: List<Double>,
        unit: String = "-",
        perCount: Double = 1.0,
    ) = RangeRewrite(
        definition(name, unit, perCount), kind,
        Map3d(oldAxis, arrayOf(1000.0), arrayOf(before.toTypedArray())),
        Map3d(newAxis, arrayOf(1000.0), arrayOf(after.toTypedArray())),
    )

    @Test
    fun `the change is taken at old and new breakpoints up to the old top`() {
        val change = RangeChange.of(
            listOf(
                rewrite(
                    "FUEL", RangeMapKind.FUEL_MASS,
                    listOf(0.0, 10.0, 20.0, 30.0, 40.0, 60.0, 80.0, 100.0),
                    // Differs hugely past the old top, which does not count.
                    listOf(0.0, 10.0, 20.0, 30.0, 50.0, 80.0, 100.0, 9000.0),
                )
            )
        ).groups.single()

        assertNull(change.first)
        // At 50, between 40 (30) and 55 (50), the new map reads 43.33 against 40.
        assertEquals(10.0 / 3.0, change.largest!!.delta, 1e-9)
        assertEquals(50.0, change.largest!!.x)
        assertEquals(1000.0, change.largest!!.y)
        assertTrue(change.largest!!.isWarning)
    }

    @Test
    fun `added advance counts first even when a retard elsewhere is bigger`() {
        val before = listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val change = RangeChange.of(
            listOf(rewrite("IGN", RangeMapKind.IGNITION, before, listOf(1.0, -5.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), "Grad KW"))
        ).groups.single()

        assertEquals(1.0, change.first!!.delta)
        assertEquals(10.0, change.first!!.x)
        assertEquals(-5.0, change.largest!!.delta)
        assertEquals(20.0, change.largest!!.x)
    }

    @Test
    fun `a lambda target that only goes rich has no lean change`() {
        val change = RangeChange.of(
            listOf(
                rewrite(
                    "LAMBDA", RangeMapKind.LAMBDA_TARGET,
                    List(8) { 1.0 }, listOf(1.0, 0.9, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0), perCount = 0.001
                )
            )
        ).groups.single()

        assertNull(change.first)
        assertEquals(-0.1, change.largest!!.delta, 1e-9)
    }

    @Test
    fun `each kind and unit keeps its own point, ignition first`() {
        val before = List(8) { 0.0 }
        val groups = RangeChange.of(
            listOf(
                rewrite("OTHER temperature", RangeMapKind.OTHER, before, listOf(40.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), "°C"),
                rewrite("OTHER time", RangeMapKind.OTHER, before, listOf(0.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0), "ms"),
                rewrite("IGN", RangeMapKind.IGNITION, before, listOf(0.0, 0.0, 0.75, 0.0, 0.0, 0.0, 0.0, 0.0), "Grad KW", 0.75),
            )
        ).groups

        assertEquals(listOf(RangeMapKind.IGNITION, RangeMapKind.OTHER, RangeMapKind.OTHER), groups.map { it.kind })
        assertEquals(listOf("Grad KW", "ms", "°C"), groups.map { it.unit })
        assertEquals(listOf(0.75, 2.0, 40.0), groups.map { it.largest!!.delta })
        // One storage step is rounding, not a warning.
        assertEquals(false, groups.first().largest!!.isWarning)
    }

    @Test
    fun `a map that does not change has no point`() {
        val same = listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0)
        val change = RangeChange.of(listOf(rewrite("FUEL", RangeMapKind.FUEL_MASS, same, same))).groups.single()

        assertNull(change.first)
        assertNull(change.largest)
    }
}
