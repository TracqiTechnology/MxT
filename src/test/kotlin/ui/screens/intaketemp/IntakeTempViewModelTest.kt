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

        fun edit(row: Int, column: Int, load: Double) {
            vm.editTarget(Map3d(state.target!!).also { it.zAxis[row][column] = load })
            settle()
        }

        /** Writes [map], and the file is read again with it. */
        fun write(map: IntakeTempMap) {
            vm.requestWrite(map)
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val (definition, values) = writer.writtenSingles.last()
            assertEquals(map.name, definition.tableName)
            calibration.updateState { s -> s.copy(tables = s.tables.map { if (it.first == definition) definition to values else it }) }
            settle()
        }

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
            assertTrue(IntakeTempMap.entries.none { vm.uiState.value.canWrite(it) }, "nothing can be written before the answer is there")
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
        assertFalse(state.canWrite(IntakeTempMap.KFTARX), "the values on screen are the old peak's until the new ones are there")
        settle()
        assertTrue(state.canWrite(IntakeTempMap.KFTARX))
        assertEquals(137.0 / 135.003, proposed(0), 1e-4, "a decimal comma")
        for (text in listOf("20", "900", "abc")) {
            vm.updatePeakLoad(text)
            settle()
            assertFalse(state.validPeakLoad, text)
            assertFalse(state.canWrite(IntakeTempMap.KFTARX), text)
            assertEquals(137.0 / 135.003, proposed(0), 1e-4, text)
        }
        vm.updatePeakLoad("")
        settle()
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    @Test
    fun `each button writes its own map and says how that went`(@TempDir tmp: File) = onStock(tmp) {
        assertEquals(listOf(true, true, false, false), IntakeTempMap.entries.map { state.canWrite(it) }, "KFLDRL and FWFTBRTA take logs")
        vm.requestWrite(IntakeTempMap.KFLDRL)
        assertNull(state.pendingWrite)
        vm.requestWrite(IntakeTempMap.KFTARX)
        // Six engine speeds at -20.25 and 0 °C.
        assertEquals("Write 12 KFTARX cell(s) to the draft BIN? Axes remain untouched.", assertNotNull(state.pendingWrite).message)
        vm.dismissWrite()
        assertNull(vm.confirmWrite())
        assertEquals(emptyList(), writer.writtenSingles.toList())

        write(IntakeTempMap.KFTARX)
        assertEquals(1.0759, writer.writtenSingles.single().second.zAxis[6][0], 5e-4)
        assertEquals(mapOf<IntakeTempMap, BinWriteOutcome>(IntakeTempMap.KFTARX to BinWriteOutcome.Success), state.outcomes)
        assertEquals(listOf(false, true, false, false), IntakeTempMap.entries.map { state.canWrite(it) }, "KFTARX is as proposed now")

        writer.nextSingleOutcome = BinWriteOutcome.Error("the disk is full")
        vm.requestWrite(IntakeTempMap.LDIATA)
        vm.confirmWrite()
        vm.clearSuccessOutcome(IntakeTempMap.KFTARX)
        vm.clearSuccessOutcome(IntakeTempMap.LDIATA)
        assertEquals(mapOf<IntakeTempMap, BinWriteOutcome>(IntakeTempMap.LDIATA to BinWriteOutcome.Error("the disk is full")), state.outcomes)
    }

    @Test
    fun `an edited load stays through a write, new logs and a new peak, and goes with Reset`(@TempDir tmp: File) = onStock(tmp) {
        edit(6, 0, 140.0)
        assertEquals(mapOf(LoadCell(5000.0, -20.25) to 140.0), state.edits)
        assertEquals(140.0 / 135.003, proposed(0), 1e-4)
        edit(6, 1, 137.0)
        write(IntakeTempMap.KFTARX)
        assertEquals(listOf(140.0, 137.0), state.target!!.zAxis[6].take(2).map { Math.round(it * 1000) / 1000.0 })
        assertFalse(state.canWrite(IntakeTempMap.KFTARX))
        logs.nextIntakeTempRows = ColdLogs.rows(ColdLogs.density(-0.001))
        vm.onToolLogsChanged(listOf(File(tmp, "cold.csv")))
        settle()
        vm.updatePeakLoad("150")
        settle()
        assertEquals(2, state.edits.size)
        assertEquals(140.0 / 135.003, proposed(0), 1e-4)
        vm.resetEdits()
        settle()
        assertEquals(emptyMap(), state.edits)
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    /** A cell opened and closed again comes back as the table shows it, with one decimal. */
    @Test
    fun `a cell left as it was, or without a load, is no edit`(@TempDir tmp: File) = onStock(tmp) {
        for (load in listOf(145.2, 145.3, 0.0, -5.0)) {
            edit(6, 0, load)
            assertEquals(emptyMap(), state.edits, "$load")
        }
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    @Test
    fun `what KFTARX cannot store is held to its range`(@TempDir tmp: File) = onStock(tmp) {
        writer.encodableRangeResolver = { 0.0..1.5 }
        edit(6, 0, 400.0)
        assertEquals(1.5, proposed(0))
        assertEquals(1.5 * 135.003, state.target!!.zAxis[6][0], 1e-3)
    }

    @Test
    fun `edits go along into the draft of the file they were made on, and not into another file`(@TempDir tmp: File) = onStock(tmp) {
        edit(6, 0, 140.0)
        open(File(tmp, "R1.bin").copyTo(File(tmp, "draft.bin")))
        assertEquals(140.0 / 135.003, proposed(0), 1e-4)
        open(File(tmp, "other.bin").also { it.writeBytes(File(tmp, "R1.bin").readBytes().also { b -> b[0x20000] = (b[0x20000] + 1).toByte() }) })
        assertEquals(emptyMap(), state.edits)
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    /** Changes KFTARX in the open definition or file, which stays the same file. */
    private fun Car.kftarx(change: (TableDefinition, Map3d) -> Pair<TableDefinition, Map3d>) {
        calibration.updateState { s -> s.copy(tables = s.tables.map { (d, m) -> if (d.tableName == "KFTARX") change(d, m) else d to m }) }
        settle()
    }

    @Test
    fun `edits go when the file's KFTARX is read through another definition`(@TempDir tmp: File) = onStock(tmp) {
        edit(6, 0, 140.0)
        kftarx { definition, map -> definition.copy(tableDescription = "from another definition") to map }
        assertEquals(emptyMap(), state.edits)
        assertEquals(1.0759, proposed(0), 5e-4)
    }

    @Test
    fun `an edit goes with its breakpoint when an axis of KFTARX changes, and the others stay`(@TempDir tmp: File) = onStock(tmp) {
        edit(6, 4, 120.0)
        edit(6, 0, 140.0)
        kftarx { definition, map -> definition to Map3d(map).also { it.xAxis[4] = 55.0 } }
        assertNull(state.failure)
        assertEquals(mapOf(LoadCell(5000.0, -20.25) to 140.0), state.edits)
        assertEquals(1.0, proposed(4), 1e-9)
    }

    @Test
    fun `a write that was asked for before the values changed is not carried out`(@TempDir tmp: File) = onStock(tmp) {
        vm.requestWrite(IntakeTempMap.KFTARX)
        vm.updatePeakLoad("137")
        assertNull(vm.confirmWrite(), "while the new values are worked out")
        settle()
        vm.requestWrite(IntakeTempMap.KFTARX)
        vm.updatePeakLoad("")
        settle()
        assertNull(vm.confirmWrite(), "after")
        assertEquals(emptyList(), writer.writtenSingles.toList())
        vm.requestWrite(IntakeTempMap.KFTARX)
        settings.setHack5120(true)
        assertTrue(state.isAnalyzing, "the 5120 setting changes the pressures")
    }

    /** The logs fill 5 °C air 1.5 % better than the file's curve, which its 0 °C breakpoint follows by 1.0205. */
    @Test
    fun `the load follows FWFTBRTA's correction once that is in the file`(@TempDir tmp: File) =
        onStock(tmp, logs = FakeLogSessionRepository().apply { nextIntakeTempRows = ColdLogs.rows(ColdLogs.density(-0.001)) }) {
            assertTrue(state.canWrite(IntakeTempMap.FWFTBRTA))
            assertEquals(1.0353, proposed(1), 5e-4)
            write(IntakeTempMap.FWFTBRTA)
            assertEquals(1.0353 * 1.0205, proposed(1), 1e-3)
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
            assertTrue(IntakeTempMap.entries.none { state.canWrite(it) })
            logs.suspendGate = null
            vm.onToolLogsChanged(emptyList())
            settle()
            assertNull(state.failure)
            assertEquals(1.0759, proposed(0), 5e-4)
        }
    }

    @Test
    fun `a definition with the wrong KFTARX axis offers nothing to write`(@TempDir tmp: File) = onStock(tmp, xdf = ColdLogs.kftarxElsewhere(File(XDF), File(tmp, "elsewhere.xdf"))) {
        assertTrue(IntakeTempMap.entries.none { state.canWrite(it) })
        assertNull(state.target)
        assertTrue("0x1BDB6" in state.result!!.notes.single())
        vm.requestWrite(IntakeTempMap.KFTARX)
        assertNull(state.pendingWrite)
    }

    @Test
    fun `a pasted map edit survives a calculation already in progress`(@TempDir tmp: File) = onStock(tmp) {
        writer.encodableRangeResolver = { 0.0..1.99 }
        val map = IntakeTempMap.KFTARX
        val edited = Map3d(state.effectiveProposed(map)!!).also { it.zAxis[6][0] = 9.99 }
        duringAnalysis {
            assertNull(vm.pasteMap(map, edited))
        }

        assertTrue(state.isMapEdited(map))
        assertEquals(9.99, state.effectiveProposed(map)!!.zAxis[6][0])
        assertTrue("9.99" in state.writeBlockedReason(map).orEmpty())
    }

    @Test
    fun `a reset map edit stays reset after a calculation already in progress`(@TempDir tmp: File) = onStock(tmp) {
        val map = IntakeTempMap.KFTARX
        val original = state.effectiveProposed(map)!!.zAxis[6][0]
        val edited = Map3d(state.effectiveProposed(map)!!).also { it.zAxis[6][0] = 9.99 }
        vm.editMap(map, edited)
        assertTrue(state.isMapEdited(map))

        duringAnalysis { vm.resetMapEdit(map) }

        assertFalse(state.isMapEdited(map))
        assertEquals(original, state.effectiveProposed(map)!!.zAxis[6][0])
        assertTrue(state.canWrite(map))
    }

    private fun Car.duringAnalysis(action: () -> Unit) {
        // Quantization is called after the job captures the map edits and before it publishes its result.
        var called = false
        writer.storedValueResolver = { _, value ->
            if (!called) {
                called = true
                assertTrue(state.isAnalyzing)
                action()
            }
            value
        }
        vm.updatePeakLoad("")
        settle()
        assertTrue(called)
        assertFalse(state.isAnalyzing)
    }

    /** #294: the writer's own batch check, not only the cell encoding, is asked before the button is offered. */
    @Test
    fun `a proposal the writer would refuse disables its own panel only, before the button`(@TempDir tmp: File) = onStock(tmp) {
        assertTrue(state.canWrite(IntakeTempMap.KFTARX))
        writer.failingTableNames += "KFTARX"
        vm.updatePeakLoad("")
        settle()

        assertEquals("Out of range on KFTARX", state.writeBlockedReason(IntakeTempMap.KFTARX))
        assertTrue(state.canWrite(IntakeTempMap.LDIATA))
        vm.requestWrite(IntakeTempMap.KFTARX)
        assertNull(state.pendingWrite)
    }

    @Test
    fun `direct map edits and pastes validate storable range per panel without clamping and reset cleanly`(@TempDir tmp: File) = onStock(tmp) {
        assertNotNull(state.boostChart)
        assertTrue(state.boostChart!!.densityCurveMbar.isNotEmpty())

        writer.encodableRangeResolver = { 0.0..1.99 }
        val base = state.effectiveProposed(IntakeTempMap.KFTARX)!!
        val outOfRange = Map3d(base).also { it.zAxis[6][0] = 9.99 }
        vm.editMap(IntakeTempMap.KFTARX, outOfRange)

        assertTrue(state.isMapEdited(IntakeTempMap.KFTARX))
        assertEquals(9.99, state.effectiveProposed(IntakeTempMap.KFTARX)!!.zAxis[6][0], 1e-9, "User map edit must never be silently clamped (W5)")
        assertFalse(state.canWrite(IntakeTempMap.KFTARX))
        assertTrue("9.99" in state.writeBlockedReason(IntakeTempMap.KFTARX).orEmpty())
        assertTrue(state.canWrite(IntakeTempMap.LDIATA), "Refusal on KFTARX panel must not block LDIATA panel")

        // Dimension mismatch paste is refused cleanly
        val badPaste = vm.pasteMap(IntakeTempMap.KFTARX, Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(1.0))))
        assertNotNull(badPaste)

        // Valid paste updates cell and re-enables Write
        val validPaste = Map3d(base).also { it.zAxis[6][0] = 1.05 }
        assertNull(vm.pasteMap(IntakeTempMap.KFTARX, validPaste))
        assertTrue(state.canWrite(IntakeTempMap.KFTARX))
        assertEquals(1.05, state.effectiveProposed(IntakeTempMap.KFTARX)!!.zAxis[6][0], 1e-9)

        vm.resetMapEdit(IntakeTempMap.KFTARX)
        assertFalse(state.isMapEdited(IntakeTempMap.KFTARX))
        assertEquals(1.0759, state.effectiveProposed(IntakeTempMap.KFTARX)!!.zAxis[6][0], 5e-4)
    }
}
