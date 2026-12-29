@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ui.screens.dualinjection

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithTag
import data.parser.xdf.TableDefinition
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
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import data.project.CarContext
import data.model.EcuPlatform
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import ui.components.ChartSeriesKey

/** Med17 PFI Share over two map switches whose KRKATE constants differ. */
class Med17PfiShareStateTest {

    @Test
    fun `the on-time math takes KRKATE from the picked map switch`(@TempDir tmp: Path) = withPage(tmp) { vm, _ ->
        assertEquals("0.230000", vm.uiState.value.split.portKrkte)
        assertEquals("0.032000", vm.uiState.value.split.diKrkte)

        vm.selectPfiMapSwitch(1)
        waitForIdle()

        assertEquals("0.115000", vm.uiState.value.split.portKrkte)
        assertEquals("0.040000", vm.uiState.value.split.diKrkte)
    }

    @Test
    fun `the suggested share holds DI on-time to the typed target`(@TempDir tmp: Path) = withPage(tmp) { vm, _ ->
        // With KRKATE = 0.032 ms/% at 100 bar ref / 240 bar op (effective 0.02066 ms/%), DEFAULT_2D_LOAD_BINS max
        // (200% load) reaches 4.13 ms DI-only, so both 4.0 ms and 3.0 ms targets actively cap DI via PFI share (#414).
        vm.updateTargetDiOnTime("4.0")
        waitForIdle()
        assertEquals(4.0, vm.uiState.value.split.suggestedDiPoints.maxOf { it.second }, 0.05)

        vm.updateTargetDiOnTime("3.0")
        waitForIdle()
        assertEquals(3.0, vm.uiState.value.split.suggestedDiPoints.maxOf { it.second }, 0.05)
    }

    @Test
    fun `a typed share over 100 is refused, not clamped`(@TempDir tmp: Path) = withPage(tmp) { vm, writer ->
        val suggested = vm.uiState.value.split.suggestedTableMap!!
        val typed = Map3d(suggested.xAxis, suggested.yAxis, Array(suggested.zAxis.size) { suggested.zAxis[it].copyOf() })
        typed.zAxis[0][0] = 150.0
        vm.editPfiSuggestedMap(typed)
        waitForIdle()

        assertEquals(150.0, vm.uiState.value.split.suggestedTableMap!!.zAxis[0][0])
        val outcome = assertIs<BinWriteOutcome.Error>(vm.writePfiShare())
        assertContains(outcome.message, "between 0 and 100")
        assertEquals(0, writer.writtenBatches.size)
    }

    @Test
    fun `the DI on-time field stays while what is typed cannot be read`(@TempDir tmp: Path) = withPage(tmp) { vm, _ ->
        for (typed in listOf("", "0", "-1")) {
            vm.updateTargetDiOnTime(typed)
            waitForIdle()
            onAllNodesWithTag("pfi-target-di-ms").assertCountEquals(1)
            onAllNodesWithTag("map-switch-picker").assertCountEquals(1)
        }
    }

    @Test
    fun `the on-time chart does not scale its axis to rounding noise`(@TempDir tmp: Path) = withPage(tmp) { vm, _ ->
        // The share is solved back into a DI on-time, which lands a rounding error off the typed limit.
        for (target in listOf("6.0", "5.7", "4.9", "3.3", "2.1", "7.7")) {
            vm.updateTargetDiOnTime(target)
            waitForIdle()
            val chart = onNode(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true).fetchSemanticsNode()
            val ms = chart.config[ChartSeriesKey].flatMap { it.points }.map { it.second }
            val span = ms.max() - ms.min()
            assertTrue(span == 0.0 || span > 1e-4, "limit $target ms: the axis spans $span ms")
        }
    }

    private val warmTables = listOf("Ethanol 0", "Ethanol 1", "Gasoline 0", "Gasoline 1").map { "PFI share normal op HOM warm $it" }
    private val averageTables = listOf("Ethanol 0", "Ethanol 1", "Gasoline 0", "Gasoline 1").map { "PFI share normal op HOM avg temp $it" }

    private fun DualInjectionViewModel.writtenTables(writer: FakeBinWriteGateway): List<String> {
        assertEquals(BinWriteOutcome.Success, writePfiShare())
        return writer.writtenBatches.last().second.map { it.first.tableName }.sorted()
    }

    @Test
    fun `all map switches write the warm pair of every switch and the average-temperature tables only when ticked`(@TempDir tmp: Path) =
        withPage(tmp) { vm, writer ->
            vm.selectPfiMapSwitch(1)
            waitForIdle()
            onAllNodesWithTag("pfi-average-tables").assertCountEquals(0)
            onNodeWithTag("pfi-write-tables").assertTextEquals("2 warm tables")
            assertEquals(listOf("PFI share normal op HOM warm Ethanol 1", "PFI share normal op HOM warm Gasoline 1"), vm.writtenTables(writer))

            onNodeWithTag("map-switch-all").performClick()
            onNodeWithTag("pfi-average-tables").assertIsOff()
            onNodeWithTag("pfi-write-tables").assertTextEquals("4 warm tables")
            assertEquals(warmTables, vm.writtenTables(writer))

            onNodeWithTag("pfi-average-tables").performClick()
            onNodeWithTag("pfi-average-tables").assertIsOn()
            onNodeWithTag("pfi-write-tables").assertTextEquals("4 warm and 4 average-temperature tables")
            assertEquals(averageTables + warmTables, vm.writtenTables(writer))
        }

    @Test
    fun `the average-temperature tick is off again after all map switches is unticked`(@TempDir tmp: Path) = withPage(tmp) { vm, writer ->
        onNodeWithTag("map-switch-all").performClick()
        onNodeWithTag("pfi-average-tables").performClick()
        onNodeWithTag("map-switch-all").performClick()
        onAllNodesWithTag("pfi-average-tables").assertCountEquals(0)

        onNodeWithTag("map-switch-all").performClick()
        onNodeWithTag("pfi-average-tables").assertIsOff()
        assertEquals(warmTables, vm.writtenTables(writer))
    }

    @Test
    fun `the average-temperature tick is off again on another BIN and stays while the same one is read again`(@TempDir tmp: Path) =
        withPage(tmp) { vm, writer ->
            onNodeWithTag("map-switch-all").performClick()
            onNodeWithTag("pfi-average-tables").performClick()

            // A write reads the BIN again: its maps go and come back.
            val loaded = calibration.state.value
            calibration.updateState { it.copy(tables = emptyList()) }
            waitForIdle()
            calibration.updateState { loaded }
            waitForIdle()
            onNodeWithTag("pfi-average-tables").assertIsOn()

            val other = tmp.resolve("other.bin").toFile().apply { writeBytes(ByteArray(2048)) }
            writer.writeTarget = WriteTarget.ToDraft(Draft(carId = "c-pfi", number = 2, parent = 0, binFile = other, createdAt = Instant.EPOCH))
            calibration.updateState { it.copy(binFile = other, mapSource = other) }
            waitForIdle()
            onNodeWithTag("pfi-average-tables").assertIsOff()
            assertEquals(warmTables, vm.writtenTables(writer))
        }

    @Test
    fun `the ticks in the write band stay where they are when they are clicked`(@TempDir tmp: Path) = listOf(860, 1100, 1500).forEach { width ->
        withPage(tmp, width = width) { _, _ ->
            fun place(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            val all = place("map-switch-all")
            onNodeWithTag("map-switch-all").performClick()
            assertEquals(all, place("map-switch-all"), "All at $width px, after it was ticked")

            val average = place("pfi-average-tables")
            onNodeWithTag("pfi-average-tables").performClick()
            assertEquals(average, place("pfi-average-tables"), "the average-temperature tick at $width px, after it was ticked")
            assertEquals(all, place("map-switch-all"), "All at $width px, after the other was ticked")
        }
    }

    @Test
    fun `a file without average-temperature tables shows no tick for them`(@TempDir tmp: Path) = withPage(tmp, averageTables = false) { vm, writer ->
        onNodeWithTag("map-switch-all").performClick()
        onAllNodesWithTag("pfi-average-tables").assertCountEquals(0)
        onNodeWithTag("pfi-write-tables").assertTextEquals("4 warm tables")
        assertEquals(warmTables, vm.writtenTables(writer))
    }

    @Test
    fun `the on-time chart draws a limit typed with a decimal comma`(@TempDir tmp: Path) = withPage(tmp) { vm, _ ->
        vm.updateTargetDiOnTime("5,5")
        waitForIdle()
        val chart = onNode(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true).fetchSemanticsNode()
        val limit = chart.config[ChartSeriesKey].singleOrNull { it.name == "Target" }
        assertEquals(listOf(5.5, 5.5), limit?.points?.map { it.second })
    }

    @Test
    fun `an on-time calculation does not forget a log that could not be read`(@TempDir tmp: Path) = withPage(tmp) { vm, _ ->
        logRead.completeExceptionally(IOException("the disk went away"))
        vm.loadPfiLogs(listOf(tmp.resolve("pull.csv").toFile()))
        waitUntil(timeoutMillis = 10_000) {
            dispatcher.scheduler.advanceUntilIdle()
            vm.uiState.value.split.hasLogError
        }

        vm.calculateAtRpm()
        waitForIdle()

        assertTrue(vm.uiState.value.split.hasLogError, "${vm.uiState.value.split.logStatus}")
        assertFalse(vm.uiState.value.canWritePfiShare, "the share on the page is the default curve, not the log's")
    }

    private val dispatcher = StandardTestDispatcher()

    /** Holds log reads back until completed; only the unreadable-log test ever reads one. */
    private val logRead = CompletableDeferred<Unit>()

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    private fun shareMap() = Map3d(
        arrayOf(100.0, 200.0, 300.0),
        arrayOf(2000.0, 4000.0, 6000.0),
        Array(3) { Array(3) { 0.0 } },
    )

    private lateinit var calibration: FakeCalibrationRepository

    private fun withPage(
        tmp: Path,
        averageTables: Boolean = true,
        width: Int = 1100,
        block: ComposeUiTest.(DualInjectionViewModel, FakeBinWriteGateway) -> Unit,
    ) =
        runDesktopComposeUiTest(width = width, height = 800) {
            val binFile: File = tmp.resolve("pfi.bin").toFile().apply { writeBytes(ByteArray(2048)) }
            var address = 0x100
            fun constant(name: String, value: Double): Pair<TableDefinition, Map3d> {
                address += 0x10
                return fakeTableDef(name, name, "ms/%", 1, 1, zAddress = address) to scalar(value)
            }
            fun share(name: String): Pair<TableDefinition, Map3d> {
                address += 0x40
                return fakeTableDef(name, name, "%", 3, 3, zAddress = address) to shareMap()
            }
            val tables = listOf(
                constant("KRKATEPFI Gasoline 0", 0.23),
                constant("KRKATEPFI Gasoline 1", 0.115),
                constant("KRKATE Gasoline 0", 0.032),
                constant("KRKATE Gasoline 1", 0.040),
                share("PFI share normal op HOM warm Gasoline 0"),
                share("PFI share normal op HOM warm Gasoline 1"),
                share("PFI share normal op HOM warm Ethanol 0"),
                share("PFI share normal op HOM warm Ethanol 1"),
            ) + if (averageTables) {
                listOf(
                    share("PFI share normal op HOM avg temp Gasoline 0"),
                    share("PFI share normal op HOM avg temp Gasoline 1"),
                    share("PFI share normal op HOM avg temp Ethanol 0"),
                    share("PFI share normal op HOM avg temp Ethanol 1"),
                )
            } else {
                emptyList()
            }
            val cal = FakeCalibrationRepository(
                CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = binFile, mapSource = binFile),
            )
            calibration = cal
            val draft = Draft(carId = "c-pfi", number = 1, parent = 0, binFile = binFile, createdAt = Instant.EPOCH)
            val writer = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
            val settings = FakeCarSettingsRepository(
                initialPrimaryFueling = PrimaryFuelingSettings(displacement = 2.48, numCylinders = 5),
                initialDualInjection = DualInjectionSettings(),
            )
            val koinApp = MxTKoin.createApplication(
                listOf(
                    fakeMxTModule(
                        dispatchers = TestDispatcherProvider(dispatcher),
                        calibration = cal,
                        binWriter = writer,
                        settings = settings,
                        logsFactory = { FakeLogSessionRepository().apply { suspendGate = logRead } },
                    ),
                ),
            )
            try {
                val ctx = CarContext.forPlatform(EcuPlatform.MED17)
                val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "pfi")
                val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
                setContent {
                    MxTTheme {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            Med17PfiShareScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()
                block(vm, writer)
                vm.close()
                scope.close()
            } finally {
                koinApp.close()
            }
        }
}
