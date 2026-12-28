package ui.screens.replay

import replay.clickPageWrite
import replay.pageWriteLabel
import replay.pageWriteButton
import replay.pageWriteMatcher
import replay.pageStatus
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.project.draft.DraftCar
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.torquetiming.TorqueTimingScreen
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The KFZW screen's write rows (404E, real wiring) with a write error showing and then no open
 * draft: the reason beside the disabled Write button ("Open the draft Rev. 2 to write") must stay
 * readable and must not grow the row. A write error stays until the next write, so a refused write
 * followed by Finish shows both at once. Checked at 1024x768 and 1100x800, dark and light.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwErrorAndNoDraftLayoutTest : Med17RealWiringTestBase() {

    private val switch0 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    private val switch1 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"

    private fun finishDraft() {
        val car = fixture.openCar!!
        fixture.drafts.finish(DraftCar(car.id, fixture.store.carDir(car.id)), "Layout check")
    }

    private fun ComposeUiTest.writeRowHeight(): Int =
        pageWriteButton().fetchSemanticsNode().layoutInfo.parentInfo!!.height

    /** The Write row at 001cebb with the error showing: the 48 px of the button's row (test windows are density 1). */
    private val normalRowPx = 48

    private fun ComposeUiTest.assertReasonReadable(rowBefore: Int, rowAfter: Int, what: String) {
        val note = onNodeWithTag("write-target-reason").fetchSemanticsNode()
        // A readable reason is one or two lines of a few hundred px; 0 px wide is one character per line.
        assertTrue(
            note.size.width >= 100 && note.size.height <= 40,
            "$what: the no-draft reason is ${note.size.width} px wide and ${note.size.height} px tall"
        )
        assertTrue(
            rowAfter <= maxOf(rowBefore, normalRowPx),
            "$what: the write row grew from $rowBefore to $rowAfter px (normal $normalRowPx px)"
        )
    }

    /** [inShell]: the screen as the user has it, inside the car shell with its navigation rail (less width than the bare screen). */
    private fun refusedWriteThenFinish(width: Int, height: Int, darkTheme: Boolean, inShell: Boolean = false) {
        runDesktopComposeUiTest(width = width, height = height) {
            setFixtureContent {
                MxTTheme(darkTheme = darkTheme) {
                    if (inShell) {
                        val navigation = androidx.compose.runtime.remember {
                            NavigationState().also { it.openStep(CalibrationStepId.TORQUE_TIMING, "KFZW") }
                        }
                        MxTApp(navigation)
                    } else {
                        ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW)
                    }
                }
            }
            waitForIdle()
            if (inShell) waitUntil(timeoutMillis = 60_000) { onAllNodesWithTag("kfzw-calculated-cell-0-0").fetchSemanticsNodes().isNotEmpty() }
            // One ignition cell the 8-bit signed storage (hand max 127 * 0.75 = 95.25) cannot encode.
            val cell = onNodeWithTag("kfzw-calculated-cell-0-0")
            onNodeWithTag("torque-timing-map-plate").performScrollTo()
            cell.performScrollTo()
            cell.performClick()
            waitForIdle()
            cell.performClick()
            waitForIdle()
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performTextReplacement("500")
            onNode(hasSetTextAction() and androidx.compose.ui.test.isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()
            assertEquals("Write KFZW to Rev. 1", pageWriteLabel())
            clickPageWrite()
            onNode(hasTestTag("write-confirm-yes") and hasText("Yes")).performClick()
            waitForIdle()
            assertTrue(pageStatus().contains("outside 8-bit signed range"), "the refused write's reason is showing")
            val rowBefore = writeRowHeight()

            finishDraft()
            fixture.openDraft()
            fixture.controller.openRevision(1)
            waitForIdle()
            mainClock.advanceTimeBy(500)
            waitForIdle()
            assertTrue(pageStatus().contains("outside 8-bit signed range"), "the error stays after Finish")
            assertReasonReadable(rowBefore, writeRowHeight(), "KFZW write row ${width}x$height dark=$darkTheme shell=$inShell")
            saveScreenshot("kfzw_write_error_no_draft_${if (inShell) "shell_" else ""}${width}x${height}_${if (darkTheme) "dark" else "light"}.png")
        }
    }

    /** With MXT_SCREENSHOT_DIR set, the window as it is now is saved there (evidence for the pull request). */
    private fun ComposeUiTest.saveScreenshot(name: String) {
        val dir = System.getenv("MXT_SCREENSHOT_DIR") ?: return
        java.io.File(dir).mkdirs()
        javax.imageio.ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", java.io.File(dir, name))
    }

    private fun enterDs1MultiSwitchMode() {
        val defs = fixture.defs
        selectMap(CalibrationMapSlot.KFMIOP, defs.first { it.tableName == "Maximum engine torque" })
        fixture.calibration.replaceAllKfzwSwitchMaps(
            listOf(
                defs.first { it.tableName == switch0 },
                defs.first { it.tableName == switch1 },
            )
        )
    }

    /**
     * DS1 multi-switch mode with no open draft (R0 is shown): the Write row holds the reason without
     * growing. The switch-maps card cannot show an error and no draft at once: a write status is
     * dropped when the BIN changes, which is what leaves the draft, and Finish restarts the screen in
     * plain KFZW mode. The card also keeps its reason under the button, not in the row beside the status.
     */
    private fun switchRowWithNoDraft(width: Int, height: Int, darkTheme: Boolean) {
        enterDs1MultiSwitchMode()
        runDesktopComposeUiTest(width = width, height = height) {
            setFixtureContent { MxTTheme(darkTheme = darkTheme) { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) } }
            waitForIdle()
            pageWriteButton().assertDoesNotExist()
            val car = fixture.openCar!!
            fixture.controller.setWorkingBin(fixture.store.revisionBin(car.id, 0))
            // Changing the BIN drops the DS1 setup; the user's setup is applied again.
            enterDs1MultiSwitchMode()
            waitUntil(timeoutMillis = 30_000) { onAllNodes(pageWriteMatcher).fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            mainClock.advanceTimeBy(500)
            waitForIdle()
            assertReasonReadable(normalRowPx, writeRowHeight(), "switch-maps write row ${width}x$height dark=$darkTheme")
        }
    }

    @Test fun `refused write then Finish 1024x768 dark`() = refusedWriteThenFinish(1024, 768, true)
    @Test fun `refused write then Finish 1024x768 light`() = refusedWriteThenFinish(1024, 768, false)
    @Test fun `refused write then Finish 1100x800 dark`() = refusedWriteThenFinish(1100, 800, true)
    @Test fun `refused write then Finish 1100x800 light`() = refusedWriteThenFinish(1100, 800, false)

    @Test fun `in the car shell refused write then Finish 1024x768 dark`() = refusedWriteThenFinish(1024, 768, true, inShell = true)
    @Test fun `in the car shell refused write then Finish 1024x768 light`() = refusedWriteThenFinish(1024, 768, false, inShell = true)
    @Test fun `in the car shell refused write then Finish 1100x800 dark`() = refusedWriteThenFinish(1100, 800, true, inShell = true)
    @Test fun `in the car shell refused write then Finish 1100x800 light`() = refusedWriteThenFinish(1100, 800, false, inShell = true)

    @Test fun `switch maps write row with no draft 1024x768 dark`() = switchRowWithNoDraft(1024, 768, true)
    @Test fun `switch maps write row with no draft 1100x800 light`() = switchRowWithNoDraft(1100, 800, false)
}
