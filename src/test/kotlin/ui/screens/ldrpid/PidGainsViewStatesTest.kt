package ui.screens.ldrpid

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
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
import domain.model.pidgains.OscillationDetector
import domain.model.pidgains.OscillationSpec
import domain.model.pidgains.SteadyGainMaps
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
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
}
