package ui.screens.dualinjection

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.DualInjectionConfig
import data.profile.PrimaryFuelingConfig
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarContext
import data.project.CarDefinitions
import data.project.CarHardware
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.WriteTarget
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import di.FakeAppProjectRepository
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarLogLibraryRepository
import di.FakeCarSettingsRepository
import di.FakeLogSessionRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import di.fakeTableDef
import domain.math.map.Map3d
import domain.model.med17.switches.Med17FuelBankTrimFactor
import domain.model.med17.switches.Med17FuelTrimFactors
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.CarLogLibraryRepository
import domain.port.CarSettingsRepository
import domain.port.DualInjectionSettings
import domain.port.PrimaryFuelingSettings
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Pure synthetic tests for MED17 Injectors: Direct-first view order, capability gating (DI-only vs PFI+GDI),
 * 20-slot DS1 writes (never native), 1-slot stock writes, unset engine fields, DNWA trim factor, and #288 live-BIN guard.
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
            initialPrimaryFueling = PrimaryFuelingSettings(displacement = 2.48, numCylinders = 5, gasolineGramsPerCubicCentimeter = 0.7135),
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
            onAllNodesWithTag("med17-injector-preset").assertCountEquals(0)
            onAllNodesWithTag("med17-fuel-preset").assertCountEquals(0)
            onAllNodesWithTag("med17-engine-preset").assertCountEquals(0)
            onAllNodesWithTag("med17-injector-adjustments").assertCountEquals(0)
            onNodeWithText("KRKATE").assertExists()

            onNode(hasText("Write KRKATE to Rev. 1") and hasClickAction()).performClick()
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
    fun `an assigned injector table stays selected with no current constant`(@TempDir dir: File) =
        runDesktopComposeUiTest(width = 1100, height = 800) {
            val bin = dir.resolve("injector-table.bin").apply { writeBytes(ByteArray(0x200)) }
            val portDef = fakeTableDef("Assigned port table", unit = "ms/%", rows = 2, cols = 2, zAddress = 0x100)
            val directDef = fakeTableDef("Assigned direct table", unit = "ms/%", rows = 2, cols = 2, zAddress = 0x120)
            val table = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), Array(2) { Array(2) { 0.020 } })
            withPage(
                bin, listOf(portDef to table, directDef to table),
                DualInjectionSettings(portInjectorFlowRateCcMin = 440.0, directInjectorFlowRateCcMin = 1077.0),
                calibration = { cal ->
                    cal.assignSlot(CalibrationMapSlot.KRKTE_PFI, portDef to table)
                    cal.assignSlot(CalibrationMapSlot.KRKTE_GDI, directDef to table)
                },
            ) { _, _ ->
                val vm = checkNotNull(activeVm)
                assertEquals(directDef, vm.uiState.value.direct.gdiMap?.first)
                assertEquals(null, vm.uiState.value.direct.beforeE0)
                onNodeWithText("—").assertExists()
                onNodeWithTag("med17-injectors-view-port").performClick()
                assertEquals(portDef, vm.uiState.value.port.pfiMap?.first)
                assertEquals(null, vm.uiState.value.port.beforeE0)
                onNodeWithText("—").assertExists()
            }
        }

    @Test
    fun `Port Injector writes all DS1 switch slots without native and refuses stale BIN`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("ds1.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val nativeDef = fakeTableDef("Conv rel fuel mass rk to effective inj time te or intake man inj PFI", "KRKATEPFI", "ms/%", 1, 1, zAddress = 0x100)
        val gas0 = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATEPFI Ethanol 0", "Port KRKATEPFI Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val gas2 = fakeTableDef("KRKATEPFI Gasoline 2", "Port KRKATEPFI Gasoline 2", "ms/%", 1, 1, zAddress = 0x130)
        val eth2 = fakeTableDef("KRKATEPFI Ethanol 2", "Port KRKATEPFI Ethanol 2", "ms/%", 1, 1, zAddress = 0x140)
        val tables = listOf(
            nativeDef to scalar(0.2384),
            gas0 to scalar(0.2384),
            eth0 to scalar(0.3720),
            gas2 to scalar(0.2384),
            eth2 to scalar(0.3720),
        )
        lateinit var cal: FakeCalibrationRepository
        withPage(
            binFile = binFile,
            tables = tables,
            dual = DualInjectionSettings(portInjectorFlowRateCcMin = 145.0, referencePortDifferentialPressureBar = 3.0),
            calibration = { cal = it },
        ) { binWriter, _ ->
            // Direct Injector is first; switch to Port Injector
            onNodeWithTag("med17-injectors-view-port").performClick()
            waitForIdle()
            onAllNodesWithTag("map-switch-picker").assertCountEquals(0)

            onNodeWithTag("med17-injector-flow").performTextReplacement("440")
            waitForIdle()
            onNode(hasText("Write KRKATE_PFI × 4 to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()

            assertEquals(1, binWriter.writtenBatches.size)
            val written = binWriter.writtenBatches.last().second
            assertEquals(
                listOf("KRKATEPFI Gasoline 0", "KRKATEPFI Gasoline 2", "KRKATEPFI Ethanol 0", "KRKATEPFI Ethanol 2"),
                written.map { it.first.tableName },
            )
            // 440 cc/min @ 3 bar, E0 0.7135 / 14.7 -> 0.083373 ms/%, E100 0.789 / 9.0 -> 0.123145 ms/%
            assertEquals(0.083373, written[0].second.zAxis[0][0], 1e-5)
            assertEquals(0.123145, written[2].second.zAxis[0][0], 1e-5)

            // #288: Switch BIN underneath -> write must refuse without touching BinWriteGateway
            val otherBin = tempDir.resolve("other.bin").toFile().apply { writeBytes(ByteArray(512)) }
            cal.updateState { it.copy(binFile = otherBin, mapSource = otherBin) }
            val refused = writePortInjectorRefused()
            assertIs<BinWriteOutcome.Error>(refused)
            assertTrue(refused.message.contains("BIN changed", ignoreCase = true))
            assertEquals(1, binWriter.writtenBatches.size)
        }
    }

    @Test
    fun `Direct Injector opens first, and Port view stays while maps are read again`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("reread.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATEPFI Gasoline 0", "Port KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATEPFI Ethanol 0", "Port KRKATEPFI Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val gdi0 = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x130)
        val tables = listOf(gas0 to scalar(0.2384), eth0 to scalar(0.3720), gdi0 to scalar(0.0322))
        lateinit var calibration: FakeCalibrationRepository
        withPage(binFile, tables, DualInjectionSettings(portInjectorFlowRateCcMin = 440.0), { calibration = it }) { _, _ ->
            // Direct Injector is first by default
            onNodeWithTag("med17-direct-write-band").assertExists()
            onNodeWithTag("med17-injectors-view-port").performClick()
            waitForIdle()
            onNodeWithTag("med17-port-write-band").assertExists()

            // Between a new BIN and its maps the app holds no tables.
            calibration.updateState { it.copy(tables = emptyList()) }
            waitForIdle()
            calibration.updateState { it.copy(tables = tables) }
            waitForIdle()

            onNodeWithTag("med17-port-write-band").assertExists()
            onAllNodesWithTag("med17-direct-write-band").assertCountEquals(0)
        }
    }

    @Test
    fun `unset non-EA855 engine leaves displacement and cylinders blank and disables write until both are typed`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("unset.bin").toFile().apply { writeBytes(ByteArray(256)) }
        val gdi = fakeTableDef("KRKATE", "Direct injector constant", "ms/%", 1, 1, zAddress = 0x100)
        withPage(
            binFile = binFile,
            tables = listOf(gdi to scalar(0.0322)),
            dual = DualInjectionSettings(directInjectorFlowRateCcMin = 1077.0),
            hardware = CarHardware(displacementUnset = true, cylindersUnset = true),
        ) { _, _ ->
            assertEquals("—", onNodeWithTag("med17-cylinder-displacement").fetchSemanticsNode().config[SemanticsProperties.Text].first().text)
            onNode(hasText("Write KRKATE to Rev. 1") and hasClickAction()).assertIsNotEnabled()

            // Typing displacement alone must not fill cylinders
            onNodeWithTag("med17-displacement").performTextReplacement("4.0")
            waitForIdle()
            assertEquals("", onNodeWithTag("med17-cylinders").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            onNode(hasText("Write KRKATE to Rev. 1") and hasClickAction()).assertIsNotEnabled()

            // Typing cylinders completes the engine and enables the write
            onNodeWithTag("med17-cylinders").performTextReplacement("8")
            waitForIdle()
            assertEquals("0.500", onNodeWithTag("med17-cylinder-displacement").fetchSemanticsNode().config[SemanticsProperties.Text].first().text)
        }
    }

    @Test
    fun `active DNWA fuel trim factor displays on Fuel plate and scales written ethanol constants`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("dnwa_trim.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATE Ethanol 0", "KRKATE Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val tables = listOf(gas0 to scalar(0.0260), eth0 to scalar(0.0390))
        withPage(
            binFile = binFile,
            tables = tables,
            dual = DualInjectionSettings(directInjectorFlowRateCcMin = 1333.0),
            hardware = CarHardware(
                dnwaFuelTrimFactors = Med17FuelTrimFactors(
                    e100 = Med17FuelBankTrimFactor(factor = 1.031),
                ),
            ),
        ) { binWriter, _ ->
            onNodeWithTag("med17-trim-factor-e100").assertExists()
            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            val written = binWriter.writtenBatches.single().second
            // Base DNWA E100 = 0.040648 ms/%, multiplied by 1.031 = 0.041908 ms/%
            assertEquals(0.027520, written[0].second.zAxis[0][0], 1e-5)
            assertEquals(0.040648 * 1.031, written[1].second.zAxis[0][0], 1e-5)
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
            onAllNodes(hasText("KRKATE is not in this definition")).assertCountEquals(2)
        }
    }

    @Test
    fun `engine and fuel numbers typed with a decimal comma are kept`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val binFile = tempDir.resolve("comma.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATE Ethanol 0", "KRKATE Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val tables = listOf(gas0 to scalar(0.0322), eth0 to scalar(0.0480))
        withPage(binFile, tables, DualInjectionSettings(directInjectorFlowRateCcMin = 1077.0)) { _, settings ->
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
                    gasolineGramsPerCubicCentimeter = 0.7135,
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
            onNodeWithTag("med17-injectors-view-port").performClick()
            waitForIdle()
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

    @Test
    fun `layouts at 1100, 1440 and 2000 px in dark and light themes render without errors`(
        @TempDir tempDir: Path,
    ) {
        val binFile = tempDir.resolve("layout.bin").toFile().apply { writeBytes(ByteArray(512)) }
        val gas0 = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATE Ethanol 0", "KRKATE Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val pfi0 = fakeTableDef("KRKATEPFI Gasoline 0", "KRKATEPFI Gasoline 0", "ms/%", 1, 1, zAddress = 0x130)
        val tables = listOf(gas0 to scalar(0.0322), eth0 to scalar(0.0480), pfi0 to scalar(0.2384))
        for (width in listOf(1100, 1440, 2000)) {
            for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = width, height = 800) {
                    withPage(binFile, tables, DualInjectionSettings(), darkTheme = dark) { _, _ ->
                        onNodeWithTag("med17-injectors-view-direct").assertExists()
                        onNodeWithTag("med17-injectors-view-port").assertExists()
                        onNodeWithTag("med17-injectors-view-dead-time").assertExists()
                        onNodeWithTag("med17-direct-write-band").assertExists()
                    }
                }
            }
        }
    }

    @Test
    fun `picking a bundled profile on a NO_PROFILE non-EA855 car fills 2_48 L and 5 cylinders and enables write`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val storeDir = tempDir.resolve("store").toFile()
        val binFile = tempDir.resolve("40t_no_profile.bin").toFile().apply { writeBytes(ByteArray(4096)) }
        val store = ProjectStore(storeDir)
        val controller = AppProjectController(store)
        val settingsRepo = StoreCarSettingsRepository(controller)
        val gas0 = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATE Ethanol 0", "KRKATE Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val tables = listOf(gas0 to scalar(0.0322), eth0 to scalar(0.0480))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = binFile,
                mapSource = binFile,
            ),
        )
        val draft = Draft(carId = "c-noprofile", number = 1, parent = 0, binFile = binFile, createdAt = Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher()),
                    calibration = cal,
                    binWriter = binWriter,
                ),
                module {
                    single<CarSettingsRepository> { settingsRepo }
                },
            ),
        )
        try {
            val customer = store.addCustomer("Tuner")
            val car = store.createCar(
                customerId = customer.id,
                name = "4.0T No Profile",
                family = EcuPlatform.MED17,
                stockBin = binFile,
                definitions = CarDefinitions(),
                profileName = Car.NO_PROFILE,
                partNumber = null,
            )
            controller.openCar(car.id)
            assertTrue(store.cars.value.first { it.id == car.id }.setup.hardware.displacementUnset)
            assertTrue(store.cars.value.first { it.id == car.id }.setup.hardware.cylindersUnset)

            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "noprofile-page")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        Med17InjectorsScreen(viewModel = vm)
                    }
                }
            }
            waitForIdle()

            // Before picking a profile: both fields blank and write button disabled
            assertEquals("", onNodeWithTag("med17-displacement").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals("", onNodeWithTag("med17-cylinders").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).assertIsNotEnabled()

            // Pick bundled DAZA profile -> clears unset flags, shows 2.48 L and 5 cylinders, enables write
            val bundledDaza = controller.defaultProfiles.value
                .first { it.ecuPlatform == EcuPlatform.MED17.name && it.name.contains("DAZA") }
            controller.applyProfile(bundledDaza, tables.map { it.first })
            waitForIdle()

            val updatedCar = store.cars.value.first { it.id == car.id }
            assertFalse(updatedCar.setup.hardware.displacementUnset, "displacementUnset must clear after profile apply")
            assertFalse(updatedCar.setup.hardware.cylindersUnset, "cylindersUnset must clear after profile apply")
            assertEquals("2.48", onNodeWithTag("med17-displacement").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals("5", onNodeWithTag("med17-cylinders").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)

            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            assertEquals(1, binWriter.writtenBatches.size, "Write must succeed after bundled profile supplies engine dimensions")
            val written = binWriter.writtenBatches.single().second
            assertEquals(0.034061, written[0].second.zAxis[0][0], 1e-5)
            assertEquals(0.050310, written[1].second.zAxis[0][0], 1e-5)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
            settingsRepo.close()
            controller.close()
        }
    }

    @Test
    fun `a profile saved from an engine-not-set car leaves another such car not set and offers no write`(
        @TempDir tempDir: Path,
    ) = runDesktopComposeUiTest(width = 1100, height = 800) {
        val storeDir = tempDir.resolve("store").toFile()
        val binFile = tempDir.resolve("40t_no_profile.bin").toFile().apply { writeBytes(ByteArray(4096)) }
        val store = ProjectStore(storeDir)
        val controller = AppProjectController(store)
        val settingsRepo = StoreCarSettingsRepository(controller)
        val gas0 = fakeTableDef("KRKATE Gasoline 0", "KRKATE Gasoline 0", "ms/%", 1, 1, zAddress = 0x110)
        val eth0 = fakeTableDef("KRKATE Ethanol 0", "KRKATE Ethanol 0", "ms/%", 1, 1, zAddress = 0x120)
        val tables = listOf(gas0 to scalar(0.0322), eth0 to scalar(0.0480))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = tables.map { it.first },
                binFile = binFile,
                mapSource = binFile,
            ),
        )
        val draft = Draft(carId = "c-noprofile", number = 1, parent = 0, binFile = binFile, createdAt = Instant.EPOCH)
        val binWriter = FakeBinWriteGateway(WriteTarget.ToDraft(draft))
        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher()),
                    calibration = cal,
                    binWriter = binWriter,
                ),
                module {
                    single<CarSettingsRepository> { settingsRepo }
                },
            ),
        )
        try {
            val customer = store.addCustomer("Tuner")
            val car = store.createCar(
                customerId = customer.id,
                name = "4.0T No Profile",
                family = EcuPlatform.MED17,
                stockBin = binFile,
                definitions = CarDefinitions(),
                profileName = Car.NO_PROFILE,
                partNumber = null,
            )
            controller.openCar(car.id)
            assertTrue(store.cars.value.first { it.id == car.id }.setup.hardware.displacementUnset)
            assertTrue(store.cars.value.first { it.id == car.id }.setup.hardware.cylindersUnset)

            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "saved-profile-page")
            val vm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }
            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        Med17InjectorsScreen(viewModel = vm)
                    }
                }
            }
            waitForIdle()

            // Before picking a profile: both fields blank and write button disabled
            assertEquals("", onNodeWithTag("med17-displacement").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals("", onNodeWithTag("med17-cylinders").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).assertIsNotEnabled()

            // Saved from a car whose engine was never typed, so it carries no engine of its own
            val source = store.createCar(
                customerId = customer.id,
                name = "4.0T Engine Not Set",
                family = EcuPlatform.MED17,
                stockBin = binFile,
                definitions = CarDefinitions(),
                profileName = Car.NO_PROFILE,
                partNumber = null,
            )
            // 1077 cc/min and 0.7135 g/cc are the fuel side of the hand values below; the engine stays untouched
            controller.updateCarSetup(source.id) {
                it.copy(
                    settings = ConfigurationProfile(
                        name = "Saved without engine",
                        ecuPlatform = EcuPlatform.MED17.name,
                        primaryFueling = PrimaryFuelingConfig(e0Density = 0.7135, gasolineGramsPerCcm = 0.7135),
                        dualInjection = DualInjectionConfig(directInjectorFlowRateCcMin = 1077.0),
                    ),
                )
            }
            val saved = controller.exportCarProfile(source.id, "Saved without engine", emptyList())
            controller.applyProfile(saved, tables.map { it.first })
            waitForIdle()

            val updatedCar = store.cars.value.first { it.id == car.id }
            assertEquals("Saved without engine", updatedCar.profileName)
            assertTrue(updatedCar.setup.hardware.displacementUnset, "displacement must stay not set")
            assertTrue(updatedCar.setup.hardware.cylindersUnset, "cylinders must stay not set")
            assertEquals("", onNodeWithTag("med17-displacement").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            assertEquals("", onNodeWithTag("med17-cylinders").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            assertEquals(0, binWriter.writtenBatches.size)

            fun text(tag: String) = onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            fun hardware() = store.cars.value.first { it.id == car.id }.setup.hardware
            fun engine() = store.cars.value.first { it.id == car.id }.setup.settings!!.primaryFueling

            // Only the displacement typed: it stays, the count stays blank
            onNodeWithTag("med17-displacement").performTextReplacement("2.48")
            waitForIdle()
            controller.applyProfile(saved, tables.map { it.first })
            waitForIdle()
            assertEquals("2.48", text("med17-displacement"))
            assertEquals("", text("med17-cylinders"))
            assertEquals(2.48, engine().displacement)
            assertFalse(hardware().displacementUnset)
            assertTrue(hardware().cylindersUnset)
            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).assertIsNotEnabled()

            // 1.2929 x 0.496 / (100 x 1.6667e-5 x AFR x 1077 x density), at 14.7 / 0.7135 and 9.0 / 0.789
            onNodeWithTag("med17-cylinders").performTextReplacement("5")
            waitForIdle()
            onNode(hasText("Write KRKATE × 2 to Rev. 1") and hasClickAction()).performClick()
            waitForIdle()
            val written = binWriter.writtenBatches.single().second
            assertEquals(0.034061, written[0].second.zAxis[0][0], 1e-5)
            assertEquals(0.050310, written[1].second.zAxis[0][0], 1e-5)

            // Both typed: both stay
            controller.applyProfile(saved, tables.map { it.first })
            waitForIdle()
            assertEquals("2.48", text("med17-displacement"))
            assertEquals("5", text("med17-cylinders"))
            assertEquals(2.48, engine().displacement)
            assertEquals(5, engine().numCylinders)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
            settingsRepo.close()
            controller.close()
        }
    }

    private fun scalar(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    private var activeVm: DualInjectionViewModel? = null
    private fun writePortInjectorRefused(): BinWriteOutcome = activeVm!!.writePortInjector()

    /** Med17 Injectors over [tables], with an open Rev. 1 draft. */
    private fun ComposeUiTest.withPage(
        binFile: File,
        tables: List<Pair<TableDefinition, Map3d>>,
        dual: DualInjectionSettings,
        calibration: (FakeCalibrationRepository) -> Unit = {},
        hardware: CarHardware = CarHardware(),
        darkTheme: Boolean = true,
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
            initialPrimaryFueling = PrimaryFuelingSettings(
                displacement = 2.48,
                numCylinders = 5,
                gasolineGramsPerCubicCentimeter = 0.7135,
                e0Density = 0.7135,
            ),
            initialDualInjection = dual,
        ).also { repo ->
            if (hardware != CarHardware()) repo.updateHardware { hardware }
        }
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
            activeVm = vm
            setContent {
                MxTTheme(darkTheme = darkTheme) {
                    CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        Med17InjectorsScreen(viewModel = vm)
                    }
                }
            }
            waitForIdle()
            block(binWriter, settings)
            activeVm = null
            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
