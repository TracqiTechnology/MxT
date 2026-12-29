package ui.screens.torquetiming

import kotlin.test.assertNotEquals
import kotlinx.coroutines.test.TestScope
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.kfzw.KfzwKnockCell
import di.FakeLogSessionRepository
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.CarHardware
import domain.model.kfmiop.Me7TorqueSensorBaseline
import domain.model.me7.withMapSensorRange
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeSharedAxisWorkspace
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.me7.MonitorMap
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfmiopSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.components.MapCellCommit
import java.io.File
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TorqueTimingCoordinatorTest {

    private val load = arrayOf(20.0, 60.0, 100.0, 140.0, 180.0)
    private val rpm = arrayOf(1000.0, 2500.0, 4500.0, 6500.0)

    private fun me7Kfmiop(xAddr: Int = 0x1000, yAddr: Int = 0x2000, zAddr: Int = 0x3000): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFMIOP", "KFMIOP", "%", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> (12.0 + r * 2.0 + c * 15.0).coerceAtMost(98.0) } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7Kfmirl(xAddr: Int = 0x4000, yAddr: Int = 0x4100, zAddr: Int = 0x4200): Pair<TableDefinition, Map3d> {
        val trq = arrayOf(10.0, 30.0, 50.0, 70.0, 90.0)
        val def = fakeTableDef("KFMIRL", "KFMIRL", "%", rows = rpm.size, cols = trq.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(trq.size) { c -> 20.0 + c * 35.0 + r * 2.0 } }
        return def to Map3d(trq, rpm.copyOf(), z)
    }

    private fun me7Kfzwop(xAddr: Int = 0x1000, yAddr: Int = 0x2000, zAddr: Int = 0x5000): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFZWOP", "KFZWOP", "deg", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> 30.0 + r * 2.0 - c * 3.0 } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7Kfzw(xAddr: Int = 0x6000, yAddr: Int = 0x6100, zAddr: Int = 0x6200): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFZW", "KFZW", "deg", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> 24.0 + r * 2.0 - c * 3.5 } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7KfmiUm(xAddr: Int = 0x7000, yAddr: Int = 0x7100, zAddr: Int = 0x7200): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFMI_UM", "KFMI_UM", "%", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> (12.0 + r * 2.0 + c * 15.0).coerceAtMost(98.0) } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7KfzwUm(xAddr: Int = 0x8000, yAddr: Int = 0x8100, zAddr: Int = 0x8200): Pair<TableDefinition, Map3d> {
        val def = fakeTableDef("KFZW_UM", "KFZW_UM", "deg", rows = rpm.size, cols = load.size, xAddress = xAddr, yAddress = yAddr, zAddress = zAddr, xUnit = "%", yUnit = "rpm")
        val z = Array(rpm.size) { r -> Array(load.size) { c -> 30.0 + r * 2.0 - c * 3.0 } }
        return def to Map3d(load.copyOf(), rpm.copyOf(), z)
    }

    private fun me7Setup(
        tmp: File,
        settings: FakeCarSettingsRepository = FakeCarSettingsRepository(),
        writeTarget: WriteTarget? = null,
        includeMonitors: Boolean = true,
        platform: EcuPlatform = EcuPlatform.ME7,
        sharedKfzwopWithKfmiop: Boolean = true,
        extraTables: List<Pair<TableDefinition, Map3d>> = emptyList(),
        logs: FakeLogSessionRepository = FakeLogSessionRepository(),
        block: TestScope.(TorqueTimingViewModel, FakeBinWriteGateway, FakeCalibrationRepository, FakeSharedAxisWorkspace) -> Unit
    ) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(128)) }
        val iop = me7Kfmiop()
        val irl = me7Kfmirl()
        val op = if (sharedKfzwopWithKfmiop) me7Kfzwop(xAddr = 0x1000, yAddr = 0x2000) else me7Kfzwop(xAddr = 0x5100, yAddr = 0x5200)
        val zw = me7Kfzw()
        val tables = buildList {
            add(iop)
            add(irl)
            add(op)
            add(zw)
            if (includeMonitors) {
                add(me7KfmiUm())
                add(me7KfzwUm())
            }
            addAll(extraTables)
        }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = bin,
                mapSource = bin,
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, iop)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, irl)
        cal.assignSlot(CalibrationMapSlot.KFZWOP, op)
        cal.assignSlot(CalibrationMapSlot.KFZW, zw)

        val target = writeTarget ?: WriteTarget.ToDraft(
            Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)
        )
        val writer = FakeBinWriteGateway(target)
        // The load axes are 16-bit, as on KFMIOP: the fake's default range for "%" is the torque maximum.
        val torqueRange = writer.encodableRangeResolver
        writer.encodableRangeResolver = { axis -> if (axis.id == "x" && axis.unit == "%") 0.0..1535.9765625 else torqueRange(axis) }
        val workspace = FakeSharedAxisWorkspace()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings, workspace, logsFactory = { logs }))
        )
        try {
            val ctx = CarContext.forPlatform(platform)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "tt-coord")
            val ttVm = scope.get<TorqueTimingViewModel> { parametersOf(ctx) }
            advanceUntilIdle()
            block(ttVm, writer, cal, workspace)
            ttVm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    /** What the store does after a write: the file is read again, with the written maps in it. */
    private fun FakeCalibrationRepository.reread(writer: FakeBinWriteGateway) {
        val written = writer.writtenBatches.last().second.associateBy { it.first.zAxis.address }
        updateState { state -> state.copy(tables = state.tables.map { written[it.first.zAxis.address] ?: it }) }
        CalibrationMapSlot.entries.forEach { slot ->
            findMap(slot)?.let { pair -> written[pair.first.zAxis.address]?.let { assignSlot(slot, it) } }
        }
    }

    /** A car with no range in Air Model: the page knows the 2500 mbar this KFMIOP stands for from the car file's pin. */
    private fun pinnedRangeSettings(): FakeCarSettingsRepository {
        val (definition, map) = me7Kfmiop()
        val pin = mapOf(Me7TorqueSensorBaseline.fingerprint(definition, map) to 2500.0)
        return FakeCarSettingsRepository(initialHardware = CarHardware(fileMapSensorRangeByKfmiop = pin))
    }

    @Test
    fun `a question stays while the same file's maps go away and come back`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, settings = pinnedRangeSettings()) { ttVm, _, cal, _ ->
            ttVm.kfmiop!!.commitKfmiopCells(listOf(MapCellCommit(1, 2, 48.0)))
            ttVm.requestWrite()
            assertEquals(2500.0, assertNotNull(ttVm.uiState.value.pendingWrite).mapSensorRangeMbar)

            // Finish reads the same bytes again: first no maps are there.
            val open = cal.state.value
            val slots = cal.slotMaps.toMap()
            cal.slotMaps.clear()
            cal.updateState { it.copy(tables = emptyList()) }
            advanceUntilIdle()

            // The maps are back for every reader, and the page rebuilds before KfmiopViewModel has heard of them.
            cal.slotMaps.putAll(slots)
            cal.pendingDelivery = open
            ttVm.selectPill(TorqueTimingPill.KFMIOP)

            assertNotNull(ttVm.uiState.value.pendingWrite, "nothing the question was worked out from has changed")
        }

    @Test
    fun `a new range in Air Model takes an open question back`(@TempDir tmp: File) {
        val settings = pinnedRangeSettings()
        me7Setup(tmp = tmp, settings = settings) { ttVm, _, _, _ ->
            ttVm.kfmiop!!.commitKfmiopCells(listOf(MapCellCommit(1, 2, 48.0)))
            ttVm.requestWrite()
            assertNotNull(ttVm.uiState.value.pendingWrite)

            settings.updateHardware { it.withMapSensorRange(3000.0) }
            advanceUntilIdle()

            assertNull(ttVm.uiState.value.pendingWrite, "the question was worked out for another sensor")
        }
    }

    @Test
    fun `typed KFMIOP rpm survives a target change and a reread before the batch write`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, cal, _ ->
            val (definition, original) = assertNotNull(cal.findMap(CalibrationMapSlot.KFMIOP))
            val typed = arrayOf(1000.0, 2600.0, 4500.0, 6500.0)
            ttVm.selectPill(TorqueTimingPill.KFMIOP)
            ttVm.updateActiveRpmAxis(arrayOf(typed))
            ttVm.updateDesiredMaxBoostPressure("1750")
            assertContentEquals(typed, ttVm.uiState.value.kfmiopState.writableKfmiop?.yAxis)

            // A calibration write rereads the same working file. The updated cells must come through
            // without replacing the typed breakpoints with the file's original RPM axis.
            val reread = definition to Map3d(original).also { it.zAxis[0][0] = 12.5 }
            cal.updateState { it.copy(tables = it.tables.map { pair -> if (pair.first == definition) reread else pair }) }
            cal.assignSlot(CalibrationMapSlot.KFMIOP, reread)
            advanceUntilIdle()
            assertContentEquals(typed, ttVm.uiState.value.kfmiopState.writableKfmiop?.yAxis)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite(), ttVm.uiState.value.batchSummary.refusal)
            val batch = writer.writtenBatches.single().second.associate { it.first.tableName to it.second }
            assertContentEquals(typed, batch.getValue("KFMIOP").yAxis)
            assertContentEquals(typed, batch.getValue("KFZWOP").yAxis)
        }

    @Test
    fun `a typed rpm breakpoint reads as stored when the file is reread before the write is recorded`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, cal, _ ->
            // Rpm is stored in steps of 0.25: 2533.3 is 10133.2 steps, and 10133 steps are 2533.25.
            writer.storedValueResolver = { axis, value -> if (axis.unit == "rpm") Math.rint(value * 4) / 4 else value }
            val (definition, original) = assertNotNull(cal.findMap(CalibrationMapSlot.KFMIOP))
            val stored = arrayOf(1000.0, 2533.25, 4500.0, 6500.0)
            ttVm.selectPill(TorqueTimingPill.KFMIOP)
            ttVm.updateActiveRpmAxis(arrayOf(arrayOf(1000.0, 2533.3, 4500.0, 6500.0)))
            writer.beforeWriteBatchToDraft = {
                val reread = definition to Map3d(original.xAxis, stored, original.zAxis)
                cal.updateState { it.copy(tables = it.tables.map { pair -> if (pair.first == definition) reread else pair }) }
                cal.assignSlot(CalibrationMapSlot.KFMIOP, reread)
                testScheduler.advanceUntilIdle()
            }

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite(), ttVm.uiState.value.batchSummary.refusal)
            advanceUntilIdle()

            assertContentEquals(stored, ttVm.uiState.value.kfmiopState.editedYAxis[0])
        }

    @Test
    fun `each torque grid follows only edited RPM rows and retains its own hand cells`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, _, _, _ ->
            val vm = assertNotNull(ttVm.kfmiop)
            val beforeIop = assertNotNull(vm.uiState.value.writableKfmiop)
            val beforeIrl = assertNotNull(vm.uiState.value.kfmirl.output)

            vm.commitKfmiopCells(listOf(MapCellCommit(1, 2, 48.0)))
            val afterIopEdit = vm.uiState.value
            val followingIrl = assertNotNull(afterIopEdit.kfmirl.output)
            assertEquals(48.0, afterIopEdit.writableKfmiop!!.zAxis[1][2])
            // 50% torque lies between 48% at load 100 and 59% at load 140.
            assertEquals(100.0 + 2.0 / 11.0 * 40.0, followingIrl.zAxis[1][2], 1e-9)
            for (r in listOf(0, 2, 3)) assertContentEquals(beforeIrl.zAxis[r], followingIrl.zAxis[r])
            assertEquals(1, afterIopEdit.kfmiopEdits?.count)
            assertNull(afterIopEdit.kfmirl.edits)

            vm.commitKfmirlCells(listOf(MapCellCommit(2, 2, 105.0)))
            val afterIrlEdit = vm.uiState.value
            val followingIop = assertNotNull(afterIrlEdit.writableKfmiop)
            val loadAt30 = 20.0 + 14.0 / 15.0 * 40.0
            assertEquals(30.0 + (100.0 - loadAt30) / (105.0 - loadAt30) * 20.0, followingIop.zAxis[2][2], 1e-9)
            assertEquals(105.0, afterIrlEdit.kfmirl.output!!.zAxis[2][2])
            assertEquals(48.0, followingIop.zAxis[1][2])
            for (r in listOf(0, 3)) assertContentEquals(beforeIop.zAxis[r], followingIop.zAxis[r])
            assertEquals(1, afterIrlEdit.kfmirl.edits?.count)
            assertEquals(1, afterIrlEdit.kfmiopEdits?.count)

            ttVm.updateDesiredMaxBoostPressure("1750")
            assertNull(vm.uiState.value.kfmiopEdits)
            assertNull(vm.uiState.value.kfmirl.edits)
        }

    @Test
    fun `KFZWOP values pasted after a target are written, not the file's resampled`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val shown = assertNotNull(ttVm.kfzwop!!.uiState.value.outputKfzwop)
            val pasted = Map3d(shown.xAxis.copyOf(), shown.yAxis.copyOf(), Array(shown.zAxis.size) { Array(shown.xAxis.size) { 20.25 } })
            assertNull(ttVm.kfzwop!!.pasteMap(pasted))

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val written = writer.writtenBatches.single().second.single { it.first.tableName == "KFZWOP" }.second
            assertTrue(written.zAxis.all { row -> row.all { it == 20.25 } }, "written: ${written.zAxis.first().toList()}")
        }

    @Test
    fun `a timing map selected after the target takes the new load axis too`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, sharedKfzwopWithKfmiop = false) { ttVm, _, cal, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val target = assertNotNull(ttVm.kfzwop!!.uiState.value.outputKfzwop).xAxis.last()
            val first = assertNotNull(cal.findMap(CalibrationMapSlot.KFZWOP))
            assertTrue(target > first.second.xAxis.last() + 1.0, "the target stretches the load axis")

            val other = first.first.copy(tableName = "KFZWOP other", zAxis = first.first.zAxis.copy(address = 0x7000)) to first.second
            cal.updateState { it.copy(tables = it.tables + other, tableDefinitions = it.tableDefinitions + other.first) }
            cal.assignSlot(CalibrationMapSlot.KFZWOP, other)

            assertEquals("KFZWOP other", ttVm.kfzwop!!.uiState.value.kfzwopPair?.first?.tableName)
            assertEquals(target, ttVm.kfzwop!!.uiState.value.outputKfzwop!!.xAxis.last(), 1e-6)
        }

    @Test
    fun `a load axis typed on KFZW stays after a write that failed`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val zw = assertNotNull(ttVm.kfzw)
            val typed = zw.uiState.value.editedXAxis[0].copyOf().also { it[it.lastIndex] = 205.0 }
            zw.updateSingleXAxis(arrayOf(typed.copyOf()))

            writer.failBatchWith = java.io.IOException("disk full")
            ttVm.requestWrite()
            assertTrue(ttVm.confirmWrite() is BinWriteOutcome.Error)
            zw.updateSingleCalculated(Map3d(zw.uiState.value.outputKfzw!!).also { it.zAxis[1][2] -= 1.5 })

            assertEquals(typed.toList(), zw.uiState.value.outputKfzw!!.xAxis.toList())
        }

    @Test
    fun `resetting the target leaves a load axis typed on KFZW`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, platform = EcuPlatform.MED9) { ttVm, _, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val zw = assertNotNull(ttVm.kfzw)
            val typed = zw.uiState.value.editedXAxis[0].copyOf().also { it[it.lastIndex] = 205.0 }
            zw.updateSingleXAxis(arrayOf(typed.copyOf()))

            ttVm.resetTargetToCurrent()

            assertEquals(typed.toList(), zw.uiState.value.outputKfzw!!.xAxis.toList())
        }

    @Test
    fun `a load axis typed on KFZW after the target stays when a switch map is added`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, _, cal, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val zw = assertNotNull(ttVm.kfzw)
            val typed = zw.uiState.value.editedXAxis[0].copyOf().also { it[it.lastIndex] = 205.0 }
            zw.updateSingleXAxis(arrayOf(typed.copyOf()))

            cal.replaceAllKfzwSwitchMaps(listOf(assertNotNull(cal.findMap(CalibrationMapSlot.KFZWOP)).first))
            assertEquals(1, zw.uiState.value.switchMaps.size)
            assertEquals(typed.toList(), zw.uiState.value.outputKfzw!!.xAxis.toList())

            ttVm.updateDesiredMaxBoostPressure("3000")
            assertNotEquals(205.0, zw.uiState.value.outputKfzw!!.xAxis.last(), "a new target is followed again")
        }

    /**
     * After a write the file is read again on a worker while the click still works out the page. What the click took
     * before the new map arrived must not end up on the page last.
     */
    @Test
    fun `a map read again while the page is being worked out stays on the page`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, cal, _ ->
            val (definition, old) = assertNotNull(cal.findMap(CalibrationMapSlot.KFZW))
            val reread = definition to Map3d(old.xAxis.copyOf().also { it[it.lastIndex] = 170.0 }, old.yAxis, old.zAxis)
            val worker = Thread {
                cal.slotMaps[CalibrationMapSlot.KFZW] = reread
                cal.updateState { state ->
                    state.copy(tables = state.tables.map { if (it.first == definition) reread else it }, readCommit = state.readCommit + 1)
                }
            }
            val click = Thread.currentThread()
            writer.storedValueResolver = { _, value ->
                // The first value the click compares: it has taken the maps by then.
                if (Thread.currentThread() === click && worker.state == Thread.State.NEW) {
                    worker.start()
                    // Until the worker has published the map, or waits for the click to be done.
                    val deadline = System.nanoTime() + 30_000_000_000
                    while (worker.state != Thread.State.TERMINATED && worker.state != Thread.State.BLOCKED) {
                        check(System.nanoTime() < deadline) { "the worker is ${worker.state}" }
                        Thread.sleep(1)
                    }
                }
                value
            }

            ttVm.selectPill(TorqueTimingPill.KFZW)
            worker.join(30_000)

            assertEquals(Thread.State.TERMINATED, worker.state)
            assertEquals(170.0, ttVm.kfzw!!.uiState.value.originalKfzw?.xAxis?.last(), "the map as KFZW has it")
            assertEquals(170.0, ttVm.uiState.value.kfzwState.originalKfzw?.xAxis?.last(), "the map as the page shows it")
        }

    /** Knock of 3 degrees in the last load column of [map]'s third row. */
    private fun knockOn(map: Map3d) = KfzwKnockOverlayResult(
        rpmOnXAxis = false, xAxis = map.xAxis.toDoubleArray(), yAxis = map.yAxis.toDoubleArray(),
        cells = Array(map.yAxis.size) { r ->
            Array(map.xAxis.size) { c ->
                val retard = if (r == 2 && c == map.xAxis.lastIndex) 3.0 else 0.0
                val samples = if (retard > 0.0) 5 else 0
                KfzwKnockCell(map.yAxis[r], map.xAxis[c], samples, samples, retard, retard, null, retard)
            }
        },
        totalSamples = 5, knockEventSamples = 5, maxKrObservedDeg = 3.0, affectedCellCount = 1
    )

    @Test
    fun `knock is not written on the load axis of a KFMIOP target that is not written itself`(@TempDir tmp: File) {
        val logs = FakeLogSessionRepository()
        me7Setup(tmp = tmp, logs = logs) { ttVm, writer, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val zw = assertNotNull(ttVm.kfzw)
            val moved = assertNotNull(zw.uiState.value.outputKfzw)
            assertTrue(moved.xAxis.last() > load.last() + 1.0, "the target stretches KFZW's load axis")
            logs.nextKfzwKnockOverlay = knockOn(moved)
            zw.refreshKnockOverlay(listOf(File("pull.csv")))
            advanceUntilIdle()
            ttVm.selectPill(TorqueTimingPill.KNOCK)
            assertEquals(1, ttVm.uiState.value.knockSummary.mapCount, "there is knock to take out")
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite, "KFZW would go to the new load axis alone")
            assertFalse(ttVm.uiState.value.knockSummary.canWrite)
            assertEquals(
                "KFMIOP has changes that move the axes of the timing maps. Write or reset them first.",
                ttVm.uiState.value.knockSummary.refusal,
            )

            // Taken back, the knock goes into the map on the file's own load axis.
            ttVm.resetTargetToCurrent()
            val file = me7Kfzw().second
            logs.nextKfzwKnockOverlay = knockOn(file)
            zw.refreshKnockOverlay(listOf(File("pull.csv")))
            advanceUntilIdle()
            assertNull(ttVm.uiState.value.knockSummary.refusal)
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val (written, map) = writer.writtenBatches.single().second.single()
            assertEquals("KFZW", written.tableName)
            assertEquals(load.toList(), map.xAxis.toList())
            assertEquals(file.zAxis[2].toList().dropLast(1) + (file.zAxis[2].last() - 3.0), map.zAxis[2].toList())
        }
    }

    @Test
    fun `KFMIRL's torque axis takes no input, so a typed load request stays and nothing else is offered`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, _, _, _ ->
            val page = assertNotNull(ttVm.kfmiop)
            ttVm.selectPill(TorqueTimingPill.KFMIRL)
            val torque = assertNotNull(page.uiState.value.kfmirl.output).xAxis
            fun typeTorqueAxis() = ttVm.updateActiveLoadAxis(arrayOf(torque.copyOf().also { it[1] += 2.0 }))

            typeTorqueAxis()
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite, "nobody changed a load request")

            page.updateKfmirlLoads(Map3d(page.uiState.value.kfmirl.output!!).also { it.zAxis[1][2] = 77.0 })
            typeTorqueAxis()
            assertEquals(77.0, page.uiState.value.kfmirl.output!!.zAxis[1][2])
        }

    @Test
    fun `emptying a MED9 pressure field leaves the other typed target`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, platform = EcuPlatform.MED9) { ttVm, writer, _, _ ->
            val page = assertNotNull(ttVm.kfmiop)
            ttVm.updateDesiredMaxBoostPressure("2800")
            ttVm.updateDesiredMaxMapPressure("")
            assertEquals("" to "2800", page.uiState.value.run { desiredMaxMapPressure to desiredMaxBoostPressure })
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals("Target MAP Sensor Max must be a positive pressure (mbar).", ttVm.uiState.value.batchSummary.refusal)

            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("")
            assertEquals("3500" to "", page.uiState.value.run { desiredMaxMapPressure to desiredMaxBoostPressure })

            ttVm.updateDesiredMaxBoostPressure("2800")
            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertTrue(writer.writtenBatches.single().second.any { it.first.tableName == "KFMIOP" })
        }

    @Test
    fun `a question asked before the file changed writes nothing`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, cal, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            ttVm.requestWrite()
            assertNotNull(ttVm.uiState.value.pendingWrite)

            val zw = assertNotNull(cal.findMap(CalibrationMapSlot.KFZW))
            val changed = zw.first to Map3d(zw.second).also { it.zAxis[0][0] += 3.0 }
            cal.updateState { state -> state.copy(tables = state.tables.map { if (it.first == zw.first) changed else it }) }
            cal.assignSlot(CalibrationMapSlot.KFZW, changed)

            assertNull(ttVm.uiState.value.pendingWrite)
            assertNull(ttVm.confirmWrite())
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `knock retard that was written is not pulled again from the same logs`(@TempDir tmp: File) {
        val logs = FakeLogSessionRepository()
        me7Setup(tmp = tmp, logs = logs) { ttVm, writer, cal, _ ->
            val zw = assertNotNull(ttVm.kfzw)
            val file = assertNotNull(cal.findMap(CalibrationMapSlot.KFZW)).second
            logs.nextKfzwKnockOverlay = knockOn(file, retard = 3.0)
            val pulls = listOf(File(tmp, "pull1.csv"))
            zw.refreshKnockOverlay(pulls)
            advanceUntilIdle()
            ttVm.selectPill(TorqueTimingPill.KNOCK)
            assertTrue(ttVm.uiState.value.knockSummary.canWrite)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val written = writer.writtenBatches.single().second.single().second
            assertEquals(file.zAxis[0][0] - 3.0, written.zAxis[0][0], 1e-9)
            cal.reread(writer)
            zw.refreshKnockOverlay(pulls)
            advanceUntilIdle()

            assertFalse(ttVm.uiState.value.knockSummary.canWrite, "the same logs must not retard the same cells twice")
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(written.zAxis[0][0], zw.uiState.value.outputKfzw!!.zAxis[0][0], 1e-9)

            zw.refreshKnockOverlay(listOf(File(tmp, "pull2.csv")))
            advanceUntilIdle()
            assertTrue(ttVm.uiState.value.knockSummary.canWrite, "newer logs may pull again")
        }
    }

    /** Knock in the first cell of [map] only. */
    private fun knockOn(map: Map3d, retard: Double) = KfzwKnockOverlayResult(
        rpmOnXAxis = false,
        xAxis = map.xAxis.toDoubleArray(),
        yAxis = map.yAxis.toDoubleArray(),
        cells = Array(map.yAxis.size) { r ->
            Array(map.xAxis.size) { c ->
                val hit = r == 0 && c == 0
                KfzwKnockCell(map.yAxis[r], map.xAxis[c], if (hit) 5 else 0, if (hit) 5 else 0, if (hit) retard else 0.0, if (hit) retard else 0.0, null, if (hit) retard else 0.0)
            }
        },
        totalSamples = 5,
        knockEventSamples = 5,
        maxKrObservedDeg = retard,
        affectedCellCount = 1
    )

    @Test
    fun `opening with stored non-default target leaves zero maps pending and publishes no axis`(@TempDir tmp: File) =
        me7Setup(
            tmp = tmp,
            settings = FakeCarSettingsRepository(initialKfmiop = KfmiopSettings(maxMapPressure = 4000.0, maxBoostPressure = 3000.0))
        ) { ttVm, writer, _, _ ->
            val st = ttVm.uiState.value
            assertEquals(0, st.batchSummary.logicalCount, "Stored settings must NOT dirty KFMIOP on open")
            assertFalse(st.batchSummary.canWrite)
            assertFalse(st.kfmiopState.userActedOnKfmiop)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `change scoping writes only KFZW after cell edit and all affected maps after new target`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, cal, _ ->
            val zwVm = assertNotNull(ttVm.kfzw)
            val edited = Map3d(zwVm.uiState.value.outputKfzw!!).also { it.zAxis[1][2] -= 1.5 }
            zwVm.updateSingleCalculated(edited)

            val singleSummary = ttVm.uiState.value.batchSummary
            assertEquals(1, singleSummary.logicalCount)
            assertEquals("KFZW", singleSummary.title)
            assertEquals("KFZW", singleSummary.what)
            assertTrue(singleSummary.canWrite)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(1, writer.writtenBatches.size)
            assertEquals(listOf("KFZW"), writer.writtenBatches.single().second.map { it.first.tableName })
            cal.reread(writer)
            assertEquals(0, ttVm.uiState.value.batchSummary.logicalCount, "Pending count returns to 0 after write")

            // Now enter a new target -> all torque, inverse, timing, and monitor maps enter ONE batch
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            val fullSummary = ttVm.uiState.value.batchSummary
            assertTrue(fullSummary.canWrite)
            assertTrue("KFMIOP" in fullSummary.labels, "Expected KFMIOP in ${fullSummary.labels}")
            assertTrue("KFMIRL" in fullSummary.labels, "Expected KFMIRL in ${fullSummary.labels}")
            assertTrue("KFZWOP" in fullSummary.labels, "Expected KFZWOP in ${fullSummary.labels}")
            assertTrue("KFZW" in fullSummary.labels, "Expected KFZW in ${fullSummary.labels}")

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            assertEquals(2, writer.writtenBatches.size)
        }

    @Test
    fun `resetting the target reverts following timing axes and leaves KFMIOP untouched`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, platform = EcuPlatform.MED9) { ttVm, writer, _, _ ->
            val fileOpAxis = ttVm.kfzwop!!.uiState.value.originalKfzwop!!.xAxis.copyOf()
            val fileZwAxis = ttVm.kfzw!!.uiState.value.originalKfzw!!.xAxis.copyOf()

            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            assertTrue(ttVm.kfzwop!!.uiState.value.editedXAxis[0].last() > fileOpAxis.last() + 5.0)
            assertTrue(ttVm.kfzw!!.uiState.value.editedXAxis[0].last() > fileZwAxis.last() + 5.0)

            ttVm.resetTargetToCurrent()
            assertContentEquals(fileOpAxis, ttVm.kfzwop!!.uiState.value.editedXAxis[0], "Reset Target must revert KFZWOP x-axis")
            assertContentEquals(fileZwAxis, ttVm.kfzw!!.uiState.value.editedXAxis[0], "Reset Target must revert KFZW x-axis")
            assertTrue(ttVm.uiState.value.batchSummary.labels.isEmpty())

            // Now edit only KFZWOP cell and write -> KFMIOP stays completely out of the batch!
            val opEdited = Map3d(ttVm.kfzwop!!.uiState.value.outputKfzwop!!).also { it.zAxis[0][0] -= 1.5 }
            ttVm.kfzwop!!.updateCalculated(opEdited)
            assertTrue(ttVm.uiState.value.batchSummary.canWrite)
            assertFalse("KFMIOP" in ttVm.uiState.value.batchSummary.labels)

            ttVm.requestWrite()
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val names = writer.writtenBatches.single().second.map { it.first.tableName }
            assertFalse("KFMIOP" in names, "KFMIOP stays at its file target")
            assertTrue("KFZWOP" in names)
        }

    @Test
    fun `editing only KFZWOP writes KFZWOP without write KFMIOP first refusal`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            val opEdited = Map3d(ttVm.kfzwop!!.uiState.value.outputKfzwop!!).also { it.zAxis[0][1] -= 0.75 }
            ttVm.kfzwop!!.updateCalculated(opEdited)

            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val names = writer.writtenBatches.single().second.map { it.first.tableName }
            assertTrue("KFZWOP" in names)
            assertFalse("KFMIOP" in names)
        }

    @Test
    fun `hand-editing shared axis on KFZWOP resamples KFMIOP and attaches KFMI_UM follower`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, sharedKfzwopWithKfmiop = true, includeMonitors = true) { ttVm, writer, _, _ ->
            val newAxis = arrayOf(20.0, 60.0, 100.0, 140.0, 220.0)
            ttVm.kfzwop!!.updateXAxis(arrayOf(newAxis))

            ttVm.requestWrite()
            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertTrue(pending.requiresWriteAnyway, "Shared-axis resampling must require Write anyway")
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val writtenNames = writer.writtenBatches.single().second.map { it.first.tableName }
            assertTrue("KFZWOP" in writtenNames)
            assertTrue("KFMIOP" in writtenNames, "Shared-axis KFMIOP must be resampled in the batch")
            assertTrue("KFMI_UM" in writtenNames, "KFMI_UM must follow resampled KFMIOP in the batch")
        }

    @Test
    fun `conflicting edits on same shared axis address are refused with zero bytes written`(@TempDir tmp: File) =
        me7Setup(tmp = tmp, sharedKfzwopWithKfmiop = true) { ttVm, writer, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            // Now hand-edit KFZWOP's shared load axis to a different value than KFMIOP's calculated axis
            ttVm.kfzwop!!.updateXAxis(arrayOf(arrayOf(20.0, 60.0, 100.0, 140.0, 199.0)))

            val summary = ttVm.uiState.value.batchSummary
            assertFalse(summary.canWrite, "Conflicting edits to shared axis must refuse write")
            assertNotNull(summary.refusal)
            assertTrue(summary.refusal!!.contains("conflict", ignoreCase = true))
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `refuses torque exceeding single count tolerance and never clamps`(@TempDir tmp: File) =
        me7Setup(tmp = tmp) { ttVm, writer, _, _ ->
            assertNotNull(ttVm.kfmiop).commitKfmiopCells(listOf(MapCellCommit(1, 2, 120.0)))
            val summary = ttVm.uiState.value.batchSummary
            assertFalse(summary.canWrite, "Excessive torque must refuse rather than clamp")
            assertNotNull(summary.refusal)
            ttVm.requestWrite()
            assertNull(ttVm.uiState.value.pendingWrite)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `refuses write when no draft is open and leaves zero batches written`(@TempDir tmp: File) =
        me7Setup(
            tmp = tmp,
            writeTarget = WriteTarget.Refused("Open a draft first.")
        ) { ttVm, writer, _, _ ->
            val edited = Map3d(ttVm.kfzw!!.uiState.value.outputKfzw!!).also { it.zAxis[0][0] -= 1.5 }
            ttVm.kfzw!!.updateSingleCalculated(edited)
            assertEquals(1, ttVm.uiState.value.batchSummary.logicalCount)
            assertEquals(0, writer.writtenBatches.size)
        }

    @Test
    fun `ME7 new target does not list KFMDS, KFZWOP or KFZWOP2 again as other shared-axis maps`(@TempDir tmp: File) {
        val mdnorm = fakeTableDef("MDNORM", "MDNORM", "Nm", rows = 1, cols = 1, xAddress = 0, yAddress = 0, zAddress = 0x9000) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(400.0)))
        val kfmds = fakeTableDef("KFMDS", "KFMDS", "%", rows = rpm.size, cols = load.size, xAddress = 0x1000, yAddress = 0x2000, zAddress = 0x9100, xUnit = "%", yUnit = "rpm") to
            Map3d(load.copyOf(), rpm.copyOf(), Array(rpm.size) { Array(load.size) { 25.0 } })
        val kfzwop2 = fakeTableDef("KFZWOP2", "KFZWOP2", "deg", rows = rpm.size, cols = load.size, xAddress = 0x1000, yAddress = 0x2000, zAddress = 0x9200, xUnit = "%", yUnit = "rpm") to
            Map3d(load.copyOf(), rpm.copyOf(), Array(rpm.size) { r -> Array(load.size) { c -> 28.0 + r * 2.0 - c * 3.0 } })
        val otherSharer = fakeTableDef("KFX_OTHER", "Other map on shared load axis", "%", rows = rpm.size, cols = load.size, xAddress = 0x1000, yAddress = 0x2000, zAddress = 0x9300, xUnit = "%", yUnit = "rpm") to
            Map3d(load.copyOf(), rpm.copyOf(), Array(rpm.size) { Array(load.size) { 50.0 } })

        me7Setup(tmp = tmp, extraTables = listOf(mdnorm, kfmds, kfzwop2, otherSharer)) { ttVm, writer, _, _ ->
            ttVm.updateDesiredMaxMapPressure("3500")
            ttVm.updateDesiredMaxBoostPressure("2800")
            ttVm.requestWrite()

            val pending = assertNotNull(ttVm.uiState.value.pendingWrite)
            assertTrue("KFMDS" in pending.baseText && "KFZWOP" in pending.baseText && "KFZWOP2" in pending.baseText, pending.baseText)
            assertEquals(
                listOf("KFX_OTHER"),
                pending.plan.listEntries,
                "KFMDS, KFZWOP and KFZWOP2 are already named in baseText and must not be listed again as other maps",
            )
            assertEquals(BinWriteOutcome.Success, ttVm.confirmWrite())
            val writtenNames = writer.writtenBatches.single().second.map { it.first.tableName }.toSet()
            assertTrue(setOf("KFMIOP", "KFMDS", "KFZWOP", "KFZWOP2", "KFX_OTHER").all { it in writtenNames }, "written=$writtenNames")
        }
    }
}
