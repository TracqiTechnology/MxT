package ui.screens.intaketemp

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.model.intaketemp.ColdLogs
import domain.model.intaketemp.LoadCell
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ui.components.MapCellCommit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Intake Temp tab's state on the public stock 551M; the expected factors are IntakeTempCalibratorTest's. */
@OptIn(ExperimentalCoroutinesApi::class)
class IntakeTempViewModelTest {

    private class Car(val scope: TestScope, val vm: IntakeTempViewModel, val calibration: FakeCalibrationRepository, val writer: FakeBinWriteGateway, val logs: FakeLogSessionRepository, val settings: FakeCarSettingsRepository) {
        val state get() = vm.uiState.value
        fun settle() = scope.advanceUntilIdle()

        /** KFTARX at 5000 rpm in the [column]th temperature: -20.25, 0, 20.25 °C. */
        fun proposed(column: Int) = state.result!!.kftarx!!.proposed.zAxis[6][column]

        fun type(map: IntakeTempMap, row: Int, column: Int, value: Double) {
            vm.commitCells(map, listOf(MapCellCommit(row, column, value)))
            settle()
        }

        /** Writes every changed table, and the file is read again with them. */
        fun write() {
            assertEquals(BinWriteOutcome.Success, vm.write())
            val written = writer.writtenBatches.last().second.toMap()
            calibration.updateState { s -> s.copy(tables = s.tables.map { (d, m) -> d to (written[d] ?: m) }) }
            settle()
        }

        fun batch() = writer.writtenBatches.last().second.map { it.first.tableName }

        fun open(file: File) {
            calibration.updateState { it.copy(binFile = file, mapSource = file) }
            settle()
        }
    }

    private companion object {
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
    }

    private fun onStock(
        tmp: File, xdf: File = File(XDF), logs: FakeLogSessionRepository = FakeLogSessionRepository(),
        file: String = "8D0907551M-0002.bin", hack5120: Boolean = false, test: Car.() -> Unit
    ) = runTest {
        val bin = File("example/me7/bin/$file").copyTo(File(tmp, "R1.bin"))
        val definitions = xdf.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        val calibration = FakeCalibrationRepository(CalibrationState(tables = tables, tableDefinitions = definitions, binFile = bin, mapSource = bin))
        val settings = FakeCarSettingsRepository(initialHack5120 = hack5120)
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH)))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), calibration, writer, settings, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "intake-temp")
            val vm = scope.get<IntakeTempViewModel> { parametersOf(context) }
            assertTrue(vm.uiState.value.isAnalyzing)
            assertFalse(vm.uiState.value.canWrite, "nothing can be written before the answer is there")
            advanceUntilIdle()
            Car(this, vm, calibration, writer, logs, settings).test()
            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `the peak load moves the proposal, and an impossible one stops the write but leaves the tables`(@TempDir tmp: File) = onStock(tmp) {
        assertEquals(1.0759, proposed(0), 5e-4)
        vm.updatePeakLoad("137,0")
        assertFalse(state.canWrite, "the values on screen are the old peak's until the new ones are there")
        settle()
        assertTrue(state.canWrite)
        assertEquals(137.0 / 135.003, proposed(0), 1e-4, "a decimal comma")
        for (text in listOf("20", "900", "abc")) {
            vm.updatePeakLoad(text)
            settle()
            assertFalse(state.validPeakLoad, text)
            assertFalse(state.canWrite, text)
            assertEquals(137.0 / 135.003, proposed(0), 1e-4, text)
        }
        vm.updatePeakLoad("")
        settle()
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    @Test
    fun `one write takes the changed tables alone in one batch, and nothing when none changed`(@TempDir tmp: File) = onStock(tmp) {
        // Without logs FWFTBRTA and KFZWWLNM stay: cold air changes KFTARX, its companion and LDIATA.
        assertEquals(listOf(IntakeTempMap.KFTARX, IntakeTempMap.KFTARXZK, IntakeTempMap.LDIATA), state.changed)
        write()
        assertEquals(listOf("KFTARX", "KFTARXZK", "LDIATA"), batch())
        assertEquals(1.0759, writer.writtenBatches.single().second.first().second.zAxis[6][0], 5e-4)
        assertEquals(BinWriteOutcome.Success, state.outcome)
        assertEquals(emptyList(), state.changed)
        assertFalse(state.canWrite)
        assertNull(vm.write())
        assertEquals(1, writer.writtenBatches.size)
        vm.clearSuccessOutcome()
        assertNull(state.outcome)
    }

    @Test
    fun `a failed write says why and writes nothing`(@TempDir tmp: File) = onStock(tmp) {
        writer.nextBatchOutcome = BinWriteOutcome.Error("the disk is full")
        assertEquals(BinWriteOutcome.Error("the disk is full"), vm.write())
        vm.clearSuccessOutcome()
        assertEquals(BinWriteOutcome.Error("the disk is full"), state.outcome)
        assertTrue(state.canWrite)
    }

    @Test
    fun `a typed KFTARX cell stays through a write, new logs and a new peak, and goes with Reset`(@TempDir tmp: File) = onStock(tmp) {
        type(IntakeTempMap.KFTARX, 6, 0, 1.037)
        assertEquals(mapOf(LoadCell(5000.0, -20.25) to 1.037), state.typed.kftarx)
        assertEquals(1.037, proposed(0), 1e-9)
        write()
        logs.nextIntakeTempRows = ColdLogs.rows(ColdLogs.density(-0.001))
        vm.onToolLogsChanged(listOf(File(tmp, "cold.csv")))
        settle()
        vm.updatePeakLoad("150")
        settle()
        assertEquals(1, state.typedCount(IntakeTempMap.KFTARX))
        assertEquals(1.037, proposed(0), 1e-9)
        vm.reset(IntakeTempMap.KFTARX)
        settle()
        assertEquals(0, state.typedCount(IntakeTempMap.KFTARX))
        assertTrue(proposed(0) > 1.04, "${proposed(0)}")
    }

    @Test
    fun `a cell left as it was is not typed`(@TempDir tmp: File) = onStock(tmp) {
        type(IntakeTempMap.KFTARX, 6, 0, Math.round(proposed(0) * 10000) / 10000.0)
        assertEquals(0, state.typedCount(IntakeTempMap.KFTARX))
    }

    @Test
    fun `typed cells go along into the draft of the file they were made on, and not into another file`(@TempDir tmp: File) = onStock(tmp) {
        type(IntakeTempMap.KFTARX, 6, 0, 1.037)
        open(File(tmp, "R1.bin").copyTo(File(tmp, "draft.bin")))
        assertEquals(1.037, proposed(0), 1e-9)
        open(File(tmp, "other.bin").also { it.writeBytes(File(tmp, "R1.bin").readBytes().also { b -> b[0x20000] = (b[0x20000] + 1).toByte() }) })
        assertEquals(0, state.typedCount(IntakeTempMap.KFTARX))
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    /** Changes KFTARX in the open definition or file, which stays the same file. */
    private fun Car.kftarx(change: (TableDefinition, Map3d) -> Pair<TableDefinition, Map3d>) {
        calibration.updateState { s -> s.copy(tables = s.tables.map { (d, m) -> if (d.tableName == "KFTARX") change(d, m) else d to m }) }
        settle()
    }

    @Test
    fun `typed cells go when the file's KFTARX is read through another definition`(@TempDir tmp: File) = onStock(tmp) {
        type(IntakeTempMap.KFTARX, 6, 0, 1.037)
        kftarx { definition, map -> definition.copy(tableDescription = "from another definition") to map }
        assertEquals(0, state.typedCount(IntakeTempMap.KFTARX))
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    @Test
    fun `KFTARXZK is typed and written on a definition without KFTARX`(@TempDir tmp: File) = onStock(tmp) {
        calibration.updateState { s -> s.copy(tables = s.tables.filterNot { it.first.tableName == "KFTARX" }) }
        settle()
        type(IntakeTempMap.KFTARXZK, 6, 1, 0.7)

        assertEquals(1, state.typedCount(IntakeTempMap.KFTARXZK))
        assertTrue(IntakeTempMap.KFTARXZK in state.changed, "${state.changed}")
        write()
        assertTrue("KFTARXZK" in batch(), "${batch()}")
        assertEquals(0.7, writer.writtenBatches.single().second.single { it.first.tableName == "KFTARXZK" }.second.zAxis[6][1], 1e-9)
    }

    /** The logs fill 5 °C air 1.5 % better than the file's curve, which its 0 °C breakpoint follows by 1.0205. */
    @Test
    fun `the load follows FWFTBRTA's correction, and both are written together`(@TempDir tmp: File) =
        onStock(tmp, logs = FakeLogSessionRepository().apply { nextIntakeTempRows = ColdLogs.rows(ColdLogs.density(-0.001)) }) {
            assertEquals(1.0353 * 1.0205, proposed(1), 1e-3)
            write()
            assertTrue("FWFTBRTA" in batch(), "${batch()}")
        }

    /**
     * This file counts pressures in halves and is the stock tune otherwise, so it asks for stock's 1570.3 hPa. The XDF shows
     * its KFURL at 0x1BDCA in %/hPa per count as 0.00000457763671875, which is exact, and as 0.000003 for this file, a
     * rounded half of that (0.00000229): read as written, the pressures would come out a quarter too low.
     */
    @Test
    fun `Setup's KFURL for the 5120 file does not bring its rounded scale into the pressures`(@TempDir tmp: File) =
        onStock(tmp, file = "8D0907551M-0002 (stock MAP 5120).bin", hack5120 = true) {
            val views = calibration.state.value.tables.filter { it.first.tableName == "KFURL" }
            assertEquals(2, views.size)
            for (view in views) {
                calibration.assignSlot(CalibrationMapSlot.KFURL, view)
                vm.updatePeakLoad("")
                settle()
                val request = state.result!!.requests.single { it.rpm == 5000.0 }
                assertEquals(1570.3, request.referencePressure, 0.5, view.first.zAxis.equation)
                assertEquals(1387.7, request.coldPressure, 0.5, view.first.zAxis.equation)
                assertEquals(1.0759, proposed(0), 5e-4, view.first.zAxis.equation)
            }
        }

    @Test
    fun `logs that cannot be read are said to be the reason, and do not stay it`(@TempDir tmp: File) {
        val logs = FakeLogSessionRepository().apply { suspendGate = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("cold.csv is gone")) } }
        onStock(tmp, logs = logs) {
            assertEquals("cold.csv is gone", state.failure)
            assertNull(state.result)
            assertFalse(state.canWrite)
            logs.suspendGate = null
            vm.onToolLogsChanged(emptyList())
            settle()
            assertNull(state.failure)
            assertEquals(1.0759, proposed(0), 5e-4)
        }
    }

    @Test
    fun `a definition with the wrong KFTARX axis offers nothing to write`(@TempDir tmp: File) = onStock(tmp, xdf = ColdLogs.kftarxElsewhere(File(XDF), File(tmp, "elsewhere.xdf"))) {
        assertFalse(state.canWrite)
        assertTrue("0x1BDB6" in state.result!!.notes.single())
        assertNull(vm.write())
        assertEquals(0, writer.writtenBatches.size)
    }

    /** #294: the writer's own batch check, not only the cell encoding, is asked before the button is offered. */
    @Test
    fun `a table the writer would refuse stops the write before the button, with its reason`(@TempDir tmp: File) = onStock(tmp) {
        assertTrue(state.canWrite)
        writer.failingTableNames += "KFTARX"
        vm.updatePeakLoad("")
        settle()

        assertEquals("Out of range on KFTARX", state.writeBlockedReason)
        assertNull(vm.write())
        assertEquals(0, writer.writtenBatches.size)
    }

    @Test
    fun `a typed value out of range is refused as typed, never clamped`(@TempDir tmp: File) = onStock(tmp) {
        assertNotNull(state.boostChart)
        writer.encodableRangeResolver = { 0.0..1.99 }
        type(IntakeTempMap.KFTARX, 6, 0, 9.99)
        assertEquals(9.99, proposed(0), 1e-9)
        assertFalse(state.canWrite)
        assertTrue("9.99" in state.writeBlockedReason.orEmpty(), state.writeBlockedReason)
        vm.reset(IntakeTempMap.KFTARX)
        settle()
        assertTrue(state.canWrite)
    }
}
