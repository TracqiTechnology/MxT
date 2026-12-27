package domain.model.mlhfm

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** A MAF curve moved to another housing: flow goes with the area of the bore. */
class HousingScalingTest {

    private fun curve(vararg flows: Double) = Map3d(
        emptyArray(),
        Array(flows.size) { 0.5 * (it + 1) },
        Array(flows.size) { arrayOf(flows[it]) },
    )

    private fun Map3d.flows() = zAxis.map { it[0] }

    private fun definition(name: String, address: Int) = TableDefinition(
        name,
        "",
        AxisDefinition("x", 0, address, 0, 16, 1, 1, "V", "X", "", emptyList()),
        AxisDefinition("y", 0, address, 0, 16, 1, 1, "V", "X", "", emptyList()),
        AxisDefinition("z", 0, address, 0, 16, 3, 1, "kg/h", "X", "", emptyList()),
    )

    @Test
    fun `a 60 mm curve on a 90 mm housing flows 2 point 25 times as much at each voltage`() {
        val inFile = curve(0.0, 40.0, 120.0)

        val scaled = HousingScaling.scale(inFile, inFileMm = 60.0, onCarMm = 90.0, mlofsKgH = 0.0)

        assertEquals(2.25, HousingScaling.areaRatio(60.0, 90.0))
        assertEquals(listOf(0.0, 90.0, 270.0), scaled.flows())
        assertContentEquals(arrayOf(0.5, 1.0, 1.5), scaled.yAxis)
        assertEquals(listOf(0.0, 40.0, 120.0), inFile.flows(), "The file's curve is not changed")
    }

    @Test
    fun `a curve that carries the 200 offset is scaled above it only`() {
        val scaled = HousingScaling.scale(curve(150.0, 200.0, 240.0), inFileMm = 60.0, onCarMm = 90.0, mlofsKgH = 200.0)

        assertEquals(listOf(150.0, 200.0, 290.0), scaled.flows())
    }

    @Test
    fun `a smaller housing flows less`() {
        val scaled = HousingScaling.scale(curve(90.0, 270.0), inFileMm = 90.0, onCarMm = 60.0, mlofsKgH = 0.0)

        assertEquals(40.0, scaled.flows()[0], 1e-9)
        assertEquals(120.0, scaled.flows()[1], 1e-9)
    }

    @Test
    fun `a housing of no size is refused`() {
        assertFailsWith<IllegalArgumentException> { HousingScaling.areaRatio(0.0, 70.0) }
        assertFailsWith<IllegalArgumentException> { HousingScaling.areaRatio(70.0, Double.NaN) }
    }

    @Test
    fun `a curve keeps its name in any file and loses it when a value or the table differs`() {
        val table = definition("MLHFM", 0x7554)
        val key = HousingScaling.curveKey(table, curve(10.0, 20.0))

        assertEquals(key, HousingScaling.curveKey(definition("MLHFM", 0x7554), curve(10.0, 20.0)))
        assertNotEquals(key, HousingScaling.curveKey(table, curve(10.0, 20.125)))
        assertNotEquals(key, HousingScaling.curveKey(definition("MLHFM", 0x9000), curve(10.0, 20.0)))
    }

    @Test
    fun `a value read back one storage step low is the value written, two steps is not`() {
        val proposed = curve(176.23, 200.0)

        assertTrue(HousingScaling.isStoredFormOf(proposed, curve(176.125, 200.0), step = 0.125))
        assertFalse(HousingScaling.isStoredFormOf(proposed, curve(175.9, 200.0), step = 0.125))
        assertFalse(HousingScaling.isStoredFormOf(proposed, curve(176.125), step = 0.125))
    }
}
