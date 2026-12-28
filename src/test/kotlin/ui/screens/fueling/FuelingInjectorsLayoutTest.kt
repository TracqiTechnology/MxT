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
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.model.EcuPlatform
import data.project.CarContext
import data.project.CarDefinitions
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
                    onNodeWithTag("fueling-tab-injector-scaling").performClick()
                    runOnIdle {
                        vm.updateOldFlowRate("349")
                        vm.updateNewFlowRate("750")
                        vm.updateNewDeadTime("0.92")
                        vm.calculateScaling()
                    }

                    val button = onNodeWithTag("fueling-write-tvub").performScrollTo().assertIsEnabled()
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
                onNodeWithTag("fueling-tab-injector-scaling").assertExists()
                onNodeWithTag("fueling-tab-fkkvs").assertExists()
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
                    .assertTextEquals("Motronic uses FGAT0; scale injector flow on Injector Scaling.")
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            }
        }
    }

    @Test
    fun `FKKVS missing definition shows Open Setup and sets band reason without logs`(@TempDir dir: File) {
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        val cal = FakeCalibrationRepository(CalibrationState(tables = emptyList(), binFile = bin, mapSource = bin))
        TestCarFixture(
            root = File(dir, "store"),
            dispatchers = TestDispatcherProvider(Dispatchers.Unconfined),
            extraModules = listOf(module { single<CalibrationRepository> { cal } }),
        ).use { fixture ->
            val customer = fixture.ensureCustomer("You")
            val car = fixture.store.createCar(customer.id, "ME7", EcuPlatform.ME7, bin, CarDefinitions(), null, null)
            fixture.controller.openCar(car.id)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme(darkTheme = true) { FuelingScreen() }
                    }
                }
                waitForIdle()
                onNodeWithTag("fueling-tab-fkkvs").performClick()
                waitForIdle()
                onNodeWithTag("fkkvs-write-band").assertExists()
                onNodeWithTag("write-target-reason").assertExists()
                onNodeWithText("Open Setup").assertExists()
            }
        }
    }

    @Test
    fun `FKKVS with map configured and no logs keeps reason null and disables write button`(@TempDir dir: File) {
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
                onNode(hasText("Write FKKVS (0 cells) to Rev. 1") and hasClickAction()).assertIsNotEnabled()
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
        block: androidx.compose.ui.test.DesktopComposeUiTest.() -> Unit,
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
    fun `tooltip icons keep their size beside long labels in a narrow window`(@TempDir dir: File) {
        val fkkvs = di.fakeTableDef("FKKVS", "Fuel supply linearization", "-", rows = 2, cols = 2, zAddress = 0x100) to
            Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        // 868 px is what the rail leaves of an 1100 px window.
        withInjectors(dir, EcuPlatform.ME7, listOf(fkkvs), width = 868) {
            fun iconWidth(label: String) = onNodeWithContentDescription("$label info").fetchSemanticsNode().size.width
            assertEquals(16, iconWidth("Stoichiometric A/F Ratio"))
            onNodeWithTag("fueling-tab-fkkvs").performClick()
            waitForIdle()
            assertEquals(14, iconWidth("Damping (0.1–1.0)"))
        }
    }

    @Test
    fun `Injector Scaling keeps each injector's four values on one row`(@TempDir dir: File) {
        withInjectors(dir, EcuPlatform.ME7, width = 1048) {
            onNodeWithTag("fueling-tab-injector-scaling").performClick()
            waitForIdle()
            val tops = listOf(
                "Flow Rate (cc/min)",
                "Fuel Pressure (bar, gauge)",
                "Operating Rail (bar, gauge)",
                "Dead Time @ 14V (ms)",
            ).map { onAllNodesWithContentDescription(it)[0].fetchSemanticsNode().boundsInRoot.top }
            assertEquals(1, tops.toSet().size, "stock injector field tops: $tops")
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
