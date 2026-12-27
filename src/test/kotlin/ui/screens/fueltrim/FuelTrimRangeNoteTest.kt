package ui.screens.fueltrim

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.Dispatchers
import org.koin.core.parameter.parametersOf
import support.nodeText
import support.onAllNodesWithTagExists
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Fuel Trim says where the rk_w load axis ends while the logs run past it, and offers Range. */
@OptIn(ExperimentalTestApi::class)
class FuelTrimRangeNoteTest {

    private fun page(loads: List<Double>, offersRange: Boolean, test: androidx.compose.ui.test.ComposeUiTest.(() -> Int) -> Unit) {
        val table = fakeTableDef("Rel fuel mass fac inj type corr HO1 Gasoline 0", "rk_w", "factor", rows = 3, cols = 3)
        val map = Map3d(arrayOf(20.0, 40.0, 62.5), arrayOf(1500.0, 2500.0, 3500.0), Array(3) { Array(3) { 1.0 } })
        val calibration = FakeCalibrationRepository().apply { assignSlot(CalibrationMapSlot.RKW, table to map) }
        val count = loads.size
        val logged = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(count) { it * 0.1 },
            Header.RPM_COLUMN_HEADER to List(count) { 2500.0 },
            Header.ENGINE_LOAD_HEADER to loads,
            Header.STFT_COLUMN_HEADER to List(count) { 1.0 },
            Header.LTFT_COLUMN_HEADER to List(count) { 1.0 },
        )
        val logs = FakeLogSessionRepository().apply { nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(logged, 1, emptyList()) }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                    calibration = calibration,
                    logsFactory = { logs },
                )
            )
        )
        val car = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, car, "fuel-trim-range-note")
        val vm = scope.get<FuelTrimViewModel> { parametersOf(car) }
        var opened = 0
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme {
                            FuelTrimScreen(viewModel = vm, onOpenRange = { opened++; Unit }.takeIf { offersRange })
                        }
                    }
                }
                vm.loadFiles(listOf(File("run.csv")))
                waitForIdle()
                test { opened }
            }
        } finally {
            vm.close()
            koinApp.close()
        }
    }

    @Test
    fun `logs past the load axis show where it ends and open Range`() = page(listOf(30.0, 80.0), offersRange = true) { opened ->
        assertEquals("Load axis ends at 62.5 %", nodeText("fuel-trim-axis-end"))

        onNodeWithTag("fuel-trim-open-range").performClick()

        assertEquals(1, opened())
    }

    @Test
    fun `logs inside the load axis say nothing`() = page(listOf(30.0, 62.5), offersRange = true) {
        assertTrue(!onAllNodesWithTagExists("fuel-trim-axis-end"))
        assertTrue(!onAllNodesWithTagExists("fuel-trim-open-range"))
    }

    @Test
    fun `a car without Range says nothing`() = page(listOf(30.0, 80.0), offersRange = false) {
        assertTrue(!onAllNodesWithTagExists("fuel-trim-axis-end"))
    }
}
