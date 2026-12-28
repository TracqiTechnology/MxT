package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.model.EcuPlatform
import data.project.draft.DraftCar
import domain.session.CarFlowClosing
import domain.session.CarFlowHistory
import domain.session.FlowStop
import domain.session.StepStatus
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Rev Limit and Idle in the running app: the band, a first write, the draft's entry and the layouts. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class EngineSpeedReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun SkikoComposeUiTest.type(tag: String, text: String) {
        onNode(hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))))
            .performScrollTo().performTextReplacement(text)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.click(tag: String) {
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.await(what: String, text: String) {
        waitUntil(what, timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun SkikoComposeUiTest.button(text: String) = hasText(text) and hasClickAction()

    private fun SkikoComposeUiTest.save(name: String) {
        val folder = File("build/reports/engine-speed").apply { mkdirs() }
        // An open popup is a root of its own, over the page's.
        val image = onAllNodes(isRoot()).let { it[it.fetchSemanticsNodes().lastIndex] }.captureToImage()
        ImageIO.write(image.toAwtImage(), "png", File(folder, "$name.png"))
    }

    @Test
    fun `a rev limit typed in the app is written to Rev 1 and named as one change`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use { car ->
            val original = bin.readBytes()
            val draftCar = DraftCar(car.id, car.fixture.store.carDir(car.id))
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes, paint = true) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.REV_LIMIT)
                await("the page's rows", "Overspeed fault at")
                val rail = "rail-sub-Engine Speed"
                val revLimit = "step-REV_LIMIT"
                val idle = "step-IDLE"
                val blank = SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription)
                val written = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Written")
                val history = car.fixture.koin.get<CarFlowHistory>()
                waitUntil("the car scan", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    history.scans.value[car.id]?.settled == true
                }
                val before = history.scans.value.getValue(car.id)
                val settingsStops = setOf(FlowStop(CalibrationStepId.REV_LIMIT), FlowStop(CalibrationStepId.IDLE))
                fun assertQuietSettings() {
                    val flow = history.scans.value.getValue(car.id)
                    assertEquals(settingsStops.associateWith { StepStatus.NONE }, flow.stops.filterKeys { it in settingsStops })
                    val readyOutsideSettings =
                        flow.stops.count { (stop, status) -> stop !in settingsStops && status == StepStatus.READY }
                    assertEquals(readyOutsideSettings, flow.stops.values.count { it == StepStatus.READY })
                    assertEquals(before.card, flow.card)
                    for (tag in listOf(rail, revLimit, idle)) onNodeWithTag(tag).assert(blank)
                }
                assertQuietSettings()
                assertTrue(
                    onAllNodes(button("Write") and hasAnyAncestor(hasTestTag("rev-limit-page-write-band")))
                        .fetchSemanticsNodes().isEmpty(),
                    "At rest the band has no button",
                )
                assertNull(car.fixture.drafts.draftOf(draftCar))

                type("rev-limit-field", "6960")
                val write = button("Write 3 maps to Rev. 1")
                waitUntil("the write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(write and isEnabled()).fetchSemanticsNodes().size == 1
                }
                assertQuietSettings()
                onNode(write).performClick()
                await("the written state", "Written successfully")
                waitUntil("Engine Speed and Rev Limit are written", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasTestTag(rail) and written).fetchSemanticsNodes().size == 1 &&
                        onAllNodes(hasTestTag(revLimit) and written).fetchSemanticsNodes().size == 1
                }
                onNodeWithTag(idle).assert(blank)

                val draft = requireNotNull(car.fixture.drafts.draftOf(draftCar))
                assertEquals(1, draft.number)
                val after = draft.binFile.readBytes()
                assertEquals(
                    listOf(0x13B52, 0x13B53, 0x1630A, 0x1630B, 0x16312, 0x16313)
                        .filter { original[it] != after[it] },
                    SweepOracles.nonChecksumChangedOffsets(original, after),
                )
                assertContentEquals(original, car.fixture.store.revisionBin(car.id, 0).readBytes())
                waitUntil("the settings-only draft can finish", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    history.scans.value[car.id]?.closing == CarFlowClosing.Finish(1)
                }
                val finish = button("Finish Rev. 1") and isEnabled()
                onNode(finish and hasAnyAncestor(hasTestTag("rev-limit-page-write-band"))).assertExists()
                // Idle has no local write or outcome to put in its band.
                openStep(CalibrationStepId.IDLE)
                onNode(finish and hasAnyAncestor(hasTestTag("idle-page-write-band"))).assertIsDisplayed()
                save("repair-idle-finish")
                assertContentEquals(after, draft.binFile.readBytes())
                openStep(CalibrationStepId.REV_LIMIT)
                await("the draft's one change", "1 change")
                onNodeWithTag("draft-changes").performClick()
                await("the page's entry", "Rev limit: NMAX, NMAXOG, NMAXF")
                save("rev-limit-draft-entry")
            }
        }
    }

    @Test
    fun `both pages lay out at 1100, 1440 and 2000 in both themes`() {
        for (dark in listOf(true, false)) for (width in listOf(1100, 1440, 2000)) {
            LogsCar.install(EcuPlatform.ME7, bin, xdf).use {
                runReplayUiTest(size = Size(width.toFloat(), 1080f), testTimeout = 5.minutes, paint = true) {
                    val theme = if (dark) "dark" else "light"
                    val fixture = ReplayHarness.currentFixture()
                    setContent {
                        fixture.ProvideKoin {
                            MxTTheme(darkTheme = dark) {
                                CompositionLocalProvider(LocalFileChooser provides FakeFileChooser()) {
                                    MxTApp(remember { NavigationState() })
                                }
                            }
                        }
                    }
                    waitForIdle()
                    openStep(CalibrationStepId.REV_LIMIT)
                    await("the page's rows", "Overspeed fault at")
                    click("launch-switch")
                    type("launch-at-field", "4160")
                    click("cut-by-IGNITION")
                    type("rev-limit-field", "6800")
                    waitUntil("the write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        onAllNodes(hasText("maps to Rev. 1", substring = true) and hasClickAction() and isEnabled())
                            .fetchSemanticsNodes().size == 1
                    }
                    onNodeWithTag("ignition-warning").assertIsDisplayed()
                    onNodeWithTag("rev-limit-page-write-band").assertIsDisplayed()
                    assertInside(width, "launch-switch", "fuel-cut-field", "rev-limit-field", "rev-limit-page-write-band")
                    save("rev-limit-$width-$theme")

                    openStep(CalibrationStepId.IDLE)
                    await("the idle rows", "NFSM · in gear")
                    type("idle-raise-field", "50")
                    waitUntil("the write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        onAllNodes(hasText("2 maps to Rev. 1", substring = true) and hasClickAction() and isEnabled())
                            .fetchSemanticsNodes().size == 1
                    }
                    assertInside(width, "idle-raise-field", "idle-page-write-band")
                    save("idle-$width-$theme")
                }
            }
        }
    }

    private fun SkikoComposeUiTest.assertInside(width: Int, vararg tags: String) {
        tags.forEach { tag ->
            val bounds = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.width > 0 && bounds.right <= width, "$tag at $width: $bounds")
        }
    }

    @Test
    fun `the keyboard reaches the fields, the switch and the write button`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.REV_LIMIT)
                await("the page's rows", "Overspeed fault at")
                type("rev-limit-field", "6960")
                waitUntil("the write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(button("Write 3 maps to Rev. 1") and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(hasSetTextAction() and hasTestTag("rev-limit-field")).performClick()
                val reached = mutableSetOf<String>()
                repeat(14) {
                    onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                        node.config.getOrNull(SemanticsProperties.TestTag)?.let(reached::add)
                        node.config.getOrNull(SemanticsProperties.Text)?.forEach { reached += it.text }
                    }
                }
                listOf("fuel-cut-field", "overspeed-field", "launch-switch", "Write 3 maps to Rev. 1").forEach {
                    assertTrue(it in reached, "Tab never reached $it, only $reached")
                }
            }
        }
    }

    @Test
    fun `curves on different temperature axes are shown apart, with a warning`() {
        val text = xdf.readText(Charsets.ISO_8859_1)
        val nfsm = text.indexOf("<title>NFSM</title>")
        val address = text.indexOf("mmedaddress=\"0x18303\"", nfsm)
        val moved = File.createTempFile("own-axis-", ".xdf").apply { deleteOnExit() }
        moved.writeText(
            text.replaceRange(address, address + "mmedaddress=\"0x18303\"".length, "mmedaddress=\"0x18304\""),
            Charsets.ISO_8859_1,
        )
        LogsCar.install(EcuPlatform.ME7, bin, moved).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes, paint = true) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.IDLE)
                await("the warning", "Temperature axes differ")
                onNodeWithTag("idle-axes-differ").assertIsDisplayed()
                save("idle-axes-differ")
            }
        }
    }

    @Test
    fun `a zero dwell row stays on the page while the page says Torque`() {
        // Stock with KFTSRL's last row zeroed and FTOMN left as it is.
        val zeroed = File.createTempFile("zero-row-", ".bin").apply {
            deleteOnExit()
            writeBytes(bin.readBytes().apply { fill(0, 0x1A4C4, 0x1A4CE) })
        }
        LogsCar.install(EcuPlatform.ME7, zeroed, xdf).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.REV_LIMIT)
                await("the page's rows", "Overspeed fault at")
                onNodeWithTag("cut-by-TORQUE").assertIsSelected()
                onNodeWithTag("dwell-cell-8-0", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Test
    fun `other families have no Engine Speed entry`() {
        LogsCar.install(EcuPlatform.MOTRONIC, File("example/motronic/06A906018CG.bin"), File("example/motronic/06A906018CG.xdf")).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                assertTrue(
                    onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.TestTag, "rail-sub-Engine Speed"))
                        .fetchSemanticsNodes().isEmpty(),
                )
            }
        }
    }
}
