package ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import data.project.draft.Draft
import data.model.EcuPlatform
import di.ProvideCarScope
import domain.session.CarFlow
import domain.session.CarFlowClosing
import replay.FakeFileChooser
import support.runDesktopComposeUiTest
import ui.navigation.LocalCarFlow
import support.RealWiringTestBase.Companion.ME7_BIN
import data.project.CarContext
import support.GatedDispatchers
import support.TestCarFixture
import support.WorkGate
import support.firstWriteCopy
import data.project.draft.WriteTarget
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPicker
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import ui.components.tq.TqNavDefaults
import ui.screens.fueling.PolynomialFitBandControls
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class WriteBandTest {

    private fun draftTarget(number: Int = 327): WriteTarget.ToDraft = WriteTarget.ToDraft(
        Draft(
            carId = "car-1",
            number = number,
            parent = (number - 1).coerceAtLeast(1),
            binFile = File("R$number.bin"),
            createdAt = Instant.EPOCH,
        ),
    )

    @Test
    fun `an idle band keeps its reason and has no write button`() = runDesktopComposeUiTest(width = 1100, height = 200) {
        setContent {
            MxTTheme {
                WriteBand(
                    "MLHFM", "MLHFM", draftTarget(), {},
                    enabled = false, reason = "No logs yet", idle = true,
                )
            }
        }
        onNodeWithText("No logs yet").assertExists()
        onNode(hasText("Write MLHFM to Rev. 327") and hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun `a pending band shows no Write Finish or Import even with a closing action`() {
        TestCarFixture().use { fixture ->
            val bin = File(ME7_BIN).copyTo(File(fixture.root, "pending-source.bin"))
            val draft = requireNotNull(fixture.openCar(bin = bin, openDraft = true).draft)
            var waiting by mutableStateOf(true)
            var closing: CarFlowClosing by mutableStateOf(CarFlowClosing.Finish(draft.number))
            runDesktopComposeUiTest(width = 1100, height = 200) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme {
                            CompositionLocalProvider(LocalCarFlow provides CarFlow(closing = closing)) {
                                WriteBand(
                                    "Fuel Trim", "rk_w", WriteTarget.ToDraft(draft), {},
                                    enabled = false,
                                    reason = "Waiting for the BIN to re-read".takeIf { waiting },
                                    pending = waiting,
                                )
                            }
                        }
                    }
                }
                val write = onNode(hasText("Write rk_w", substring = true) and hasClickAction())
                val finish = onNode(hasText("Finish Rev. 1") and hasClickAction())
                val import = onNode(hasText("Import logs into Rev. 1…") and hasClickAction())
                onNodeWithText("Waiting for the BIN to re-read").assertExists()
                write.assertDoesNotExist()
                finish.assertDoesNotExist()

                runOnIdle { closing = CarFlowClosing.ImportLogs(1) }
                write.assertDoesNotExist()
                import.assertDoesNotExist()

                runOnIdle { waiting = false }
                import.assertIsEnabled()
                runOnIdle { closing = CarFlowClosing.Finish(1) }
                finish.assertIsEnabled()
            }
        }
    }

    @Test
    fun `own result and always present write take precedence over Finish`() {
        TestCarFixture().use { fixture ->
            val bin = File(ME7_BIN).copyTo(File(fixture.root, "finish-source.bin"))
            val car = fixture.openCar(bin = bin, openDraft = true)
            val draft = requireNotNull(car.draft)
            var enabled by mutableStateOf(true)
            var alwaysWrite by mutableStateOf(false)
            var writes = 0
            runDesktopComposeUiTest(width = 1100, height = 680) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme {
                            CompositionLocalProvider(LocalCarFlow provides CarFlow(
                                closing = CarFlowClosing.Finish(draft.number),
                            )) {
                                WriteBand("Fueling", "KRKTE", WriteTarget.ToDraft(draft), { writes++ },
                                    enabled = enabled, alwaysWrite = alwaysWrite)
                            }
                        }
                    }
                }

                val write = onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction())
                val finish = onNode(hasText("Finish Rev. 1") and hasClickAction())
                write.assertIsEnabled().performClick()
                assertEquals(1, writes)
                finish.assertDoesNotExist()

                runOnIdle {
                    enabled = false
                    alwaysWrite = true
                }
                write.assertIsNotEnabled()
                finish.assertDoesNotExist()

                runOnIdle { alwaysWrite = false }
                write.assertDoesNotExist()
                finish.assertIsEnabled().performClick()
                onNodeWithTag("draft-finish-name").assertExists()
                assertEquals(1, writes)
            }
        }
    }

    @Test
    fun `closing Import files logs on the finished revision from a read only band`() {
        TestCarFixture().use { fixture ->
            val bin = File(ME7_BIN).copyTo(File(fixture.root, "import-source.bin"))
            val opened = fixture.openCar(bin = bin)
            val log = File("example/me7/logs/me7/log_typical_20201016_211141.csv")
                .copyTo(File(fixture.root, "drive.csv"))
            val picker = FakeFileChooser().apply { queueOpenMultiple(listOf(log)) }
            runDesktopComposeUiTest(width = 1100, height = 200) {
                setContent {
                    fixture.ProvideKoin {
                        MxTTheme {
                            CompositionLocalProvider(
                                LocalCarFlow provides CarFlow(closing = CarFlowClosing.ImportLogs(0)),
                                LocalFileChooser provides picker,
                            ) {
                                WriteBand("Fueling", "KRKTE", WriteTarget.Refused("No draft"),
                                    { error("The calibration write must not run") }, enabled = false)
                            }
                        }
                    }
                }

                onNode(hasText("Write KRKTE") and hasClickAction()).assertDoesNotExist()
                onNode(hasText("Import logs into Rev. 0…") and hasClickAction()).assertIsEnabled().performClick()
                waitUntil(timeoutMillis = 10_000) { fixture.logLibrary.count(opened.car.id, 0) == 1 }
                assertEquals(listOf("Import logs into Rev. 0"), picker.openTitles)
            }
        }
    }

    @Test
    fun `finished revision offers import while the BIN is read only`() = runDesktopComposeUiTest(width = 1100, height = 200) {
        var imports = 0
        setContent {
            MxTTheme {
                WriteBand(
                    title = "10 % run",
                    what = "10 % run",
                    target = WriteTarget.Refused("Rev. 1 is finished."),
                    onWrite = { error("The import action must not write a BIN") },
                    action = WriteBandAction("Import logs into Rev. 1…", { imports++ })
                )
            }
        }
        onNodeWithText("Import logs into Rev. 1…").assertIsEnabled().performClick()
        assertEquals(1, imports)
        onNodeWithText("Write 10 % run").assertDoesNotExist()
    }

    @Test
    fun `first write waits for the IO copy and disables the button while it runs`() {
        val gate = WorkGate()
        TestCarFixture(dispatchers = GatedDispatchers(gate, gateDefault = false)).use { fixture ->
            val bytes = ByteArray(128) { it.toByte() }
            val source = File(fixture.root, "stock.bin").apply { writeBytes(bytes) }
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = source)
            fixture.controller.openRevision(0)
            val target = fixture.binWriter.resolveWriteTarget()
            assertTrue(target !is WriteTarget.Refused)
            val stage = firstWriteCopy(fixture.store.carDir(opened.car.id))
            var clicks = 0
            try {
                runDesktopComposeUiTest(width = 1100, height = 200) {
                    setContent {
                        MxTTheme {
                            fixture.ProvideKoin {
                                ProvideCarScope(CarContext.forCar(opened.car), "first-write-band") {
                                    WriteBand(title = "KRKTE", what = "KRKTE", target = target, onWrite = { clicks++ })
                                }
                            }
                        }
                    }
                    val button = onNode(hasText("Write KRKTE to Rev. 1") and hasClickAction())
                    gate.holdOnly {
                        button.assertIsEnabled().performClick()
                        waitForIdle()
                    }
                    button.assertIsNotEnabled()
                    assertEquals(0, clicks)
                    assertTrue(!stage.exists())
                    button.performClick()
                    waitForIdle()
                    assertEquals(1, gate.heldCount)
                    gate.release()
                    gate.awaitQuiescent()
                    waitUntil(timeoutMillis = 5_000) { clicks == 1 }
                    button.assertIsEnabled()
                    kotlin.test.assertContentEquals(bytes, stage.readBytes())
                    assertTrue(!File(stage.parentFile, "draft.json").exists())
                }
            } finally {
                gate.release()
            }
        }
    }

    @Test
    fun `writable band formats Rev label displays before after values and invokes onWrite`() = runDesktopComposeUiTest(
        width = 1100,
        height = 200,
    ) {
        var writes = 0
        setContent {
            MxTTheme {
                WriteBand(
                    title = "KRKTE",
                    what = "KRKTE",
                    target = draftTarget(327),
                    onWrite = { writes++ },
                    values = listOf(
                        WriteBandValue(
                            label = "In Rev. 327",
                            before = "0.0258",
                            after = "0.0972",
                            unit = "ms/%",
                            change = "+277 %",
                        ),
                    ),
                )
            }
        }
        onNodeWithText("KRKTE").assertExists()
        onNodeWithText("In Rev. 327").assertExists()
        onNodeWithText("0.0258").assertExists()
        onNodeWithText("0.0972").assertExists()
        onNodeWithText("ms/%").assertExists()
        onNodeWithText("+277 %").assertExists()
        // Revision label must read "Rev. 327", never "R327".
        onNodeWithText("Write KRKTE to R327").assertDoesNotExist()
        onNode(hasText("Write KRKTE to Rev. 327") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(1, writes)
    }

    @Test
    fun `refused target replaces options with reason disables button even when enabled is true`() = runDesktopComposeUiTest(
        width = 1100,
        height = 200,
    ) {
        var writes = 0
        setContent {
            MxTTheme {
                WriteBand(
                    title = "KRKTE",
                    what = "KRKTE",
                    target = WriteTarget.Refused("Open the draft Rev. 1 to write"),
                    onWrite = { writes++ },
                    enabled = true,
                    options = {
                        TqOutlineButton("Select map", onClick = {}, size = TqButtonSize.MEDIUM, modifier = Modifier.testTag("band-opt"))
                    },
                )
            }
        }
        onNodeWithTag("band-opt").assertDoesNotExist()
        onNodeWithTag("write-target-reason").assertExists()
        onNodeWithText("Open the draft Rev. 1 to write").assertExists()
        onNode(hasText("Write KRKTE") and hasClickAction()).assertIsNotEnabled().performClick()
        assertEquals(0, writes)
    }

    @Test
    fun `explicit reason replaces options and disables button even with a writable draft target`() = runDesktopComposeUiTest(
        width = 1100,
        height = 200,
    ) {
        var writes = 0
        setContent {
            MxTTheme {
                WriteBand(
                    title = "KRKTE",
                    what = "KRKTE",
                    target = draftTarget(3),
                    onWrite = { writes++ },
                    enabled = true,
                    reason = "Configure the KRKTE map definition in Setup.",
                    options = {
                        TqOutlineButton("Option", onClick = {}, size = TqButtonSize.MEDIUM, modifier = Modifier.testTag("band-opt"))
                    },
                )
            }
        }
        onNodeWithTag("band-opt").assertDoesNotExist()
        onNodeWithTag("write-target-reason").assertExists()
        onNodeWithText("Configure the KRKTE map definition in Setup.").assertExists()
        onNode(hasText("Write KRKTE to Rev. 3") and hasClickAction()).assertIsNotEnabled().performClick()
        assertEquals(0, writes)
    }

    @Test
    fun `status shows Written successfully on Success and refusal text on Blocked or Error`() = runDesktopComposeUiTest(
        width = 1100,
        height = 240,
    ) {
        var status by mutableStateOf<BinWriteStatus>(BinWriteStatus.Success)
        setContent {
            MxTTheme {
                WriteBand(
                    title = "KRKTE",
                    what = "KRKTE",
                    target = draftTarget(8),
                    onWrite = {},
                    status = status,
                )
            }
        }
        onNodeWithText("Written successfully").assertExists()

        status = BinWriteStatus.Blocked("Shared axis overlaps KFMIRL")
        waitForIdle()
        onNodeWithText("Shared axis overlaps KFMIRL").assertExists()
        onNodeWithText("Written successfully").assertDoesNotExist()

        status = BinWriteStatus.Error("Value 12.5 cannot be encoded")
        waitForIdle()
        onNodeWithText("Write failed: Value 12.5 cannot be encoded").assertExists()
    }

    @Test
    fun `at 1100 px with rail options wrap before primary write button is cut or crushed`() {
        // Measure the primary button's unconstrained natural width first.
        var naturalButtonWidth = 0f
        runDesktopComposeUiTest(width = 1100, height = 120) {
            setContent {
                MxTTheme {
                    WriteBand(
                        title = "KFTARX",
                        what = "KFTARX",
                        target = draftTarget(327),
                        onWrite = {},
                    )
                }
            }
            val b = onNode(hasText("Write KFTARX to Rev. 327") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            naturalButtonWidth = b.right - b.left
        }

        // Now render inside an 1100 x 800 window with a 248 dp rail and wide multi-map title + options.
        runDesktopComposeUiTest(width = 1100, height = 800) {
            setContent {
                MxTTheme {
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.width(248.dp).fillMaxHeight())
                        Box(Modifier.weight(1f).padding(horizontal = 24.dp, vertical = 16.dp)) {
                            WriteBand(
                                title = "KFMIOP · KFMIRL · KFZWOP · KFZWOP2 · KFZW · KFZW2",
                                what = "KFTARX",
                                target = draftTarget(327),
                                onWrite = {},
                                modifier = Modifier.testTag("wide-band"),
                                values = listOf(
                                    WriteBandValue("E0 in Rev. 327", "0.2400", "0.0630", "ms/%"),
                                    WriteBandValue("E100 in Rev. 327", "0.3750", "0.0985", "ms/%"),
                                ),
                                options = {
                                    TqPicker(
                                        options = listOf("Map switch 1", "Map switch 2"),
                                        selected = "Map switch 2",
                                        onSelect = {},
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = false, onCheckedChange = {})
                                        Text("All 10 map switches")
                                    }
                                    TqOutlineButton("Write FWFTBRTA to Rev. 327", onClick = {}, size = TqButtonSize.MEDIUM)
                                    TqOutlineButton("Write KFLDRL to Rev. 327", onClick = {}, size = TqButtonSize.MEDIUM)
                                },
                            )
                        }
                    }
                }
            }
            val bandBounds = onNodeWithTag("wide-band").fetchSemanticsNode().boundsInRoot
            val btnBounds = onNode(hasText("Write KFTARX to Rev. 327") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            val actualButtonWidth = btnBounds.right - btnBounds.left

            assertTrue(
                btnBounds.right <= bandBounds.right,
                "write button must stay inside band right edge (${btnBounds.right} <= ${bandBounds.right})",
            )
            assertTrue(
                btnBounds.left >= bandBounds.left,
                "write button must stay inside band left edge (${btnBounds.left} >= ${bandBounds.left})",
            )
            assertTrue(
                actualButtonWidth >= naturalButtonWidth - 1f,
                "write button must not be crushed or ellipsized (actual=$actualButtonWidth, natural=$naturalButtonWidth)",
            )
        }
    }

    @Test
    fun `pinned write band stays fixed while scrolling and last row clears the upward shadow`() = runDesktopComposeUiTest(
        width = 1100,
        height = 800,
    ) {
        var lastRowClicks = 0
        val scrollStateHolder = arrayOfNulls<androidx.compose.foundation.ScrollState>(1)
        setContent {
            MxTTheme {
                val scrollState = rememberScrollState()
                scrollStateHolder[0] = scrollState
                PageWithWriteBand(
                    scrollState = scrollState,
                    band = {
                        WriteBand(
                            title = "KFMIOP · KFMIRL · KFZWOP · KFZWOP2 · KFZW · KFZW2",
                            what = "6 maps",
                            target = draftTarget(327),
                            onWrite = {},
                            modifier = Modifier.testTag("pinned-band"),
                            options = {
                                TqPicker(
                                    options = listOf("Map switch 1", "Map switch 2"),
                                    selected = "Map switch 2",
                                    onSelect = {},
                                )
                                TqOutlineButton("Write FWFTBRTA to Rev. 327", onClick = {}, size = TqButtonSize.MEDIUM)
                                TqOutlineButton("Write KFLDRL to Rev. 327", onClick = {}, size = TqButtonSize.MEDIUM)
                            },
                        )
                    },
                ) {
                    repeat(30) { index ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .padding(horizontal = 16.dp)
                                .testTag("row-$index"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (index == 29) {
                                TqOutlineButton(
                                    text = "Row 29 action",
                                    onClick = { lastRowClicks++ },
                                    size = TqButtonSize.SMALL,
                                    modifier = Modifier.testTag("row-29-btn"),
                                )
                            } else {
                                Text("Calculator row $index")
                            }
                        }
                    }
                }
            }
        }

        val bandBefore = onNodeWithTag("pinned-band").fetchSemanticsNode().boundsInRoot
        val scrollState = scrollStateHolder[0]!!
        assertTrue(scrollState.maxValue > 0, "30 rows at 1100 x 800 must require scrolling")

        runOnUiThread {
            scrollState.dispatchRawDelta(scrollState.maxValue.toFloat())
        }
        waitForIdle()

        val bandAfter = onNodeWithTag("pinned-band").fetchSemanticsNode().boundsInRoot
        assertEquals(bandBefore.top, bandAfter.top, "pinned band must stay at the same Y position after scrolling")
        assertEquals(bandBefore.bottom, bandAfter.bottom, "pinned band bottom must stay fixed")

        val row0 = onNodeWithTag("row-0").fetchSemanticsNode().boundsInRoot
        assertTrue(row0.bottom <= 0f, "row-0 should have scrolled off-screen (bottom=${row0.bottom})")

        val row29 = onNodeWithTag("row-29").fetchSemanticsNode().boundsInRoot
        val shadowTop = bandAfter.top - WriteBandShadowHeight.value
        assertTrue(
            row29.bottom <= shadowTop + 0.5f,
            "last row bottom (${row29.bottom}) must end at or above the top of the ${WriteBandShadowHeight.value} dp shadow ($shadowTop; band top=${bandAfter.top})",
        )

        onNodeWithTag("row-29-btn").performClick()
        assertEquals(1, lastRowClicks)
    }

    @Test
    fun `nullable before omits arrow and before column while rendering afterLabel caption`() = runDesktopComposeUiTest(
        width = 1100,
        height = 200,
    ) {
        setContent {
            MxTTheme {
                WriteBand(
                    title = "KRKTE",
                    what = "KRKTE",
                    target = draftTarget(327),
                    onWrite = {},
                    values = listOf(
                        WriteBandValue(
                            label = "In Rev. 327",
                            before = null,
                            after = "0.0972",
                            unit = "ms/%",
                            afterLabel = "Calculated",
                        ),
                    ),
                )
            }
        }
        onNodeWithText("Calculated").assertExists()
        onNodeWithText("0.0972").assertExists()
        onNodeWithText("ms/%").assertExists()
        onNodeWithText("→").assertDoesNotExist()
        onNodeWithText("In Rev. 327").assertDoesNotExist()
    }

    @Test
    fun `before with afterLabel renders both kickers and arrow`() = runDesktopComposeUiTest(
        width = 1100,
        height = 200,
    ) {
        setContent {
            MxTTheme {
                WriteBand(
                    title = "KRKTE",
                    what = "KRKTE",
                    target = draftTarget(327),
                    onWrite = {},
                    values = listOf(
                        WriteBandValue(
                            label = "In Rev. 327",
                            before = "0.0258",
                            after = "0.0972",
                            unit = "ms/%",
                            change = "+277 %",
                            afterLabel = "Calculated",
                        ),
                    ),
                )
            }
        }
        onNodeWithText("In Rev. 327").assertExists()
        onNodeWithText("0.0258").assertExists()
        onNodeWithText("→").assertExists()
        onNodeWithText("Calculated").assertExists()
        onNodeWithText("0.0972").assertExists()
        onNodeWithText("ms/%").assertExists()
        onNodeWithText("+277 %").assertExists()
    }

    @Test
    fun `left controls stay mounted and clickable when target is Refused or reason is set`() = runDesktopComposeUiTest(
        width = 1100,
        height = 220,
    ) {
        var fitClicks = 0
        var target by mutableStateOf<WriteTarget>(WriteTarget.Refused("Create a draft to write"))
        var reason by mutableStateOf<String?>(null)
        setContent {
            MxTTheme {
                WriteBand(
                    title = "MLHFM",
                    what = "MLHFM",
                    target = target,
                    onWrite = {},
                    reason = reason,
                    controls = {
                        TqOutlineButton(
                            text = "Fit MLHFM",
                            onClick = { fitClicks++ },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("band-fit"),
                        )
                    },
                    options = {
                        TqOutlineButton(
                            text = "Hidden option",
                            onClick = {},
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("band-opt"),
                        )
                    },
                )
            }
        }
        onNodeWithTag("band-opt").assertDoesNotExist()
        onNodeWithTag("write-target-reason").assertExists()
        onNodeWithTag("band-fit").assertIsEnabled().performClick()
        assertEquals(1, fitClicks)
        onNode(hasText("Write MLHFM") and hasClickAction()).assertIsNotEnabled()

        target = draftTarget(8)
        reason = "MLHFM is not in this definition"
        waitForIdle()
        onNodeWithTag("band-opt").assertDoesNotExist()
        onNodeWithTag("band-fit").assertIsEnabled().performClick()
        assertEquals(2, fitClicks)
        onNode(hasText("Write MLHFM to Rev. 8") and hasClickAction()).assertIsNotEnabled()
    }

    @Test
    fun `at 1100 px with rail left controls and status wrap without clipping write button`() {
        var naturalButtonWidth = 0f
        runDesktopComposeUiTest(width = 1100, height = 120) {
            setContent {
                MxTTheme {
                    WriteBand(
                        title = "MLHFM",
                        what = "MLHFM",
                        target = draftTarget(327),
                        onWrite = {},
                    )
                }
            }
            val b = onNode(hasText("Write MLHFM to Rev. 327") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            naturalButtonWidth = b.right - b.left
        }

        runDesktopComposeUiTest(width = 1100, height = 800) {
            setContent {
                MxTTheme {
                    Row(Modifier.fillMaxSize()) {
                        Box(Modifier.width(248.dp).fillMaxHeight())
                        Box(Modifier.weight(1f).padding(horizontal = 24.dp, vertical = 16.dp)) {
                            WriteBand(
                                title = "MLHFM",
                                what = "MLHFM",
                                target = draftTarget(327),
                                onWrite = {},
                                status = BinWriteStatus.Success,
                                modifier = Modifier.testTag("mlhfm-band"),
                                controls = {
                                    Text("Polynomial fit")
                                    TqOutlineButton("−", onClick = {}, size = TqButtonSize.SMALL)
                                    Text("6")
                                    TqOutlineButton("+", onClick = {}, size = TqButtonSize.SMALL)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = false, onCheckedChange = {})
                                        Text("Monotone")
                                    }
                                    TqOutlineButton("Fit MLHFM", onClick = {}, size = TqButtonSize.MEDIUM)
                                },
                            )
                        }
                    }
                }
            }
            val bandBounds = onNodeWithTag("mlhfm-band").fetchSemanticsNode().boundsInRoot
            val btnBounds = onNode(hasText("Write MLHFM to Rev. 327") and hasClickAction()).fetchSemanticsNode().boundsInRoot
            val actualButtonWidth = btnBounds.right - btnBounds.left

            assertTrue(btnBounds.right <= bandBounds.right, "write button right must stay inside band (${btnBounds.right} <= ${bandBounds.right})")
            assertTrue(btnBounds.left >= bandBounds.left, "write button left must stay inside band (${btnBounds.left} >= ${bandBounds.left})")
            assertTrue(actualButtonWidth >= naturalButtonWidth - 1f, "write button must not be crushed ($actualButtonWidth vs $naturalButtonWidth)")
        }
    }

    @Test
    fun `at 1100 px with rail a write status moves no control and no button (issue 370)`() = runDesktopComposeUiTest(
        width = 1100,
        height = 800,
    ) {
        var status by mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle)
        val longReason = "Refusing to write 'MLHFM': its 1024 bytes at 0x14254 run outside the 82616-byte BIN, " +
            "so nothing was written. Load the BIN this definition was made for, then write again."
        setContent {
            MxTTheme {
                Row(Modifier.fillMaxSize()) {
                    Box(Modifier.width(TqNavDefaults.Width).fillMaxHeight())
                    PageWithWriteBand(
                        modifier = Modifier.weight(1f),
                        band = {
                            WriteBand(
                                title = "MLHFM",
                                what = "MLHFM",
                                target = draftTarget(8),
                                onWrite = {},
                                status = status,
                                modifier = Modifier.testTag("band"),
                                controls = {
                                    PolynomialFitBandControls(
                                        prefix = "cl",
                                        degreeText = "6",
                                        enforceMonotone = false,
                                        fitEnabled = true,
                                        onDegreeChange = {},
                                        onStepDegree = {},
                                        onMonotoneChange = {},
                                        onFit = {},
                                    )
                                },
                            )
                        },
                    ) { Text("content") }
                }
            }
        }
        val writeButton = hasText("Write MLHFM to Rev. 8") and hasClickAction()
        fun bounds() = listOf("cl-poly-degree-dec", "cl-fit-monotone", "cl-fit-mlhfm")
            .map { onNodeWithTag(it).fetchSemanticsNode().boundsInRoot } + onNode(writeButton).fetchSemanticsNode().boundsInRoot
        val idle = bounds()

        for ((next, shown) in listOf(
            BinWriteStatus.Success to "Written successfully",
            BinWriteStatus.Error(longReason) to "Write failed: $longReason",
            BinWriteStatus.Blocked(longReason) to longReason,
        )) {
            status = next
            waitForIdle()
            assertEquals(idle, bounds(), "a control moved when the status became $next")
            val band = onNodeWithTag("band").fetchSemanticsNode().boundsInRoot
            val text = onNodeWithText(shown).fetchSemanticsNode()
            assertTrue(text.boundsInRoot.left >= band.left && text.boundsInRoot.right <= band.right, "status stays inside the band")
            val layouts = mutableListOf<TextLayoutResult>()
            text.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
            val layout = layouts.single()
            val last = layout.lineCount - 1
            assertEquals(shown.length, layout.getLineEnd(last, visibleEnd = true), "every character of the status is laid out")
            assertTrue(!layout.didOverflowHeight && !layout.isLineEllipsized(last), "status is readable in full")
        }

        status = BinWriteStatus.Idle
        waitForIdle()
        assertEquals(idle, bounds(), "a control moved when the status cleared")
    }
}
