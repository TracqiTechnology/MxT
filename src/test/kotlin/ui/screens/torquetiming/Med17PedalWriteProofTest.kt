package ui.screens.torquetiming

import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.WriteTarget
import di.MxTKoin
import domain.math.map.Map3d
import domain.model.pedal.PedalGrid
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import replay.BinPair
import replay.BinSweepPairs
import replay.RawXdf
import replay.RealCars
import replay.SweepOracles
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.torquetiming.pedal.PedalViewModel
import java.io.File
import kotlin.math.abs
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * MED17 writes from the Pedal tab, read back from the file's bytes with [RawXdf]. Maps are told apart by Bosch's names
 * in the definition, and what the monitor has to reach is worked out from the written driver maps here.
 */
@RequiresPrivateTestData
class Med17PedalWriteProofTest {
    private val cases = BinSweepPairs.all.filter { it.platform == "MED17" }
    private val stock = cases.first { it.quick }
    private val ds1 = cases.first { it.xdfPath == stock.xdfPath && "OTS" in it.label }
    private val stockFull by lazy { RealCars.corpus.single { RealCars.isBig(it) && it.label.substringBefore(",") == stock.label } }

    private class Page(val vm: PedalViewModel, val raw: RawXdf, val bin: File, private val fixture: TestCarFixture) {
        private fun grids(symbols: String): List<RawXdf.Table> {
            val name = Regex("""(?<!\w)(?:$symbols)(?!\w)""")
            return raw.tables.filter { name.containsMatchIn(it.name) || name.containsMatchIn(it.description) }
                .distinctBy { it.z.address }
        }

        val driver get() = grids("""AccPed_trqEng\w*_MAP|AccPed_tqEngDO_MAP""").filter { it.z.rows > 1 && it.z.cols > 1 }
        val monitor get() = grids("""MoF_trqEngAPP_[012]_MAP|MoX_trqEngAPP_MAP""").filter { it.z.rows > 1 && it.z.cols > 1 }
        val maxima get() = grids("""Mo[FX]_trqEngAPPMax_C""")
        val state get() = vm.uiState.value

        /** Types [change] of each cell over every driver map, by its pedal position and engine speed. */
        fun type(change: (pedal: Double, rpm: Double, value: Double) -> Double) {
            for (map in state.maps) {
                val grid = PedalGrid(map.shown)
                vm.editMap(
                    map.definition.zAxis.address,
                    grid.replaced { r, p -> change(grid.pedal[p], grid.rpm[r], grid.value(r, p)) },
                )
            }
        }

        fun write(): ByteArray {
            assertTrue(state.canWrite)
            val read = fixture.calibration.state.value.readCommit
            val target: WriteTarget = fixture.koin.get<BinWriteGateway>().writeTargetFlow.value
            vm.requestWrite(target)
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            fixture.awaitCalibrationState { it.readCommit > read && !it.isRereadPending }
            return bin.readBytes()
        }
    }

    private fun <T> withPage(dir: File, pair: BinPair, block: Page.() -> T): T =
        withPage(dir, PrivateTestData.file(pair.xdfPath), PrivateTestData.file(pair.binPath), block)

    private fun <T> withPage(dir: File, definition: File, bin: File, block: Page.() -> T): T {
        dir.mkdirs()
        val xdf = definition.copyTo(File(dir, "definition.xdf"))
        val source = bin.copyTo(File(dir, "source.bin"))
        return TestCarFixture.unconfined().use { fixture ->
            val opened = fixture.openCar(EcuPlatform.MED17, bin = source, xdf = xdf, openDraft = true)
            val raw = RawXdf(xdf)
            raw.tables.firstOrNull { Regex("""(?<!\w)KFMIRL(?!\w)""").containsMatchIn("${it.name} ${it.description}") }?.let { listed ->
                fixture.calibration.state.value.tables.firstOrNull { it.first.zAxis.address == listed.z.address }
                    ?.let { fixture.calibration.selectMap(CalibrationMapSlot.KFMIRL, it.first) }
            }
            val context = CarContext.forCar(checkNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context)
            try {
                val vm = scope.get<PedalViewModel> { parametersOf(context) }
                Page(vm, raw, checkNotNull(opened.draft).binFile, fixture).block()
            } finally {
                scope.close()
            }
        }
    }

    private fun ranges(tables: List<RawXdf.Table>) = tables.flatMap { it.z.bytes!!.toList() }.toSet()

    /** The most any driver map asks for at this monitor breakpoint. */
    private fun Page.asked(bin: ByteArray, pedal: Double, rpm: Double) = driver.maxOf { it.at(bin, pedal, rpm) }

    private fun assertOnlyRaised(tables: List<RawXdf.Table>, before: ByteArray, after: ByteArray) {
        for (table in tables) {
            val from = table.z.values(before).flatten()
            val to = table.z.values(after).flatten()
            assertTrue(from.indices.all { to[it] >= from[it] }, "a cell of ${table.symbol} went down")
        }
    }

    /**
     * Every monitor variant the definition holds reaches, within its stored step, what the driver maps now ask for, and
     * is left alone where they ask for no more than before. Returns how many of its cells changed.
     */
    private fun Page.assertMonitorFollows(before: ByteArray, after: ByteArray): Int {
        var changed = 0
        for (table in monitor) {
            val speeds = table.speedAxis(before).values(before).flatten()
            val pedals = table.otherAxis(before).values(before).flatten()
            val onX = table.speedAxis(before) === table.x
            val old = table.z.values(before)
            val new = table.z.values(after)
            val step = table.z.oneCount(before)
            for ((s, speed) in speeds.withIndex()) for ((p, pedal) in pedals.withIndex()) {
                val (row, column) = if (onX) p to s else s to p
                // The last pedal point is what the monitor reads at 100 % too.
                val position = if (p == pedals.lastIndex) 100.0 else pedal
                val asked = asked(after, position, speed)
                if (asked > asked(before, position, speed) + 1e-6) {
                    assertTrue(new[row][column] >= asked - step - 1e-6, "${table.symbol} falls short at $pedal % $speed rpm")
                } else {
                    assertEquals(old[row][column], new[row][column], "${table.symbol} moved at $pedal % $speed rpm")
                }
                if (new[row][column] != old[row][column]) changed++
            }
        }
        return changed
    }

    private fun Page.assertUntouched(case: String) {
        assertEquals(driver.size, state.maps.size, case)
        assertEquals(state.maps.size, state.maps.map { it.label }.toSet().size, "two maps go by one label: $case")
        assertEquals(emptyList(), state.notices, case)
        assertFalse(state.tickOffered, case)
        assertFalse(state.canWrite, case)
        assertTrue(state.maps.all { it.changed.isEmpty() }, case)
    }

    @Test
    fun `untouched files on DS1 definitions open with a map per driver map, no count, no tick and nothing to write`(
        @TempDir dir: File,
    ) {
        for ((index, pair) in listOf(stock, ds1).withIndex()) {
            withPage(File(dir, "case-$index"), pair) { assertUntouched("case $index") }
        }
    }

    @Test
    @Tag("internal-fixture")
    fun `an untouched full definition opens with no count, no tick and nothing to write`(@TempDir dir: File) =
        withPage(dir, stockFull) { assertUntouched("full") }

    @Test
    @Tag("internal-fixture")
    fun `a raise on a full definition takes every monitor variant and a passed maximum with it and lowers nothing`(
        @TempDir dir: File,
    ) = withPage(dir, stockFull) {
        val before = bin.readBytes()
        assertEquals(4, monitor.size, "a full definition holds the extended monitor's map and three variants")
        assertEquals(2, maxima.size)
        type { _, _, value -> value * 1.15 }
        assertTrue(state.tickOffered)
        assertTrue(state.tickOn, "comes on by itself when a cell asks for more than before")
        val after = write()

        val changed = SweepOracles.nonChecksumChangedOffsets(before, after)
        assertTrue(changed.all { it in ranges(driver + monitor + maxima) }, "bytes changed elsewhere")
        assertOnlyRaised(driver + monitor + maxima, before, after)
        assertTrue(assertMonitorFollows(before, after) > 0)
        for (table in monitor) assertTrue(changed.any { it in table.z.bytes!! }, "${table.symbol} was not written")

        val extended = monitor.single { "MoX_" in it.name + it.description }
        val pedals = extended.otherAxis(after).values(after).flatten()
        val onX = extended.speedAxis(after) === extended.x
        val values = extended.z.values(after)
        val top = if (onX) values.last().max() else values.maxOf { it.last() }
        assertTrue(pedals.last() > 90.0)
        for (maximum in maxima) {
            val old = maximum.z.values(before).single().single()
            val new = maximum.z.values(after).single().single()
            if (top > old) assertTrue(abs(new - top) <= maximum.z.oneCount(before), "${maximum.symbol} is not the full-pedal value")
            else assertEquals(old, new)
        }
        assertTrue(maxima.any { maximum -> changed.any { it in maximum.z.bytes!! } }, "the raise passes a maximum")
        assertTrue(state.title == "Pedal maps", "nothing left to write: ${state.title}")
    }

    @Test
    @Tag("internal-fixture")
    fun `with full pedal unchanged neither maximum is written`(@TempDir dir: File) = withPage(dir, stockFull) {
        val before = bin.readBytes()
        type { pedal, _, value -> if (pedal < 40.0) value * 1.15 else value }
        assertTrue(state.tickOn)
        val after = write()
        assertTrue(assertMonitorFollows(before, after) > 0)
        for (maximum in maxima) assertContentEquals(
            before.sliceArray(maximum.z.bytes!!), after.sliceArray(maximum.z.bytes!!), maximum.symbol,
        )
    }

    @Test
    @Tag("internal-fixture")
    fun `unticked, the count covers every monitor cell the tick would write`(@TempDir dir: File) = withPage(dir, stockFull) {
        val before = bin.readBytes()
        type { _, _, value -> value * 1.15 }
        vm.setTick(false)
        val notice = state.notices.single { it.startsWith("Torque monitor not raised at ") }
        val counted = Regex("""\d+""").find(notice)!!.value.toInt()
        vm.setTick(true)
        assertTrue(state.notices.none { it.startsWith("Torque monitor") })
        val after = write()
        val maximaWritten = maxima.count { it.z.values(before) != it.z.values(after) }
        assertEquals(assertMonitorFollows(before, after) + maximaWritten, counted)
    }

    @Test
    fun `a Boost from under the pedal axis is not taken`(@TempDir dir: File) = withPage(dir, ds1) {
        // Only one map applied, one whose pedal axis starts above 0 %: the knob stands on its line.
        val bytes = bin.readBytes()
        val starts = state.maps.associate { map ->
            map.definition.zAxis.address to
                driver.single { it.z.address == map.definition.zAxis.address }.otherAxis(bytes).values(bytes).flatten().first()
        }
        val (only, start) = starts.entries.first { it.value > 0.5 }.toPair()
        for (address in starts.keys) if (address != only) vm.setApplies(address, false)
        val knob = state.boostFrom.first()
        vm.setBoostFrom(knob.rpm, (start / 2).toString())
        assertEquals(knob, state.boostFrom.first())
        assertFalse(state.canWrite)
    }

    @Test
    fun `the band counts the maps a raised Boost from cannot move`(@TempDir dir: File) = withPage(dir, ds1) {
        val before = state.maps
        for (knob in state.boostFrom) vm.setBoostFrom(knob.rpm, (knob.value * 1.4).toString())
        assertTrue(state.boostFrom.any { it.typed })
        // What stayed: a speed of a map that asks for boost, from 1250 rpm up, whose curve is the file's still.
        var stayed = 0
        for ((index, map) in state.maps.withIndex()) {
            val now = PedalGrid(map.shown)
            val was = PedalGrid(before[index].shown)
            for (r in now.rpm.indices) {
                val asks = now.pedal.indices.any { now.tableCell(r, it) in map.line }
                if (now.rpm[r] >= 1250.0 && asks && now.curve(r).contentEquals(was.curve(r))) stayed++
            }
        }
        assertTrue(stayed > 0, "the case needs a map whose line would pass the end of the pedal")
        assertTrue("Boost from not moved at $stayed points" in state.notices, "${state.notices}, $stayed stayed")
    }

    /**
     * The 404E normal definition, whose stock driver maps already ask for more at full pedal than the monitor's map holds: a
     * change under full pedal must not lift that, although the monitor's last pedal point lies just short of 100 %.
     */
    @Test
    fun `with full pedal unchanged a DS1 definition writes neither maximum`(@TempDir dir: File) = withPage(
        dir, File("example/med17/404E/404E_normal.xdf"), File("example/med17/404E/MED17_1_62_STOCK.bin"),
    ) {
        val before = bin.readBytes()
        for (knob in state.boostFrom.drop(1).take(3)) vm.setBoostFrom(knob.rpm, "30")
        vm.setResponse("20")
        assertTrue(state.tickOn)
        val after = write()
        assertTrue(assertMonitorFollows(before, after) > 0)
        assertEquals(2, maxima.size)
        for (maximum in maxima) assertContentEquals(
            before.sliceArray(maximum.z.bytes!!), after.sliceArray(maximum.z.bytes!!), maximum.symbol,
        )
        for (table in monitor) assertEquals(fullPedalColumn(table, before), fullPedalColumn(table, after), table.symbol)
    }

    /** The monitor map's values at its last pedal point, by engine speed. */
    private fun fullPedalColumn(table: RawXdf.Table, bin: ByteArray): List<Double> {
        val values = table.z.values(bin)
        return if (table.speedAxis(bin) === table.x) values.last() else values.map { it.last() }
    }

    @Test
    fun `a DS1 definition writes the monitor variant it lists`(@TempDir dir: File) = withPage(dir, ds1) {
        val before = bin.readBytes()
        assertTrue(monitor.isNotEmpty())
        type { _, _, value -> value * 1.15 }
        assertTrue(state.tickOn)
        val after = write()
        val changed = SweepOracles.nonChecksumChangedOffsets(before, after)
        assertTrue(changed.all { it in ranges(driver + monitor + maxima) })
        assertOnlyRaised(driver + monitor + maxima, before, after)
        assertTrue(assertMonitorFollows(before, after) > 0)
        for (table in monitor) assertTrue(changed.any { it in table.z.bytes!! }, "${table.symbol} was not written")
    }

    @Test
    @Tag("internal-fixture")
    fun `full pedal stretches the maps it applies to and leaves an unticked map byte for byte`(@TempDir dir: File) =
        withPage(dir, stockFull) {
            val before = bin.readBytes()
            val normalization = raw.tables.first { "MDNORM" in it.name + " " + it.description }.z.values(before).single().single()
            val first = state.maps.first()
            val left = driver.single { it.z.address == first.definition.zAxis.address }
            vm.setApplies(first.definition.zAxis.address, false)
            val share = checkNotNull(state.fullPedal).toDouble() + 5.0
            vm.setFullPedal(share.toString())
            vm.setTick(false)
            val after = write()

            assertContentEquals(before.sliceArray(left.z.bytes!!), after.sliceArray(left.z.bytes!!))
            assertTrue(SweepOracles.nonChecksumChangedOffsets(before, after).all { it in ranges(driver) })
            val wanted = share / 100.0 * normalization
            var reached = 0
            for (table in driver.filter { it.z.address != left.z.address }) {
                val speeds = table.speedAxis(before).values(before).flatten()
                val onX = table.speedAxis(before) === table.x
                val old = table.z.values(before)
                val new = table.z.values(after)
                val step = table.z.oneCount(before)
                for ((s, speed) in speeds.withIndex()) {
                    val was = if (onX) old.last()[s] else old[s].last()
                    val now = if (onX) new.last()[s] else new[s].last()
                    if (abs(now - wanted) <= step) reached++ else assertEquals(was, now, "${table.symbol} at $speed rpm")
                    if (speed < 1250.0) assertEquals(was, now, "${table.symbol} at $speed rpm is below the knobs")
                }
            }
            assertTrue(reached > 0)
        }
}
