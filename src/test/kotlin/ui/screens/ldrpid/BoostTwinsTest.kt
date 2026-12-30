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
import domain.model.ldrpid.BoostTwin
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
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BoostTwinsTest {

    @Test
    fun `finishing writes low-lift twins as copies of the written main maps and omits them when unticked`(@TempDir dir: File) = runTest {
        withTwinPage(dir) { vm, draft ->
            vm.onToolLogsChanged("pulls", listOf(File(dir, "pulls.csv")), "Pulls", hasLogs = true)
            advanceUntilIdle()

            // Edit both main maps to known hand-derived values so the twin copies are verified directly.
            val editedDrl = Map3d(
                arrayOf(0.0, 20.0, 40.0),
                arrayOf(3000.0),
                arrayOf(arrayOf(5.0, 22.5, 45.0))
            )
            val editedImx = Map3d(
                arrayOf(200.0, 500.0, 800.0),
                arrayOf(3000.0),
                arrayOf(arrayOf(18.0, 33.0, 52.0))
            )
            vm.editKfldrl(editedDrl)
            vm.editKfldimx(editedImx)
            vm.useTheseLogs()

            // Both ticked: Finish batch writes KFLDRL + KFLDRLAVS (copy of KFLDRL) and KFLDIMX + KFLDIAVSMX (copy of KFLDIMX).
            vm.requestFinishingWrite(WriteTarget.ToDraft(draft))
            val both = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val byName = both.batch.associate { it.first.tableName to it.second }
            val drlTwin = assertNotNull(byName["KFLDRLAVS"], "KFLDRLAVS must be written with KFLDRL; got ${both.names}")
            assertNotEquals(
                listOf(1.0, 11.0, 21.0),
                drlTwin.zAxis[0].toList(),
                "KFLDRLAVS must not revert to its original cells"
            )
            assertEquals(listOf(5.0, 22.5, 45.0), drlTwin.zAxis[0].toList())

            val imxTwin = assertNotNull(byName["KFLDIAVSMX"], "KFLDIAVSMX must be written with KFLDIMX; got ${both.names}")
            assertEquals(listOf(18.0, 33.0, 52.0), imxTwin.zAxis[0].toList())
            assertTrue("KFLDRLAVS" in both.names && "KFLDIAVSMX" in both.names, "Band names must list twins: ${both.names}")
            vm.dismissSweepWrite()

            // Untick KFLDRL: KFLDRLAVS must also drop out of the batch while KFLDIMX + KFLDIAVSMX stay.
            vm.tick(BoostMap.KFLDRL, false)
            vm.requestFinishingWrite(WriteTarget.ToDraft(draft))
            val imxOnly = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val imxOnlyByName = imxOnly.batch.associate { it.first.tableName to it.second }
            assertNull(imxOnlyByName["KFLDRL"])
            assertNull(imxOnlyByName["KFLDRLAVS"], "KFLDRLAVS must not be written when KFLDRL is unticked")
            assertNotNull(imxOnlyByName["KFLDIMX"])
            assertNotNull(imxOnlyByName["KFLDIAVSMX"])
            vm.dismissSweepWrite()

            // Tick KFLDRL, untick KFLDIMX: KFLDIAVSMX must drop out while KFLDRL + KFLDRLAVS stay.
            vm.tick(BoostMap.KFLDRL, true)
            vm.tick(BoostMap.KFLDIMX, false)
            vm.requestFinishingWrite(WriteTarget.ToDraft(draft))
            val drlOnly = assertNotNull(vm.uiState.value.pendingSweepWrite, vm.uiState.value.writeOutcome.toString())
            val drlOnlyByName = drlOnly.batch.associate { it.first.tableName to it.second }
            assertNotNull(drlOnlyByName["KFLDRL"])
            assertNotNull(drlOnlyByName["KFLDRLAVS"])
            assertNull(drlOnlyByName["KFLDIMX"])
            assertNull(drlOnlyByName["KFLDIAVSMX"], "KFLDIAVSMX must not be written when KFLDIMX is unticked")
        }
    }

    @Test
    fun `BoostTwin copies exact values when axes match, follows moved shared axis, and resamples when shape differs`() {
        val mainDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 2, cols = 3, xUnit = "hPa", yUnit = "1/min", xAddress = 0x5000, zAddress = 0x3000)
        val mainNew = Map3d(
            arrayOf(200.0, 600.0, 1000.0),
            arrayOf(2000.0, 4000.0),
            arrayOf(
                arrayOf(10.0, 30.0, 50.0),
                arrayOf(20.0, 40.0, 60.0),
            )
        )

        // Shared load axis (same address 0x5000): twin gets new load breakpoints and exact Z copy.
        val sharedTwinDef = fakeTableDef("KFLDIAVSMX", "KFLDIAVSMX", "%", rows = 2, cols = 3, xUnit = "hPa", yUnit = "1/min", xAddress = 0x5000, zAddress = 0x4000)
        val sharedTwinOld = Map3d(
            arrayOf(150.0, 450.0, 750.0),
            arrayOf(2000.0, 4000.0),
            arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0))
        )
        val sharedResult = BoostTwin.copyToTwin(mainDef, mainNew, sharedTwinDef, sharedTwinOld)
        assertEquals(listOf(200.0, 600.0, 1000.0), sharedResult.xAxis.toList())
        assertEquals(listOf(10.0, 30.0, 50.0), sharedResult.zAxis[0].toList())
        assertEquals(listOf(20.0, 40.0, 60.0), sharedResult.zAxis[1].toList())

        // Different shape and own axis (different address 0x6000): bilinearly resampled onto twin's own breakpoints.
        val differentTwinDef = fakeTableDef("KFLDRLAVS", "KFLDRLAVS", "%", rows = 2, cols = 2, xUnit = "hPa", yUnit = "1/min", xAddress = 0x6000, zAddress = 0x4100)
        val differentTwinOld = Map3d(
            arrayOf(400.0, 800.0),
            arrayOf(3000.0, 5000.0),
            arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0))
        )
        val resampled = BoostTwin.copyToTwin(mainDef, mainNew, differentTwinDef, differentTwinOld)
        assertEquals(listOf(400.0, 800.0), resampled.xAxis.toList())
        assertEquals(listOf(3000.0, 5000.0), resampled.yAxis.toList())
        // At rpm=3000 (halfway 2000..4000): row is [15, 35, 55] at [200, 600, 1000] -> 25 at 400, 45 at 800.
        assertEquals(25.0, resampled.zAxis[0][0], 1e-6)
        assertEquals(45.0, resampled.zAxis[0][1], 1e-6)
        // At rpm=5000 (clamped at 4000): row is [20, 40, 60] at [200, 600, 1000] -> 30 at 400, 50 at 800.
        assertEquals(30.0, resampled.zAxis[1][0], 1e-6)
        assertEquals(50.0, resampled.zAxis[1][1], 1e-6)
    }

    private fun TestScope.withTwinPage(
        dir: File,
        check: TestScope.(LdrpidViewModel, Draft) -> Unit
    ) {
        val draft = Draft("med17", 1, 0, File(dir, "R1.bin").apply { writeBytes(byteArrayOf(1)) }, Instant.EPOCH)
        val stock = File(dir, "R0.bin").apply { writeBytes(byteArrayOf(0)) }
        val car = Car(
            "med17", "owner", "404H", EcuPlatform.MED17, createdAt = Instant.EPOCH.toString(),
            revisions = listOf(
                Revision(0, "Stock", binFileName = stock.name, sourceFileName = stock.name, createdAt = Instant.EPOCH.toString())
            )
        )
        val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min", zAddress = 0x1000)
        val drlTwinDef = fakeTableDef("KFLDRLAVS", "KFLDRLAVS", "%", rows = 1, cols = 3, xUnit = "%", yUnit = "1/min", zAddress = 0x2000)
        val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 1, cols = 3, xUnit = "hPa", yUnit = "1/min", zAddress = 0x3000)
        val imxTwinDef = fakeTableDef("KFLDIAVSMX", "KFLDIAVSMX", "%", rows = 1, cols = 3, xUnit = "hPa", yUnit = "1/min", zAddress = 0x4000)

        val drlOrig = Map3d(arrayOf(0.0, 20.0, 40.0), arrayOf(3000.0), arrayOf(arrayOf(0.0, 20.0, 40.0)))
        val drlTwinOrig = Map3d(arrayOf(0.0, 20.0, 40.0), arrayOf(3000.0), arrayOf(arrayOf(1.0, 11.0, 21.0)))
        val imxOrig = Map3d(arrayOf(200.0, 500.0, 800.0), arrayOf(3000.0), arrayOf(arrayOf(15.0, 25.0, 40.0)))
        val imxTwinOrig = Map3d(arrayOf(200.0, 500.0, 800.0), arrayOf(3000.0), arrayOf(arrayOf(10.0, 20.0, 30.0)))

        val tables = listOf(
            drlDef to drlOrig,
            drlTwinDef to drlTwinOrig,
            imxDef to imxOrig,
            imxTwinDef to imxTwinOrig
        )
        val calibration = FakeCalibrationRepository(
            CalibrationState(
                binFile = draft.binFile,
                mapSource = draft.binFile,
                tables = tables,
                tableDefinitions = tables.map { it.first }
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drlOrig)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imxOrig)
            revisionBins[car.id to 0] = stock
            binTables[stock] = tables
        }
        val workspace = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(
                openCarId = car.id,
                binFile = draft.binFile,
                revisions = listOf(WorkspaceRevisionBin(0, "Stock", false, stock)),
                openDraft = WorkspaceOpenDraft(1, 0, draft.binFile)
            )
        )
        val writer = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler))
        val logs = FakeLogSessionRepository().apply {
            nextLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
                me7FormatValues = mapOf(
                    Header.TIME_STAMP_COLUMN_HEADER to List(6) { it * 0.1 },
                    Header.RPM_COLUMN_HEADER to List(6) { 3000.0 },
                    Header.THROTTLE_PLATE_ANGLE_HEADER to List(6) { 95.0 },
                    Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(0.0, 0.0, 0.0, 40.0, 40.0, 40.0),
                    Header.BAROMETRIC_PRESSURE_HEADER to List(6) { 1000.0 },
                    Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1300.0, 1300.0, 1300.0, 1900.0, 1900.0, 1900.0),
                    Header.REQUESTED_PRESSURE_HEADER to List(6) { 1800.0 }
                )
            )
        }
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers, calibration, binWriter = writer, workspace = workspace, logsFactory = { logs }))
        )
        val context = CarContext.forCar(car)
        val (scope, _) = MxTKoin.openCarScope(koin.koin, context, "boost-twins")
        try {
            val session = scope.get<CarSession> { parametersOf(context) }
            LdrpidViewModel(session).use { vm -> check(vm, draft) }
        } finally {
            scope.close()
            koin.close()
        }
    }
}
