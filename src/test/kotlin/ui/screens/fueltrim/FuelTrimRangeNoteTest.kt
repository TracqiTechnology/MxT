package ui.screens.fueltrim

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.onNodeWithTag
import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.Dispatchers
import org.koin.core.parameter.parametersOf
import replay.ComposeInteractions.editCell
import replay.showView
import support.nodeText
import support.onAllNodesWithTagExists
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import ui.components.MapCellDashedKey
import java.io.File
import java.time.Instant
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The warning stays on the page that now edits the fuel axes. */
@OptIn(ExperimentalTestApi::class)
class FuelTrimRangeNoteTest {

    @TempDir
    lateinit var temp: File

    private fun page(
        loads: List<Double>,
        rpm: Double = 2500.0,
        trim: Double = 1.0,
        fileMaxLoad: Double? = null,
        test: androidx.compose.ui.test.ComposeUiTest.() -> Unit,
    ) {
        val table = fakeTableDef(
            "Rel fuel mass fac inj type corr HO1", "InjSys_RelMCorHom1_MAP", "factor",
            rows = 3, cols = 3, xAddress = 16, yAddress = 32, zAddress = 48,
        ).let { it.copy(xAxis = it.xAxis!!.copy(equation = "X*0.5")) }
        val map = Map3d(arrayOf(20.0, 40.0, 62.5), arrayOf(1500.0, 2500.0, 3500.0), Array(3) { Array(3) { 1.0 } })
        val bin = temp.resolve("sample.bin").apply { writeBytes(ByteArray(80)) }
        val target = WriteTarget.ToDraft(Draft("fuel-trim-car", 1, 0, bin, Instant.EPOCH))
        val torque = fileMaxLoad?.let {
            fakeTableDef("KFMIOP", rows = 1, cols = 1, zAddress = 72) to
                Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(it)))
        }
        val tables = listOfNotNull(table to map, torque)
        val calibration = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = bin, mapSource = bin))
            .apply {
                assignSlot(CalibrationMapSlot.RKW, table to map)
                torque?.let { assignSlot(CalibrationMapSlot.KFMIOP, it) }
                revisionBins["fuel-trim-car" to 0] = bin
                binTables[bin] = tables
            }
        val count = loads.size
        val logged = mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(count) { it * 0.1 },
            Header.RPM_COLUMN_HEADER to List(count) { rpm },
            Header.ENGINE_LOAD_HEADER to loads,
            Header.STFT_COLUMN_HEADER to List(count) { trim },
            Header.LTFT_COLUMN_HEADER to List(count) { 1.0 },
        )
        val logs = FakeLogSessionRepository().apply { nextFuelTrimOutcome = FuelTrimLogOutcome.Loaded(logged, 1, emptyList()) }
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
                    calibration = calibration,
                    binWriter = FakeBinWriteGateway(target),
                    logsFactory = { logs },
                )
            )
        )
        val car = CarContext.forPlatform(EcuPlatform.MED17)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, car, "fuel-trim-range-note")
        val vm = scope.get<FuelTrimViewModel> { parametersOf(car) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme {
                            FuelTrimScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                vm.syncToolContext("fuel-trim-car", "run.csv", listOf(File("run.csv")), setOf(0), true, target)
                waitForIdle()
                test()
            }
        } finally {
            vm.close()
            koinApp.close()
        }
    }

    @Test
    fun `an automatic proposal that reaches the logged load leaves the note hidden`() = page(listOf(30.0, 80.0), fileMaxLoad = 75.0) {
        assertEquals("80", nodeText("fuel-trim-grid-load-2"))
        assertTrue(!onAllNodesWithTagExists("fuel-trim-axis-end"))
        assertTrue(onAllNodesWithTagExists("fuel-trim-axes"))
        assertTrue(!onAllNodesWithTagExists("fuel-trim-open-range"))
    }

    @Test
    fun `the file Max Load leads when the highest logged load is smaller`() = page(listOf(30.0, 80.0), fileMaxLoad = 100.0) {
        assertEquals("100", nodeText("fuel-trim-grid-load-2"))
        assertTrue(!onAllNodesWithTagExists("fuel-trim-axis-end"))
    }

    @Test
    fun `the note names a typed top below the log and the file top when the typed row is refused`() = page(listOf(30.0, 80.0)) {
        editCell("fuel-trim-axis-load-cell-0-2", "70")
        assertEquals("Load axis ends at 70 %", nodeText("fuel-trim-axis-end"))

        editCell("fuel-trim-axis-load-cell-0-2", "50")
        assertEquals("Load axis ends at 62.5 %", nodeText("fuel-trim-axis-end"))
    }

    @Test
    fun `only uncorrected extrapolated cells are dashed in Proposed and Change`() =
        page(List(8) { 80.0 }, rpm = 4000.0, trim = 1.10) {
            assertEquals("62.5", nodeText("fuel-trim-grid-load-1"))
            assertEquals("80", nodeText("fuel-trim-grid-load-2"))
            assertEquals("4000", nodeText("fuel-trim-grid-rpm-2"))
            val dashed = SemanticsMatcher.expectValue(MapCellDashedKey, true)
            val plain = SemanticsMatcher.keyNotDefined(MapCellDashedKey)
            for (view in listOf("draft", "change")) {
                showView(view)
                onNodeWithTag("fuel-trim-grid-cell-2-0").assert(dashed)
                onNodeWithTag("fuel-trim-grid-cell-0-2").assert(dashed)
                onNodeWithTag("fuel-trim-grid-cell-2-2").assert(plain)
                onNodeWithTag("fuel-trim-grid-cell-1-1").assert(plain)
            }
            for (view in listOf("parent", "samples")) {
                showView(view)
                onNodeWithTag("fuel-trim-grid-cell-2-0").assert(plain)
                onNodeWithTag("fuel-trim-grid-cell-0-2").assert(plain)
            }
        }

    @Test
    fun `logs inside the load axis keep its stored top without a warning`() = page(listOf(30.0, 55.0)) {
        assertEquals("62.5", nodeText("fuel-trim-grid-load-2"))
        assertTrue(!onAllNodesWithTagExists("fuel-trim-axis-end"))
        assertTrue(!onAllNodesWithTagExists("fuel-trim-open-range"))
    }
}
