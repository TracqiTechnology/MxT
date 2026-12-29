package ui.screens.fueling

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.project.CarContext
import di.FakeCalibrationRepository
import di.ProvideCarScope
import di.rememberFuelingViewModel
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import support.GatedDispatchers
import support.TestCarFixture
import support.WorkGate
import support.firstWriteCopy
import support.runDesktopComposeUiTest
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class FuelingInjectorsLayoutTest {

    private fun simpleKrkteDef() = di.fakeTableDef("KRKTE", "Primary fueling constant", "ms/%", rows = 1, cols = 1, zAddress = 0x100)

    @Test
    fun `TVUB disables the first-write button until the checked copy is ready`(@TempDir dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "stock.xdf"))
        val gate = WorkGate()
        TestCarFixture(root = File(dir, "store"), dispatchers = GatedDispatchers(gate, gateDefault = false)).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf)
            val parent = requireNotNull(opened.r0Bin)
            val stage = firstWriteCopy(fixture.store.carDir(opened.car.id))
            try {
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    lateinit var vm: FuelingViewModel
                    setContent {
                        fixture.ProvideKoin {
                            MxTTheme {
                                ProvideCarScope(CarContext.forCar(opened.car), "tvub-first-write") {
                                    vm = rememberFuelingViewModel()
                                    FuelingScreen(viewModel = vm)
                                }
                            }
                        }
                    }
                    onNodeWithTag("fueling-tab-tvub").performClick()
                    runOnIdle { vm.updateTvubAt14V("0.92") }

                    val button = onNode(hasText("Write TVUB to Rev. 1") and hasClickAction()).assertIsEnabled()
                    gate.holdOnly {
                        button.performClick()
                        waitForIdle()
                    }
                    button.assertIsNotEnabled()
                    onNodeWithTag("write-confirm-yes").assertDoesNotExist()
                    assertFalse(stage.exists())

                    gate.release()
                    gate.awaitQuiescent()
                    onNodeWithText("Write TVUB to Rev. 1?").assertExists()
                    assertContentEquals(parent.readBytes(), stage.readBytes())
                    assertFalse(File(stage.parentFile, "draft.json").exists())
                    onNodeWithText("No").performClick()
                }
            } finally {
                gate.release()
            }
        }
    }

    @Test
    fun `ME7 shows KRKTE write band with Rev label, Calculated caption, and hides prerequisite rows`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val def = simpleKrkteDef()
        val map = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.0258)))
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(def to map), binFile = bin, mapSource = bin))
            .apply { assignSlot(CalibrationMapSlot.KRKTE, def to map) }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-krkte").assertExists()
                onNodeWithTag("fueling-tab-tvub").assertDoesNotExist()
                onNodeWithTag("fueling-tab-temin").assertDoesNotExist()
                onNodeWithTag("fueling-tab-fkkvs").assertDoesNotExist()
                onNodeWithTag("krkte-write-band").assertExists()
                onNodeWithText("In Rev. 1").assertExists()
                onNodeWithText("0.0258").assertExists()
                onNodeWithText("Calculated").assertExists()
                onNodeWithText("→").assertExists()
                onNodeWithText("BIN file:").assertDoesNotExist()
                onNodeWithText("KRKTE map:").assertDoesNotExist()
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsEnabled()
            }
        }
    }

    @Test
    fun `when BIN value is unknown write band omits arrow and shows only calculated side`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = emptyList(), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = false) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithText("Calculated").assertExists()
                onNodeWithText("→").assertDoesNotExist()
                assert(onAllNodesWithText("KRKTE is not in this definition").fetchSemanticsNodes().size == 2) {
                    "Expected KRKTE missing message in both body plate and write band"
                }
                onNodeWithText("Open Setup").assertExists()
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
        }
    }

    @Test
    fun `Motronic names the view and the band FGAT0, says why once, and disables band write`(@TempDir dir: File) {
        val bin = File(dir, "motronic.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = emptyList(), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.MOTRONIC, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-fgat0").assertTextEquals("FGAT0")
                onNodeWithTag("fueling-tab-fkkvs").assertDoesNotExist()
                // The view pill and the band title, and nothing else, read exactly "FGAT0".
                assertEquals(2, onAllNodesWithText("FGAT0").fetchSemanticsNodes().size)
                onNodeWithText("KHFM", substring = true).assertDoesNotExist()
                // The band's reason is the one notice.
                onNodeWithTag("krkte-motronic-warning").assertDoesNotExist()
                onNodeWithTag("write-target-reason")
                    .assertTextEquals("FGAT0 requires a Motronic calculation.")
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
        }
    }

    @Test
    fun `FKKVS with no logs offers a no-op write`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val fkkvsDef = di.fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 2, cols = 2, zAddress = 0x100)
        val fkkvsMap = Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(fkkvsDef to fkkvsMap), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitForIdle()
                onNodeWithTag("write-target-reason").assertDoesNotExist()
                val write = onNode(hasText("Write FKKVS to Rev. 1") and hasClickAction())
                write.assertIsEnabled().performClick()
                onNodeWithTag("write-confirm-yes").assertDoesNotExist()
                onNodeWithTag("fkkvs-original-cell-0-0").assertExists()
                onNodeWithTag("fkkvs-calculated-cell-0-0").assertExists()
            }
        }
    }

    private fun withInjectors(
        dir: File,
        family: EcuPlatform,
        tables: List<Pair<data.parser.xdf.TableDefinition, Map3d>> = emptyList(),
        width: Int = 1100,
        block: androidx.compose.ui.test.SkikoComposeUiTest.() -> Unit,
    ) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = tables, binFile = bin, mapSource = bin))
            .apply { tables.firstOrNull { it.first.tableName == "KRKTE" }?.let { assignSlot(CalibrationMapSlot.KRKTE, it) } }
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = family, bin = bin, openDraft = true)
            runDesktopComposeUiTest(width = width, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = true) { FuelingScreen() } } }
                waitForIdle()
                block()
            }
        }
    }

    @Test
    fun `Motronic band still shows the calculated KRKTE, named as KRKTE and without a file value`(@TempDir dir: File) {
        withInjectors(dir, EcuPlatform.MOTRONIC) {
            onNodeWithText("Calculated KRKTE").assertExists()
            onNodeWithText("ms/%").assertExists()
            onNodeWithText("→").assertDoesNotExist()
            onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
        }
    }

    @Test
    fun `a change under one percent keeps a decimal instead of reading minus zero`(@TempDir dir: File) {
        // The default 2.7 l, 349 cc/min car calculates about 0.0971, a quarter of a percent under this.
        val map = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.09740)))
        withInjectors(dir, EcuPlatform.ME7, listOf(simpleKrkteDef() to map)) {
            onNodeWithText("-0 %").assertDoesNotExist()
            onNode(SemanticsMatcher("a change with one decimal") { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { Regex("-0\\.[1-9] %").matches(it.text) }
            }).assertExists()
        }
    }

    @Test
    fun `full ME7 definition gives four independent writes and reports invalid input in each band`(@TempDir dir: File) {
        withBundledDefinition(dir, EcuPlatform.ME7, "example/me7/bin/8D0907551M-0002.bin",
            "example/me7/xdf/8D0907551M-20190711.xdf") {
            for (view in listOf("krkte", "tvub", "temin", "fkkvs")) onNodeWithTag("fueling-tab-$view").assertExists()
            onNodeWithText("Injector Scaling").assertDoesNotExist()
            onNodeWithText("Beta").assertDoesNotExist()

            val injectorSize = onNodeWithContentDescription("Injector Size")
            injectorSize.performTextReplacement("0")
            onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            onNodeWithTag("write-target-reason").assertTextEquals("Enter positive values for the injector calculation.")

            onNodeWithTag("fueling-tab-tvub").performClick()
            val tvubWrite = onNode(hasText("Write TVUB to Rev. 1") and hasClickAction())
            tvubWrite.assertIsEnabled().performClick()
            onNodeWithTag("write-confirm-yes").assertDoesNotExist()
            onNodeWithTag("fueling-tvub-input").performTextReplacement("NaN")
            tvubWrite.assertIsNotEnabled()
            onNodeWithTag("write-target-reason").assertTextEquals("Enter a non-negative dead time.")

            onNodeWithTag("fueling-tab-temin").performClick()
            val teminWrite = onNode(hasText("Write TEMIN to Rev. 1") and hasClickAction())
            teminWrite.assertIsEnabled().performClick()
            onNodeWithTag("write-confirm-yes").assertDoesNotExist()
            onNodeWithTag("fueling-temin-input").performTextReplacement("9999")
            teminWrite.assertIsNotEnabled()
            onNodeWithTag("write-target-reason").assertTextEquals("TEMIN is outside the storable range.")
        }
    }

    @Test
    fun `a definition with TEMIN and FKKVS but without TVUB skips only TVUB`(@TempDir dir: File) {
        val temin = di.fakeTableDef("TEMIN", "Minimum pulse width", "ms", rows = 1, cols = 1, zAddress = 0xA0) to
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.908)))
        val fkkvs = di.fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 2, cols = 2, zAddress = 0xB0) to
            Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        withInjectors(dir, EcuPlatform.ME7, listOf(temin, fkkvs)) {
            onNodeWithTag("fueling-tab-krkte").assertExists()
            onNodeWithTag("fueling-tab-tvub").assertDoesNotExist()
            onNodeWithTag("fueling-tab-temin").assertExists()
            onNodeWithTag("fueling-tab-fkkvs").assertExists()
        }
    }

    @Test
    fun `bundled MED9 and Motronic definitions show only the primary view`(@TempDir dir: File) {
        withBundledDefinition(File(dir, "med9"), EcuPlatform.MED9,
            "binaries/med9/1K0907115S_STOCK.bin", "binaries/med9/1K0907115S.xdf") {
            onNodeWithTag("fueling-tab-krkate").assertExists()
            for (view in listOf("tvub", "temin", "fkkvs")) onNodeWithTag("fueling-tab-$view").assertDoesNotExist()
            onNodeWithText("Consumption display").assertDoesNotExist()
        }
        withBundledDefinition(File(dir, "motronic"), EcuPlatform.MOTRONIC,
            "example/motronic/06A906018CG.bin", "example/motronic/06A906018CG.xdf") {
            onNodeWithTag("fueling-tab-fgat0").assertExists()
            for (view in listOf("tvub", "temin", "fkkvs")) onNodeWithTag("fueling-tab-$view").assertDoesNotExist()
        }
    }

    private fun withBundledDefinition(
        dir: File,
        family: EcuPlatform,
        binPath: String,
        xdfPath: String,
        check: androidx.compose.ui.test.SkikoComposeUiTest.() -> Unit,
    ) {
        val bin = File(binPath).copyTo(File(dir, "stock.bin"))
        val xdf = File(xdfPath).copyTo(File(dir, "stock.xdf"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            fixture.openCar(family, bin, xdf, openDraft = true)
            if (family == EcuPlatform.ME7) fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                waitForIdle()
                check()
            }
        }
    }

    @Test
    fun `FKKVS names the log it could not read beside the ones it did (issue 307)`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val fkkvs = di.fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 2, cols = 2, zAddress = 0x100) to
            Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(fkkvs), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, openDraft = true)
            val head = "ECU identified with following data:\nVW/Audi part number: 8D0907551M\n"
            val good = File(dir, "good.csv").apply {
                writeText(head + "TimeStamp,nmot,ti_b1,fr_w\ns,rpm,ms,-\n0.0,2000,2.0,1.08\n")
            }
            val bad = File(dir, "missing_cols.csv").apply {
                writeText(head + "TimeStamp,nmot,wdkba\ns,rpm,%\n0.0,2000,50.0\n")
            }
            replay.CarLogs.open(listOf(good, bad), fixture = fixture)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = true) { FuelingScreen() } } }
                waitForIdle()
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitUntil(timeoutMillis = 30_000) {
                    onAllNodesWithText("Skipped missing_cols.csv: lacks ti_b1, fr_w.").fetchSemanticsNodes().isNotEmpty()
                }
            }
        }
    }
}
