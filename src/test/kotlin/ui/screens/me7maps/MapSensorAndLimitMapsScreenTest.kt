package ui.screens.me7maps

import javax.imageio.ImageIO
import ui.components.tq.ScreenGround
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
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
import data.writer.BinWriter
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
    fun `MAP Sensor opens on the file with nothing to write, takes a range, and writes atomically`(
        @TempDir tmp: File
    ) {
        val (cal, binCopy) = load551MStock(tmp)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binCopy, createdAt = Instant.EPOCH))
        )
        writer.encodableRangeResolver = { BinWriter.encodableRange(it) }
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

                // Stock 551M BIN: 541.00 hPa/V, -16.41 hPa. The button is there, and with nothing changed writes nothing.
                onNodeWithTag("map-wizard-range").assertIsDisplayed()
                onNodeWithTag("map-wizard-reset").assertDoesNotExist()
                onNodeWithText("DSLGRAD · In Rev. 1").assertExists()
                onNodeWithText("DSLOFS · In Rev. 1").assertExists()
                onNode(write).assertIsEnabled().performClick()
                waitForIdle()
                onNodeWithTag("write-confirm-yes").assertDoesNotExist()
                onNodeWithText("Nothing changed").assertExists()
                assertEquals(0, writer.writtenBatches.size)

                // 3000 mbar: (3000 - 200) / (4.65 - 0.40) = 658.82 hPa/V, 200 - 658.8235 * 0.40 = -63.53 hPa
                onNodeWithTag("map-wizard-range").performTextReplacement("3000")
                waitForIdle()
                onNodeWithTag("map-wizard-dslgrad").assertTextEquals("658.82")
                onNodeWithTag("map-wizard-dslofs").assertTextEquals("-63.53")
                onNode(write).assertIsEnabled()

                // Confirm atomic write of DSLGRAD + DSLOFS
                onNode(write).performClick()
                waitForIdle()
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()

                assertEquals(1, writer.writtenBatches.size)
                assertEquals(listOf("DSLGRAD", "DSLOFS"), writer.writtenBatches.single().second.map { it.first.tableName })

                // Invalid V2 <= V1 disables write with concrete validation reason
                onNodeWithTag("map-wizard-v2").performTextReplacement("0.20")
                waitForIdle()
                onNodeWithTag("write-target-reason").assertExists()
                onNode(hasText("Write", substring = true) and hasClickAction()).assertIsNotEnabled()

                // Reset shows only while a constant is typed.
                onNodeWithTag("map-wizard-v2").performTextReplacement("4.65")
                onNodeWithTag("map-wizard-dslgrad").performTextReplacement("700")
                waitForIdle()
                onNodeWithTag("map-wizard-reset").performClick()
                waitForIdle()
                onNodeWithTag("map-wizard-dslgrad").assertTextEquals("658.82")
                onNodeWithTag("map-wizard-reset").assertDoesNotExist()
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
        width: Int = 1100,
        height: Int = 760,
        dark: Boolean = true,
        test: androidx.compose.ui.test.ComposeUiTest.(Me7ProtectionViewModel) -> Unit
    ) {
        val (cal, binCopy) = load551MStock(tmp, binName)
        cal.updateState(transform)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binCopy, createdAt = Instant.EPOCH))
        )
        writer.encodableRangeResolver = { BinWriter.encodableRange(it) }
        writer.storedValueResolver = BinWriter::storedValue
        val platform = domain.model.platform.CalibrationPlatformService.binary(EcuPlatform.ME7, binCopy, cal.state.value.tableDefinitions)
        val settings = FakeCarSettingsRepository(initialHack5120 = platform == domain.model.platform.CalibrationPlatform.ME7_5120)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher()), cal, writer, settings))
        )
        val ctx = CarContext.forPlatform(EcuPlatform.ME7)
        val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "map-sensor-ui")
        val vm = scope.get<Me7ProtectionViewModel> { parametersOf(ctx) }
        try {
            runDesktopComposeUiTest(width = width, height = height) {
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                        MxTTheme(darkTheme = dark) { ScreenGround { Me7ProtectionScreen(viewModel = vm) } }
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

    @Test
    fun `MAP Sensor fits 1100, 1440 and 2000 in light, and Tab goes down the levels`(@TempDir tmp: File) {
        for ((width, height) in listOf(1100 to 800, 1440 to 940, 2000 to 1100)) {
            withSensorPage(File(tmp, "$width").apply { mkdirs() }, { it }, width = width, height = height, dark = false) { _ ->
                onNodeWithTag("map-wizard-range").performTextReplacement("3000")
                waitForIdle()
                onNodeWithTag("map-sensor-points").assertIsDisplayed()
                onNodeWithTag("map-sensor-constants").assertIsDisplayed()
                onNode(write).assertIsDisplayed().assertIsEnabled()
                val folder = File("build/reports/map-sensor").apply { mkdirs() }
                ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(folder, "${width}x$height-light.png"))

                onNodeWithTag("map-wizard-range").requestFocus()
                for (next in listOf("v1", "p1", "v2", "p2", "dslgrad", "dslofs")) {
                    onRoot().performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onNodeWithTag("map-wizard-$next").assertIsFocused()
                }
            }
        }
    }

    @Test
    fun `with only DSLGRAD defined the band shows the value the write takes`(@TempDir tmp: File) = withSensorPage(
        tmp,
        transform = { state -> state.copy(tables = state.tables.filterNot { it.first.tableName == "DSLOFS" }) },
    ) { _ ->
        onNodeWithTag("map-wizard-dslgrad").performTextReplacement("700")
        waitForIdle()
        onNodeWithText("700.00").assertExists()
        onNode(hasText("Write DSLGRAD to Rev. 1") and hasClickAction()).assertIsEnabled()
    }

    @Test
    fun `the band shows what the file will hold, not what is typed`(@TempDir tmp: File) =
        withSensorPage(tmp, transform = { it }) { _ ->
            // A third of a count past 700 = 44800 / 64: the file holds 700.
            onNodeWithTag("map-wizard-dslgrad").performTextReplacement("700.0052")
            waitForIdle()
            val inBand = hasAnyAncestor(hasTestTag("map-sensor-write-band"))
            onNode(hasText("700.00") and inBand).assertExists()
            onNode(hasText("700.01") and inBand).assertDoesNotExist()
        }

    @Test
    fun `with no BIN the button is there, greyed, with its reason`(@TempDir tmp: File) = withSensorPage(
        tmp,
        transform = { CalibrationState() },
    ) { _ ->
        onNode(hasText("Write", substring = true) and hasClickAction()).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("write-target-reason").assertTextEquals("No BIN loaded")
    }

    @Test
    fun `with neither constant defined the button is there, greyed, with its reason`(@TempDir tmp: File) = withSensorPage(
        tmp,
        transform = { state ->
            state.copy(tables = state.tables.filterNot { it.first.tableName in setOf("DSLGRAD", "DSLOFS") })
        },
    ) { _ ->
        onNode(hasText("Write", substring = true) and hasClickAction()).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag("write-target-reason").assertTextEquals("DSLGRAD and DSLOFS are not in this definition")
    }

    /** 1200 hPa/V with the stock -16.41 hPa: 463.59 hPa at 0.40 V and 5563.59 hPa at 4.65 V, no known sensor. */
    @Test
    fun `a sensor MxT does not know is shown from the file, with no range`(@TempDir tmp: File) = withSensorPage(
        tmp,
        transform = { state ->
            state.copy(tables = state.tables.map { (def, map) ->
                if (def.tableName != "DSLGRAD") def to map
                else def to Map3d(map.xAxis, map.yAxis, arrayOf(arrayOf(1200.0)))
            })
        }
    ) { vm ->
        assertEquals("", vm.uiState.value.rangeText)
        assertEquals("1200.00", vm.uiState.value.dslgradText)
        assertEquals(463.59, vm.uiState.value.p1Text.toDouble(), 0.01)
        assertEquals(5563.59, vm.uiState.value.p2Text.toDouble(), 0.01)
        assertTrue(vm.uiState.value.changedConstants.isEmpty())
    }

    @Test
    fun `a detected 5120 file halves the new sensor values and proposes nothing until edited`(@TempDir tmp: File) =
        withSensorPage(tmp, transform = { it }, binName = "8D0907551M-0002 (stock MAP 5120).bin") { vm ->
            assertTrue(vm.uiState.value.hack5120)
            assertTrue(vm.uiState.value.changedConstants.isEmpty())
            onNodeWithTag("map-wizard-5120").assertDoesNotExist()
            onNodeWithTag("map-wizard-range").performTextReplacement("3000")
            waitForIdle()
            onNodeWithTag("map-wizard-dslgrad").assertTextEquals("329.41")
            onNodeWithTag("map-wizard-dslofs").assertTextEquals("-31.76")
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
        writer.encodableRangeResolver = { BinWriter.encodableRange(it) }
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
        writer.encodableRangeResolver = { BinWriter.encodableRange(it) }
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
