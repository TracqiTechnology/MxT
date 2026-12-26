package di

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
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
import domain.port.KfvpdksdLogOutcome
import domain.port.PlsolSettings
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.plsol.PbrintsSource
import ui.screens.plsol.PlsolViewModel
import java.io.File
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure in-memory fake-backed tests for Wave 3A ViewModels ([MlhfmViewModel], [PlsolViewModel],
 * [KfvpdksdViewModel], [KfzwViewModel]) wired through isolated Koin car scopes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave3AViewModelTest {

    @Test
    fun `MlhfmViewModel seeds initial MLHFM curve and reacts to calibration updates`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val mlhfmDef = fakeTableDef("MLHFM", "Mass Air Flow Linearization", "kg/h", rows = 3, cols = 1)
        val mlhfmMap = Map3d(
            arrayOf(0.0),
            arrayOf(1.0, 2.5, 4.5),
            arrayOf(arrayOf(25.0), arrayOf(180.0), arrayOf(620.0))
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = listOf(mlhfmDef to mlhfmMap), tableDefinitions = listOf(mlhfmDef))
        ).apply { assignSlot(CalibrationMapSlot.MLHFM, mlhfmDef to mlhfmMap) }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), calibration = cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "mlhfm-test")
            val vm = scope.get<MlhfmViewModel> { parametersOf(ctx) }

            assertEquals("MLHFM Mass Air Flow Linearization", vm.uiState.value.statusText)
            assertEquals(3, vm.uiState.value.chartPoints.size)
            assertEquals(180.0, vm.uiState.value.chartPoints[1].second, 1e-6)

            cal.assignSlot(CalibrationMapSlot.MLHFM, null)
            advanceUntilIdle()
            assertEquals("No Definition Selected", vm.uiState.value.statusText)
            assertTrue(vm.uiState.value.chartPoints.isEmpty())

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `a pbrints_w set by a profile replaces the one typed earlier on Boost Request`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settings = FakeCarSettingsRepository()
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), settings = settings))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "plsol-profile")
            val first = scope.get<PlsolViewModel> { parametersOf(ctx) }
            first.updatePbrints("0")
            assertEquals(PbrintsSource.TYPED, first.uiState.value.pbrintsSource)

            // A profile applied while the page is open.
            settings.savePlsolSettings(settings.loadPlsolSettings().copy(pbrints = 340.0))
            settings.bumpProfileVersion()
            advanceUntilIdle()
            assertEquals("340.0", first.uiState.value.pbrints)
            assertEquals(PbrintsSource.SAVED, first.uiState.value.pbrintsSource)
            first.close()

            // And one applied while the tuner was elsewhere, seen when the page is opened again.
            val typed = scope.get<PlsolViewModel> { parametersOf(ctx) }
            typed.updatePbrints("0")
            typed.close()
            settings.savePlsolSettings(settings.loadPlsolSettings().copy(pbrints = 250.0))
            val returned = scope.get<PlsolViewModel> { parametersOf(ctx) }
            assertEquals("250.0", returned.uiState.value.pbrints)
            assertEquals(PbrintsSource.SAVED, returned.uiState.value.pbrintsSource)
            returned.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `PlsolViewModel auto-fills MED17 fupsrls and pbrints from WOT logs and tracks source transitions`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val settings = FakeCarSettingsRepository(
            initialPlsolFull = PlsolSettings(
                barometricPressure = 1000.0,
                intakeAirTemperature = 20.0,
                kfurl = 0.1037,
                pbrints = PlsolSettings.DEFAULT_PBRINTS_HPA,
                displacement = 2.5,
                rpm = 7000
            )
        )
        val logs = FakeLogSessionRepository().apply {
            nextPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
                loadValues = listOf(60.0, 180.0, 210.0),
                pressureValues = listOf(1100.0, 2400.0, 2600.0),
                baroValues = listOf(995.0, 998.0, 1002.0),
                throttleValues = listOf(25.0, 99.0, 100.0), // Only indices 1, 2 are WOT
                fupsrlsValues = listOf(0.08, 0.1100, 0.1140),
                pbrintsValues = listOf(120.0, 330.0, 350.0),
                intakeTempValues = listOf(25.0, 32.0, 34.0)
            )
        }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    settings = settings,
                    logsFactory = { logs }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "plsol-med17")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.usesAdaptiveVe)
            assertEquals(PbrintsSource.MISSING, vm.uiState.value.pbrintsSource)
            assertNotNull(vm.uiState.value.pbrintsNoteText)

            vm.loadLogFiles(listOf(File("pull.csv")), "Rev. 1")
            advanceUntilIdle()

            assertEquals(2, vm.uiState.value.loggedPoints.size)
            assertEquals(PbrintsSource.LOGGED, vm.uiState.value.pbrintsSource)
            assertNull(vm.uiState.value.pbrintsNoteText)
            assertEquals("340.0", vm.uiState.value.pbrints)
            assertEquals("0.1120", vm.uiState.value.kfurl)
            assertEquals(340.0, settings.plsolSettings.value.pbrints, 1e-6)
            assertEquals(0.1120, settings.plsolSettings.value.kfurl, 1e-6)

            // Subsequent log without pbrints_w downgrades LOGGED -> SAVED (non-default 340.0)
            logs.nextPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
                loadValues = listOf(190.0),
                pressureValues = listOf(2500.0),
                baroValues = listOf(1000.0),
                throttleValues = listOf(100.0),
                fupsrlsValues = listOf(0.1120),
                pbrintsValues = emptyList()
            )
            vm.loadLogFiles(listOf(File("pull2.csv")), "Rev. 2")
            advanceUntilIdle()
            assertEquals(PbrintsSource.SAVED, vm.uiState.value.pbrintsSource)
            assertTrue(vm.uiState.value.pbrintsNoteText!!.contains("using the saved"))

            // Typing hand-entered value marks TYPED and survives a log without pbrints_w
            vm.updatePbrints("280")
            assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)
            vm.loadLogFiles(listOf(File("pull3.csv")), "Rev. 3")
            advanceUntilIdle()
            assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)

            // #314: typing 0 marks TYPED and survives recreating PlsolViewModel within the same CarScope
            vm.updatePbrints("0")
            assertEquals(PbrintsSource.TYPED, vm.uiState.value.pbrintsSource)
            assertEquals("pbrints_w entered by hand: using 0.0 hPa", vm.uiState.value.pbrintsNoteText)
            vm.close()

            val returnedVm = scope.get<PlsolViewModel> { parametersOf(ctx) }
            assertEquals(PbrintsSource.TYPED, returnedVm.uiState.value.pbrintsSource)
            assertEquals("pbrints_w entered by hand: using 0.0 hPa", returnedVm.uiState.value.pbrintsNoteText)

            // #303: refusing or failing on a later log clears previously plotted WOT points
            logs.nextPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
                loadValues = listOf(190.0),
                pressureValues = listOf(2500.0),
                baroValues = listOf(1000.0),
                throttleValues = listOf(100.0),
            )
            returnedVm.loadLogFiles(listOf(File("good.csv")), "Rev. 3")
            advanceUntilIdle()
            assertEquals(1, returnedVm.uiState.value.loggedPoints.size)

            logs.nextPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
                loadValues = emptyList(),
                pressureValues = emptyList(),
                baroValues = emptyList(),
                throttleValues = emptyList(),
                problem = "Missing pvdks_w",
            )
            returnedVm.loadLogFiles(listOf(File("bad.csv")), "Rev. 3")
            advanceUntilIdle()
            assertEquals("Missing pvdks_w", returnedVm.uiState.value.logProblem)
            assertTrue(returnedVm.uiState.value.loggedPoints.isEmpty())
            assertTrue(returnedVm.uiState.value.loggedPointsMbar.isEmpty())
            assertTrue(returnedVm.uiState.value.loggedWotRpmPoints.isEmpty())
            assertFalse(returnedVm.uiState.value.hasLogs)

            returnedVm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `PlsolViewModel cancels in-flight log parse on CarScope close`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gate = CompletableDeferred<Unit>()
        val logs = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
                loadValues = listOf(200.0),
                pressureValues = listOf(2400.0),
                baroValues = listOf(1000.0),
                throttleValues = listOf(100.0)
            )
        }
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher), logsFactory = { logs }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "plsol-cancel")
            val vm = scope.get<PlsolViewModel> { parametersOf(ctx) }

            vm.loadLogFiles(listOf(File("slow.csv")), "Slow")
            testScheduler.runCurrent()
            assertTrue(vm.uiState.value.showProgress)

            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.loggedPoints.isEmpty())
            vm.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KfvpdksdViewModel generates suggestion, flags WGDC warning, writes shared-axis batch, and guards MED9 KFVPDKLD`(
        @TempDir tempDir: Path
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val binFile = tempDir.resolve("me7.bin").toFile().apply { writeBytes(ByteArray(256)) }

        fun ratioAxis(id: String, count: Int, addr: Int, eq: String) = AxisDefinition(
            id = id,
            type = 0,
            address = addr,
            indexCount = count,
            sizeBits = 16,
            rowCount = if (id == "z") 3 else 1,
            columnCount = if (id == "z") 4 else count,
            unit = "",
            equation = eq,
            varId = "X",
            axisValues = emptyList()
        )
        val kfvpdksdDef = TableDefinition(
            tableName = "KFVPDKSD",
            tableDescription = "Max permissible pressure ratio",
            xAxis = ratioAxis("x", 4, 0x100, "X*0.000030517578125"),
            yAxis = ratioAxis("y", 3, 0x120, "X*40"),
            zAxis = ratioAxis("z", 12, 0x140, "X*0.000030517578125")
        )
        val kfvpdksdMap = Map3d(
            arrayOf(0.95, 1.00, 1.05, 1.15),
            arrayOf(2000.0, 4000.0, 6000.0),
            arrayOf(
                arrayOf(0.95, 0.95, 1.0, 1.0),
                arrayOf(0.95, 0.95, 1.0, 1.0),
                arrayOf(0.95, 0.95, 1.0, 1.0)
            )
        )
        val kfvpdksdSiblingDef = TableDefinition(
            tableName = "KFVPDKSE",
            tableDescription = "Shared ratio sibling",
            xAxis = ratioAxis("x", 4, 0x100, "X*0.000030517578125"),
            yAxis = ratioAxis("y", 3, 0x220, "X*40"),
            zAxis = ratioAxis("z", 12, 0x240, "X*0.000030517578125")
        )
        val kfvpdksdSiblingMap = Map3d(
            arrayOf(0.95, 1.00, 1.05, 1.15),
            arrayOf(2000.0, 4000.0, 6000.0),
            arrayOf(
                arrayOf(0.96, 0.97, 0.99, 1.0),
                arrayOf(0.96, 0.97, 0.99, 1.0),
                arrayOf(0.96, 0.97, 0.99, 1.0)
            )
        )

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfvpdksdDef to kfvpdksdMap, kfvpdksdSiblingDef to kfvpdksdSiblingMap),
                tableDefinitions = listOf(kfvpdksdDef, kfvpdksdSiblingDef),
                binFile = binFile,
                mapSource = binFile
            )
        ).apply { assignSlot(CalibrationMapSlot.KFVPDKSD, kfvpdksdDef to kfvpdksdMap) }

        val draft = Draft(
            carId = "c1",
            number = 1,
            parent = 0,
            binFile = binFile,
            createdAt = java.time.Instant.EPOCH
        )
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val logs = FakeLogSessionRepository().apply {
            nextKfvpdksdOutcome = KfvpdksdLogOutcome.Loaded(
                mapOf(
                    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to listOf(0.1, 0.2, 0.3),
                    Me7LogFileContract.Header.RPM_COLUMN_HEADER to listOf(2000.0, 4000.0, 6000.0),
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0, 99.0),
                    Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to listOf(1000.0, 1000.0, 1000.0),
                    Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to listOf(1800.0, 2200.0, 2100.0),
                    Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to listOf(65.0, 75.0, 80.0)
                )
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = binWriter,
                    logsFactory = { logs }
                )
            )
        )
        try {
            // ME7 path: generates suggestion, shows WGDC warning, writes KFVPDKSD + shared sibling KFVPDKSE
            val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (me7Scope, _) = MxTKoin.openCarScope(koinApp.koin, me7Ctx, "kfvpdksd-me7")
            val me7Vm = me7Scope.get<KfvpdksdViewModel> { parametersOf(me7Ctx) }

            me7Vm.loadLogFiles(listOf(File("wot.csv")), "Rev. 1")
            advanceUntilIdle()
            // Boosted runs only (65-80 % duty): no table until the tuner takes these logs.
            assertTrue(me7Vm.uiState.value.needsBaseBoostRun)
            assertFalse(me7Vm.uiState.value.canWrite)
            me7Vm.useTheseLogs()
            advanceUntilIdle()

            assertTrue(me7Vm.uiState.value.hasResult)
            assertTrue(me7Vm.uiState.value.canWrite)
            assertTrue(me7Vm.uiState.value.hasWgdcChannel)
            assertNotNull(me7Vm.uiState.value.wgdcWarning)

            me7Vm.requestWrite()
            val pending = assertNotNull(me7Vm.uiState.value.pendingWrite)
            assertEquals(1, pending.plan.impacts.size)
            assertEquals("KFVPDKSE", pending.plan.impacts.first().affectedTables.first())

            val outcome = me7Vm.confirmWrite()
            assertIs<BinWriteOutcome.Success>(outcome)
            assertEquals(1, binWriter.writtenBatches.size)
            assertEquals(listOf("KFVPDKSD", "KFVPDKSE"), binWriter.writtenBatches.first().second.map { it.first.tableName })

            me7Vm.close()
            me7Scope.close()

            // MED9 path: KFVPDKLD diagnostic ratio table guard blocks calibration suggestion
            val med9Ctx = CarContext.forPlatform(EcuPlatform.MED9)
            val (med9Scope, _) = MxTKoin.openCarScope(koinApp.koin, med9Ctx, "kfvpdksd-med9")
            val med9Vm = med9Scope.get<KfvpdksdViewModel> { parametersOf(med9Ctx) }
            assertEquals("KFVPDKLD", med9Vm.uiState.value.mapLabel)
            assertTrue(med9Vm.uiState.value.problem!!.contains("MED9 KFVPDKLD"))
            assertFalse(med9Vm.uiState.value.canWrite)

            med9Vm.close()
            med9Scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KfzwViewModel handles single-map rescaling, knock overlay, and DS1 multi-switch mapSource reset (#199)`(
        @TempDir tempDir: Path
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bin1 = tempDir.resolve("a.bin").toFile().apply { writeBytes(ByteArray(256)) }
        val bin2 = tempDir.resolve("b.bin").toFile().apply { writeBytes(ByteArray(256)) }

        val kfzwDef = fakeTableDef("KFZW", "Ignition timing", "deg", rows = 2, cols = 3, xAddress = 0x100, yAddress = 0x110, zAddress = 0x120)
        val kfzwMap = Map3d(
            arrayOf(50.0, 100.0, 150.0),
            arrayOf(2000.0, 5000.0),
            arrayOf(
                arrayOf(24.0, 18.0, 12.0),
                arrayOf(28.0, 20.0, 14.0)
            )
        )
        val kfmiopDef = fakeTableDef("KFMIOP", "Opt torque", "%", rows = 2, cols = 3, xAddress = 0x200, yAddress = 0x210, zAddress = 0x220)
        val kfmiopMap = Map3d(
            arrayOf(50.0, 100.0, 150.0),
            arrayOf(2000.0, 5000.0),
            arrayOf(arrayOf(30.0, 60.0, 85.0), arrayOf(32.0, 62.0, 88.0))
        )

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfzwDef to kfzwMap, kfmiopDef to kfmiopMap),
                tableDefinitions = listOf(kfzwDef, kfmiopDef),
                binFile = bin1,
                mapSource = bin1
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFZW, kfzwDef to kfzwMap)
            assignSlot(CalibrationMapSlot.KFMIOP, kfmiopDef to kfmiopMap)
        }
        val draft = Draft(carId = "c1", number = 1, parent = 0, binFile = bin1, createdAt = java.time.Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val sharedAxes = FakeSharedAxisWorkspace()
        val logs = FakeLogSessionRepository().apply {
            nextKfzwKnockOverlay = KfzwKnockOverlayResult(
                rpmOnXAxis = false,
                xAxis = doubleArrayOf(50.0, 125.0, 200.0), // the breakpoints KFZW is moved to below
                yAxis = kfzwMap.yAxis.toDoubleArray(),
                cells = arrayOf(
                    arrayOf(
                        KfzwKnockCell(2000.0, 50.0, 0, 0, 0.0, 0.0, null, 0.0),
                        KfzwKnockCell(2000.0, 125.0, 0, 0, 0.0, 0.0, null, 0.0),
                        KfzwKnockCell(2000.0, 200.0, 5, 5, 3.0, 2.5, 11.0, 3.0)
                    ),
                    arrayOf(
                        KfzwKnockCell(5000.0, 50.0, 0, 0, 0.0, 0.0, null, 0.0),
                        KfzwKnockCell(5000.0, 125.0, 0, 0, 0.0, 0.0, null, 0.0),
                        KfzwKnockCell(5000.0, 200.0, 0, 0, 0.0, 0.0, null, 0.0)
                    )
                ),
                totalSamples = 5,
                knockEventSamples = 5,
                maxKrObservedDeg = 3.0,
                affectedCellCount = 1
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = binWriter,
                    sharedAxes = sharedAxes,
                    logsFactory = { logs }
                )
            )
        )
        try {
            // 1. Single-map mode: axis sync + knock overlay + write
            val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (me7Scope, _) = MxTKoin.openCarScope(koinApp.koin, me7Ctx, "kfzw-me7")
            val me7TtVm = me7Scope.get<TorqueTimingViewModel> { parametersOf(me7Ctx) }
            val me7Vm = me7TtVm.kfzw!!

            assertFalse(me7Vm.uiState.value.useMultiSwitchMode)
            assertTrue(me7Vm.uiState.value.canWriteSingle)

            sharedAxes.setKfmiopEditedXAxis(arrayOf(50.0, 125.0, 200.0))
            advanceUntilIdle()
            me7Vm.applySyncXAxisToSingle(arrayOf(50.0, 125.0, 200.0))
            assertEquals(200.0, me7Vm.uiState.value.outputKfzw!!.xAxis.last(), 1e-6)
            assertNotNull(me7Vm.uiState.value.pastAxisNotice)

            me7Vm.refreshKnockOverlay(listOf(File("knock.csv")))
            advanceUntilIdle()
            assertEquals(1, me7Vm.uiState.value.knockOverlay?.affectedCellCount)
            me7Vm.applyKnockRetard()
            // 24, 18, 12 at 50, 100, 150 % run on to 6 at 200 %; 3 degrees of knock leave 3 there and nothing else changes.
            assertEquals(listOf(24.0, 15.0, 3.0), me7Vm.uiState.value.outputKfzw!!.zAxis[0].toList())
            assertNotNull(me7Vm.uiState.value.knockAppliedNote)

            me7TtVm.requestWrite()
            assertNotNull(me7TtVm.uiState.value.pendingWrite)
            assertIs<BinWriteOutcome.Success>(me7TtVm.confirmWrite())
            assertEquals(1, binWriter.writtenBatches.size)

            me7TtVm.close()
            me7Scope.close()

            // 2. DS1 Multi-Switch mode with scalar KFMIOP + #199 mapSource drop check
            val scalarKfmiopDef = fakeTableDef("KFMIOP", "Scalar", "%", rows = 1, cols = 1)
            val scalarKfmiopMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(300.0)))
            val sw0Def = fakeTableDef("KFZW Gas 0", "DS1 Gas 0", "deg", rows = 2, cols = 3, xAddress = 0x300, yAddress = 0x310, zAddress = 0x320)
            val sw0MapBin1 = Map3d(
                arrayOf(50.0, 100.0, 150.0),
                arrayOf(2000.0, 5000.0),
                arrayOf(arrayOf(20.0, 15.0, 10.0), arrayOf(24.0, 18.0, 12.0))
            )
            val sw0MapBin2 = Map3d(
                arrayOf(50.0, 100.0, 150.0),
                arrayOf(2000.0, 5000.0),
                arrayOf(arrayOf(16.0, 11.0, 6.0), arrayOf(19.0, 14.0, 8.0))
            )

            cal.updateState {
                it.copy(
                    tables = listOf(scalarKfmiopDef to scalarKfmiopMap, sw0Def to sw0MapBin1),
                    tableDefinitions = listOf(scalarKfmiopDef, sw0Def),
                    binFile = bin1,
                    mapSource = bin1
                )
            }
            cal.assignSlot(CalibrationMapSlot.KFMIOP, scalarKfmiopDef to scalarKfmiopMap)
            cal.replaceAllKfzwSwitchMaps(listOf(sw0Def))

            val med17Ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (med17Scope, _) = MxTKoin.openCarScope(koinApp.koin, med17Ctx, "kfzw-med17")
            val med17TtVm = med17Scope.get<TorqueTimingViewModel> { parametersOf(med17Ctx) }
            val med17Vm = med17TtVm.kfzw!!

            assertTrue(med17Vm.uiState.value.useMultiSwitchMode)
            assertEquals("300.0", med17Vm.uiState.value.switchTargetMaxLoad)

            // User edits slot 0 locally
            val userEdited = Map3d(sw0MapBin1).apply { zAxis[0][0] = 99.0 }
            med17Vm.updateSwitchCalculated(userEdited)
            assertEquals(99.0, med17Vm.uiState.value.activeSwitchOutput!!.zAxis[0][0], 1e-6)

            // Switching to bin2 (#199) MUST drop the stale edited copy from bin1 immediately
            cal.updateState {
                it.copy(
                    tables = listOf(scalarKfmiopDef to scalarKfmiopMap, sw0Def to sw0MapBin2),
                    binFile = bin2,
                    mapSource = bin2
                )
            }
            advanceUntilIdle()
            assertEquals(16.0, med17Vm.uiState.value.activeSwitchOutput!!.zAxis[0][0], 1e-6)

            // Batch write succeeds: the scalar in the file is the maps' load target only once it is typed as one.
            med17Vm.updateSwitchTargetMaxLoad("300")
            med17TtVm.requestWrite()
            assertNotNull(med17TtVm.uiState.value.pendingWrite)
            assertIs<BinWriteOutcome.Success>(med17TtVm.confirmWrite())
            assertEquals(2, binWriter.writtenBatches.size)

            med17TtVm.close()
            med17Scope.close()
        } finally {
            koinApp.close()
        }
    }
}
