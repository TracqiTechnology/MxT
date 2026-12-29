package ui.screens.me7maps

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import di.FakeBinWriteGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.LocalMxTKoin
import di.MxTKoin
import di.TestDispatcherProvider
import di.fakeMxTModule
import domain.math.map.Map3d
import domain.port.CalibrationState
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MapSensorAndLimitMapsScreenTest {

    private fun load551MStock(
        tmp: File,
        binName: String = "8D0907551M-0002.bin"
    ): Pair<FakeCalibrationRepository, File> {
        val binSrc = File("example/me7/bin/$binName")
        val xdfSrc = File("example/me7/xdf/8D0907551M-20190711.xdf")
        assertTrue(binSrc.isFile && xdfSrc.isFile, "Missing 551M fixture files")
        val binCopy = binSrc.copyTo(File(tmp, "R1.bin"), overwrite = true)
        val defs = xdfSrc.inputStream().use { XdfParser.parseToList(it) }.second
        val tables = binCopy.inputStream().use { BinParser.parseToList(it, defs) }
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = tables,
                tableDefinitions = defs,
                binFile = binCopy,
                mapSource = binCopy,
            )
        )
        return cal to binCopy
    }

    @Test
    fun `MAP Sensor initializes on Stock with zero diff, computes 3_0 bar, and writes atomically`(
        @TempDir tmp: File
    ) {
        val (cal, binCopy) = load551MStock(tmp)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binCopy, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(initialHack5120 = false)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), cal, writer, settings))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "map-sensor-ui")
        val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }

        try {
            runDesktopComposeUiTest(width = 1100, height = 760) {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) {
                            Me7ProtectionScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()

                // Stock 551M BIN: 541.00 hPa/V, -16.41 hPa -> matches Stock pill, Write disabled (unchanged)
                onNodeWithTag("map-preset-0").assertIsDisplayed()
                onNodeWithTag("map-preset-1").assertIsDisplayed()
                onNodeWithTag("map-preset-2").assertIsDisplayed()
                onNodeWithTag("map-preset-3").assertIsDisplayed()
                onNodeWithText("DSLGRAD · In Rev. 1").assertExists()
                onNodeWithText("DSLOFS · In Rev. 1").assertExists()
                onNodeWithText("Write DSLGRAD + DSLOFS to R1").assertDoesNotExist()
                onNode(hasText("Write DSLGRAD + DSLOFS to Rev. 1") and hasClickAction()).assertDoesNotExist()

                // Pick 3.0 bar -> (3000 - 200) / (4.65 - 0.40) = 658.82 hPa/V, 200 - 658.8235 * 0.40 = -63.53 hPa
                onNodeWithTag("map-preset-2").performClick()
                waitForIdle()
                onNodeWithText("658.82").assertExists()
                onNodeWithText("-63.53").assertExists()
                onNode(hasText("Write DSLGRAD + DSLOFS to Rev. 1") and hasClickAction()).assertIsEnabled()

                // Confirm atomic write of DSLGRAD + DSLOFS
                onNode(hasText("Write DSLGRAD + DSLOFS to Rev. 1") and hasClickAction()).performClick()
                waitForIdle()
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()

                assertEquals(1, writer.writtenBatches.size)
                assertEquals(listOf("DSLGRAD", "DSLOFS"), writer.writtenBatches.single().second.map { it.first.tableName })

                // Invalid V2 <= V1 disables write with concrete validation reason
                onNodeWithTag("map-wizard-v2").performTextReplacement("0.20")
                waitForIdle()
                onNodeWithTag("write-target-reason").assertExists()
                onNode(hasText("Write DSLGRAD + DSLOFS to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
        } finally {
            vm.close()
            scope.close()
            koinApp.close()
        }
    }

    /** The sensor already in the file: what MAP Sensor shows before anything is picked, with nothing to write. */
    private fun withSensorPage(
        tmp: File,
        transform: (CalibrationState) -> CalibrationState,
        binName: String = "8D0907551M-0002.bin",
        test: androidx.compose.ui.test.ComposeUiTest.(Me7ProtectionViewModel) -> Unit
    ) {
        val (cal, binCopy) = load551MStock(tmp, binName)
        cal.updateState(transform)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binCopy, createdAt = Instant.EPOCH))
        )
        val platform = domain.model.platform.CalibrationPlatformService.binary(EcuPlatform.ME7, binCopy, cal.state.value.tableDefinitions)
        val settings = FakeCarSettingsRepository(initialHack5120 = platform == domain.model.platform.CalibrationPlatform.ME7_5120)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), cal, writer, settings))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "map-sensor-ui")
        val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }
        try {
            runDesktopComposeUiTest(width = 1100, height = 760) {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) { Me7ProtectionScreen(viewModel = vm) }
                    }
                }
                waitForIdle()
                test(vm)
            }
        } finally {
            vm.close()
            scope.close()
            koinApp.close()
        }
    }

    private val write = hasText("Write DSLGRAD + DSLOFS to Rev. 1") and hasClickAction()

    /** 1200 hPa/V with the stock -16.41 hPa: 463.59 hPa at 0.40 V and 5563.59 hPa at 4.65 V, no preset. */
    @Test
    fun `a sensor of no preset is shown from the file, not as Stock`(@TempDir tmp: File) = withSensorPage(
        tmp,
        transform = { state ->
            state.copy(tables = state.tables.map { (def, map) ->
                if (def.tableName != "DSLGRAD") def to map
                else def to Map3d(map.xAxis, map.yAxis, arrayOf(arrayOf(1200.0)))
            })
        }
    ) { vm ->
        assertEquals(null, vm.uiState.value.selectedPill)
        onNodeWithText("463.59").assertExists()
        onNodeWithText("5563.59").assertExists()
        onNode(write).assertDoesNotExist()
    }

    @Test
    fun `a detected 5120 file halves the new sensor values and offers no write until edited`(@TempDir tmp: File) =
        withSensorPage(tmp, transform = { it }, binName = "8D0907551M-0002 (stock MAP 5120).bin") { vm ->
            assertTrue(vm.uiState.value.hack5120)
            onNode(write).assertDoesNotExist()
            onNodeWithTag("map-wizard-5120").assertDoesNotExist()
            onNodeWithTag("map-preset-2").performClick()
            waitForIdle()
            onNodeWithText("329.41").assertExists()
            onNodeWithText("-31.76").assertExists()
        }

    /** The V1/P1 and V2/P2 dots are read from the fields: a comma is the same number, so the same chart. */
    @Test
    fun `a decimal comma keeps the chart's end markers`(@TempDir tmp: File) = withSensorPage(tmp, transform = { it }) {
        fun chartAfter(v1: String, v2: String): IntArray {
            onNodeWithTag("map-wizard-v1").performTextReplacement(v1)
            onNodeWithTag("map-wizard-v2").performTextReplacement(v2)
            waitForIdle()
            val image = onNodeWithTag("map-sensor-chart").captureToImage()
            return IntArray(image.width * image.height).also { image.readPixels(it) }
        }

        val dotted = chartAfter("0.50", "4.50")
        val commas = chartAfter("0,50", "4,50")

        assertEquals(0, dotted.indices.count { dotted[it] != commas[it] }, "pixels that differ between 0.50 and 0,50")
    }

    @Test
    fun `Limit Maps offers Write only while the table differs from the file's`(@TempDir tmp: File) {
        val (cal, binCopy) = load551MStock(tmp)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binCopy, createdAt = Instant.EPOCH))
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "limit-maps-unchanged")
        val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }
        val write = hasText("Write", substring = true) and hasClickAction() and
            hasAnyAncestor(hasTestTag("me7-prot-write-band"))

        try {
            runDesktopComposeUiTest(width = 1100, height = 760) {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = true) { LimitMapsScreen(viewModel = vm) }
                    }
                }
                waitForIdle()
                onNode(write).assertIsNotEnabled()

                onNodeWithTag("me7-prot-scale-apply").performClick()
                waitForIdle()
                onNode(write).assertIsEnabled()

                onNodeWithTag("me7-prot-reset").performClick()
                waitForIdle()
                onNode(write).assertIsNotEnabled()
            }
        } finally {
            vm.close()
            scope.close()
            koinApp.close()
        }
    }

    @Test
    fun `Limit Maps offers its raw limit maps and none that another page writes`(
        @TempDir tmp: File
    ) {
        val (cal, binCopy) = load551MStock(tmp)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binCopy, createdAt = Instant.EPOCH))
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), cal, writer))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "limit-maps-ui")
        val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }

        try {
            runDesktopComposeUiTest(width = 1100, height = 760) {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = false) {
                            LimitMapsScreen(viewModel = vm)
                        }
                    }
                }
                waitForIdle()

                // 6 Boost & Protection specs present
                for (key in listOf("kfdluls", "ldrq0dy", "ldrq1dy", "ldrq1st", "ldrq0s", "kfldrq2")) {
                    onNodeWithTag("me7-spec-$key").assertExists()
                }
                // Excluded specs must not exist in Limit Maps
                for (excluded in listOf("ldrxn", "ldrxnzk", "kfldhbn", "kftarx", "kfmizufil", "dslgrad", "dslofs")) {
                    onNodeWithTag("me7-spec-$excluded").assertDoesNotExist()
                }

                // Switch to WOT Fueling: KFLBTS & TABGBTS remain; LAMFA moved to Fueling -> Lambda Target
                onNodeWithTag("me7-maps-tab-fueling").performClick()
                waitForIdle()
                onNodeWithTag("me7-spec-lamfa").assertDoesNotExist()
                for (key in listOf("kflbts", "tabgbts")) {
                    onNodeWithTag("me7-spec-$key").assertExists()
                }
            }
        } finally {
            vm.close()
            scope.close()
            koinApp.close()
        }
    }
}
