package domain.model.axisrescaler

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.math.EdgeMode
import domain.math.ResamplingMethod
import domain.math.map.Map3d
import ui.screens.axisrescaler.MapClipboardParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RescalerModelTest {

    private fun map(x: List<Double>, y: List<Double>, vararg rows: List<Double>) =
        Map3d(x.toTypedArray(), y.toTypedArray(), rows.map { it.toTypedArray() }.toTypedArray())

    /** Load 10..140 against two engine speeds. */
    private val pasted = map(
        listOf(10.0, 40.0, 100.0, 140.0), listOf(1000.0, 3000.0),
        listOf(1.0, 4.0, 10.0, 14.0), listOf(2.0, 8.0, 20.0, 28.0),
    )

    private val fromClipboard = Rescaler().withSource(RescalerSource.Pasted(pasted))

    private fun axisDef(decimals: Int) =
        AxisDefinition("", 0, 0x10, 4, 16, 1, 4, "", "X", "X", emptyList(), decimalPl = decimals)

    private fun fromCar(map: Map3d, x: Int = 2, y: Int = 0, z: Int = 1) = Rescaler().withSource(
        RescalerSource.FromCar(TableDefinition("KFLDIMX", "", axisDef(x), axisDef(y), axisDef(z)), map)
    )

    private fun Rescaler.cells() = result().getOrThrow().rescaledMap.zAxis.map { it.toList() }

    @Test
    fun `it opens on an empty 8 by 8 map to type into, holding the last value with the cap ticked`() {
        val opened = Rescaler()
        assertTrue(opened.source is RescalerSource.Typed)
        assertEquals((1..8).map { it.toDouble() }, opened.xAxis)
        assertEquals((1..8).map { it.toDouble() }, opened.yAxis)
        assertEquals(List(8) { List(8) { 0.0 } }, opened.cells())
        assertEquals(EdgeMode.CLAMP, opened.edgeMode)
        assertTrue(opened.cap)
        assertEquals(EdgeMode.LINEAR_BOUNDED, opened.copy(past = PastAxis.SLOPE).edgeMode)
        assertEquals(EdgeMode.LINEAR_UNBOUNDED, opened.copy(past = PastAxis.SLOPE, cap = false).edgeMode)
    }

    @Test
    fun `an unchanged breakpoint carries its value over bit for bit, with either interpolation`() {
        val awkward = 0.1 + 0.2 // 0.30000000000000004, which no interpolation from its neighbours returns
        val source = map(
            listOf(1.0, 2.0, 7.0), listOf(5.0, 9.0, 10.0),
            listOf(0.0, awkward, 3.0), listOf(1.0 / 3.0, 2.0 / 3.0, 5.0), listOf(9.0, 9.5, 11.0),
        )
        ResamplingMethod.entries.forEach { method ->
            val result = Rescaler(method = method).withSource(RescalerSource.Pasted(source))
                .withNewAxis(RescalerAxis.X, listOf(1.0, 2.0, 5.0))
                .cells()
            assertEquals(awkward.toBits(), result[0][1].toBits(), "$method")
            assertEquals((2.0 / 3.0).toBits(), result[1][1].toBits(), "$method")
            assertEquals(9.0.toBits(), result[2][0].toBits(), "$method")
        }
    }

    @Test
    fun `a new count runs the axis evenly between its ends`() {
        val six = fromClipboard.withNewCount(RescalerAxis.X, 6)
        assertEquals(listOf(10.0, 36.0, 62.0, 88.0, 114.0, 140.0), six.xAxis)
        assertEquals(listOf(1000.0, 3000.0), six.yAxis)
        assertEquals(listOf(10.0), fromClipboard.withNewCount(RescalerAxis.X, 1).xAxis)
        assertEquals(listOf(1000.0, 2000.0, 3000.0), fromClipboard.withNewCount(RescalerAxis.Y, 3).yAxis)
        assertEquals(50, fromClipboard.withNewCount(RescalerAxis.X, 200).xAxis.size)
        assertEquals(140.0, fromClipboard.withNewCount(RescalerAxis.X, 50).xAxis.last())
    }

    @Test
    fun `typed ends are kept when the count changes`() {
        val typed = fromClipboard.withNewAxis(RescalerAxis.X, listOf(20.0, 40.0, 100.0, 200.0)).withNewCount(RescalerAxis.X, 3)
        assertEquals(listOf(20.0, 110.0, 200.0), typed.xAxis)
        // "12" typed into the size passes through 1: the ends stay.
        val twelve = typed.withNewCount(RescalerAxis.X, 1).withNewCount(RescalerAxis.X, 12).xAxis
        assertEquals(listOf(20.0, 200.0, 12), listOf(twelve.first(), twelve.last(), twelve.size))
    }

    @Test
    fun `a size typed again runs the axis evenly, also back at the first size`() {
        val back = fromClipboard.withNewCount(RescalerAxis.X, 6).withNewCount(RescalerAxis.X, 4)

        // 10 to 140 in three equal steps of 130/3.
        assertEquals(listOf(10.0, 53.333333333333336, 96.66666666666667, 140.0), back.xAxis)
        assertEquals(listOf(1000.0, 3000.0), back.yAxis, "a size that was not typed keeps its axis")
    }

    @Test
    fun `an untouched new axis follows a typed source breakpoint, a typed one stays`() {
        val wider = Map3d(pasted).also { it.xAxis[3] = 170.0 }
        assertEquals(listOf(10.0, 40.0, 100.0, 170.0), fromClipboard.withSourceMap(wider).xAxis)
        val typed = fromClipboard.withNewAxis(RescalerAxis.X, listOf(10.0, 50.0, 100.0, 140.0))
        assertEquals(listOf(10.0, 50.0, 100.0, 140.0), typed.withSourceMap(wider).xAxis)
    }

    @Test
    fun `a new source size cuts or pads with zeros and starts the new axes over`() {
        val typed = fromClipboard.withNewAxis(RescalerAxis.X, listOf(20.0, 40.0, 100.0, 200.0))
        val smaller = typed.withSourceSize(rows = 2, columns = 2)
        assertEquals(listOf(10.0, 40.0), smaller.xAxis)
        assertEquals(listOf(listOf(1.0, 4.0), listOf(2.0, 8.0)), smaller.cells())
        val larger = fromClipboard.withSourceSize(rows = 3, columns = 5)
        assertEquals(listOf(10.0, 40.0, 100.0, 140.0, 180.0), larger.xAxis)
        assertEquals(listOf(1000.0, 3000.0, 5000.0), larger.yAxis)
        assertEquals(listOf(listOf(1.0, 4.0, 10.0, 14.0, 0.0), listOf(2.0, 8.0, 20.0, 28.0, 0.0), List(5) { 0.0 }), larger.cells())
    }

    @Test
    fun `a map of the car is not typed over, and its size back takes its axis back`() {
        val car = fromCar(pasted)
        assertEquals(car, car.withSourceMap(Map3d(pasted).also { it.zAxis[0][0] = 99.0 }))
        assertEquals(car, car.withSourceSize(3, 3))
        val moved = car.withNewAxis(RescalerAxis.X, listOf(10.0, 40.0, 100.0, 160.0))
        val narrower = moved.withNewCount(RescalerAxis.X, 3)
        assertEquals(listOf(10.0, 85.0, 160.0), narrower.xAxis)
        assertEquals(listOf(10.0, 40.0, 100.0, 140.0), narrower.withNewCount(RescalerAxis.X, 4).xAxis)
    }

    @Test
    fun `the cells typed by hand are known, and none of a map of the car`() {
        val typed = fromClipboard.withSourceMap(Map3d(pasted).also { it.zAxis[1][2] = 99.0 })
        assertTrue(typed.isTyped(1, 2))
        assertFalse(typed.isTyped(0, 2))
        assertTrue(typed.withSourceSize(3, 4).isTyped(1, 2))
        assertFalse(typed.withSourceSize(1, 4).isTyped(1, 2))
        assertFalse(fromCar(pasted).isTyped(1, 2))
    }

    @Test
    fun `an axis that does not rise gives the writer's reason and no result`() {
        val falling = fromClipboard.withNewAxis(RescalerAxis.X, listOf(10.0, 100.0, 40.0, 140.0))
        assertEquals("X-axis must be finite and strictly monotonically increasing", falling.result().exceptionOrNull()?.message)
    }

    @Test
    fun `a map of one axis is rescaled along it`() {
        val line = fromCar(map(listOf(1000.0, 2000.0, 4000.0), emptyList(), listOf(10.0, 20.0, 40.0)))
        val result = line.withNewAxis(RescalerAxis.X, listOf(1000.0, 3000.0, 4000.0)).result().getOrThrow().rescaledMap
        assertEquals(listOf(10.0, 30.0, 40.0), result.zAxis.single().toList())
        assertTrue(result.yAxis.isEmpty())
        assertEquals(line, line.withNewCount(RescalerAxis.Y, 5))
    }

    @Test
    fun `a map larger than the tool takes is refused with both sizes`() {
        val wide = Map3d(Array(51) { it.toDouble() }, arrayOf(1.0), arrayOf(Array(51) { 0.0 }))
        assertEquals("KFLDRL (1×51) exceeds maximum Axis Rescaler dimension (50×50)", tooLargeToRescale("KFLDRL", wide))
        assertNull(tooLargeToRescale("KFLDRL", pasted))
    }

    // ── Copy ──────────────────────────────────────────────────────────────

    private fun Rescaler.copied() = rescalerCopyText(this, result().getOrThrow().rescaledMap)

    @Test
    fun `copy of a pasted map keeps its decimals, never fewer than two`() {
        val fine = map(
            listOf(1.0, 2.0), listOf(1000.0, 2000.0),
            listOf(0.1125, 20.0), listOf(9.75, 10.5),
        )
        val state = Rescaler().withSource(RescalerSource.Pasted(fine))
        assertEquals("\t1\t2\n1000\t0.1125\t20\n2000\t9.75\t10.5", state.copied())

        val whole = Rescaler().withSource(RescalerSource.Pasted(map(listOf(10.0, 20.0), listOf(1.0), listOf(1.0, 2.0))))
        // 40 / 3 along the axis gives thirds, written with two decimals.
        assertEquals("\t10\t13.33\t16.67\t20\n1\t1\t1.33\t1.67\t2", whole.withNewCount(RescalerAxis.X, 4).copied())
    }

    @Test
    fun `copy of a car map has the definition's decimals, more where the file's values need them`() {
        val car = fromCar(
            map(listOf(200.0, 1000.0), listOf(1000.0, 2000.0), listOf(9.7656, 10.0), listOf(20.0, 30.0)),
            x = 1, y = 0, z = 1,
        )
        val state = car.withNewAxis(RescalerAxis.X, listOf(200.0, 600.0))
        // The file's 9.7656 has four decimals, so the worked-out 9.8828 is written with four.
        assertEquals("\t200\t600\n1000\t9.7656\t9.8828\n2000\t20\t25", state.copied())
    }

    @Test
    fun `copy keeps a typed breakpoint's decimals`() {
        val typed = fromCar(pasted, x = 0).withNewAxis(RescalerAxis.X, listOf(10.125, 40.0, 100.0, 140.0))
        assertEquals("10.125", typed.copied().substringBefore("\n").split("\t")[1])
    }

    @Test
    fun `copy gives a typed breakpoint every decimal that was typed`() {
        val typed = fromClipboard
            .withNewAxis(RescalerAxis.X, listOf(10.1234567, 40.0, 100.0, 140.0))
            .withNewAxis(RescalerAxis.Y, listOf(1000.0000001, 3000.0))
        val lines = typed.copied().split("\n")

        assertEquals("\t10.1234567\t40\t100\t140", lines[0])
        assertEquals("1000.0000001", lines[1].substringBefore("\t"))
    }

    @Test
    fun `what is copied is read back by paste`() {
        val state = fromClipboard.withNewCount(RescalerAxis.X, 6)
        val read = MapClipboardParser.parseTsvOrThrow(state.copied())
        assertEquals(state.xAxis, read.xAxis.toList())
        assertEquals(state.yAxis, read.yAxis.toList())
        assertEquals(3.6, read.zAxis[0][1])
    }
}
