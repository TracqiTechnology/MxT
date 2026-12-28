package ui.screens.wdkugdn

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which maps `Air Model -> Alpha-N` offers, and what it lets the tuner write, on the 551M's definition. */
@OptIn(ExperimentalTestApi::class)
class WdkugdnScreenTest {

    private val views = listOf("alphan-view-wdkugdn", "alphan-view-kfmsnwdk", "alphan-view-kfwdkmsn")

    @Test
    fun `a definition with all three maps offers each, and the throttle flow pair is read-only`(@TempDir tmp: File) =
        screen(tmp) { _, writer ->
            views.forEach { assertTrue(shows(it), it) }

            onNodeWithTag("alphan-view-kfmsnwdk").performClick()
            waitForIdle()
            assertTrue(shows("alphan-kfmsnwdk-root"))
            assertTrue(onAllNodes(hasText("Read-only — no KFMSNWDK / KFWDKMSN calculator")).fetchSemanticsNodes().isNotEmpty())
            onNode(hasText("Write KFMSNWDK + KFWDKMSN to Rev. 1") and hasClickAction()).assertIsNotEnabled()

            onNodeWithTag("alphan-view-kfwdkmsn").performClick()
            waitForIdle()
            assertTrue(shows("alphan-kfwdkmsn-root"))
            onNode(hasText("Write KFMSNWDK + KFWDKMSN to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            assertTrue(writer.writtenSingles.isEmpty() && writer.writtenBatches.isEmpty())
        }

    @Test
    fun `a view is offered only when the definition has its map`(@TempDir tmp: File) =
        screen(tmp, without = setOf("KFMSNWDK")) { _, _ ->
            assertTrue(shows("alphan-view-wdkugdn"))
            assertTrue(!shows("alphan-view-kfmsnwdk"))
            assertTrue(shows("alphan-view-kfwdkmsn"))
        }

    @Test
    fun `a definition with none of them says so and leads to Setup`(@TempDir tmp: File) =
        screen(tmp, without = setOf("WDKUGDN", "KFMSNWDK", "KFWDKMSN")) { _, _ ->
            views.forEach { assertTrue(!shows(it), it) }
            assertTrue(onAllNodes(hasText("WDKUGDN is not in this definition")).fetchSemanticsNodes().isNotEmpty())
            assertTrue(shows("alphan-open-setup"))
        }

    @Test
    fun `a cell typed over the calculated map is the value written`(@TempDir tmp: File) = screen(tmp) { vm, writer ->
        val calculated = vm.uiState.value.outputMap!!
        val typed = Array(calculated.zAxis.size) { calculated.zAxis[it].copyOf() }
        typed[0][3] = 12.5

        vm.editWdkugdn(Map3d(calculated.xAxis, calculated.yAxis, typed))
        waitForIdle()
        onNode(hasText("Write WDKUGDN to Rev. 1") and hasClickAction()).performClick()
        waitForIdle()
        onNodeWithTag("write-confirm-yes").performClick()
        waitForIdle()

        val (definition, written) = writer.writtenSingles.single()
        assertEquals("WDKUGDN", definition.tableName)
        assertEquals(12.5, written.zAxis[0][3])
        assertEquals(calculated.zAxis[0][4], written.zAxis[0][4])
    }

    @Test
    fun `a WDKUGDN equal to the file's offers nothing to write`(@TempDir tmp: File) = screen(tmp) { vm, _ ->
        val file = vm.uiState.value.wdkugdnPair!!.second
        vm.editWdkugdn(Map3d(file.xAxis, file.yAxis, file.zAxis))
        waitForIdle()
        onNode(hasText("Write WDKUGDN to Rev. 1") and hasClickAction()).assertDoesNotExist()
    }

    /** #312: until the logs are in, the cam angles are not the car's. */
    @Test
    fun `WDKUGDN cannot be written while the logs are still being read`(@TempDir tmp: File) {
        val gate = CompletableDeferred<Unit>()
        val logs = FakeLogSessionRepository().apply { suspendGate = gate }
        screen(tmp, logs = logs) { vm, _ ->
            val write = hasText("Write WDKUGDN to Rev. 1") and hasClickAction()
            vm.onToolLogsChanged("sig", listOf(File(tmp, "pull.csv")), "1 log", hasLogs = true)
            dispatcher.scheduler.advanceUntilIdle()
            waitForIdle()
            onNodeWithTag("wdkugdn-logs-loading").assertExists()
            onNode(write).assertDoesNotExist()

            gate.complete(Unit)
            dispatcher.scheduler.advanceUntilIdle()
            waitForIdle()
            onNode(write).assertIsEnabled()
        }
    }

    private val dispatcher = StandardTestDispatcher()

    private fun ComposeUiTest.shows(tag: String): Boolean =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun screen(
        tmp: File,
        without: Set<String> = emptySet(),
        logs: FakeLogSessionRepository = FakeLogSessionRepository(),
        test: ComposeUiTest.(WdkugdnViewModel, FakeBinWriteGateway) -> Unit
    ) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "R1.bin"))
        val defs = File("example/me7/xdf/8D0907551M-20190711.xdf").inputStream().use { XdfParser.parseToList(it) }.second
            .filter { it.tableName !in without }
        val tables = bin.inputStream().use { BinParser.parseToList(it, defs) }
        val calibration = FakeCalibrationRepository(
            CalibrationState(tables = tables, tableDefinitions = defs, binFile = bin, mapSource = bin)
        )
        // The car's setup: the 551M's plain KFURL and KFPRG suit its stock sensor.
        fun assign(slot: CalibrationMapSlot, name: String, unless: (TableDefinition) -> Boolean = { false }) {
            tables.firstOrNull { it.first.tableName == name && !unless(it.first) }?.let { calibration.assignSlot(slot, it) }
        }
        assign(CalibrationMapSlot.WDKUGDN, "WDKUGDN")
        assign(CalibrationMapSlot.KFWDKMSN, "KFWDKMSN")
        assign(CalibrationMapSlot.KFURL, "KFURL") { "2x value" in it.tableDescription }
        assign(CalibrationMapSlot.KFPRG, "KFPRG") { "1/2 value" in it.tableDescription }

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    TestDispatcherProvider(dispatcher), calibration, writer, FakeCarSettingsRepository(),
                    logsFactory = { logs }
                )
            )
        )
        val car = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, car, "alphan-ui")
        val vm = scope.get<WdkugdnViewModel> { parametersOf(car) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 760) {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) { WdkugdnScreen(viewModel = vm) }
                    }
                }
                waitForIdle()
                test(vm, writer)
            }
        } finally {
            scope.close()
            koinApp.close()
        }
    }
}
