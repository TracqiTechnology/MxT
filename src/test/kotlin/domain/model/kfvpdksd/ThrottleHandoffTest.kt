package domain.model.kfvpdksd

import data.contract.Me7LogFileContract.Header
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import domain.math.map.Map3d
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The two maps of Throttle Handoff, from hand-built logs. A count is 2/65536 of a pressure ratio. */
class ThrottleHandoffTest {

    private val writer = FakeBinWriteGateway(WriteTarget.Refused("no car"))

    private fun ratio(counts: Int) = counts * 2.0 / 65536

    /** PSPVDKUG is not named: the FR's 0.95 is assumed, so a throttled cell holds 31129 and an open one 32768. */
    private val t = ratio(31129)
    private val o = ratio(32768)
    private val missing = Kfvpdksd.Companion.Pspvdkug.Missing

    private fun axis(id: String, address: Int, count: Int, equation: String) = AxisDefinition(
        id = id, type = 0, address = address, indexCount = count, sizeBits = 16, rowCount = 1, columnCount = count,
        unit = "", equation = equation, varId = "X", axisValues = emptyList(),
    )

    private fun table(name: String, zAddress: Int, rows: Int): Pair<TableDefinition, Map3d> {
        val definition = TableDefinition(
            tableName = name,
            tableDescription = "",
            xAxis = axis("x", 0x100, 4, "X*0.000061"),
            yAxis = axis("y", 0x120, rows, "X*40"),
            zAxis = axis("z", zAddress, rows * 4, "X*0.000030517578125"),
        )
        val rpm = arrayOf(1000.0, 2000.0, 4000.0, 6000.0).take(rows).toTypedArray()
        return definition to Map3d(arrayOf(1.2, 1.4, 1.6, 1.8), rpm, Array(rows) { arrayOf(t, t, o, o) })
    }

    private class Row(val rpm: Double, val throttle: Double, val request: Double, val boost: Double)

    /** Segments are 10 s apart, so nothing is read from one into the next. */
    private fun log(segments: List<List<Row>>): Map<Header, List<Double>> {
        val times = mutableListOf<Double>()
        val rows = mutableListOf<Row>()
        segments.forEachIndexed { s, segment ->
            segment.forEachIndexed { i, row -> times += s * 10.0 + i * 0.1; rows += row }
        }
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to times,
            Header.RPM_COLUMN_HEADER to rows.map { it.rpm },
            Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { it.throttle },
            Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { it.boost },
            Header.REQUESTED_PRESSURE_HEADER to rows.map { it.request },
        )
    }

    /** Full throttle with the boost on the request: no tip-in, only what the turbo holds. */
    private fun held(rpm: Double, boost: Double) = listOf(Row(rpm, 99.0, boost, boost))

    /** At part plate the request passes the boost, and [soon] is there half a second later, [late] after a second. */
    private fun tipIn(rpm: Double, soon: Double, late: Double) = listOf(Row(rpm, 50.0, 900.0, 1000.0)) +
        List(11) { i -> Row(rpm, 50.0, 2500.0, if (i == 0) 1000.0 else if (i <= 5) 1000.0 + (soon - 1000.0) * i / 5 else soon + (late - soon) * (i - 5) / 5) }

    private val logs = log(
        listOf(
            held(2000.0, 1500.0), held(4000.0, 1700.0), held(6000.0, 1800.0),
            tipIn(2000.0, 1250.0, 1450.0), tipIn(2000.0, 1250.0, 1450.0),
            tipIn(6000.0, 1900.0, 1900.0), tipIn(6000.0, 1900.0, 1900.0),
        )
    )

    private fun calculate(window: Double, steady: Boolean = true) = ThrottleHandoff.calculate(
        table("KFVPDKSD", 0x140, 4), table("KFVPDKSE", 0x240, 4).takeIf { steady }, logs, null, window, missing, false, writer,
    )

    @Test
    fun `the steady map follows the boost held and the dynamic one what is there within the window`() {
        val maps = calculate(0.5)
        // Held: 1.5, 1.7, 1.8 at 2000, 4000, 6000. The 1000 rpm row has no full-throttle sample and keeps the file's,
        // but as the lowest row not the two cells that reach PSPVDKUG.
        assertMap(listOf(listOf(t, t, t, t), listOf(t, t, o, o), listOf(t, t, t, o), listOf(t, t, t, t)), maps.steady!!.map)
        // Within 0.5 s: 1.25 at 2000, 1.8 at 6000 (there at once, so the two agree), 1.525 by rpm between at 4000.
        assertMap(listOf(listOf(t, t, t, t), listOf(t, o, o, o), listOf(t, t, o, o), listOf(t, t, t, t)), maps.primary.map)
        assertEquals(ThrottleHandoff.TipInRows(measured = 2, rows = 4, tipIns = 4), maps.tipInRows)
        assertEquals("Tip-ins at 2 of 4 rpm rows", maps.tipInRows!!.note)
    }

    @Test
    fun `a longer window moves only the dynamic map`() {
        val soon = calculate(0.5)
        val later = calculate(1.0)
        assertContentEquals(soon.steady!!.map.zAxis[1], later.steady!!.map.zAxis[1])
        // 1.45 is there after a second at 2000 rpm: the plate is held one column further.
        assertContentEquals(arrayOf(t, t, o, o), later.primary.map.zAxis[1])
    }

    @Test
    fun `with a duty ceiling tip-ins above it shape neither map`() {
        // Held at 0 % duty, every tip-in row (part plate) at 60 %.
        val throttle = logs.getValue(Header.THROTTLE_PLATE_ANGLE_HEADER)
        val boosted = logs + (Header.WASTEGATE_DUTY_CYCLE_HEADER to throttle.map { if (it > 80.0) 0.0 else 60.0 })
        val maps = ThrottleHandoff.calculate(
            table("KFVPDKSD", 0x140, 4), table("KFVPDKSE", 0x240, 4), boosted, 5.0, 0.5, missing, false, writer,
        )
        assertMap(maps.steady!!.map.zAxis.map { it.toList() }, maps.primary.map)
        assertEquals("No tip-ins in these logs", maps.tipInRows!!.note)
    }

    @Test
    fun `without a steady map the picked one gets the dynamic calculation`() {
        val maps = calculate(0.5, steady = false)
        assertNull(maps.steady)
        assertContentEquals(arrayOf(t, o, o, o), maps.primary.map.zAxis[1])
    }

    @Test
    fun `without tip-ins both maps hold the steady values`() {
        val withoutRequest = logs - Header.REQUESTED_PRESSURE_HEADER
        val maps = ThrottleHandoff.calculate(
            table("KFVPDKSD", 0x140, 4), table("KFVPDKSE", 0x240, 4), withoutRequest, null, 0.5, missing, false, writer,
        )
        assertMap(maps.steady!!.map.zAxis.map { it.toList() }, maps.primary.map)
        assertEquals("No tip-ins in these logs", maps.tipInRows!!.note)
    }

    @Test
    fun `one tip-in at a row measures nothing and is not said to be none`() {
        val single = log(listOf(held(2000.0, 1500.0), held(4000.0, 1700.0), tipIn(2000.0, 1250.0, 1450.0)))
        val maps = ThrottleHandoff.calculate(
            table("KFVPDKSD", 0x140, 4), table("KFVPDKSE", 0x240, 4), single, null, 0.5, missing, false, writer,
        )
        assertMap(maps.steady!!.map.zAxis.map { it.toList() }, maps.primary.map)
        assertEquals("Tip-ins at 0 of 4 rpm rows", maps.tipInRows!!.note)
    }

    @Test
    fun `a measured row is the median of two or more tip-ins and a row between two is linear by rpm`() {
        fun at(rpm: Double, ratio: Double) = TipIn(0.0, rpm, ratio, 0.0, null)
        val axis = arrayOf(1000.0, 2000.0, 3000.0, 4000.0, 5000.0)
        val byRow = ThrottleHandoff.tipInsByRow(
            listOf(at(1990.0, 1.2), at(2010.0, 1.4), at(4000.0, 2.0), at(4100.0, 2.2), at(3900.0, 2.4), at(5000.0, 1.0)),
            axis,
        )
        val within = ThrottleHandoff.within(axis, byRow, TipIn::ratio, arrayOf(1.5, 1.6, 2.1, 2.1, 1.9))
        // 1000 and 5000 are outside the measured rows (one tip-in measures nothing): the steady ratio.
        // 2000: median 1.3. 3000: half way from 1.3 to 2.2. 4000: median 2.2, never above the held 2.1.
        assertContentEquals(doubleArrayOf(1.5, 1.3, 1.75, 2.1, 1.9), within.toDoubleArray().also { round(it) })
        val unreached = ThrottleHandoff.within(axis, byRow, TipIn::ratio, arrayOf(Double.NaN, 1.6, 2.1, 2.1, 1.9))
        assertEquals(true, unreached[0].isNaN())
    }

    private fun round(values: DoubleArray) {
        for (i in values.indices) values[i] = Math.round(values[i] * 1e9) / 1e9
    }

    /** FR %LDRPLS: at the lowest rpm row neither map may reach PSPVDKUG. */
    @Test
    fun `a calculated lowest row is throttled whatever the logs or the ramp say`() {
        val pair = table("KFVPDKSD", 0x140, 3)
        val suggestion = ThrottleHandoff.suggest(pair, pair.second.xAxis, arrayOf(1.2, 1.2, 1.9), emptyList(), missing, true, writer)
        assertContentEquals(arrayOf(t, t, t, t), suggestion.map.zAxis[0])
    }

    @Test
    fun `a lowest row kept from the file has only the cells that reach PSPVDKUG throttled`() {
        val pair = table("KFVPDKSD", 0x140, 3)
        // 30802 is PSPVDKUG here: 30000 and 30801 stay, 30802 and 1.0 are throttled to 30801.
        pair.second.zAxis[0] = arrayOf(ratio(30000), ratio(30801), ratio(30802), ratio(32768))
        val found = Kfvpdksd.Companion.Pspvdkug.Found(30802)
        val suggestion = ThrottleHandoff.suggest(pair, pair.second.xAxis, arrayOf(0.0, 1.5, 1.7), listOf(0), found, false, writer)
        assertContentEquals(arrayOf(ratio(30000), ratio(30801), ratio(30801), ratio(30801)), suggestion.map.zAxis[0])
    }

    @Test
    fun `typed cells of the lowest row at or above PSPVDKUG are counted`() {
        val pair = table("KFVPDKSD", 0x140, 3)
        val limit = ThrottleHandoff.pspvdkugValue(pair.first, missing, writer)
        assertEquals(ratio(31130), limit)
        val typed = Map3d(pair.second.xAxis, pair.second.yAxis, arrayOf(arrayOf(t, ratio(31130), o, t), arrayOf(o, o, o, o), arrayOf(o, o, o, o)))
        assertEquals(2, ThrottleHandoff.lowestRowReaching(pair.first, typed, missing, writer))
    }

    /** The writer stores the nearest count: 30801.6 lies below PSPVDKUG (30802) and is stored as PSPVDKUG. */
    @Test
    fun `a cell of the lowest row that is stored as PSPVDKUG counts as reaching it`() {
        val nearest = FakeBinWriteGateway(WriteTarget.Refused("no car")).apply {
            storedValueResolver = { _, value -> ratio(Math.rint(value * 32768).toInt()) }
        }
        val found = Kfvpdksd.Companion.Pspvdkug.Found(30802)
        val pair = table("KFVPDKSD", 0x140, 3)
        pair.second.zAxis[0] = arrayOf(30801.4 / 32768, 30801.6 / 32768, ratio(30801), ratio(30000))

        assertEquals(1, ThrottleHandoff.lowestRowReaching(pair.first, pair.second, found, nearest))
        val suggestion = ThrottleHandoff.suggest(pair, pair.second.xAxis, arrayOf(0.0, 1.5, 1.7), listOf(0), found, false, nearest)
        assertContentEquals(arrayOf(30801.4 / 32768, ratio(30801), ratio(30801), ratio(30000)), suggestion.map.zAxis[0])
    }

    /**
     * An axis stored in steps of 0.05 up to the highest ratio held, 1.98: 1.2, 1.46, 1.72 and 1.98 are stored as 1.2,
     * 1.45, 1.7 and 2.0. The boost logged is compared as logged, so 1.43 opens the plate at 1.45. The last breakpoint
     * is the ratio held at 6000 rpm, so it stays throttled there although 2.0 lies above 1.98.
     */
    @Test
    fun `a coarse ratio axis moves neither the boost logged nor the last breakpoint past it`() {
        val picked = table("KFVPDKSD", 0x200, 4)
        val steady = table("KFVPDKSE", 0x300, 4)
        val coarse = log(listOf(held(1000.0, 1300.0), held(2000.0, 1500.0), held(4000.0, 1430.0), held(6000.0, 1980.0)))

        val maps = ThrottleHandoff.calculate(picked, steady, coarse, null, 0.5, missing, false, writer) { _, axis ->
            Array(axis.size) { Math.rint(axis[it] / 0.05) * 0.05 }
        }

        for (map in listOf(maps.primary.map, maps.steady!!.map)) {
            listOf(1.2, 1.45, 1.7, 2.0).forEachIndexed { i, stored -> assertEquals(stored, map.xAxis[i], 1e-9) }
            assertContentEquals(arrayOf(t, t, o, o), map.zAxis[1], "2000 rpm holds 1.5")
            assertContentEquals(arrayOf(t, o, o, o), map.zAxis[2], "4000 rpm holds 1.43")
            assertContentEquals(arrayOf(t, t, t, t), map.zAxis[3], "6000 rpm holds 1.98")
        }
    }

    @Test
    fun `CWLDRPLS switches the dynamic map off with all three bits and partly otherwise`() {
        assertNull(ThrottleHandoff.cwldrplsNote(null))
        assertNull(ThrottleHandoff.cwldrplsNote(0))
        assertEquals("CWLDRPLS 7: KFVPDKSD not used", ThrottleHandoff.cwldrplsNote(7))
        for (partly in listOf(1, 2, 4, 6)) {
            assertEquals("CWLDRPLS $partly: KFVPDKSD partly off", ThrottleHandoff.cwldrplsNote(partly))
        }
        val definition = table("CWLDRPLS", 0x300, 1).first
        val value = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(6.0)))
        assertEquals(6, ThrottleHandoff.readCwldrpls(listOf(definition to value)))
        assertNull(ThrottleHandoff.readCwldrpls(emptyList()))
    }

    @Test
    fun `a picked KFVPDKSE gets the held values and no second map`() {
        val picked = table("KFVPDKSE", 0x240, 4)
        assertNull(ThrottleHandoff.steadyBeside(picked.first, listOf(picked)))
        val maps = ThrottleHandoff.calculate(picked, null, logs, null, 0.5, missing, false, writer)
        assertMap(listOf(listOf(t, t, t, t), listOf(t, t, o, o), listOf(t, t, t, o), listOf(t, t, t, t)), maps.primary.map)
        assertNull(maps.tipInRows)
    }

    @Test
    fun `a KFVPDKSE read by guessing its layout is not calculated`() {
        val dynamic = table("KFVPDKSD", 0x140, 4).first
        val steady = table("KFVPDKSE", 0x240, 4)
        assertEquals(steady, ThrottleHandoff.steadyBeside(dynamic, listOf(steady)))
        assertNull(ThrottleHandoff.steadyBeside(dynamic, listOf(steady.first.copy(kpAddressNote = true) to steady.second)))
    }

    private fun assertMap(expected: List<List<Double>>, actual: Map3d) {
        assertEquals(expected, actual.zAxis.map { it.toList() })
    }
}
