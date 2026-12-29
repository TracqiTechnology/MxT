package ui.screens.ldrpid

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.WriteTarget
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.ldrpid.BoostTracking
import domain.model.optimizer.PidGainOptimizer
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.OscillationSpec
import domain.model.pidgains.SteadyGainMaps
import domain.model.simulator.PidSimulator
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runDesktopComposeUiTest
import ui.components.PageWithWriteBand
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PidGainsViewStatesTest {

    private val rpm = arrayOf(2000.0, 3500.0, 5000.0, 6500.0)
    private val lde = arrayOf(50.0, 100.0, 200.0, 400.0)

    private fun withVm(
        tmp: File,
        tables: List<Pair<data.parser.xdf.TableDefinition, Map3d>>,
        assignSlots: (FakeCalibrationRepository) -> Unit = {},
        block: (PidGainsViewModel) -> Unit
    ) {
        val bin = File(tmp, "test.bin").apply { writeBytes(ByteArray(64)) }
        val cal = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = bin, mapSource = bin)
        )
        assignSlots(cal)
        val koin = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), cal, logsFactory = { FakeLogSessionRepository() }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koin.koin, ctx, "pid-states")
            val vm = scope.get<PidGainsViewModel> { parametersOf(ctx) }
            try {
                block(vm)
            } finally {
                vm.close()
            }
        } finally {
            koin.close()
        }
    }

    @Test
    fun `missing map shows Open Setup and calls callback`(@TempDir tmp: File) {
        var openedSetup = false
        withVm(tmp, tables = emptyList()) { vm ->
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        Surface(Modifier.fillMaxSize()) {
                            PidGainsView(
                                state = PidGainsUiState(),
                                display = BoostDisplay.PSI_OVER_AMBIENT,
                                viewModel = vm,
                                onOpenSetup = { openedSetup = true },
                                onOpenMeasured = {}
                            )
                        }
                    }
                }
                onNodeWithText("KFLDRQ2 is not in this definition").assertExists()
                onNodeWithTag("ldrpid-open-setup-kfldrq2").performClick()
                assertTrue(openedSetup)
            }
        }
    }

    @Test
    fun `no baseline opens Measured view and read-only target disables write`(@TempDir tmp: File) {
        val pDef = fakeTableDef("LDRQ0DY", "LDRQ0DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val pMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(5.0, 10.0, 10.0, 10.0)))
        var openedMeasured = false
        withVm(tmp, listOf(pDef to pMap)) { vm ->
            val state = PidGainsUiState(
                entries = listOf(PidGainEntry("LDRQ0DY", PidGainRole.DYNAMIC_P, pDef to pMap)),
                hasKfldrl = true,
                hasKfldimx = true,
                hasBaselineRun = false
            )
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        Surface(Modifier.fillMaxSize()) {
                            PageWithWriteBand(
                                modifier = Modifier.fillMaxSize(),
                                band = {
                                    OscillationBand(
                                        gainsState = state,
                                        ldrpidState = LdrpidUiState(),
                                        target = WriteTarget.Refused("Read-only"),
                                        viewModel = vm,
                                        toolLogs = null
                                    )
                                }
                            ) {
                                PidGainsView(
                                    state = state,
                                    display = BoostDisplay.PSI_OVER_AMBIENT,
                                    viewModel = vm,
                                    onOpenSetup = {},
                                    onOpenMeasured = { openedMeasured = true }
                                )
                            }
                        }
                    }
                }
                onNodeWithText("No 0 % baseline").assertExists()
                onNodeWithTag("ldrpid-pid-open-measured").performClick()
                assertTrue(openedMeasured)
                onNode(hasText("Read-only") and hasAnyAncestor(hasTestTag("ldrpid-pid-write-band"))).assertExists()
            }
        }
    }

    @Test
    fun `error and refused oscillation states render cleanly and steady tick switches band to run mode`(@TempDir tmp: File) {
        val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val sPDef = fakeTableDef("LDRQ0S", "LDRQ0S", "%/100hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val sP = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(2.0)))
        val sIDef = fakeTableDef("LDRQ1ST", "LDRQ1ST", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val sI = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(0.3, 0.3, 0.3, 0.3)))
        val limDef = fakeTableDef("UMDYLDR", "UMDYLDR", "hPa", rows = 1, cols = 1, xUnit = "-", yUnit = "-")
        val lim = Map3d(arrayOf(0.0), arrayOf(0.0), arrayOf(arrayOf(100.0)))
        val spec = OscillationSpec("LDRQ0S", "LDRQ1ST", listOf("UMDYLDR"), 0.05)

        withVm(tmp, listOf(q2Def to q2, sPDef to sP, sIDef to sI, limDef to lim), assignSlots = {
            it.assignSlot(CalibrationMapSlot.KFLDRQ2, q2Def to q2)
        }) { vm ->
            val state = PidGainsUiState(
                entries = listOf(PidGainEntry("KFLDRQ2", PidGainRole.DYNAMIC_D, q2Def to q2)),
                hasKfldrl = true,
                hasKfldimx = true,
                hasBaselineRun = true,
                oscillationSpec = spec,
                steadyMaps = SteadyGainMaps.resolve(listOf(sPDef to sP, sIDef to sI, limDef to lim), spec = spec),
                steadyTicked = true,
                gainForRunText = "10",
                loadError = "Error: bad CSV",
                oscillationResult = OscillationDetector.Result.Refused("Too few cycles")
            )
            assertEquals(OscillationBandMode.Run, state.bandMode)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        Surface(Modifier.fillMaxSize()) {
                            PageWithWriteBand(
                                modifier = Modifier.fillMaxSize(),
                                band = {
                                    OscillationBand(
                                        gainsState = state,
                                        ldrpidState = LdrpidUiState(),
                                        target = WriteTarget.ToNewDraft("s4", parent = 0, number = 1),
                                        viewModel = vm,
                                        toolLogs = null
                                    )
                                }
                            ) {
                                PidGainsView(
                                    state = state,
                                    display = BoostDisplay.PSI_OVER_AMBIENT,
                                    viewModel = vm,
                                    onOpenSetup = {},
                                    onOpenMeasured = {}
                                )
                            }
                        }
                    }
                }
                onNodeWithTag("ldrpid-pid-log-status").assertExists()
                onNodeWithTag("ldrpid-osc-gain").assertExists()
                onNodeWithText("Write oscillation run to Rev. 1").assertExists()
                onNodeWithTag("ldrpid-pid-steady-tick").assertExists()
            }
        }
    }

    @Test
    fun `PID gains renders ErrorStrip, at-I-limit count, 1D curves with No load steps, and 3 side-by-side 2D maps at 1440px`(@TempDir tmp: File) {
        val pDef = fakeTableDef("LDRQ0DY", "LDRQ0DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val pMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(5.0, 10.0, 10.0, 10.0)))
        val iDef = fakeTableDef("LDRQ1DY", "LDRQ1DY", "%/100hPa", rows = 1, cols = 4, xUnit = "rpm", yUnit = "-")
        val iMap = Map3d(rpm, arrayOf(0.0), arrayOf(arrayOf(4.0, 4.0, 4.0, 4.0)))
        val q2Def = fakeTableDef("KFLDRQ2", "KFLDRQ2", "%", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
        val q2 = Map3d(lde, rpm, Array(4) { Array(4) { 10.0 } })
        val sim = PidSimulator.PidSimulationResult(
            states = emptyList(),
            diagnosis = PidSimulator.PidDiagnosis(
                overshootDetected = false,
                overshootMagnitude = 0.0,
                oscillationDetected = false,
                oscillationCount = 0,
                windupDetected = true,
                windupDurationMs = 200.0,
                slowConvergence = false,
                convergenceTimeMs = 150.0,
                avgAbsLde = 22.0,
                recommendations = emptyList()
            )
        )
        val opt = PidGainOptimizer.PidOptimizationResult(
            suggestedKfldrq0 = null,
            suggestedKfldrq1 = null,
            suggestedKfldrq2 = null,
            kfldrq0Delta = null,
            kfldrq1Delta = null,
            kfldrq2Delta = null,
            changedCellsQ0 = 0,
            changedCellsQ1 = 0,
            changedCellsQ2 = 0,
            baselineSimulation = sim,
            predictedSimulation = sim,
            summaryLines = emptyList(),
            measuredSamples = 12,
            atIlimitCount = 4,
            loadStepCount = 0
        )
        val tracking = listOf(
            BoostTracking.Row(3500.0, requested = 1400.0, logged = 1380.0, ambient = 1000.0),
            BoostTracking.Row(5000.0, requested = 1400.0, logged = 1410.0, ambient = 1000.0),
        )
        withVm(tmp, listOf(pDef to pMap, iDef to iMap, q2Def to q2)) { vm ->
            val me7State = PidGainsUiState(
                entries = listOf(
                    PidGainEntry("LDRQ0DY", PidGainRole.DYNAMIC_P, pDef to pMap),
                    PidGainEntry("LDRQ1DY", PidGainRole.DYNAMIC_I, iDef to iMap),
                    PidGainEntry("KFLDRQ2", PidGainRole.DYNAMIC_D, q2Def to q2),
                ),
                hasKfldrl = true,
                hasKfldimx = true,
                hasBaselineRun = true,
                hasLogs = true,
                tracking = tracking,
                optimization = opt,
            )
            runDesktopComposeUiTest(width = 1440, height = 1200) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        Surface(Modifier.fillMaxSize()) {
                            PageWithWriteBand(modifier = Modifier.fillMaxSize(), band = {}) {
                                PidGainsView(me7State, BoostDisplay.PSI_OVER_AMBIENT, vm, onOpenSetup = {})
                            }
                        }
                    }
                }
                onNodeWithTag("ldrpid-pid-chart").assertExists()
                onNodeWithTag("ldrpid-tracking-errors").assertExists()
                onNodeWithText("4 at I-limit", substring = true).assertExists()
                onNodeWithTag("ldrpid-pid-no-load-steps").assertExists()
                onNodeWithTag("ldrpid-pid-ldrq0dy-chart").assertExists()
                onNodeWithTag("ldrpid-pid-ldrq1dy-chart").assertExists()
                onNodeWithTag("ldrpid-pid-ldrq1dy-calculated-cell-0-0", useUnmergedTree = true).assertExists()
                onNodeWithTag("ldrpid-pid-kfldrq2-calculated-cell-0-0", useUnmergedTree = true).assertExists()
            }

            // 3 side-by-side 2D maps (MED17 style) at 1440 px sit on one row left-to-right.
            val q0Def = fakeTableDef("KFLDRQ0", "KFLDRQ0", "%", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
            val q1Def = fakeTableDef("KFLDRQ1", "KFLDRQ1", "%", rows = 4, cols = 4, xUnit = "hPa", yUnit = "rpm")
            val med17State = PidGainsUiState(
                entries = listOf(
                    PidGainEntry("KFLDRQ0", PidGainRole.DYNAMIC_P, q0Def to q2),
                    PidGainEntry("KFLDRQ1", PidGainRole.DYNAMIC_I, q1Def to q2),
                    PidGainEntry("KFLDRQ2", PidGainRole.DYNAMIC_D, q2Def to q2),
                ),
                hasKfldrl = true,
                hasKfldimx = true,
                hasBaselineRun = true,
                tracking = tracking,
            )
            runDesktopComposeUiTest(width = 1440, height = 1000) {
                setContent {
                    MxTTheme(darkTheme = false) {
                        Surface(Modifier.fillMaxSize()) {
                            PageWithWriteBand(modifier = Modifier.fillMaxSize(), band = {}) {
                                PidGainsView(med17State, BoostDisplay.PSI_OVER_AMBIENT, vm, onOpenSetup = {})
                            }
                        }
                    }
                }
                val b0 = onNodeWithTag("ldrpid-pid-kfldrq0-calculated-root").getUnclippedBoundsInRoot()
                val b1 = onNodeWithTag("ldrpid-pid-kfldrq1-calculated-root").getUnclippedBoundsInRoot()
                val b2 = onNodeWithTag("ldrpid-pid-kfldrq2-calculated-root").getUnclippedBoundsInRoot()
                assertTrue(b0.left < b1.left && b1.left < b2.left, "3 2D maps must sit side by side at 1440 px: $b0 / $b1 / $b2")
            }
        }
    }
}
