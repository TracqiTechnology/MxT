package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.ProjectWorkspaceState
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import domain.session.CarSession
import ecu.api.EcuLogAdapter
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Verifies Captain points 6 & 7: leaving an oscillation run from Boost Control's other views restores steady maps. */
@OptIn(ExperimentalCoroutinesApi::class)
class OscillationRestoreFromSweepTest {

    @Test
    fun `finishing write and fixed-duty write from an oscillation run restore UMDYLDR and steady gains`(@TempDir dir: File) = runTest {
        runScenario(dir) { vm, writer, draft ->
            advanceUntilIdle()
            assertTrue(vm.uiState.value.fixedDuty?.holdsOscillationRun == true)
            assertEquals("Rev. 1 holds an oscillation run.", vm.uiState.value.fixedDuty?.warning)

            // Fixed-duty 0 % run write from an oscillation run must restore UMDYLDR, LDRQ0S, LDRQ1ST in the same batch.
            vm.requestRunWrite(WriteTarget.ToDraft(draft), duty = 0)
            val runPending = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val runByName = runPending.batch.associateBy { it.first.tableName }
            assertEquals(2.0, runByName["LDRQ0S"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(0.3, runByName["LDRQ1ST"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(100.0, runByName["UMDYLDR"]!!.second.zAxis[0][0], 1e-6)
            vm.dismissSweepWrite()

            // Finishing write from an oscillation run must also restore UMDYLDR, LDRQ0S, LDRQ1ST in the same batch.
            vm.requestFinishingWrite(WriteTarget.ToDraft(draft))
            val finishPending = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val finishByName = finishPending.batch.associateBy { it.first.tableName }
            assertEquals(2.0, finishByName["LDRQ0S"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(0.3, finishByName["LDRQ1ST"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(100.0, finishByName["UMDYLDR"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(BinWriteOutcome.Success, vm.confirmSweepWrite())
            val written = writer.writtenBatches.single().second.associateBy { it.first.tableName }
            assertEquals(2.0, written["LDRQ0S"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(0.3, written["LDRQ1ST"]!!.second.zAxis[0][0], 1e-6)
            assertEquals(100.0, written["UMDYLDR"]!!.second.zAxis[0][0], 1e-6)
        }
    }

    private fun TestScope.runScenario(
        dir: File,
        check: TestScope.(LdrpidViewModel, FakeBinWriteGateway, Draft) -> Unit
    ) {
        val stock = File(dir, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val draftFile = File(dir, "R1.bin").apply { writeBytes(byteArrayOf(1)) }
        val draft = Draft("me7", 1, 0, draftFile, Instant.EPOCH)
        val car = Car("me7", "owner", "551M", EcuPlatform.ME7, createdAt = Instant.EPOCH.toString(), revisions = listOf(
            Revision(0, "Stock", binFileName = stock.name, sourceFileName = stock.name, createdAt = Instant.EPOCH.toString())
        ))
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min")
        val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 3, xUnit = "mbar", yUnit = "1/min")
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 3, xUnit = "rpm", yUnit = "-")
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val cwDef = fakeTableDef("CWMDAPP", "CWMDAPP", "", rows = 1, cols = 1, xUnit = "", yUnit = "")
        val tvDef = fakeTableDef("TVLDMX", "TVLDMX", "%", rows = 1, cols = 1, xUnit = "", yUnit = "")

        val drl = Map3d(arrayOf(0.0, 10.0, 20.0), arrayOf(3000.0), arrayOf(arrayOf(0.0, 10.0, 20.0)))
        val imx = Map3d(arrayOf(200.0, 500.0, 800.0), arrayOf(3000.0), arrayOf(arrayOf(15.0, 25.0, 40.0)))
        val baseTables = listOf(
            drlDef to drl,
            sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0))),
            sIDef to Map3d(arrayOf(2000.0, 3000.0, 4000.0), arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3))),
            limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0))),
            cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
        )
        val maxLim = 2550.0
        val runTables = listOf(
            drlDef to drl,
            imxDef to imx,
            sPDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(10.0))),
            sIDef to Map3d(arrayOf(2000.0, 3000.0, 4000.0), arrayOf(0.0), arrayOf(arrayOf(0.0, 0.0, 0.0))),
            limDef to Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(maxLim))),
            cwDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0))),
            tvDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(95.0)))
        )
        val calibration = FakeCalibrationRepository(
            CalibrationState(
                binFile = draftFile,
                mapSource = draftFile,
                tables = runTables,
                tableDefinitions = runTables.map { it.first }
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
            revisionBins[car.id to 0] = stock
            binTables[stock] = baseTables
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                binFile = draftFile,
                revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, stock)),
                openDraft = WorkspaceOpenDraft(1, 0, draftFile)
            )
        )
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(draft)).apply {
            encodableRangeResolver = { axis ->
                if (axis == limDef.zAxis) 0.0..maxLim else 0.0..1000.0
            }
        }
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1, 0.2),
                    Header.RPM_COLUMN_HEADER to List(3) { 3000.0 },
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(3) { 95.0 },
                    Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(5.0, 10.0, 15.0),
                    Header.BAROMETRIC_PRESSURE_HEADER to List(3) { 1000.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1350.0, 1400.0, 1500.0),
                    Header.REQUESTED_PRESSURE_HEADER to List(3) { 1600.0 }
                )
            )
        }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, calibration, binWriter = writer, workspace = workspace, logsFactory = { logs }))
        )
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "osc-restore")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { vm -> check(vm, writer, draft) }
        } finally {
            scope.close()
            koin.close()
        }
    }
}
