package replay

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.model.EcuPlatform
import domain.model.me7.withMapSensorRange

/**
 * Compose interaction helpers for real-wiring replay tests.
 *
 * Test-tag dialects used by the two table components:
 *  - [ui.components.MapTable]: cells `"$prefix-cell-$row-$col"`, root `"$prefix-root"`
 *  - [ui.components.MapAxis]:  cells `"${prefix}_cell_${row}_${col}"`, root `"${prefix}_root"`
 *
 * Pass the full cell/root tag to these helpers.
 */
@OptIn(ExperimentalTestApi::class)
object ComposeInteractions {

    /** Enter a sensor range through the car settings seam for replays that begin on Torque & Timing. */
    fun ComposeUiTest.setMe7MapRange(value: String?) {
        val fixture = ReplayHarness.currentFixture()
        check(fixture.openCar?.family == EcuPlatform.ME7)
        fixture.settings.updateHardware { it.withMapSensorRange(value?.replace(',', '.')?.toDouble()) }
        waitForIdle()
    }

    /**
     * Edits one cell by test tag: click to select, click to enter edit mode, replace the
     * text, commit with Enter. Works for both MapTable and MapAxis cells.
     */
    fun ComposeUiTest.editCell(cellTag: String, text: String) {
        val rootTag = when {
            "-cell-" in cellTag -> "${cellTag.substringBefore("-cell-")}-root"
            "_cell_" in cellTag -> "${cellTag.substringBefore("_cell_")}_root"
            else -> null
        }
        if (rootTag != null) {
            runCatching { onNodeWithTag(rootTag).performScrollTo() }
            waitForIdle()
        }
        val cell = onNodeWithTag(cellTag)
        runCatching { cell.performScrollTo() }   // a wide table shows its last columns only once it is scrolled
        waitForIdle()
        cell.performClick()          // select
        waitForIdle()
        cell.performClick()          // enter edit mode
        waitForIdle()
        // The editor is a BasicTextField child of the tagged cell Box.
        val field = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cellTag)))
        field.performTextReplacement(text)
        // Enter bubbles to the table root's onPreviewKeyEvent, which commits the edit.
        field.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        // Some change notifications are debounced by ~100 ms.
        mainClock.advanceTimeBy(200)
        waitForIdle()
    }

    /** The write button of the write band tagged [bandTag]: the band's button carries no tag of its own. */
    fun bandWriteButton(bandTag: String): SemanticsMatcher =
        hasClickAction() and hasAnyAncestor(hasTestTag(bandTag)) and hasText("Write", substring = true)

    fun ComposeUiTest.clickBandWrite(bandTag: String) {
        onNode(bandWriteButton(bandTag)).performClick()
        waitForIdle()
    }

    /**
     * Pastes [text] into the table whose root has [rootTag]: selects the cell at [cellTag]
     * first, puts [text] on the AWT system clipboard and sends Ctrl+V to the root node.
     *
     * [clipboard] is the one the app under test was given: the machine's own is shared and absent headless.
     */
    fun ComposeUiTest.pasteBlock(clipboard: ClipboardManager, rootTag: String, cellTag: String, text: String) {
        onNodeWithTag(cellTag).performClick()   // select the anchor cell
        waitForIdle()
        clipboard.setText(AnnotatedString(text))
        onNodeWithTag(rootTag).performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        mainClock.advanceTimeBy(200)            // paste notifications are debounced
        waitForIdle()
    }

    /**
     * Clicks the write button with [buttonText], asserts the confirmation dialog shows
     * [dialogText], confirms with "Yes" and waits for the (synchronous) write to finish.
     */
    fun ComposeUiTest.clickWriteAndConfirm(buttonText: String, dialogText: String) {
        onNodeWithText(buttonText).performClick()
        waitForIdle()
        onNodeWithText(dialogText).assertExists()
        onNodeWithText("Yes").performClick()
        waitForIdle()
    }
}
