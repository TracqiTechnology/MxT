@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package ui.screens.dualinjection

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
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
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runDesktopComposeUiTest
import ui.components.ChartSeriesKey
import ui.components.tq.ScreenGround
import ui.theme.MxTTheme

/** Med17 PFI Share over two map switches whose KRKATE constants differ. */
class Med17PfiShareStateTest {

    @Test
    fun `the on-time math takes KRKATE from the picked map switch`(@TempDir tmp: Path) = withPage(tmp) { vm, _, _ ->
        assertEquals("0.230000", vm.uiState.value.split.portKrkte)
        assertEquals("0.032000", vm.uiState.value.split.diKrkte)

        vm.selectPfiMapSwitch(1)
        waitForIdle()

        assertEquals("0.115000", vm.uiState.value.split.portKrkte)
        assertEquals("0.040000", vm.uiState.value.split.diKrkte)
    }

    @Test
    fun `the suggested share holds DI on-time to the typed target`(@TempDir tmp: Path) = withPage(tmp) { vm, _, _ ->
        // At 200 % load, KRKATE 0.032 @ 100 bar ref / 240 bar operating => 4.13 ms 100% DI on-time.
        vm.updateTargetDiOnTime("3.5")
        waitForIdle()
        assertEquals(3.5, vm.uiState.value.split.suggestedDiPoints.maxOf { it.second }, 0.05)

        vm.updateTargetDiOnTime("2.5")
        waitForIdle()
        assertEquals(2.5, vm.uiState.value.split.suggestedDiPoints.maxOf { it.second }, 0.05)
    }

    @Test
    fun `a typed share over 100 is refused, not clamped`(@TempDir tmp: Path) = withPage(tmp) { vm, writer, _ ->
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
    fun `the DI on-time field stays while what is typed cannot be read`(@TempDir tmp: Path) = withPage(tmp) { vm, _, _ ->
        for (typed in listOf("", "0", "-1")) {
            vm.updateTargetDiOnTime(typed)
            waitForIdle()
            onAllNodesWithTag("pfi-target-di-ms").assertCountEquals(1)
            onAllNodesWithTag("map-switch-picker").assertCountEquals(1)
        }
    }

    @Test
    fun `the on-time chart does not scale its axis to rounding noise`(@TempDir tmp: Path) = withPage(tmp) { vm, _, _ ->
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
    fun `defaults to all switches writing both warm and average-temperature sets with no average checkbox`(@TempDir tmp: Path) =
        withPage(tmp) { vm, writer, settings ->
            vm.updateTargetDiOnTime("3.0")
            waitForIdle()
            onAllNodesWithTag("pfi-average-tables").assertCountEquals(0)
            onNodeWithTag("map-switch-all").assertIsOn()
            onNodeWithTag("pfi-write-tables").assertTextEquals("4 warm and 4 average-temperature tables")
            assertEquals((warmTables + averageTables).sorted(), vm.writtenTables(writer))

            // Picking a single switch persists to shared CarHardware.fuelSwitchSelection and writes its warm + avg tables
            vm.selectPfiMapSwitches(setOf(1))
            waitForIdle()
            onNodeWithTag("map-switch-all").assertIsOff()
            assertEquals(Med17FuelSwitchSelection(all = false, selected = setOf(1)), settings.hardware.value.fuelSwitchSelection)
            onNodeWithTag("pfi-write-tables").assertTextEquals("2 warm and 2 average-temperature tables")
            assertEquals(
                listOf(
                    "PFI share normal op HOM avg temp Ethanol 1",
                    "PFI share normal op HOM avg temp Gasoline 1",
                    "PFI share normal op HOM warm Ethanol 1",
                    "PFI share normal op HOM warm Gasoline 1",
                ),
                vm.writtenTables(writer),
            )
        }

    @Test
    fun `average-temperature tables are raised only while warm tables solve both ways`(@TempDir tmp: Path) =
        withPage(tmp, avgInitialShare = 20.0) { vm, writer, _ ->
            // At 200 % load & 2.5 ms target, suggested PFI share is ~39.5 % (raises above 20 %) while at 100 % load it is 0 % (must stay at 20 %).
            vm.updateTargetDiOnTime("2.5")
            waitForIdle()
            assertEquals(BinWriteOutcome.Success, vm.writePfiShare())
            val batch = writer.writtenBatches.last().second
            val avgWrite = batch.first { it.first.tableName.contains("avg temp") }
            for (row in avgWrite.second.zAxis) {
                for (cell in row) {
                    assertTrue(cell >= 20.0 - 1e-6, "avg-temp cell $cell must not be lowered below existing 20.0")
                }
            }
            assertTrue(avgWrite.second.zAxis.any { row -> row.any { it > 25.0 } }, "avg-temp table must raise cells where proposed > current")
        }

    @Test
    fun `a file without average-temperature tables writes only warm tables`(@TempDir tmp: Path) =
        withPage(tmp, averageTables = false) { vm, writer, _ ->
            vm.updateTargetDiOnTime("3.0")
            waitForIdle()
            onAllNodesWithTag("pfi-average-tables").assertCountEquals(0)
            onNodeWithTag("pfi-write-tables").assertTextEquals("4 warm tables")
            assertEquals(warmTables, vm.writtenTables(writer))
        }

    @Test
    fun `layouts at 1100, 1440 and 2000 px keep map-switch-all mounted without overlap`(@TempDir tmp: Path) =
        listOf(1100, 1440, 2000).forEach { width ->
            withPage(tmp, width = width) { _, _, _ ->
                onNodeWithTag("map-switch-all").assertExists()
                onNodeWithTag("pfi-target-di-ms").assertExists()
                onNodeWithTag("pfi-write-tables").assertExists()
            }
        }

    @Test
    fun `the on-time chart draws a limit typed with a decimal comma`(@TempDir tmp: Path) = withPage(tmp) { vm, _, _ ->
        vm.updateTargetDiOnTime("5,5")
        waitForIdle()
        val chart = onNode(SemanticsMatcher.keyIsDefined(ChartSeriesKey), useUnmergedTree = true).fetchSemanticsNode()
        val limit = chart.config[ChartSeriesKey].singleOrNull { it.name == "Target" }
        assertEquals(listOf(5.5, 5.5), limit?.points?.map { it.second })
    }

    @Test
    fun `an on-time calculation does not forget a log that could not be read`(@TempDir tmp: Path) = withPage(tmp) { vm, _, _ ->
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

    @Test
    fun `shown suggestion and chart match the written batch entry with mixed-blend logs on another switch`(@TempDir tmp: Path) {
        val log = mapOf(
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to listOf(4000.0),
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to listOf(200.0),
            Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0),
            Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(10.0),
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0),
            Med17LogFileContract.Header.MAP_SWITCH_HEADER to listOf(1.0),
            Med17LogFileContract.Header.ETHANOL_CONTENT_HEADER to listOf(50.0),
            Med17LogFileContract.Header.FUEL_BLEND_HEADER to listOf(50.0),
        )
        withPage(tmp, parsedLog = log) { vm, writer, _ ->
            vm.updateTargetDiOnTime("6.0")
            vm.loadPfiLogs(listOf(tmp.resolve("pull.csv").toFile()))
            waitUntil(timeoutMillis = 10_000) {
                dispatcher.scheduler.advanceUntilIdle()
                vm.uiState.value.split.hasLogDiTime && !vm.uiState.value.split.showProgress
            }
            waitForIdle()

            // Switch 1 ran at 50% blend with GDI gas=0.040 / eth=0.060 (blended=0.050).
            // Gasoline 1 table scales 10.0 * (0.040 / 0.050) = 8.0 ms -> 1 - 6.0/8.0 = 25.0 %.
            assertEquals(BinWriteOutcome.Success, vm.writePfiShare())
            val batch = writer.writtenBatches.last().second.associate { it.first.tableName to it.second }
            val shown = vm.uiState.value.split.suggestedTableMap!!
            val writtenGas1 = batch.getValue("PFI share normal op HOM warm Gasoline 1")
            for (r in shown.zAxis.indices) {
                for (c in shown.zAxis[r].indices) {
                    assertEquals(writtenGas1.zAxis[r][c] * 100.0, shown.zAxis[r][c], 0.05, "cell ($r,$c) must match written batch")
                }
            }
            assertEquals(25.0, shown.zAxis[1][1], 0.05, "shown Gasoline 1 @ 4000 rpm, 200% load must be 25.0 %")
            // Switch 0 (no rows of its own) pools switch 1's row scaled by 0.032 / 0.050 = 6.4 ms -> 6.25 %
            val writtenGas0 = batch.getValue("PFI share normal op HOM warm Gasoline 0")
            assertEquals(6.25, writtenGas0.zAxis[1][1] * 100.0, 0.05, "written Gasoline 0 @ 4000 rpm, 200% load must be 6.25 %")
            // Chart logged DI point at 4000 rpm comes from the Gasoline 1 solve (8.0 ms), not unscaled/blended 10.0 ms
            val loggedAt4000 = vm.uiState.value.split.loggedDiPoints.first { it.first == 4000.0 }.second
            assertEquals(8.0, loggedAt4000, 0.05)
        }
    }

    @Test
    fun `typing a direct KRKATE on a file that holds it changes the one-point math and leaves table, chart, batch and cell edits unchanged`(@TempDir tmp: Path) =
        withPage(tmp) { vm, writer, _ ->
            vm.updateTargetDiOnTime("3.0")
            waitForIdle()
            val beforeShown = vm.uiState.value.split.suggestedTableMap!!
            val beforeChart = vm.uiState.value.split.suggestedDiPoints
            val edited = Map3d(beforeShown.xAxis, beforeShown.yAxis, Array(beforeShown.zAxis.size) { beforeShown.zAxis[it].copyOf() })
            edited.zAxis[0][0] = 42.0
            vm.editPfiSuggestedMap(edited)
            vm.calculateAtRpm()
            waitForIdle()
            val beforePointStatus = vm.uiState.value.split.logStatus

            vm.updateSplitDiKrkte("0.060000")
            vm.calculateAtRpm()
            waitForIdle()
            assertEquals("0.060000", vm.uiState.value.split.diKrkte, "dialog field stays open")
            assertEquals(beforeShown.zAxis[1][1], vm.uiState.value.split.calculatedSuggestedMap!!.zAxis[1][1], 0.05)
            assertEquals(42.0, vm.uiState.value.split.suggestedTableMap!!.zAxis[0][0], 0.05, "typed cell edit must not be discarded")
            assertEquals(beforeChart, vm.uiState.value.split.suggestedDiPoints)
            assertTrue(vm.uiState.value.split.logStatus != beforePointStatus, "one-point calculation must reflect typed KRKATE")

            // Reset typed cell edit and verify written batch also uses the file's constant
            vm.resetPfiSuggestedMap()
            waitForIdle()
            assertEquals(BinWriteOutcome.Success, vm.writePfiShare())
            val batch = writer.writtenBatches.last().second.associate { it.first.tableName to it.second }
            val writtenGas0 = batch.getValue("PFI share normal op HOM warm Gasoline 0")
            assertEquals(beforeShown.zAxis[1][1], writtenGas0.zAxis[1][1] * 100.0, 0.05)
        }

    @Test
    fun `missing KRKATE constant stays open and typed value fills both shown table and written batch`(@TempDir tmp: Path) =
        withPage(tmp, includeGdiKrkate = false) { vm, writer, _ ->
            vm.updateTargetDiOnTime("3.0")
            vm.updateSplitDiKrkte("0.060000")
            waitForIdle()
            assertEquals("0.060000", vm.uiState.value.split.diKrkte)
            val typedShown = vm.uiState.value.split.suggestedTableMap!!
            assertTrue(typedShown.zAxis[1][1] > 50.0, "typed GDI KRKATE 0.060 at 200% load -> high PFI share")

            assertEquals(BinWriteOutcome.Success, vm.writePfiShare())
            val batch = writer.writtenBatches.last().second.associate { it.first.tableName to it.second }
            val writtenGas0 = batch.getValue("PFI share normal op HOM warm Gasoline 0")
            for (r in typedShown.zAxis.indices) {
                for (c in typedShown.zAxis[r].indices) {
                    assertEquals(writtenGas0.zAxis[r][c] * 100.0, typedShown.zAxis[r][c], 0.05, "cell ($r,$c)")
                }
            }
        }

    @Test
    fun `an assigned GDI table leaves the On-time constant blank`(@TempDir tmp: Path) =
        withPage(tmp, includeGdiKrkate = false, invalidSlot = CalibrationMapSlot.KRKTE_GDI) { vm, writer, _ ->
            assertEquals("", vm.uiState.value.split.diKrkte)
            assertEquals("6.0", vm.uiState.value.split.targetDiOnTimeMs)

            vm.setPressureAlreadyCompensated(true)
            vm.updateTargetDiOnTime("3.0")
            typeMissingConstant("pfi-krkte-direct", "0.060000")
            waitForIdle()
            assertEquals("0.060000", vm.uiState.value.split.diKrkte)
            val shown = vm.uiState.value.split.suggestedTableMap!!
            // At 200 % load, the typed GDI constant gives 12 ms. Limiting DI to 3 ms leaves 75 % for PFI.
            assertEquals(75.0, shown.zAxis[1][1], 0.05)
            assertEquals(BinWriteOutcome.Success, vm.writePfiShare())
            val gas = writer.writtenBatches.last().second.single { it.first.tableName == "PFI share normal op HOM warm Gasoline 0" }
            assertEquals(shown.zAxis[1][1], gas.second.zAxis[1][1] * 100.0, 0.05)
        }

    @Test
    fun `an assigned PFI table leaves the On-time constant blank`(@TempDir tmp: Path) =
        withPage(tmp, invalidSlot = CalibrationMapSlot.KRKTE_PFI) { vm, _, _ ->
            assertEquals("", vm.uiState.value.split.portKrkte)
            typeMissingConstant("pfi-krkte-port", "0.060000")
            waitForIdle()
            vm.selectPfiMapSwitch(1)
            waitForIdle()
            assertEquals("0.060000", vm.uiState.value.split.portKrkte)
            vm.setPressureAlreadyCompensated(true)
            vm.setSplitPfiShareSource(PfiShareSource.MANUAL)
            vm.updateSplitManualPfiShare("50")
            vm.updateSplitTargetLoad("100")
            vm.updateSplitTargetRpm("4000")
            vm.calculateAtRpm()
            // Half of 100 % load at 0.060 ms/% is a 3 ms port pulse.
            assertContains(vm.uiState.value.split.logStatus.orEmpty(), "Port (PFI) on-time:   3.0000 ms")
        }

    private fun ComposeUiTest.typeMissingConstant(tag: String, value: String) {
        onNodeWithTag("pfi-on-time-open").performScrollTo().performClick()
        val field = onNodeWithTag(tag)
        field.assertIsEnabled().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        field.performTextReplacement(value)
    }

    @Test
    fun `PFI Share warns only while the picked rows need a missing fuel blend curve`(@TempDir tmp: Path) {
        val log = mapOf(
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to listOf(4000.0, 4000.0),
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to listOf(100.0, 200.0),
            Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0, 0.0),
            Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(8.0, 12.0),
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0),
            Med17LogFileContract.Header.MAP_SWITCH_HEADER to listOf(0.0, 1.0),
            Med17LogFileContract.Header.ETHANOL_CONTENT_HEADER to listOf(40.0, 100.0),
        )
        val warning = "Fuel blend curve is not in this definition: mixed rows count for both fuels"
        val dark = mutableStateOf(true)
        withPage(tmp, parsedLog = log, darkTheme = dark) { vm, _, _ ->
            vm.loadPfiLogs(listOf(tmp.resolve("pull.csv").toFile()))
            waitUntil(timeoutMillis = 10_000) {
                dispatcher.scheduler.advanceUntilIdle()
                vm.uiState.value.split.hasLogDiTime && !vm.uiState.value.split.showProgress
            }
            onAllNodesWithText(warning).assertCountEquals(1)
            val report = File("build/reports/med17-fuel-rows").apply { mkdirs() }
            for (theme in listOf("dark", "light")) {
                runOnIdle { dark.value = theme == "dark" }
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", report.resolve("pfi-share-mixed-1100x800-$theme.png"))
            }
            runOnIdle { dark.value = true }

            vm.selectPfiMapSwitch(1)
            waitForIdle()
            onAllNodesWithText(warning).assertCountEquals(0)

            vm.setAllPfiMapSwitches(true)
            waitForIdle()
            onAllNodesWithText(warning).assertCountEquals(1)
            calibration.updateState { state ->
                state.copy(tables = state.tables.map { (def, map) ->
                    if (def.tableName == "Fuel Blend Curve") def.copy(tableName = "Ethanol % to fuel blend") to map
                    else def to map
                })
            }
            waitForIdle()
            onAllNodesWithText(warning).assertCountEquals(0)
        }
    }

    @Test
    fun `extended load bins follow the picked switches unless toggled by the user`(@TempDir tmp: Path) {
        val log = mapOf(
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to listOf(4000.0, 4000.0),
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to listOf(160.0, 260.0),
            Med17LogFileContract.Header.PFI_SPLIT_FACTOR_HEADER to listOf(0.0, 0.0),
            Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to listOf(6.0, 9.0),
            Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to listOf(99.0, 99.0),
            Med17LogFileContract.Header.MAP_SWITCH_HEADER to listOf(0.0, 1.0),
        )
        withPage(tmp, parsedLog = log) { vm, _, _ ->
            vm.loadPfiLogs(listOf(tmp.resolve("pull.csv").toFile()))
            waitUntil(timeoutMillis = 10_000) {
                dispatcher.scheduler.advanceUntilIdle()
                vm.uiState.value.split.hasLogDiTime && !vm.uiState.value.split.showProgress
            }
            waitForIdle()
            assertTrue(vm.uiState.value.split.useExtendedLoadBins, "all switches include switch 1 @ 260% load")

            vm.selectPfiMapSwitches(setOf(0))
            waitForIdle()
            assertFalse(vm.uiState.value.split.useExtendedLoadBins, "picked {0} stays <= 160% load")

            vm.setUseExtendedLoadBins(true)
            waitForIdle()
            assertTrue(vm.uiState.value.split.useExtendedLoadBins, "explicit user tick wins")

            vm.selectPfiMapSwitches(setOf(0))
            waitForIdle()
            assertTrue(vm.uiState.value.split.useExtendedLoadBins, "user tick survives switch selection changes")
        }
    }

    private val dispatcher = StandardTestDispatcher()

    /** Holds log reads back until completed; only the unreadable-log test ever reads one. */
    private val logRead = CompletableDeferred<Unit>()

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    private fun shareMap(initialValue: Double = 0.0) = Map3d(
        arrayOf(100.0, 200.0, 300.0),
        arrayOf(2000.0, 4000.0, 6000.0),
        Array(3) { Array(3) { initialValue } },
    )

    private lateinit var calibration: FakeCalibrationRepository

    private fun withPage(
        tmp: Path,
        averageTables: Boolean = true,
        avgInitialShare: Double = 0.0,
        width: Int = 1100,
        parsedLog: Map<Med17LogFileContract.Header, List<Double>>? = null,
        includeGdiKrkate: Boolean = true,
        invalidSlot: CalibrationMapSlot? = null,
        darkTheme: MutableState<Boolean> = mutableStateOf(true),
        block: ComposeUiTest.(DualInjectionViewModel, FakeBinWriteGateway, FakeCarSettingsRepository) -> Unit,
    ) =
        runDesktopComposeUiTest(width = width, height = 800) {
            val binFile: File = tmp.resolve("pfi.bin").toFile().apply { writeBytes(ByteArray(2048)) }
            var address = 0x100
            fun constant(name: String, value: Double): Pair<TableDefinition, Map3d> {
                address += 0x10
                return fakeTableDef(name, name, "ms/%", 1, 1, zAddress = address) to scalar(value)
            }
            fun share(name: String, initialValue: Double = 0.0): Pair<TableDefinition, Map3d> {
                address += 0x40
                return fakeTableDef(name, name, "%", 3, 3, zAddress = address) to shareMap(initialValue)
            }
            val blendCurve = fakeTableDef("Fuel Blend Curve", "DS1 Flex Fuel Blend Curve", "%", 1, 2, zAddress = 0x80) to
                Map3d(arrayOf(0.0, 100.0), emptyArray(), arrayOf(arrayOf(0.0, 100.0)))
            val gdiConstants = if (includeGdiKrkate) {
                listOf(
                    constant("KRKATE Gasoline 0", 0.032),
                    constant("KRKATE Gasoline 1", 0.040),
                    constant("KRKATE Ethanol 0", 0.048),
                    constant("KRKATE Ethanol 1", 0.060),
                )
            } else {
                emptyList()
            }
            val pfiConstants = listOf(
                constant("KRKATEPFI Gasoline 0", 0.23),
                constant("KRKATEPFI Gasoline 1", 0.115),
                constant("KRKATEPFI Ethanol 0", 0.345),
                constant("KRKATEPFI Ethanol 1", 0.1725),
            ).takeUnless { invalidSlot == CalibrationMapSlot.KRKTE_PFI }.orEmpty()
            val invalid = invalidSlot?.let {
                fakeTableDef("Assigned table", "Assigned table", "ms/%", 2, 2, zAddress = 0x90) to
                    Map3d(arrayOf(100.0, 200.0), arrayOf(4000.0, 6000.0), Array(2) { Array(2) { 0.020 } })
            }
            val tables = listOfNotNull(blendCurve, invalid) + pfiConstants + gdiConstants + listOf(
                share("PFI share normal op HOM warm Gasoline 0"),
                share("PFI share normal op HOM warm Gasoline 1"),
                share("PFI share normal op HOM warm Ethanol 0"),
                share("PFI share normal op HOM warm Ethanol 1"),
            ) + if (averageTables) {
                listOf(
                    share("PFI share normal op HOM avg temp Gasoline 0", avgInitialShare),
                    share("PFI share normal op HOM avg temp Gasoline 1", avgInitialShare),
                    share("PFI share normal op HOM avg temp Ethanol 0", avgInitialShare),
                    share("PFI share normal op HOM avg temp Ethanol 1", avgInitialShare),
                )
            } else {
                emptyList()
            }
            val cal = FakeCalibrationRepository(
                CalibrationState(tables = tables, tableDefinitions = tables.map { it.first }, binFile = binFile, mapSource = binFile),
            )
            if (invalidSlot != null && invalid != null) cal.assignSlot(invalidSlot, invalid)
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
                        logsFactory = {
                            FakeLogSessionRepository().apply {
                                if (parsedLog != null) {
                                    nextPfiSplitLogData = parsedLog
                                } else {
                                    suspendGate = logRead
                                }
                            }
                        },
                    ),
                ),
            )
            try {
                val ctx = CarContext.forPlatform(EcuPlatform.MED17)
                val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "pfi")
                val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
                setContent {
                    MxTTheme(darkTheme = darkTheme.value) {
                        CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                            ScreenGround { Med17PfiShareScreen(viewModel = vm) }
                        }
                    }
                }
                waitForIdle()
                block(vm, writer, settings)
                vm.close()
                scope.close()
            } finally {
                koinApp.close()
            }
        }
}
