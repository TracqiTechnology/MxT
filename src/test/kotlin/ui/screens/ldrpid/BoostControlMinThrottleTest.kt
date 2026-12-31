package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.OptimizerConfig
import data.project.Car
import data.project.CarContext
import data.project.CarSetup
import data.project.draft.WriteTarget
import ui.screens.logs.LogTool
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.FakeProjectWorkspaceRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.OptimizerSettings
import domain.port.ProjectWorkspaceState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BoostControlMinThrottleTest {

    private val rpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
    private val lde = arrayOf(50.0, 100.0, 200.0, 400.0)
    private val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 4, cols = 4, xUnit = "mbar", yUnit = "1/min")
    private val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 30.0 } })
    private val drlDef = fakeTableDef("KFLDRL", "KFLDRL", "%", rows = 4, cols = 3, xUnit = "%", yUnit = "1/min")
    private val drl = Map3d(arrayOf(20.0, 50.0, 80.0), rpm, Array(4) { arrayOf(20.0, 50.0, 80.0) })
    private val imxDef = fakeTableDef("KFLDIMX", "KFLDIMX", "%", rows = 4, cols = 2, xUnit = "mbar", yUnit = "1/min")
    private val imx = Map3d(arrayOf(500.0, 1500.0), rpm, Array(4) { Array(2) { 80.0 } })

    /** Pull whose rows sit at 70 deg throttle (below default 80 deg, above 60 deg) and overshoot request. */
    private val pullAt70 = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(20) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to List(20) { 3500.0 + it * 25.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(20) { 70.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(20) { 70.0 },
            Header.BAROMETRIC_PRESSURE_HEADER to List(20) { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(20) { if (it < 5) 2200.0 else 2700.0 },
            Header.REQUESTED_PRESSURE_HEADER to List(20) { 2500.0 }
        )
    )

    @Test
    fun `Boost Control and PID gains follow Setup minThrottleAngle and reload when it changes`(@TempDir tmp: File) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val bin = File(tmp, "8D0907551M.bin").apply { writeBytes(ByteArray(64)) }
        val log = File(tmp, "pull70.csv").apply { writeText("stub") }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(q2Def to q2, drlDef to drl, imxDef to imx),
                tableDefinitions = listOf(q2Def, drlDef, imxDef),
                binFile = bin,
                mapSource = bin,
            )
        ).apply {
            assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
            assignSlot(CalibrationMapSlot.KFLDRL, drlDef to drl)
            assignSlot(CalibrationMapSlot.KFLDIMX, imxDef to imx)
        }
        val settings = FakeCarSettingsRepository(
            initialOptimizer = OptimizerSettings(minThrottleAngle = 80.0)
        )
        val logs = FakeLogSessionRepository().apply { nextLdrpidLogs = pullAt70 }
        val app = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = FakeBinWriteGateway(WriteTarget.Refused("read only")),
                    settings = settings,
                    workspace = FakeProjectWorkspaceRepository(
                        ProjectWorkspaceState(openCarId = "car", openCarFamily = EcuPlatform.ME7, binFile = bin)
                    ),
                    logsFactory = { logs },
                )
            )
        )
        try {
            val context = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(app.koin, context, "min-throttle-test")
            val ldrpidVm = scope.get<LdrpidViewModel> { parametersOf(context) }
            val pidVm = scope.get<PidGainsViewModel> { parametersOf(context) }
            ldrpidVm.onToolLogsChanged("rev0:pull70", listOf(log), "pull70.csv", hasLogs = true)
            pidVm.onToolLogsChanged("rev0:pull70", listOf(log), "pull70.csv", hasLogs = true)
            advanceUntilIdle()

            assertEquals(0, ldrpidVm.uiState.value.tracking.count { it.logged != null }, "80 deg excludes 70 deg rows from Boost Control tracking")
            assertEquals(0, ldrpidVm.uiState.value.logDiagnostics.sumOf { it.sampleCount })
            assertEquals(0, pidVm.uiState.value.tracking.count { it.logged != null }, "80 deg excludes 70 deg rows from PID gains tracking")
            assertNull(pidVm.uiState.value.optimization, "80 deg excludes 70 deg rows from PID optimization")

            // Lower Setup's Min Throttle Angle to 60 deg on the open page: both ViewModels must re-run and see the pull.
            settings.saveOptimizerSettings(OptimizerSettings(minThrottleAngle = 60.0))
            advanceUntilIdle()

            assertTrue(ldrpidVm.uiState.value.tracking.any { it.logged != null }, "60 deg includes 70 deg rows in Boost Control tracking")
            assertTrue(ldrpidVm.uiState.value.logDiagnostics.sumOf { it.sampleCount } > 0)
            assertTrue(
                (ldrpidVm.uiState.value.proposal?.measured?.nonLinearSampleCounts?.sumOf { it.sum() } ?: 0) > 0,
                "60 deg includes 70 deg rows in measured boost"
            )
            assertNotNull(ldrpidVm.uiState.value.pidOptimization, "60 deg runs PID optimization in LdrpidViewModel")

            assertTrue(pidVm.uiState.value.tracking.any { it.logged != null }, "60 deg reloads PID gains tracking")
            val opt = assertNotNull(pidVm.uiState.value.optimization, "60 deg reloads PID gains optimization")
            assertTrue(opt.measuredSamples > 0)
        } finally {
            app.close()
        }
    }

    @Test
    fun `LogDetailScreen wotRows counts Boost Control WOT rows using car Setup minThrottleAngle`(@TempDir tmp: File) {
        val log = File(tmp, "pull70.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w")
                repeat(10) { i ->
                    appendLine("${i * 0.05},3500,70,60,1000,1800,3,1800")
                }
            })
        }
        val stored = StoredLog(
            carId = "c1", revision = 0, file = log, origin = LogOrigin.IMPORTED,
            originalName = log.name, addedAt = null, sha256 = "0", facts = LogFacts(kind = LogKind.ME7LOGGER_CSV, rows = 10),
        )
        val carAt60 = Car(
            id = "c1", customerId = "cust", name = "S4", family = EcuPlatform.ME7, createdAt = "2026-01-01T00:00:00Z",
            setup = CarSetup(settings = ConfigurationProfile(name = "c", optimizer = OptimizerConfig(minThrottleAngle = 60.0))),
        )
        val carAt80 = carAt60.copy(
            setup = CarSetup(settings = ConfigurationProfile(name = "c", optimizer = OptimizerConfig(minThrottleAngle = 80.0))),
        )

        assertEquals(10, ui.screens.logs.wotRows(carAt60, LogTool.LDRPID, stored, carAt60.setup.settings))
        assertEquals(0, ui.screens.logs.wotRows(carAt80, LogTool.LDRPID, stored, carAt80.setup.settings))
    }
}
