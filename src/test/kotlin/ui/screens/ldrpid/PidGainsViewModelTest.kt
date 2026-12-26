package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import data.project.CarContext
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The PID gains view of an ME7 car, whose one 2D gain map is KFLDRQ2, over a pull that overshoots its request. */
@OptIn(ExperimentalCoroutinesApi::class)
class PidGainsViewModelTest {

    private val rpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
    private val lde = arrayOf(50.0, 100.0, 200.0, 400.0)

    private val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 4, cols = 4, xUnit = "mbar", yUnit = "1/min")
    private val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 30.0 } })
    private val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 4, cols = 3, xUnit = "%", yUnit = "1/min")
    private val drl = Map3d(arrayOf(20.0, 50.0, 80.0), rpm, Array(4) { arrayOf(20.0, 50.0, 80.0) })
    private val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 4, cols = 2, xUnit = "mbar", yUnit = "1/min")
    private val imx = Map3d(arrayOf(500.0, 1500.0), rpm, Array(4) { Array(2) { 80.0 } })

    /** Short of the request for five samples, then 200 mbar over it. */
    private val overshoot = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(20) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to List(20) { 3500.0 + it * 25.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(20) { 99.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(20) { 70.0 },
            Header.BAROMETRIC_PRESSURE_HEADER to List(20) { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(20) { if (it < 5) 2200.0 else 2700.0 },
            Header.REQUESTED_PRESSURE_HEADER to List(20) { 2500.0 }
        )
    )

    private class Page(
        val vm: PidGainsViewModel,
        val calibration: FakeCalibrationRepository,
        val writer: FakeBinWriteGateway,
        val logs: FakeLogSessionRepository
    )

    private fun TestScope.page(tmp: File, gate: CompletableDeferred<Unit>? = null, test: TestScope.(Page) -> Unit) {
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(q2Def, drlDef, imxDef),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = overshoot
            suspendGate = gate
        }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, cal, binWriter = writer, logsFactory = { logs }))
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-pid")
            val vm = scope.get<PidGainsViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()
            test(Page(vm, cal, writer, logs))
            vm.close()
        } finally {
            koin.close()
        }
    }

    @Test
    fun `the one write holds the changed gain map without its axes`(@TempDir tmp: File) = runTest {
        page(tmp) { page ->
            assertEquals(PidGain.KFLDRQ2, page.vm.uiState.value.gain)
            val suggested = assertNotNull(page.vm.uiState.value.suggested(PidGain.KFLDRQ2))
            assertTrue(suggested.zAxis.any { row -> row.any { it > 30.0 } }, "an overshoot raises D")

            page.vm.requestWrite()
            assertEquals("Are you sure you want to write KFLDRQ2 to the binary?", page.vm.uiState.value.pendingWrite?.message)
            assertEquals(BinWriteOutcome.Success, page.vm.confirmWrite())

            val (definition, map) = page.writer.writtenBatches.single().second.single()
            assertEquals("KFLDRQ2", definition.tableName)
            assertEquals(0, map.xAxis.size + map.yAxis.size, "the lde and rpm axes are shared and stay")
            assertEquals(suggested.zAxis.map { it.toList() }, map.zAxis.map { it.toList() })
        }
    }

    @Test
    fun `a typed gain is what is written, and reset goes back to the suggestion`(@TempDir tmp: File) = runTest {
        page(tmp) { page ->
            val typed = Map3d(lde, rpm, Array(4) { Array(4) { 31.0 } })
            page.vm.edit(PidGain.KFLDRQ2, typed)
            assertEquals(31.0, page.vm.uiState.value.writes.single().second.zAxis[0][0])

            page.vm.reset(PidGain.KFLDRQ2)

            assertEquals(
                page.vm.uiState.value.suggested(PidGain.KFLDRQ2)?.zAxis?.map { it.toList() },
                page.vm.uiState.value.writes.single().second.zAxis.map { it.toList() }
            )
        }
    }

    @Test
    fun `a load in flight when the BIN changes does not land`(@TempDir tmp: File) = runTest {
        val first = CompletableDeferred<Unit>()
        page(tmp, gate = first) { page ->
            val second = CompletableDeferred<Unit>()
            page.logs.suspendGate = second
            val other = File(tmp, "4Z7907551R.bin").apply { writeBytes(ByteArray(64)) }
            page.calibration.updateState { it.copy(binFile = other, mapSource = other) }
            runCurrent()
            first.complete(Unit)
            advanceUntilIdle()

            assertNull(page.vm.uiState.value.optimization, "the load of the BIN that is gone landed")
            assertEquals(2, page.logs.ldrpidParseCalls)
        }
    }
}
