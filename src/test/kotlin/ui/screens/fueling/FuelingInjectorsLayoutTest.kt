package ui.screens.fueling

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.project.CarContext
import di.FakeCalibrationRepository
import di.ProvideCarScope
import di.TestDispatcherProvider
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import replay.ComposeInteractions.editCell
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
import kotlin.test.assertTrue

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
                    setContent {
                        fixture.ProvideKoin {
                            MxTTheme {
                                ProvideCarScope(CarContext.forCar(opened.car), "tvub-first-write") {
                                    FuelingScreen()
                                }
                            }
                        }
                    }
                    onNodeWithTag("fueling-tab-tvub").performClick()
                    onNodeWithTag("fueling-tvub-input").performTextReplacement("0.92")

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
    fun `FKKVS with no logs offers a no-op write and disables an unencodable typed cell`(@TempDir dir: File) {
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
                editCell("fkkvs-calculated-cell-0-0", "1000000")
                write.assertIsNotEnabled()
                onNodeWithTag("write-target-reason").assertTextEquals("FKKVS is outside the storable range.")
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
            injectorSize.performTextReplacement("585")
            onNodeWithText("KRKTE · KVB").assertExists()
            onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsEnabled()
            assertFalse(onAllNodesWithText("Consumption display", ignoreCase = true).fetchSemanticsNodes().isEmpty())
            injectorSize.performTextReplacement("0")
            onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsNotEnabled()
            onNodeWithTag("write-target-reason").assertTextEquals("Enter positive values for the injector calculation.")

            onNodeWithTag("fueling-tab-tvub").performClick()
            tvubCell("original", "0.704").assertExists()
            val tvubWrite = onNode(hasText("Write TVUB to Rev. 1") and hasClickAction())
            tvubWrite.assertIsEnabled().performClick()
            onNodeWithTag("write-confirm-yes").assertDoesNotExist()
            onNodeWithTag("fueling-tvub-input").performTextReplacement("0.700")
            tvubCell("calculated", "0.696").assertExists()
            editCell("tvub-calculated-cell-0-3", "0.83")
            onNodeWithTag("tvub-by-hand").assertTextEquals("1 by hand")
            tvubCell("calculated", "0.83").assertExists()
            onNodeWithTag("fueling-tvub-input").performTextReplacement("0.800")
            onNodeWithTag("tvub-by-hand").assertDoesNotExist()
            tvubCell("calculated", "0.795").assertExists()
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
    fun `bundled WinOLS CSV writes KVB with KRKTE and shows consumption in the band`(@TempDir dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(dir, "551M.csv"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            val opened = fixture.openCar(EcuPlatform.ME7, bin, winOlsCsv = csv, openDraft = true)
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            val draft = checkNotNull(opened.draft).binFile
            val before = draft.readBytes()
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                onNodeWithContentDescription("Injector Size").performTextReplacement("585")
                onNodeWithText("KRKTE · KVB").assertExists()
                assertFalse(onAllNodesWithText("Consumption display", ignoreCase = true).fetchSemanticsNodes().isEmpty())
                onNodeWithText("320").assertExists()
                onNode(hasText("585") and !hasSetTextAction()).assertExists()
                onNode(hasText("Write 2 maps to Rev. 1") and hasClickAction()).assertIsEnabled().performClick()
                onNodeWithText("Write 2 maps to Rev. 1?").assertExists()
                onNodeWithText("Yes").performClick()
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithText("Write KRKTE to Rev. 1").fetchSemanticsNodes().isNotEmpty()
                }
                val after = draft.readBytes()
                // WinOLS KVB: 8-bit at 0x1A4D7, 3.046875 cm³/min per count.
                assertEquals(192, after[0x1A4D7].toUByte().toInt())
                // 585 cm³/min with the stock MBox setup gives 0.057939 ms/%.
                val krkte = after[0x1C2BC].toUByte().toInt() + 256 * after[0x1C2BD].toUByte().toInt()
                assertEquals(0.057939, krkte * 0.000111, 0.000111)
                val checksumSlots = Me7Checksum.checksumByteRanges(before)
                assertTrue(Me7Checksum.verify(after).allValid)
                assertEquals(listOf(0x1A4D7, 0x1C2BC, 0x1C2BD), before.indices.filter { address ->
                    before[address] != after[address] && checksumSlots.none { address in it }
                })
                onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction()).assertIsEnabled().performClick()
                onNodeWithText("Yes").assertDoesNotExist()
                assertContentEquals(after, draft.readBytes())
            }
        }
    }

    @Test
    fun `bundled WinOLS CSV TVUB fills every breakpoint from the 14 V input`(@TempDir dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(dir, "551M.csv"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            fixture.openCar(EcuPlatform.ME7, bin, winOlsCsv = csv, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                onNodeWithTag("fueling-tab-tvub").performClick()
                val input = onNodeWithTag("fueling-tvub-input")
                // The stock words 300 and 264 at 12.0384 and 14.08 V interpolate to 0.708 ms at 14 V.
                assertEquals("0.708", input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
                input.performTextReplacement("0.700")
                // 0x14EE9 holds 100, 143, 171, 200, 254 as bytes. At 0.0704 V/count these give
                // 7.04, 10.0672, 12.0384, 14.08 and 17.8816 V. Divide 0.700 × 14 by each voltage.
                for ((column, expected) in listOf("1.392", "0.973", "0.814", "0.696", "0.548").withIndex()) {
                    tvubCell("calculated", expected, column).assertExists()
                }
                onNode(hasText("Write TVUB to Rev. 1") and hasClickAction()).assertIsEnabled()
                onNodeWithTag("write-target-reason").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `TVUB refuses a 14 V fill if its axis is not rising or stops below 14 V`(@TempDir dir: File) {
        val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(dir, "551M.csv"))
        val stock = File("example/me7/bin/8D0907551M-0002.bin").readBytes()
        val invalidAxes = mapOf(
            "not-rising" to byteArrayOf(100, 120, 110, 127, 240.toByte()),
            "below-14v" to byteArrayOf(100, 110, 120, 125, 127),
        )
        for ((scenario, axis) in invalidAxes) {
            val bin = File(dir, "$scenario.bin").apply {
                writeBytes(stock.copyOf().also { axis.copyInto(it, destinationOffset = 0x14EE9) })
            }
            TestCarFixture.unconfined(File(dir, "$scenario-store")).use { fixture ->
                val opened = fixture.openCar(EcuPlatform.ME7, bin, winOlsCsv = csv, openDraft = true)
                val draft = checkNotNull(opened.draft).binFile
                val before = draft.readBytes()
                runDesktopComposeUiTest(width = 1100, height = 800) {
                    setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                    onNodeWithTag("fueling-tab-tvub").performClick()
                    val input = onNodeWithTag("fueling-tvub-input")
                    assertEquals("", input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text, scenario)
                    input.performTextReplacement("0.700")
                    onNode(hasText("Write TVUB to Rev. 1") and hasClickAction()).assertIsNotEnabled().performClick()
                    onNodeWithTag("write-target-reason").assertTextEquals("TVUB needs a valid voltage axis.")
                    onNodeWithTag("write-confirm-yes").assertDoesNotExist()
                    assertContentEquals(before, draft.readBytes(), scenario)
                }
            }
        }
    }

    @Test
    fun `WinOLS CSV TVUB distinguishes values less than a hundredth of a millisecond apart`(@TempDir dir: File) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val csv = File("example/me7/kp/8D0907551M-20190711.csv").copyTo(File(dir, "551M.csv"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            fixture.openCar(EcuPlatform.ME7, bin, winOlsCsv = csv, openDraft = true)
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                onNodeWithTag("fueling-tab-tvub").performClick()
                tvubCell("original", "0.704").assertExists()
                onNodeWithTag("fueling-tvub-input").performTextReplacement("0.700")
                tvubCell("calculated", "0.696").assertExists()
            }
        }
    }

    private fun androidx.compose.ui.test.SkikoComposeUiTest.tvubCell(table: String, shown: String, column: Int = 3) =
        onNode(hasTestTag("tvub-$table-cell-0-$column") and hasAnyDescendant(hasText(shown)), useUnmergedTree = true)

    @Test
    fun `TVUB validates unentered text and writes a valid open cell`(@TempDir dir: File) {
        exerciseOpenCell(dir, "tvub", 0x14EEE, "1.0668", 400)
    }

    @Test
    fun `FKKVS validates unentered text and writes a valid open cell`(@TempDir dir: File) {
        exerciseOpenCell(dir, "fkkvs", 0x1C08E, "1.125", 0x9000)
    }

    private fun exerciseOpenCell(dir: File, view: String, address: Int, typed: String, expectedCount: Int) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "stock.xdf"))
        TestCarFixture.unconfined(File(dir, "store")).use { fixture ->
            val draft = checkNotNull(fixture.openCar(EcuPlatform.ME7, bin, xdf, openDraft = true).draft).binFile
            val before = draft.readBytes()
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent { fixture.ProvideKoin { MxTTheme(darkTheme = false) { FuelingScreen() } } }
                onNodeWithTag("fueling-tab-$view").performClick()
                val symbol = view.uppercase(java.util.Locale.ROOT)
                val write = onNode(hasText("Write $symbol to Rev. 1") and hasClickAction())
                val cellTag = "$view-calculated-cell-0-0"
                val cell = onNodeWithTag(cellTag)
                val editor = hasSetTextAction() and hasAnyAncestor(hasTestTag(cellTag))
                fun openEditor() {
                    repeat(2) {
                        if (onAllNodes(editor).fetchSemanticsNodes().isEmpty()) cell.performClick()
                    }
                }

                openEditor()
                onNode(editor).performTextReplacement("abc")
                write.assertIsNotEnabled()
                onNodeWithTag("write-target-reason").assertTextEquals("Enter a number for $symbol.")
                onNode(editor).performTextReplacement("1000000")
                write.assertIsNotEnabled()
                onNodeWithTag("write-target-reason").assertTextEquals("$symbol is outside the storable range.")
                onNode(editor).performKeyInput { pressKey(Key.Escape) }
                write.assertIsEnabled()
                onNodeWithTag("write-target-reason").assertDoesNotExist()
                assertContentEquals(before, draft.readBytes())

                openEditor()
                onNode(editor).performTextReplacement(typed)
                write.assertIsEnabled().performClick()
                onNodeWithTag("write-confirm-yes").performClick()
                val after = draft.readBytes()
                val actual = after[address].toUByte().toInt() + 256 * after[address + 1].toUByte().toInt()
                assertEquals(expectedCount, actual)
            }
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
            for (view in listOf("tvub", "temin", "fkkvs", "injector-scaling")) {
                onNodeWithTag("fueling-tab-$view").assertDoesNotExist()
            }
            onNodeWithText("Consumption display").assertDoesNotExist()
        }
        withBundledDefinition(File(dir, "motronic"), EcuPlatform.MOTRONIC,
            "example/motronic/06A906018CG.bin", "example/motronic/06A906018CG.xdf") {
            onNodeWithTag("fueling-tab-fgat0").assertExists()
            for (view in listOf("tvub", "temin", "fkkvs", "injector-scaling")) {
                onNodeWithTag("fueling-tab-$view").assertDoesNotExist()
            }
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
