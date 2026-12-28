package domain.model.range

import data.parser.xdf.AxisDefinition
import domain.math.map.Map3d
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RangeRowTest {

    private val bin = RangeSyntheticBin()
    private val gateway = bin.gateway()
    private val halfSteps = axis("0.5 * X")
    private val oneToEight = listOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0)

    private fun axis(equation: String, signed: Boolean = false) = AxisDefinition(
        id = "x", type = if (signed) 1 else 0, address = 0x100, indexCount = 8, sizeBits = 16, rowCount = 1,
        columnCount = 8, unit = "%", equation = equation, varId = "X", axisValues = emptyList()
    )

    private fun row(vararg values: Double) = values.toList()

    /** A one-row map on [x] whose cells are [values], on the x axis of the stretch. */
    private fun on(kind: RangeMapKind, x: List<Double>, values: List<Double>) = RangeMapOnAxis(
        kind = kind,
        z = axis("0.001 * X", signed = true),
        map = Map3d(x.toTypedArray(), arrayOf(1000.0), arrayOf(values.toTypedArray())),
        along = RangeAnchorAxis.X,
    )

    private fun on(kind: RangeMapKind, vararg values: Double) = on(kind, oneToEight, values.toList())

    private fun propose(newTop: Double, vararg maps: RangeMapOnAxis) =
        RangeRow.propose(oneToEight, newTop, halfSteps, "KFTEST", maps.toList()).getOrThrow()

    @Test
    fun `a half count rounds away from zero`() {
        val signed = axis("0.5 * X", signed = true)
        assertEquals(1.5, RangeCodec.nearest(signed, 1.25))
        assertEquals(-1.5, RangeCodec.nearest(signed, -1.25))
        assertEquals(6.5, RangeCodec.nearest(signed, 6.3))
    }

    @Test
    fun `the proposed top is the next value the axis stores`() {
        val load = axis("0.0234375 * X")
        assertEquals(334.21875, RangeRow.proposedTop(load, 334.2, "KFTEST", gateway).getOrThrow())
        assertEquals(334.21875, RangeRow.proposedTop(load, 334.21875, "KFTEST", gateway).getOrThrow())
    }

    @Test
    fun `a logged value above what the axis stores is refused with the maximum, not clamped`() {
        val failure = RangeRow.proposedTop(axis("0.0234375 * X"), 2000.0, "KFTEST", gateway).exceptionOrNull()
        val message = failure?.message.orEmpty()
        assertTrue(message.startsWith("Refusing to write 'KFTEST'"), message)
        assertTrue("1535.98" in message, message)
    }

    @Test
    fun `the plain stretch keeps the lower half and moves the nearest stretched breakpoint onto the old top`() {
        fun stretch(top: Double) = RangeRow.baseline(oneToEight, top, halfSteps, "KFTEST").getOrThrow()
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 55.0, 70.0, 80.0, 100.0), stretch(100.0))
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 60.0, 80.0, 100.0, 120.0), stretch(120.0))
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 50.5, 61.0, 80.0, 82.0), stretch(82.0))
    }

    @Test
    fun `an axis of two breakpoints has no place for the old top`() {
        val failure = RangeRow.baseline(row(10.0, 20.0), 30.0, halfSteps, "KFTEST").exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("Refusing to write 'KFTEST'"))
    }

    @Test
    fun `a top at the top in the file stretches nothing`() {
        assertTrue(RangeRow.baseline(oneToEight, 80.0, halfSteps, "KFTEST").isFailure)
    }

    @Test
    fun `candidates hold the lower half, the old top, the breakpoints between the tops and the new top`() {
        assertEquals(
            setOf(
                row(10.0, 20.0, 30.0, 40.0, 50.0, 80.0, 100.0, 120.0),
                row(10.0, 20.0, 30.0, 40.0, 60.0, 80.0, 100.0, 120.0),
                row(10.0, 20.0, 30.0, 40.0, 70.0, 80.0, 100.0, 120.0),
                // Two between the tops: 93.33 and 106.67 on an axis of half steps.
                row(10.0, 20.0, 30.0, 40.0, 80.0, 93.5, 106.5, 120.0),
            ),
            RangeRow.candidates(oneToEight, 120.0, halfSteps).toSet()
        )
    }

    @Test
    fun `with no room between the tops every candidate is skipped and the plain stretch is proposed`() {
        assertEquals(emptyList(), RangeRow.candidates(oneToEight, 80.5, halfSteps))
        val proposal = propose(80.5, on(RangeMapKind.FUEL_MASS, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0))
        assertTrue(proposal.isBaseline)
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 50.0, 60.5, 80.0, 80.5), proposal.row)
    }

    @Test
    fun `the row that drops breakpoints the map is straight across wins`() {
        val x = listOf(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 80.0, 90.0, 100.0)
        // Straight from 50 to 80, bent at 80 and 90: 60 and 70 cost nothing.
        val map = on(RangeMapKind.FUEL_MASS, x, listOf(0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 3.0, 8.0, 9.0))
        val proposal = RangeRow.propose(x, 150.0, halfSteps, "KFTEST", listOf(map)).getOrThrow()
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 50.0, 80.0, 90.0, 100.0, 125.0, 150.0), proposal.row)
        assertFalse(proposal.isBaseline)
        assertEquals(0.0, proposal.harm.getValue(RangeMapKind.FUEL_MASS), 1e-9)
        assertTrue(proposal.baselineHarm.getValue(RangeMapKind.FUEL_MASS) > 1.0)
    }

    @Test
    fun `equal rows are settled by closeness to the plain stretch, then by the lower row`() {
        val flat = on(RangeMapKind.FUEL_MASS, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0)
        val proposal = propose(100.0, flat)
        // Keeping 50 and keeping 60 are both 25 from the plain stretch's 55, 70, 80.
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 50.0, 80.0, 90.0, 100.0), proposal.row)
        assertEquals(proposal, propose(100.0, flat))
    }

    @Test
    fun `a row that harms a kind the plain stretch spares is out`() {
        // Straight from 40 to 70: the plain stretch leaves it alone, a row without 70 does not.
        val spared = on(RangeMapKind.FUEL_MASS, 0.0, 0.0, 0.0, 0.0, 10.0, 20.0, 30.0, 30.0)
        // Leaner under the plain stretch, and left alone by the row that keeps 50, which the fuel map rules out.
        val bentAtFifty = on(RangeMapKind.LAMBDA_TARGET, 0.0, 0.0, 0.0, 0.0, 0.0, 0.01, 0.02, 0.03)
        val proposal = propose(100.0, spared, bentAtFifty)
        assertTrue(proposal.isBaseline, "the rows that are left all do more harm than the plain stretch")
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 55.0, 70.0, 80.0, 100.0), proposal.row)
    }

    @Test
    fun `the plain stretch is proposed when every row does more harm than it`() {
        val curved = on(RangeMapKind.FUEL_MASS, 0.0, 0.0, 0.0, 0.0, 7.0, 10.0, 11.0, 11.0)
        val proposal = propose(100.0, curved)
        assertTrue(proposal.isBaseline)
        assertEquals(row(10.0, 20.0, 30.0, 40.0, 55.0, 70.0, 80.0, 100.0), proposal.row)
    }

    /** The search gives a losing row up before it has seen every map. This one looks at all maps of all rows. */
    @Test
    fun `the row and its harm are those of a search that looks at every map`() {
        val random = Random(17)
        val x = List(12) { 10.0 * (it + 1) }
        var stretched = 0
        repeat(60) { round ->
            val top = listOf(135.0, 150.0, 170.0, 200.0)[round % 4]
            val maps = List(4) { index ->
                on(RangeMapKind.entries[index % 3], x, List(x.size) { random.nextInt(-8000, 8000) / 1000.0 })
            }
            val proposal = RangeRow.propose(x, top, halfSteps, "KFTEST", maps).getOrThrow()
            val plain = RangeRow.baseline(x, top, halfSteps, "KFTEST").getOrThrow()
            val plainHarm = harmOf(maps, plain)
            // A kind the plain stretch leaves alone must be left alone; it has no share to compare.
            fun share(row: List<Double>) = harmOf(maps, row).maxOf { (kind, harm) ->
                val plainOne = plainHarm.getValue(kind)
                if (plainOne > 1e-12) harm / plainOne else if (harm > 1e-12) Double.POSITIVE_INFINITY else 0.0
            }
            fun distance(row: List<Double>) = row.indices.sumOf { abs(row[it] - plain[it]) }
            val candidates = RangeRow.candidates(x, top, halfSteps)
            val least = candidates.minOf(::share)

            assertEquals(least > 1.0, proposal.isBaseline)
            if (proposal.isBaseline) assertEquals(plain, proposal.row) else {
                val equals = candidates.filter { share(it) <= least + 1e-9 }
                assertTrue(proposal.row in equals, "${proposal.row} does ${share(proposal.row)}, the best row $least")
                assertEquals(equals.minOf(::distance), distance(proposal.row), 1e-9)
            }
            assertEquals(harmOf(maps, proposal.row), proposal.harm)
            assertEquals(plainHarm, proposal.baselineHarm)
            if (!proposal.isBaseline) stretched++
        }
        assertTrue(stretched in 1..59, "both outcomes are covered: $stretched of 60")
    }

    private fun harmOf(maps: List<RangeMapOnAxis>, row: List<Double>): Map<RangeMapKind, Double> =
        maps.groupBy { it.kind }.mapValues { (kind, ofKind) ->
            ofKind.maxOf { entry ->
                val after = RangeResample.onto(entry.z, entry.map, row.toTypedArray(), null)
                (entry.map.xAxis + row).filter { it <= entry.map.xAxis.last() }.maxOf { x ->
                    val change = after.lookup(x, 1000.0) - entry.map.lookup(x, 1000.0)
                    if (kind == RangeMapKind.FUEL_MASS) abs(change) else maxOf(change, 0.0)
                }
            }
        }

    @Test
    fun `maps that are not ignition, lambda or fuel mass do not rank rows`() {
        val proposal = propose(100.0, on(RangeMapKind.OTHER, 0.0, 0.0, 0.0, 0.0, 0.0, 10.0, 20.0, 30.0))
        assertTrue(proposal.isBaseline)
        assertEquals(emptyMap(), proposal.harm)
    }

    @Test
    fun `an edited row is refused when it does not rise, cannot be stored, or ends below the file's top`() {
        fun refusal(vararg values: Double) =
            RangeRow.validate(axis("0.5 * X"), oneToEight, values.toList(), "KFTEST", gateway).exceptionOrNull()?.message

        listOf(
            refusal(10.0, 20.0, 30.0, 40.0, 40.0, 60.0, 80.0, 100.0),
            // Both round to the same count.
            refusal(10.0, 20.0, 30.0, 40.0, 40.1, 60.0, 80.0, 100.0),
            refusal(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 80.0, 40000.0),
            refusal(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0, 79.0),
            refusal(10.0, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0),
            refusal(10.0, 20.0, 30.0, Double.NaN, 50.0, 60.0, 70.0, 100.0),
        ).forEach { assertTrue(it.orEmpty().startsWith("Refusing to write 'KFTEST'"), "$it") }

        assertEquals(
            row(10.0, 20.0, 30.0, 40.0, 50.5, 60.0, 80.0, 100.0),
            RangeRow.validate(
                axis("0.5 * X"), oneToEight, row(10.0, 20.0, 30.0, 40.0, 50.3, 60.0, 80.0, 100.0), "KFTEST", gateway
            ).getOrThrow()
        )
    }
}
