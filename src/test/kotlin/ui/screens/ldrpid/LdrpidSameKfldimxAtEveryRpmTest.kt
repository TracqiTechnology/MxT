package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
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
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.OptimizerCalculator.BoostControlMode
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #439: a KFLDIMX that is the same at every rpm looks like feed-forward boost control to the app, and the KFLDRL worked
 * out for that can give the car less duty than the logs held. Boost Control linearizes such a file like every other.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LdrpidSameKfldimxAtEveryRpmTest {

    private val rpm = arrayOf(3000.0, 4000.0)
    private val duty = arrayOf(20.0, 35.0, 50.0, 65.0, 80.0)
    private val fileKfldrl = arrayOf(arrayOf(20.0, 35.0, 50.0, 65.0, 80.0), arrayOf(22.0, 37.0, 52.0, 67.0, 82.0))
    private val fileKfldimx = Array(2) { arrayOf(20.0, 40.0, 60.0, 80.0) }

    private val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 2, cols = 5, xUnit = "%", yUnit = "1/min")
    private val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 2, cols = 4, xUnit = "mbar", yUnit = "1/min")
    private val drl = Map3d(duty, rpm, fileKfldrl)
    private val imx = Map3d(arrayOf(400.0, 700.0, 1000.0, 1300.0), rpm, fileKfldimx)

    /** Twelve rows at each duty and 4000 rpm, all on their boost request; [boost] is mbar over an ambient of 1000. */
    private fun held(boost: List<Double>): EcuLogAdapter.ParsedLdrpidLogs {
        val rows = duty.zip(boost).flatMap { row -> List(12) { row } }
        return EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = mapOf(
                Header.TIME_STAMP_COLUMN_HEADER to rows.indices.map { it * 0.1 },
                Header.RPM_COLUMN_HEADER to rows.map { 4000.0 },
                Header.THROTTLE_PLATE_ANGLE_HEADER to rows.map { 99.0 },
                Header.WASTEGATE_DUTY_CYCLE_HEADER to rows.map { it.first },
                Header.BAROMETRIC_PRESSURE_HEADER to rows.map { 1000.0 },
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to rows.map { 1000.0 + it.second },
                Header.REQUESTED_PRESSURE_HEADER to rows.map { 1000.0 + it.second }
            )
        )
    }

    @Test
    fun `KFLDRL and KFLDIMX are the linearization of the measured boost`(@TempDir tmp: File) = runTest {
        page(tmp, held(listOf(400.0, 800.0, 1000.0, 1100.0, 1200.0))) { vm, _ ->
            assertEquals(
                BoostControlMode.FEED_FORWARD_PRECONTROL, OptimizerCalculator.detectBoostControlMode(imx, drl),
                "the file must be one the app takes for feed-forward"
            )
            val state = vm.uiState.value

            // The line from 400 mbar at 20 % to 1200 at 80 % is at 800, 1000 and 1200 mbar in the 50, 65 and 80 %
            // columns. The log made 800 with 35 % duty, 1000 with 50 % and 1200 with 80 %.
            val kfldrl = assertNotNull(state.kfldrlMap).zAxis[1]
            assertEquals(20.0, kfldrl[0], 1e-6)
            assertEquals(35.0, kfldrl[2], 1e-6)
            assertEquals(50.0, kfldrl[3], 1e-6)
            assertEquals(80.0, kfldrl[4], 1e-6)
            assertEquals(fileKfldrl[0].toList(), state.kfldrlMap!!.zAxis[0].toList(), "no log at 3000 rpm")
            assertTrue(state.proposes(BoostMap.KFLDRL) && state.proposes(BoostMap.KFLDIMX))

            assertNull(state.proposal!!.kfldimxNote, "the page says it ran feed-forward")
            assertTrue(state.steadyDutyApplies, "KFLDIMX from steady duty is kept from the tuner")
        }
    }

    @Test
    fun `a file whose logs cannot be linearized keeps both maps`(@TempDir tmp: File) = runTest {
        page(tmp, held(listOf(1200.0, 1100.0, 1000.0, 800.0, 400.0))) { vm, writer ->
            val state = vm.uiState.value

            assertEquals(fileKfldrl.map { it.toList() }, assertNotNull(state.kfldrlMap).zAxis.map { it.toList() })
            assertEquals(fileKfldimx.map { it.toList() }, assertNotNull(state.kfldimxMap).zAxis.map { it.toList() })
            assertFalse(state.proposes(BoostMap.KFLDRL) || state.proposes(BoostMap.KFLDIMX))
            assertEquals(LDRPID_NOTHING_TO_WRITE, state.nothingToWriteReason)

            vm.requestWrite()
            advanceUntilIdle()
            assertEquals(BinWriteOutcome.Error(LDRPID_NOTHING_TO_WRITE), vm.uiState.value.writeOutcome)
            assertTrue(writer.writtenSingles.isEmpty() && writer.writtenBatches.isEmpty())
        }
    }

    @Test
    fun `choosing Feed-forward proposes KFLDRL alone and keeps the file's KFLDIMX`(@TempDir tmp: File) = runTest {
        page(tmp, held(listOf(400.0, 800.0, 1000.0, 1100.0, 1200.0))) { vm, _ ->
            assertTrue(vm.uiState.value.showsBoostStrategy, "a KFLDIMX equal at every rpm offers the choice")
            assertFalse(vm.uiState.value.feedForward, "the shape of the file selects nothing")

            vm.setFeedForward(true)
            advanceUntilIdle()

            val state = vm.uiState.value
            assertEquals(BoostControlMode.FEED_FORWARD_PRECONTROL, assertNotNull(state.proposal).strategy)
            assertTrue(state.proposes(BoostMap.KFLDRL))
            assertFalse(state.proposes(BoostMap.KFLDIMX))
            assertEquals(fileKfldimx.map { it.toList() }, state.kfldimxMap!!.zAxis.map { it.toList() })

            vm.setFeedForward(false)
            advanceUntilIdle()
            assertEquals(BoostControlMode.BOSCH_LINEARIZED_PID, vm.uiState.value.proposal?.strategy)
        }
    }

    @Test
    fun `a saved Feed-forward on a KFLDIMX that differs by rpm proposes KFLDRL alone, on any car's choice`(
        @TempDir tmp: File
    ) = runTest {
        val differs = arrayOf(arrayOf(20.0, 40.0, 60.0, 80.0), arrayOf(30.0, 50.0, 70.0, 90.0))
        page(tmp, held(listOf(400.0, 800.0, 1000.0, 1100.0, 1200.0)), differs, feedForward = true) { vm, _ ->
            val state = vm.uiState.value
            assertNull(state.writeBlockReason)
            assertTrue(state.showsBoostStrategy, "the choice stays reachable")
            assertEquals(BoostControlMode.FEED_FORWARD_PRECONTROL, assertNotNull(state.proposal).strategy)
            assertTrue(state.proposes(BoostMap.KFLDRL))
            assertFalse(state.proposes(BoostMap.KFLDIMX))
            assertEquals(differs.map { it.toList() }, state.kfldimxMap!!.zAxis.map { it.toList() })

            vm.setFeedForward(false)
            advanceUntilIdle()
            assertNull(vm.uiState.value.writeBlockReason)
            assertEquals(BoostControlMode.BOSCH_LINEARIZED_PID, vm.uiState.value.proposal?.strategy)
            assertTrue(vm.uiState.value.showsBoostStrategy, "every car with both maps offers the choice")
        }
    }

    @Test
    fun `going back to a strategy brings back its cells, ticks and typed values`(@TempDir tmp: File) = runTest {
        page(tmp, held(listOf(400.0, 800.0, 1000.0, 1100.0, 1200.0))) { vm, _ ->
            fun cells(map: Map3d?) = map?.zAxis?.map { it.toList() }
            fun typed(map: Map3d, value: Double) = Map3d(
                map.xAxis, map.yAxis, map.zAxis.mapIndexed { r, row ->
                    Array(row.size) { c -> if (r == 0 && c == 0) value else row[c] }
                }.toTypedArray()
            )
            vm.editKfldrl(typed(assertNotNull(vm.uiState.value.kfldrlMap), 21.0))
            vm.editKfldimx(typed(assertNotNull(vm.uiState.value.kfldimxMap), 22.0))
            vm.tick(BoostMap.KFLDIMX, false)
            val drl = cells(vm.uiState.value.kfldrlMap)
            val imx = cells(vm.uiState.value.kfldimxMap)

            vm.setFeedForward(true)
            advanceUntilIdle()
            val feedForwardDrl = assertNotNull(vm.uiState.value.kfldrlMap)
            assertEquals(null, vm.uiState.value.editedKfldrl, "the other strategy's table is not the one typed over")
            vm.editKfldrl(typed(feedForwardDrl, 23.0))
            vm.tick(BoostMap.KFLDRL, false)
            val forward = cells(vm.uiState.value.kfldrlMap)

            vm.setFeedForward(false)
            advanceUntilIdle()
            val back = vm.uiState.value
            assertEquals(BoostControlMode.BOSCH_LINEARIZED_PID, back.proposal?.strategy)
            assertEquals(drl, cells(back.kfldrlMap))
            assertEquals(imx, cells(back.kfldimxMap))
            assertTrue(back.writeKfldrlTicked, "KFLDRL was ticked under Bosch PID")
            assertFalse(back.writeKfldimxTicked, "KFLDIMX was not")

            vm.setFeedForward(true)
            advanceUntilIdle()
            assertEquals(forward, cells(vm.uiState.value.kfldrlMap))
            assertFalse(vm.uiState.value.writeKfldrlTicked)
        }
    }

    private fun TestScope.page(
        tmp: File,
        parsed: EcuLogAdapter.ParsedLdrpidLogs,
        kfldimxZ: Array<Array<Double>> = fileKfldimx,
        feedForward: Boolean = false,
        test: TestScope.(LdrpidViewModel, FakeBinWriteGateway) -> Unit
    ) {
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(drlDef to drl, imxDef to Map3d(imx.xAxis, imx.yAxis, kfldimxZ)),
                tableDefinitions = listOf(drlDef, imxDef),
                binFile = bin,
                mapSource = bin,
                xdfSource = File(tmp, "8D0907551M.xdf")
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
        cal.assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to Map3d(imx.xAxis, imx.yAxis, kfldimxZ))
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = parsed }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val koin = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers, cal, binWriter = writer, logsFactory = { logs },
                    settings = FakeCarSettingsRepository(initialFeedForward = feedForward)
                )
            )
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "ldrpid-439")
            val vm = scope.get<LdrpidViewModel> { parametersOf(context) }
            vm.onToolLogsChanged("rev0:wot.csv", listOf(File(tmp, "wot.csv")), "1 log from Rev. 0", hasLogs = true)
            advanceUntilIdle()
            test(vm, writer)
            vm.close()
            scope.close()
        } finally {
            koin.close()
        }
    }
}
