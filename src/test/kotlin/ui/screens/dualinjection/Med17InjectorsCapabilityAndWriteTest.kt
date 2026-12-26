package ui.screens.dualinjection

import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.contract.Med17LogFileContract
import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeAppProjectRepository
import di.FakeBinWriteGateway
import di.FakeCarLogLibraryRepository
import di.FakeLogSessionRepository
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import ui.theme.MxTTheme
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pure synthetic tests for MED17 Injectors capability gating (DI-only vs PFI+GDI), single-switch
 * vs all-switch atomic E0+E100 writes, and #288 live-BIN / definition guard.
 */
@OptIn(ExperimentalTestApi::class)
class Med17InjectorsCapabilityAndWriteTest {

    @Test
    fun `DI-only definition hides Port Injector and Dead Time pills and omits MapSwitchPicker`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("di_only.bin").toFile().apply { writeBytes(ByteArray(256)) }
        val gdiDef = fakeTableDef("KRKATE", "Direct injector constant", "ms/%", rows = 1, cols = 1, zAddress = 0x100)
        val gdiMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0322)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(gdiDef to gdiMap),
                tableDefinitions = listOf(gdiDef),
                binFile = binFile,
                mapSource = binFile,
            ),
        ).apply { assignSlot(CalibrationMapSlot.KRKTE_GDI, gdiDef to gdiMap) }
        val draft = Draft(carId = "c-di", number = 1, parent = 0, binFile = binFile, createdAt = Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val settings = FakeCarSettingsRepository(
            initialPrimaryFueling = PrimaryFuelingSettings(displacement = 2.48, numCylinders = 5),
            initialDualInjection = DualInjectionSettings(directInjectorFlowRateCcMin = 1077.0),
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher()),
                    calibration = cal,
                    binWriter = binWriter,
                    settings = settings,
                ),
            ),
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "di-only")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }

            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        Med17InjectorsScreen(viewModel = vm)
                    }
                }
            }

            onNodeWithTag("med17-injectors-view-direct").assertExists()
            onAllNodesWithTag("med17-injectors-view-port").assertCountEquals(0)
            onAllNodesWithTag("med17-injectors-view-dead-time").assertCountEquals(0)
            onAllNodesWithTag("map-switch-picker").assertCountEquals(0)
            onNodeWithText("KRKATE_GDI").assertExists()

            onNode(hasText("Write KRKATE_GDI to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            assertEquals(1, binWriter.writtenBatches.size)
            assertEquals(listOf("KRKATE"), binWriter.writtenBatches.single().second.map { it.first.tableName })

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `Port Injector writes selected switch E0 plus E100 or all switches atomically and refuses stale BIN`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("ds1.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val nativeDef = fakeTableDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI", "ms/%", 1, 1, zAddress = 0x100)
        val gas0 = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATEPFI Ethanol 0", "Port KRKATEPFI Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val gas2 = fakeTableDef("KRKATEPFI Gasoline 2", "Port KRKATEPFI Gasoline 2", "ms/%", 1, 1, zAddress = 0x130)
        val eth2 = fakeTableDef("KRKATEPFI Ethanol 2", "Port KRKATEPFI Ethanol 2", "ms/%", 1, 1, zAddress = 0x140)
        val scalar = { v: Double -> Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(v))) }
        val tables = listOf(
            nativeDef to scalar(0.2384),
            gas0 to scalar(0.2384),
            eth0 to scalar(0.3720),
            gas2 to scalar(0.2384),
            eth2 to scalar(0.3720),
        )
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = binFile,
                mapSource = binFile,
            ),
        ).apply { assignSlot(CalibrationMapSlot.KRKTE_PFI, nativeDef to scalar(0.2384)) }
        val draft = Draft(carId = "c-ds1", number = 1, parent = 0, binFile = binFile, createdAt = Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val settings = FakeCarSettingsRepository(
            initialPrimaryFueling = PrimaryFuelingSettings(displacement = 2.48, numCylinders = 5),
            initialDualInjection = DualInjectionSettings(portInjectorFlowRateCcMin = 145.0, referencePortDifferentialPressureBar = 3.0),
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher()),
                    calibration = cal,
                    binWriter = binWriter,
                    settings = settings,
                ),
            ),
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ds1-pfi")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }

            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        Med17InjectorsScreen(viewModel = vm)
                    }
                }
            }

            // Pick 440 cc/min, choose Map switch 2, write -> writes Gasoline 2 (E0) + Ethanol 2 (E100) only
            onNodeWithTag("med17-injector-flow").performTextReplacement("440")
            onNodeWithTag("map-switch-picker").performClick()
            waitForIdle()
            onNodeWithTag("map-switch-option-2").performClick()
            waitForIdle()
            onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()

            assertEquals(1, binWriter.writtenBatches.size)
            val sw2Write = binWriter.writtenBatches.last().second
            assertEquals(listOf("KRKATEPFI Gasoline 2", "KRKATEPFI Ethanol 2"), sw2Write.map { it.first.tableName })
            assertEquals(0.078790, sw2Write[0].second.zAxis[0][0], 1e-5)
            assertEquals(0.123145, sw2Write[1].second.zAxis[0][0], 1e-5)

            // Tick "All 2 map switches" and write -> writes all switch slots + native atomically
            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()
            onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            assertEquals(2, binWriter.writtenBatches.size)
            assertEquals(5, binWriter.writtenBatches.last().second.size)

            // #288: Switch BIN underneath -> write must refuse without touching BinWriteGateway
            val otherBin = tempDir.resolve("other.bin").toFile().apply { writeBytes(ByteArray(512)) }
            cal.updateState { it.copy(binFile = otherBin, mapSource = otherBin) }
            val refused = vm.writePortInjector()
            assertIs<BinWriteOutcome.Error>(refused)
            assertTrue(refused.message.contains("BIN changed", ignoreCase = true))
            assertEquals(2, binWriter.writtenBatches.size)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `offset scales E0 and E100, shows on the button and lands in both written words`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("offset.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATEPFI Ethanol 0", "Port KRKATEPFI Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val tables = listOf(gas0 to scalar(0.2384), eth0 to scalar(0.3720))
        withPage(binFile, tables, DualInjectionSettings(portInjectorFlowRateCcMin = 440.0)) { binWriter, _ ->
            onNodeWithText("Blend & offset...").assertExists()

            onNodeWithTag("med17-injector-adjustments").performClick()
            onNodeWithTag("med17-offset-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(12f) }
            waitForIdle()
            // The blend does nothing on a file with gasoline and ethanol slots, so it is not offered
            onAllNodesWithTag("med17-blend-slider").assertCountEquals(0)
            onNodeWithTag("med17-adjustments-dialog-done").performClick()
            waitForIdle()

            onNodeWithText("Offset +12 %").assertExists()
            onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            // 440 cc/min at 3 bar: E0 0.078790 x 1.12, E100 0.123145 x 1.12
            val written = binWriter.writtenBatches.single().second
            assertEquals(0.088245, written[0].second.zAxis[0][0], 1e-5)
            assertEquals(0.137922, written[1].second.zAxis[0][0], 1e-5)
        }
    }

    @Test
    fun `a file with the native KRKATE only takes its fuel from the blend and names it on the button`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("native.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val native = fakeTableDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI", "ms/%", 1, 1, zAddress = 0x100)
        withPage(binFile, listOf(native to scalar(0.2384)), DualInjectionSettings(portInjectorFlowRateCcMin = 980.0)) { binWriter, settings ->
            onNodeWithText("Blend & offset...").assertExists()

            onNodeWithTag("med17-injector-adjustments").performClick()
            onNodeWithTag("med17-blend-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(85f) }
            waitForIdle()
            onNodeWithTag("med17-adjustments-dialog-done").performClick()
            waitForIdle()

            onNodeWithText("E85").assertExists()
            // 15 % of 0.755/14.7 and 85 % of 0.789/9.0 by volume: 0.7839 g/cc, 9.823479 by mass
            assertEquals(0.7839, settings.primaryFuelingSettings.value.gasolineGramsPerCubicCentimeter, 1e-9)
            assertEquals(9.823479, settings.primaryFuelingSettings.value.stoichiometricAfr, 1e-6)
            onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            // 0.6412784 / (0.0016667 x 9.823479 x 980 x 0.7839) = 0.050984
            val written = binWriter.writtenBatches.single().second.single()
            assertEquals(0.050984, written.second.zAxis[0][0], 1e-5)
        }
    }

    @Test
    fun `the port view and the picked map switch stay while the maps are read again`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("reread.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATEPFI Ethanol 0", "Port KRKATEPFI Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val gas1 = fakeTableDef("KRKATEPFI Gasoline 1", "Port KRKATEPFI Gasoline 1", "ms/%", 1, 1, zAddress = 0x130)
        val eth1 = fakeTableDef("KRKATEPFI Ethanol 1", "Port KRKATEPFI Ethanol 1", "ms/%", 1, 1, zAddress = 0x140)
        val tables = listOf(gas0 to scalar(0.2384), eth0 to scalar(0.3720), gas1 to scalar(0.2384), eth1 to scalar(0.3720))
        lateinit var calibration: FakeCalibrationRepository
        withPage(binFile, tables, DualInjectionSettings(portInjectorFlowRateCcMin = 440.0), { calibration = it }) { binWriter, _ ->
            onNodeWithTag("map-switch-picker").performClick()
            onNodeWithTag("map-switch-option-1").performClick()
            waitForIdle()

            // Between a new BIN and its maps the app holds no tables.
            calibration.updateState { it.copy(tables = emptyList()) }
            waitForIdle()
            calibration.updateState { it.copy(tables = tables) }
            waitForIdle()

            onNodeWithTag("med17-port-write-band").assertExists()
            onAllNodesWithTag("med17-direct-write-band").assertCountEquals(0)
            onNode(hasText("Write KRKATE_PFI to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            assertEquals(
                listOf("KRKATEPFI Gasoline 1", "KRKATEPFI Ethanol 1"),
                binWriter.writtenBatches.single().second.map { it.first.tableName },
            )
        }
    }

    @Test
    fun `an injector preset fills the size on either injector`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("preset.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val port = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val direct = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x120)
        withPage(binFile, listOf(port to scalar(0.2384), direct to scalar(0.0322)), DualInjectionSettings()) { _, _ ->
            fun size() = onNodeWithTag("med17-injector-flow").fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            fun pick(preset: String) {
                onNodeWithTag("med17-injector-preset").performScrollTo().performClick()
                waitForIdle()
                onNode(hasText(preset, substring = true) and hasClickAction()).performClick()
                waitForIdle()
            }
            pick("Bosch EV14 980")
            assertEquals("980", size().removeSuffix(".0"))
            onNodeWithTag("med17-injectors-view-direct").performClick()
            waitForIdle()
            pick("DNWA GDI")
            assertEquals("1333", size().removeSuffix(".0"))
        }
    }

    @Test
    fun `a definition without the injector constant says which map is missing`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("empty.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val other = fakeTableDef("Some other map", "Some other map", "-", 1, 1, zAddress = 0x110)
        withPage(binFile, listOf(other to scalar(1.0)), DualInjectionSettings()) { _, _ ->
            onNodeWithTag("med17-missing-definition").assertExists()
            // Once on the page and once beside the write button.
            onAllNodes(hasText("KRKATE_GDI is not in this definition")).assertCountEquals(2)
        }
    }

    @Test
    fun `the picker starts on the switch the logs ran on, but not over a tick the tuner set`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("logged.bin").toFile().apply { writeBytes(ByteArray(512)) }
        fun slot(name: String, address: Int) = fakeTableDef(name, name, "ms/%", 1, 1, zAddress = address) to scalar(0.2384)
        val tables = listOf(
            slot("KRKATEPFI Gasoline 0", 0x110), slot("KRKATEPFI Ethanol 0", 0x120),
            slot("KRKATEPFI Gasoline 1", 0x130), slot("KRKATEPFI Ethanol 1", 0x140),
            slot("KRKATE Gasoline 0", 0x150), slot("KRKATE Ethanol 0", 0x160),
            slot("KRKATE Gasoline 1", 0x170), slot("KRKATE Ethanol 1", 0x180),
        )
        val car = Car(
            id = "c-page", customerId = "c", name = "RS3", family = EcuPlatform.MED17, createdAt = "2026-01-01T00:00:00Z",
            revisions = listOf(Revision(0, "Stock", binFileName = "R0.bin", sourceFileName = "stock.bin", createdAt = "2026-01-01T00:00:00Z")),
        )
        val pull = StoredLog(
            carId = car.id, revision = 0, file = tempDir.resolve("pull.csv").toFile().apply { writeText("") },
            origin = LogOrigin.IMPORTED, originalName = "pull.csv", addedAt = null, sha256 = "a1", facts = LogFacts(LogKind.DS1_CSV),
        )
        val library = object : CarLogLibraryRepository by FakeCarLogLibraryRepository() {
            override fun listCar(car: Car) = mapOf(0 to listOf(pull))
        }
        val read = CompletableDeferred<Unit>()
        val logs = FakeLogSessionRepository().apply {
            suspendGate = read
            nextPfiSplitLogData = mapOf(Med17LogFileContract.Header.MAP_SWITCH_HEADER to listOf(1.0, 1.0, 1.0))
        }
        val dispatcher = StandardTestDispatcher()
        withPage(
            binFile, tables, DualInjectionSettings(portInjectorFlowRateCcMin = 440.0, directInjectorFlowRateCcMin = 1077.0),
            projects = FakeAppProjectRepository(car), logLibrary = library, logs = logs, dispatcher = dispatcher,
        ) { binWriter, _ ->
            fun written() = binWriter.writtenBatches.last().second.map { it.first.tableName }
            fun write(map: String) {
                onNode(hasText("Write $map to Rev. 1") and hasClickAction()).performClick()
                waitForIdle()
            }
            // Ticked while the log is still being read
            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()

            read.complete(Unit)
            dispatcher.scheduler.advanceUntilIdle()
            waitForIdle()

            onNodeWithTag("map-switch-all").performClick()
            waitForIdle()
            write("KRKATE_PFI")
            assertEquals(listOf("KRKATEPFI Gasoline 0", "KRKATEPFI Ethanol 0"), written())

            onNodeWithTag("med17-injectors-view-direct").performClick()
            waitForIdle()
            write("KRKATE_GDI")
            assertEquals(listOf("KRKATE Gasoline 1", "KRKATE Ethanol 1"), written())
        }
    }

    @Test
    fun `engine and fuel numbers typed with a decimal comma are kept`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("comma.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATEPFI Ethanol 0", "Port KRKATEPFI Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val tables = listOf(gas0 to scalar(0.2384), eth0 to scalar(0.3720))
        withPage(binFile, tables, DualInjectionSettings(portInjectorFlowRateCcMin = 440.0)) { _, settings ->
            fun type(tag: String, text: String) = onNodeWithTag(tag).performScrollTo().performTextReplacement(text)
            type("med17-air-density", "1,25")
            type("med17-displacement", "2,75")
            type("med17-e0-density", "0,745")
            type("med17-e0-afr", "14,1")
            type("med17-e100-density", "0,785")
            type("med17-e100-afr", "9,2")
            waitForIdle()

            assertEquals(
                PrimaryFuelingSettings(
                    airDensity = 1.25,
                    displacement = 2.75,
                    numCylinders = 5,
                    e0Density = 0.745,
                    e0Afr = 14.1,
                    e100Density = 0.785,
                    e100Afr = 9.2,
                ),
                settings.primaryFuelingSettings.value,
            )
        }
    }

    @Test
    fun `the native fuel and the dead time at 14 V typed with a decimal comma are kept`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("comma_native.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val native = fakeTableDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI", "ms/%", 1, 1, zAddress = 0x100)
        val tvub = fakeTableDef("TVUB_PFI", "TVUB_PFI", "ms", rows = 1, cols = 4, zAddress = 0x140)
        val deadTimes = Map3d(arrayOf(10.0, 12.0, 14.0, 16.0), emptyArray(), arrayOf(arrayOf(1.4, 1.1, 0.9, 0.7)))
        val tables = listOf(native to scalar(0.2384), tvub to deadTimes)
        withPage(binFile, tables, DualInjectionSettings(portInjectorFlowRateCcMin = 980.0)) { _, settings ->
            onNodeWithTag("med17-fuel-density").performScrollTo().performTextReplacement("0,742")
            onNodeWithTag("med17-fuel-afr").performScrollTo().performTextReplacement("14,3")
            onNodeWithTag("med17-injectors-view-dead-time").performClick()
            waitForIdle()
            onNodeWithTag("med17-tvub-14v").performScrollTo().performTextReplacement("0,85")
            waitForIdle()

            assertEquals(0.742, settings.primaryFuelingSettings.value.gasolineGramsPerCubicCentimeter)
            assertEquals(14.3, settings.primaryFuelingSettings.value.stoichiometricAfr)
            assertEquals(0.85, settings.dualInjectionSettings.value.portInjectorDeadTimeMs)
        }
    }

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    /** Med17 Injectors over [tables], with an open Rev. 1 draft. */
    private fun ComposeUiTest.withPage(
        binFile: File,
        tables: List<Pair<TableDefinition, Map3d>>,
        dual: DualInjectionSettings,
        calibration: (FakeCalibrationRepository) -> Unit = {},
        projects: FakeAppProjectRepository = FakeAppProjectRepository(),
        logLibrary: CarLogLibraryRepository = FakeCarLogLibraryRepository(),
        logs: FakeLogSessionRepository = FakeLogSessionRepository(),
        dispatcher: TestDispatcher = StandardTestDispatcher(),
        block: ComposeUiTest.(FakeBinWriteGateway, FakeCarSettingsRepository) -> Unit,
    ) {
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = binFile,
                mapSource = binFile,
            ),
        )
        calibration(cal)
        val draft = Draft(carId = "c-page", number = 1, parent = 0, binFile = binFile, createdAt = Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val settings = FakeCarSettingsRepository(
            initialPrimaryFueling = PrimaryFuelingSettings(displacement = 2.48, numCylinders = 5),
            initialDualInjection = dual,
        )
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(dispatcher),
                    calibration = cal,
                    binWriter = binWriter,
                    settings = settings,
                    projects = projects,
                    logLibrary = logLibrary,
                    logsFactory = { logs },
                ),
            ),
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "page")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        Med17InjectorsScreen(viewModel = vm)
                    }
                }
            }
            waitForIdle()
            block(binWriter, settings)
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
