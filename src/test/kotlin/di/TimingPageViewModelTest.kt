package di

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.kfzw.KfzwKnockCell
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private typealias Table = Pair<TableDefinition, Map3d>

/** What the timing page keeps, drops and writes, on made-up maps whose cells are told apart by hand. */
@OptIn(ExperimentalCoroutinesApi::class)
class TimingPageViewModelTest {

    private val load = arrayOf(50.0, 100.0, 150.0)
    private val rpm = arrayOf(2000.0, 5000.0)
    private val atRest = arrayOf(arrayOf(24.0, 18.0, 12.0), arrayOf(28.0, 20.0, 14.0))
    private val switched = arrayOf(arrayOf(21.0, 15.0, 9.0), arrayOf(25.0, 17.0, 11.0))

    /** A 2 x 3 map; the ones that share [axes] stand on the same breakpoints in the file. */
    private fun table(name: String, cells: Array<Array<Double>>, z: Int, axes: Int = 0x100, load: Array<Double> = this.load): Table =
        fakeTableDef(name, name, "deg", rows = 2, cols = 3, xAddress = axes, yAddress = axes + 0x10, zAddress = z) to Map3d(load, rpm, cells)

    private val kfmiop = table("KFMIOP", arrayOf(arrayOf(30.0, 60.0, 85.0), arrayOf(32.0, 62.0, 88.0)), z = 0x220, axes = 0x200)
    private val scalarKfmiop: Table = fakeTableDef("KFMIOP", "Scalar", "%", rows = 1, cols = 1) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(150.0)))

    private class Page(val scope: TestScope, val cal: FakeCalibrationRepository, val writer: FakeBinWriteGateway, val logs: FakeLogSessionRepository) {
        fun written(name: String): Map3d = writer.writtenBatches.last().second.single { it.first.tableName == name }.second
    }

    private inline fun page(tmp: File, slot: CalibrationMapSlot, family: EcuPlatform, vararg tables: Table, crossinline check: Page.(ui.screens.torquetiming.TorqueTimingViewModel) -> Unit) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables.toList(), tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin))
        cal.assignSlot(slot, tables[0])
        cal.assignSlot(CalibrationMapSlot.KFMIOP, tables.last())
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft(carId = "car-1", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)))
        val (torqueDefinition, torqueMap) = tables.last()
        if (family == EcuPlatform.MED17 && torqueMap.xAxis.isEmpty()) {
            val existingRange = writer.encodableRangeResolver
            writer.encodableRangeResolver = { axis ->
                if (axis == torqueDefinition.zAxis) 0.0..600.0 else existingRange(axis)
            }
        }
        val logs = FakeLogSessionRepository()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, logsFactory = { logs }))
        )
        try {
            val ctx = CarContext.forPlatform(family)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "timing-page")
            Page(this, cal, writer, logs).check(scope.get<ui.screens.torquetiming.TorqueTimingViewModel> { parametersOf(ctx) })
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    private fun Map3d.typed(row: Int, column: Int, value: Double) = Map3d(this).also { it.zAxis[row][column] = value }
    private fun Map3d?.cells() = this!!.zAxis.map { it.toList() }
    private fun Array<Array<Double>>.cells() = map { it.toList() }
    private fun flat(value: Double) = Map3d(load, rpm, Array(2) { Array(3) { value } })

    /** Knock of [retard] degrees in the cell at 5000 rpm and 150 % load. */
    private fun knock(retard: Double) = KfzwKnockOverlayResult(
        rpmOnXAxis = false, xAxis = load.toDoubleArray(), yAxis = rpm.toDoubleArray(),
        cells = Array(2) { r -> Array(3) { c -> if (r == 1 && c == 2) KfzwKnockCell(5000.0, 150.0, 5, 5, retard, retard, null, retard) else KfzwKnockCell(rpm[r], load[c], 0, 0, 0.0, 0.0, null, 0.0) } },
        totalSamples = 5, knockEventSamples = 5, maxKrObservedDeg = retard, affectedCellCount = 1
    )

    // ── The maps for the two cam positions ────────────────────────────────

    @Test
    fun `paste and reset on KFZW2 leave KFZW alone`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, table("KFZW", atRest, 0x120), table("KFZW2", switched, 0x140), kfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            vm.updateSingleCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            vm.showSwitched(true)
            assertNull(vm.pasteSingleMap(flat(5.0)))
            assertEquals(flat(5.0).cells(), vm.uiState.value.switched!!.output.cells())
            assertEquals(listOf(30.0, 18.0, 12.0), vm.uiState.value.outputKfzw.cells()[0], "KFZW keeps what was typed")
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(flat(5.0).cells(), written("KFZW2").cells())
            assertEquals(listOf(30.0, 18.0, 12.0), written("KFZW").cells()[0])

            vm.resetSingle()
            assertEquals(switched.cells(), vm.uiState.value.switched!!.output.cells())
            assertEquals(30.0, vm.uiState.value.outputKfzw.cells()[0][0], "Reset is for the map that is shown")
            vm.showSwitched(false)
            assertNull(vm.pasteSingleMap(flat(6.0)))
            vm.resetSingle()
            assertEquals(atRest.cells(), vm.uiState.value.outputKfzw.cells(), "Reset takes a pasted map back")
        }

    @Test
    fun `paste and reset on KFZWOP2 leave KFZWOP alone`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZWOP, EcuPlatform.ME7, table("KFZWOP", atRest, 0x120), table("KFZWOP2", switched, 0x140), kfmiop) { ttVm ->
            val vm = ttVm.kfzwop!!
            vm.updateCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            vm.showSwitched(true)
            assertNull(vm.pasteMap(flat(5.0)))
            assertEquals(flat(5.0).cells(), vm.uiState.value.switched!!.output.cells())
            assertEquals(listOf(30.0, 18.0, 12.0), vm.uiState.value.outputKfzwop.cells()[0])
            vm.resetShown()
            assertEquals(switched.cells(), vm.uiState.value.switched!!.output.cells())
            assertEquals(30.0, vm.uiState.value.outputKfzwop.cells()[0][0])
            vm.showSwitched(false)
            assertNull(vm.pasteMap(flat(6.0)))
            vm.resetShown()
            assertEquals(atRest.cells(), vm.uiState.value.outputKfzwop.cells())
        }

    // ── What the edits belong to ──────────────────────────────────────────

    @Test
    fun `typed timing does not go to another map that holds the same values`(@TempDir tmp: File) {
        val other = table("KFZW copy", atRest, 0x920, axes = 0x900)
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, table("KFZW", atRest, 0x120), other, kfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            vm.updateSingleCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            vm.selectKfzwMap(other.first)
            assertEquals("KFZW copy", vm.uiState.value.kfzwMapName)
            assertEquals(atRest.cells(), vm.uiState.value.outputKfzw.cells())
        }
        page(tmp, CalibrationMapSlot.KFZWOP, EcuPlatform.ME7, table("KFZWOP", atRest, 0x120), other, kfmiop) { ttVm ->
            val vm = ttVm.kfzwop!!
            vm.updateCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            vm.selectKfzwopMap(other.first)
            assertEquals("KFZW copy", vm.uiState.value.kfzwopMapName)
            assertEquals(atRest.cells(), vm.uiState.value.outputKfzwop.cells())
        }
    }

    @Test
    fun `typed timing stays when the open revision is read again and goes when another one opens`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, table("KFZW", atRest, 0x120), kfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            val calculated = vm.uiState.value.outputKfzw.cells()[0][0]
            vm.updateSingleCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            cal.updateState { it.copy(tables = it.tables.toList()) }
            assertEquals(30.0, vm.uiState.value.outputKfzw.cells()[0][0])

            val other = File(tmp, "r2.bin").apply { writeBytes(ByteArray(64)) }
            cal.updateState { it.copy(binFile = other, mapSource = other) }
            assertEquals(calculated, vm.uiState.value.outputKfzw.cells()[0][0], "the same maps, in another revision")
        }

    @Test
    fun `cells typed for a MED17 mode do not go into another file's map`(@TempDir tmp: File) {
        val native = table("Opt model ref ignition", atRest, 0x120, axes = 0x100)
        val gdi = table("Opt model ref ignition BDE op", switched, 0x180, axes = 0x160)
        page(tmp, CalibrationMapSlot.KFZWOP, EcuPlatform.MED17, native, gdi, kfmiop) { ttVm ->
            val vm = ttVm.kfzwop!!
            fun output(mode: String) = vm.uiState.value.med17ModeOutputs.getValue(mode).second.zAxis[0][0]
            fun openFile(vararg maps: Table) {
                val file = File(tmp, "r${cal.state.value.binFile!!.name.filter(Char::isDigit).toInt() + 1}.bin").apply { writeBytes(ByteArray(64)) }
                cal.updateState { it.copy(tables = maps.toList() + kfmiop, binFile = file, mapSource = file) }
                cal.assignSlot(CalibrationMapSlot.KFZWOP, maps.single { it.first == vm.uiState.value.kfzwopPair!!.first })
            }
            vm.updateCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            vm.selectMed17Mode("GDI", gdi.first)
            vm.updateCalculated(vm.uiState.value.calculated!!.typed(0, 0, 31.0))
            openFile(native, gdi)
            assertEquals(listOf(30.0, 31.0), listOf("Native", "GDI").map(::output), "a draft of the same revision")

            openFile(native.first to flat(10.0), gdi)
            assertEquals(listOf(10.0, 31.0), listOf("Native", "GDI").map(::output), "Native is another map now")
            openFile(native.first to flat(10.0), gdi.first to flat(11.0))
            assertEquals(listOf(10.0, 11.0), listOf("Native", "GDI").map(::output))
            nothingToWrite(ttVm)
        }
    }

    @Test
    fun `the file's rpm axis typed back after a paste is the axis that is written`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, table("KFZW", atRest, 0x120), kfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            // Rows of 10 and 20 degrees at 3000 and 5000 rpm.
            assertNull(vm.pasteSingleMap(Map3d(load, arrayOf(3000.0, 5000.0), arrayOf(Array(3) { 10.0 }, Array(3) { 20.0 }))))
            vm.updateSingleYAxis(arrayOf(arrayOf(4000.0, 5000.0)))
            assertEquals(listOf(15.0, 20.0), vm.uiState.value.outputKfzw.cells().map { it[0] }, "4000 rpm is halfway")
            vm.updateSingleYAxis(arrayOf(rpm.copyOf()))
            assertEquals(rpm.toList(), vm.uiState.value.outputKfzw!!.yAxis.toList())
            vm.updateSingleCalculated(vm.uiState.value.calculated!!.typed(0, 0, 30.0))
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(rpm.toList(), written("KFZW").yAxis.toList())
        }

    // ── Knock ─────────────────────────────────────────────────────────────

    @Test
    fun `knock is not taken out while the logs are being read again`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, table("KFZW", atRest, 0x120), kfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            logs.nextKfzwKnockOverlay = knock(3.0)
            vm.refreshKnockOverlay(listOf(File("pull.csv")))
            scope.advanceUntilIdle()
            assertTrue(vm.uiState.value.canApplyKnock)

            val gate = CompletableDeferred<Unit>()
            logs.suspendGate = gate
            logs.nextKfzwKnockOverlay = knock(4.5)
            vm.setKnockMarginFactor(1.25)
            assertFalse(vm.uiState.value.canApplyKnock, "what is there was worked out with the other margin")
            vm.applyKnockRetard()
            assertEquals(atRest.cells(), vm.uiState.value.outputKfzw.cells())

            gate.complete(Unit)
            scope.advanceUntilIdle()
            assertTrue(vm.uiState.value.canApplyKnock)
            vm.applyKnockRetard()
            assertEquals(14.0 - 4.5, vm.uiState.value.outputKfzw.cells()[1][2])
            vm.resetSingle()
            assertEquals(atRest.cells(), vm.uiState.value.outputKfzw.cells(), "Reset puts the knock back too")
            assertNull(vm.uiState.value.knockAppliedNote)
        }

    @Test
    fun `knock found for KFZW alone is not used once the definition brings KFZW2`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, table("KFZW", atRest, 0x120), kfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            logs.nextKfzwKnockOverlay = knock(3.0)
            vm.refreshKnockOverlay(listOf(File("pull.csv")))
            scope.advanceUntilIdle()
            val second = table("KFZW2", switched, 0x140)
            cal.updateState { it.copy(tables = it.tables + second, tableDefinitions = it.tableDefinitions + second.first) }
            assertNotNull(vm.uiState.value.switched)
            assertFalse(vm.uiState.value.canApplyKnock, "the logs were not told apart by the cam")
        }

    // ── DS1's switch maps ─────────────────────────────────────────────────

    private val gas = table("KFZW Gas 0", atRest, 0x320, axes = 0x300)
    private val ethanol = table("KFZW Ethanol 0", switched, 0x420, axes = 0x400)

    private fun switchPage(tmp: File, vararg maps: Table, check: Page.(KfzwViewModel) -> Unit) =
        switchTorquePage(tmp, *maps) { check(it.kfzw!!) }

    private fun switchTorquePage(tmp: File, vararg maps: Table, check: Page.(ui.screens.torquetiming.TorqueTimingViewModel) -> Unit) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.MED17, *maps, scalarKfmiop) { ttVm ->
            val vm = ttVm.kfzw!!
            cal.replaceAllKfzwSwitchMaps(maps.map { it.first })
            assertTrue(vm.uiState.value.useMultiSwitchMode)
            check(ttVm)
        }

    private val ds1Name = "Ignition GDI ex cam control/std valve lift (MAIN)"
    private val ds1Gas = table("$ds1Name Gasoline 0", atRest, 0x320, axes = 0x300)
    private val ds1Ethanol = table("$ds1Name Ethanol 0", switched, 0x420, axes = 0x400)

    @Test
    fun `ds1 knock is pulled from the cells of the load axis being written`(@TempDir tmp: File) = switchTorquePage(tmp, ds1Gas, ds1Ethanol) { ttVm ->
        val vm = ttVm.kfzw!!
        vm.updateSwitchTargetMaxLoad("300") // the load axis 50, 100, 150 becomes 50, 175, 300
        val before = vm.uiState.value.switchOutputs.getValue(0).second
        assertEquals(300.0, before.xAxis.last(), 1e-9)
        // Knock at 80 % load: nearest 100 % on the file's axis (column 1), nearest 50 % on the one written (column 0).
        val log = File(tmp, "ds1.csv").apply {
            writeText(
                "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%),Ignition Blend(blendignition)(%)\n" +
                    (0 until 10).joinToString("") { "${it / 10.0},5000,80,-3,0,10,0\n" }
            )
        }
        vm.refreshKnockOverlay(listOf(log))
        scope.advanceUntilIdle()
        ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
        ttVm.requestWrite()
        assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

        val after = written("$ds1Name Gasoline 0")
        assertEquals(before.zAxis[1][0] - 3.0, after.zAxis[1][0], 1e-9, "the cell the knock was logged in")
        assertEquals(before.zAxis[1][1], after.zAxis[1][1], 1e-9)
    }

    private val ds1Gas2 = table("$ds1Name Gasoline 2", atRest, 0x520, axes = 0x500)

    /** A pull at 5000 rpm and 100 % load with 3 degrees of knock, run on map switch position [switch]. */
    private fun ds1Pull(tmp: File, switch: Int) = File(tmp, "switch$switch.csv").apply {
        writeText(
            "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%),Ignition Blend(blendignition)(%)\n" +
                (0 until 10).joinToString("") { "${it / 10.0},5000,100,-3,$switch,10,0\n" }
        )
    }

    /** The switch positions the picker shows ticked. */
    private fun KfzwViewModel.ticked() = uiState.value.run { selectedKnockSwitches.ifEmpty { loggedDs1Switches.toSet() } }

    @Test
    fun `ds1 knock from replaced logs goes to the switch they ran on, not the one the old logs ran on`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            vm.refreshKnockOverlay(listOf(ds1Pull(tmp, 0)))
            scope.advanceUntilIdle()
            assertEquals(setOf(0), vm.ticked())
            vm.refreshKnockOverlay(listOf(ds1Pull(tmp, 2)))
            scope.advanceUntilIdle()
            assertEquals(setOf(2), vm.ticked())
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            assertEquals(listOf("$ds1Name Gasoline 2"), writer.writtenBatches.last().second.map { it.first.tableName })
            assertEquals(listOf(28.0, 17.0, 14.0), written("$ds1Name Gasoline 2").cells()[1])
        }

    @Test
    fun `a switch ticked for one set of logs stays while they are read again and is dropped with them`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            val first = listOf(ds1Pull(tmp, 0))
            vm.refreshKnockOverlay(first)
            scope.advanceUntilIdle()
            vm.toggleKnockSwitch(2)
            scope.advanceUntilIdle()
            assertEquals(setOf(0, 2), vm.ticked())
            // A reread of the same logs, and the moment in which the page has none yet.
            vm.refreshKnockOverlay(emptyList())
            vm.refreshKnockOverlay(first)
            scope.advanceUntilIdle()
            assertEquals(setOf(0, 2), vm.ticked())

            vm.refreshKnockOverlay(listOf(ds1Pull(tmp, 4)))
            scope.advanceUntilIdle()
            assertEquals(setOf(4), vm.ticked())
        }

    /** A scalar KFMIOP past the end of the timing maps' load axis, as a DS1 torque limit is. */
    private val torqueLimit: Table = fakeTableDef("KFMIOP", "Scalar", "%", rows = 1, cols = 1) to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(465.0)))

    private fun Page.nothingToWrite(ttVm: ui.screens.torquetiming.TorqueTimingViewModel) {
        for (pill in ui.screens.torquetiming.TorqueTimingPill.entries) {
            ttVm.selectPill(pill)
            scope.advanceUntilIdle()
            ttVm.requestWrite()
            scope.advanceUntilIdle()
            assertTrue(ttVm.uiState.value.pendingWrite == null, "$pill has something to write: ${ttVm.uiState.value.pendingWrite}")
        }
    }

    @Test
    fun `a single-value KFMIOP moves no timing axis until it is changed`(@TempDir tmp: File) {
        val kfzw = table("KFZW", atRest, 0x120)
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.ME7, kfzw, torqueLimit) { ttVm ->
            val vm = ttVm.kfzw!!
            scope.advanceUntilIdle()
            assertEquals(load.toList(), vm.uiState.value.outputKfzw!!.xAxis.toList(), "opened on the file's load axis")
            nothingToWrite(ttVm)

            ttVm.updateEditedScalarValue("300")
            scope.advanceUntilIdle()
            assertEquals(300.0, vm.uiState.value.outputKfzw!!.xAxis.last(), 1e-9, "a changed scalar is their load target")
        }
    }

    @Test
    fun `a target leaves a load axis that two timing maps read with different lengths, and KFMIOP is still written`(@TempDir tmp: File) {
        // One definition of an MED9 reads the 12 points of an axis with 11 for KFZWOP: each map would follow the target
        // by its own calculation into the same bytes.
        val kfzwop = table("KFZWOP", atRest, 0x120)
        val longer = arrayOf(50.0, 100.0, 150.0, 170.0)
        val kfzw: Table = fakeTableDef("KFZW", "KFZW", "deg", rows = 2, cols = 4, xAddress = 0x100, yAddress = 0x110, zAddress = 0x140) to
            Map3d(longer, rpm, Array(2) { Array(4) { 10.0 } })
        page(tmp, CalibrationMapSlot.KFZWOP, EcuPlatform.ME7, kfzwop, kfzw, torqueLimit) { ttVm ->
            cal.assignSlot(CalibrationMapSlot.KFZW, kfzw)
            scope.advanceUntilIdle()
            ttVm.updateEditedScalarValue("300")
            scope.advanceUntilIdle()
            assertEquals(load.toList(), ttVm.kfzwop!!.uiState.value.outputKfzwop!!.xAxis.toList())
            assertEquals(longer.toList(), ttVm.kfzw!!.uiState.value.outputKfzw!!.xAxis.toList())

            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertTrue("KFZWOP reads it with 3 points and KFZW with 4" in pending.toString(), pending.toString())
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(listOf("KFMIOP"), writer.writtenBatches.last().second.map { it.first.tableName })
        }
    }

    @Test
    fun `a load axis in a timing map that nobody typed and KFMIOP did not bring is not written`(@TempDir tmp: File) {
        val kfzwop = table("KFZWOP", atRest, 0x120, axes = 0x300)
        val kfzw = table("KFZW", atRest, 0x140)
        page(tmp, CalibrationMapSlot.KFZWOP, EcuPlatform.ME7, kfzwop, kfzw, kfmiop) { ttVm ->
            cal.assignSlot(CalibrationMapSlot.KFZW, kfzw)
            scope.advanceUntilIdle()
            // What a target taken back too late leaves behind: a stretched axis, with KFMIOP as the file has it.
            ttVm.kfzwop!!.applyTargetLoad(180.0)
            ttVm.kfzw!!.applyTargetLoad(180.0)
            scope.advanceUntilIdle()
            nothingToWrite(ttVm)

            ttVm.kfzwop!!.applyTargetLoad(180.0)
            ttVm.kfzwop!!.updateCalculated(Map3d(load, rpm, atRest).typed(0, 0, 30.0))
            scope.advanceUntilIdle()
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(listOf("KFZWOP"), writer.writtenBatches.last().second.map { it.first.tableName })
            assertEquals(load.toList(), written("KFZWOP").xAxis.toList())
            assertEquals(30.0, written("KFZWOP").zAxis[0][0])
        }
    }

    @Test
    fun `ds1 switch maps stand on the file's axis under a single-value KFMIOP, and knock moves none`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.MED17, ds1Gas, ds1Ethanol, torqueLimit) { ttVm ->
            val vm = ttVm.kfzw!!
            cal.replaceAllKfzwSwitchMaps(listOf(ds1Gas.first, ds1Ethanol.first))
            scope.advanceUntilIdle()
            assertEquals(load.toList(), vm.uiState.value.switchOutputs.getValue(0).second.xAxis.toList(), "opened on the file's load axis")
            nothingToWrite(ttVm)

            readKnock(vm, ds1Pull(tmp, 0))
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(listOf("$ds1Name Gasoline 0"), writer.writtenBatches.last().second.map { it.first.tableName })
            val written = written("$ds1Name Gasoline 0")
            assertEquals(load.toList(), written.xAxis.toList(), "a knock write moves no axis")
            assertEquals(listOf(atRest[0].toList(), listOf(28.0, 17.0, 14.0)), written.cells())

            ttVm.updateMed17MaxLoad("300")
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, true)
            scope.advanceUntilIdle()
            assertEquals(300.0, vm.uiState.value.switchOutputs.getValue(0).second.xAxis.last(), 1e-9, "a changed scalar is their load target")
        }

    @Test
    fun `ds1 knock is not written on the load axis of a KFMIOP target that is not written itself`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.MED17, ds1Gas, ds1Ethanol, torqueLimit) { ttVm ->
            val vm = ttVm.kfzw!!
            cal.replaceAllKfzwSwitchMaps(listOf(ds1Gas.first, ds1Ethanol.first))
            ttVm.updateMed17MaxLoad("300")
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, true)
            scope.advanceUntilIdle()
            readKnock(vm, ds1Pull(tmp, 0))
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite, "the switch map would go to the new load axis alone")

            ttVm.updateMed17MaxLoad("465")
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, false)
            scope.advanceUntilIdle()
            readKnock(vm, ds1Pull(tmp, 0))
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val written = written("$ds1Name Gasoline 0")
            assertEquals(load.toList(), written.xAxis.toList())
            assertEquals(listOf(atRest[0].toList(), listOf(28.0, 17.0, 14.0)), written.cells())
        }

    @Test
    fun `a load axis typed on the switch maps after the target stays when one of them is removed`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.MED17, gas, ethanol, torqueLimit) { ttVm ->
            val vm = ttVm.kfzw!!
            cal.replaceAllKfzwSwitchMaps(listOf(gas.first, ethanol.first))
            ttVm.updateMed17MaxLoad("300")
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, true)
            scope.advanceUntilIdle()
            val typed = arrayOf(60.0, 120.0, 250.0)
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KFZW)
            ttVm.updateActiveLoadAxis(arrayOf(typed.copyOf()))

            vm.removeSwitchMap(1)
            scope.advanceUntilIdle()
            assertEquals(listOf(typed.toList()), vm.uiState.value.switchOutputs.values.map { it.second.xAxis.toList() })

            ttVm.updateMed17MaxLoad("320")
            scope.advanceUntilIdle()
            assertEquals(typed.toList(), vm.uiState.value.switchOutputs.getValue(0).second.xAxis.toList())
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, false)
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, true)
            scope.advanceUntilIdle()
            assertEquals(320.0, vm.uiState.value.switchOutputs.getValue(0).second.xAxis.last(), 1e-9, "a new target is followed again")
        }

    @Test
    fun `the switch map that comes first after another is removed stands on the target's load axis`(@TempDir tmp: File) =
        page(tmp, CalibrationMapSlot.KFZW, EcuPlatform.MED17, gas, ethanol, torqueLimit) { ttVm ->
            val vm = ttVm.kfzw!!
            cal.replaceAllKfzwSwitchMaps(listOf(gas.first, ethanol.first))
            ttVm.updateMed17MaxLoad("300")
            ttVm.setMed17TorqueTick(ui.screens.torquetiming.med17.Med17TorqueTick.IGNITION, true)
            scope.advanceUntilIdle()
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KFZW)
            ttVm.updateActiveLoadAxis(arrayOf(arrayOf(60.0, 120.0, 250.0)))

            vm.removeSwitchMap(0)
            scope.advanceUntilIdle()
            assertEquals(listOf(50.0, 150.0, 300.0), vm.uiState.value.switchOutputs.values.single().second.xAxis.toList())
        }

    /**
     * A pull of knock at 5000 rpm and 100 % load on map switch [positions], on [ethanol] % ethanol with the ignition
     * blend all on the ethanol table from 60 % up and all on the gasoline table below it.
     */
    private fun ds1Blend(tmp: File, ethanol: Int, vararg positions: Int) = File(tmp, "e$ethanol-${positions.joinToString("-")}.csv").apply {
        writeText(
            "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%),Ignition Blend(blendignition)(%)\n" +
                positions.joinToString("") { switch -> (0 until 10).joinToString("") { "${it / 10.0},5000,100,-3,$switch,$ethanol,${if (ethanol >= 60) 100 else 0}\n" } }
        )
    }

    @Test
    fun `knock logged on a switch without a table goes into no other switch's table`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            readKnock(vm, ds1Blend(tmp, 10, 4))
            ttVm.requestWrite()
            assertTrue(ttVm.uiState.value.pendingWrite == null, "switch 4 has no table: ${ttVm.uiState.value.pendingWrite}")
            assertEquals("KFZW for map switch 4 is not in this definition", ttVm.uiState.value.knockSummary.missing)
            assertEquals(listOf(0, 2), vm.uiState.value.ds1TableSwitches, "the picker offers the switches with a table")

            readKnock(vm, ds1Blend(tmp, 10, 2, 4))
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(listOf("$ds1Name Gasoline 2"), writer.writtenBatches.last().second.map { it.first.tableName })
            assertEquals("KFZW for map switch 4 is not in this definition", ttVm.uiState.value.knockSummary.missing)
        }

    /** Pulls at 5000 rpm and 100 % load: 3 degrees of knock on switch [knocking], none on [quiet]. */
    private fun ds1KnockAndQuiet(tmp: File, knocking: Int, quiet: Int) = File(tmp, "knock$knocking-quiet$quiet.csv").apply {
        writeText(
            "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%),Ignition Blend(blendignition)(%)\n" +
                listOf(knocking to -3, quiet to 0).joinToString("") { (switch, knock) ->
                    (0 until 10).joinToString("") { "${it / 10.0},5000,100,$knock,$switch,10,0\n" }
                }
        )
    }

    @Test
    fun `the question names where the knock comes from for a switch the logs did not run on`(@TempDir tmp: File) {
        val ds1Gas4 = table("$ds1Name Gasoline 4", atRest, 0x720, axes = 0x700)
        val ds1Gas5 = table("$ds1Name Gasoline 5", atRest, 0x820, axes = 0x800)
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Gas4, ds1Gas5, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            fun Page.question(): String? {
                scope.advanceUntilIdle()
                ttVm.requestWrite()
                val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
                ttVm.dismissWrite()
                return pending.untouchedNote
            }
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)

            readKnock(vm, ds1Pulls(tmp, 0, 2))
            assertNull(question(), "both tables take their own switch's knock")
            vm.toggleKnockSwitch(5)
            assertEquals("KFZW Gasoline 5: knock from map switches 0, 2.", question())

            // Switch 0 ran without knock: what goes into the other tables comes from 2.
            readKnock(vm, ds1KnockAndQuiet(tmp, knocking = 2, quiet = 0))
            assertNull(question())
            vm.setKnockAllSwitches(true)
            assertEquals("KFZW Gasoline 4, KFZW Gasoline 5: knock from map switch 2.", question())
        }
    }

    @Test
    fun `a switch with a gasoline table only takes no ethanol knock`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            readKnock(vm, ds1Blend(tmp, 80, 2))
            ttVm.requestWrite()
            assertTrue(ttVm.uiState.value.pendingWrite == null, "no ethanol table for switch 2: ${ttVm.uiState.value.pendingWrite}")
            assertEquals("Ethanol KFZW for map switch 2 is not in this definition", ttVm.uiState.value.knockSummary.missing)
        }

    /** A pull of knock run on each of the map switch [positions]. */
    private fun ds1Pulls(tmp: File, vararg positions: Int) = File(tmp, "switches${positions.joinToString("-")}.csv").apply {
        writeText(
            "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%),Ignition Blend(blendignition)(%)\n" +
                positions.joinToString("") { switch -> (0 until 10).joinToString("") { "${it / 10.0},5000,100,-3,$switch,10,0\n" } }
        )
    }

    private fun Page.readKnock(vm: KfzwViewModel, log: File) {
        vm.refreshKnockOverlay(listOf(log))
        scope.advanceUntilIdle()
    }

    @Test
    fun `new logs keep the tuner's tick they ran on and drop the one they did not`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            readKnock(vm, ds1Pull(tmp, 0))
            vm.toggleKnockSwitch(2)
            vm.toggleKnockSwitch(4)
            scope.advanceUntilIdle()
            assertEquals(setOf(0, 2, 4), vm.ticked())

            readKnock(vm, ds1Pulls(tmp, 4, 6))
            assertEquals(setOf(4), vm.ticked(), "6 was not picked, and the logs did not run on 2")
        }

    @Test
    fun `a switch ticked from the old logs alone is not ticked for the new ones`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, table("$ds1Name Gasoline 4", atRest, 0x720, axes = 0x700), ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            readKnock(vm, ds1Pulls(tmp, 0, 2))
            vm.toggleKnockSwitch(4)
            scope.advanceUntilIdle()
            assertEquals(setOf(0, 2, 4), vm.ticked())

            readKnock(vm, ds1Pulls(tmp, 2, 4))
            assertEquals(setOf(4), vm.ticked(), "2 was ticked by the old logs, not by the tuner")
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(listOf("$ds1Name Gasoline 4"), writer.writtenBatches.last().second.map { it.first.tableName }, "nothing for switch 2")
        }

    @Test
    fun `new logs on another switch start on it, whatever was ticked before`(@TempDir tmp: File) =
        switchTorquePage(tmp, ds1Gas, ds1Gas2, ds1Ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            readKnock(vm, ds1Pull(tmp, 0))
            vm.toggleKnockSwitch(4)
            scope.advanceUntilIdle()

            readKnock(vm, ds1Pull(tmp, 2))
            assertEquals(setOf(2), vm.ticked())
        }

    @Test
    fun `knock on switch maps without a table per switch is pulled from the map being shown`(@TempDir tmp: File) =
        switchTorquePage(tmp, gas, ethanol) { ttVm ->
            val vm = ttVm.kfzw!!
            vm.setActiveSwitchIndex(1)
            val shown = vm.uiState.value.activeSwitchOutput!!.cells()[1]
            logs.nextKfzwKnockOverlay = knock(3.0)
            vm.refreshKnockOverlay(listOf(File("pull.csv")))
            scope.advanceUntilIdle()
            ttVm.selectPill(ui.screens.torquetiming.TorqueTimingPill.KNOCK)
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())

            assertEquals(listOf("KFZW Ethanol 0"), writer.writtenBatches.last().second.map { it.first.tableName })
            assertEquals(listOf(shown[0], shown[1], shown[2] - 3.0), written("KFZW Ethanol 0").cells()[1], "only the cell the knock was logged in")
        }

    @Test
    fun `reset takes back a switch map's typed, pasted and pulled cells`(@TempDir tmp: File) = switchPage(tmp, gas, ethanol) { vm ->
        vm.updateSwitchCalculated(vm.uiState.value.activeSwitchCalculated!!.typed(0, 0, 30.0))
        vm.setActiveSwitchIndex(1)
        vm.updateSwitchCalculated(vm.uiState.value.activeSwitchCalculated!!.typed(0, 0, 31.0))
        assertTrue(vm.uiState.value.activeSwitchIsEdited)
        vm.resetSwitch()
        assertEquals(switched.cells(), vm.uiState.value.activeSwitchOutput.cells())
        assertNull(vm.pasteSwitchMap(flat(5.0)))
        assertEquals(flat(5.0).cells(), vm.uiState.value.activeSwitchOutput.cells())
        vm.resetSwitch()
        assertEquals(switched.cells(), vm.uiState.value.activeSwitchOutput.cells())

        logs.nextKfzwKnockOverlay = knock(3.0)
        vm.refreshKnockOverlay(listOf(File("pull.csv")))
        scope.advanceUntilIdle()
        vm.applyKnockRetard()
        assertEquals(listOf(25.0, 17.0, 8.0), vm.uiState.value.activeSwitchOutput.cells()[1], "3 degrees out of the 11 at 150 %")
        vm.resetSwitch()
        assertEquals(switched.cells(), vm.uiState.value.activeSwitchOutput.cells())
        vm.setActiveSwitchIndex(0)
        assertEquals(30.0, vm.uiState.value.activeSwitchOutput.cells()[0][0], "the other map keeps its own")
    }

    @Test
    fun `a switch map keeps its typed cells when the list around it changes`(@TempDir tmp: File) = switchPage(tmp, gas, ethanol) { vm ->
        vm.setActiveSwitchIndex(1)
        vm.updateSwitchCalculated(vm.uiState.value.activeSwitchCalculated!!.typed(0, 0, 31.0))
        vm.removeSwitchMap(0)
        vm.setActiveSwitchIndex(0)
        assertEquals(listOf(31.0, 15.0, 9.0), vm.uiState.value.activeSwitchOutput.cells()[0], "it moved up")
        cal.replaceAllKfzwSwitchMaps(listOf(gas.first, ethanol.first))
        vm.setActiveSwitchIndex(1)
        assertEquals(listOf(31.0, 15.0, 9.0), vm.uiState.value.activeSwitchOutput.cells()[0], "and down again")
        vm.setActiveSwitchIndex(0)
        assertEquals(atRest.cells(), vm.uiState.value.activeSwitchOutput.cells())
    }

    @Test
    fun `the switch maps are written together or not at all`(@TempDir tmp: File) {
        val late = table("KFZW Late", switched, 0x420, axes = 0x400, load = arrayOf(80.0, 100.0, 150.0))
        switchTorquePage(tmp, gas, late) { ttVm ->
            val vm = ttVm.kfzw!!
            assertTrue(vm.uiState.value.canWriteSwitch)
            vm.updateSwitchTargetMaxLoad("70") // above gas's first breakpoint, below the other's
            assertFalse(vm.uiState.value.canWriteSwitch)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite, "neither switch map is written alone")
        }
    }
}
