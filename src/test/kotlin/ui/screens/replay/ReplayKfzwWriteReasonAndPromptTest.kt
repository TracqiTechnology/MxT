package ui.screens.replay

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import org.junit.jupiter.api.Tag
import androidx.compose.ui.test.runComposeUiTest
import support.Med17RealWiringTestBase
import support.nodeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15 / A1 + B3(i) on the 404E KFZW screen, through the app's real wiring.
 *
 * A1: a write the writer refuses must show the writer's actual reason on
 * screen (selectable, persistent), not the bare "Write failed", and must
 * leave the BIN byte-identical.
 *
 * B3(i): a write that changes the KFZW load axis — raw storage 0x9D98D6,
 * which 68 XDF tables reference (grep mmedaddress="0x9D98D6" = 68) — must
 * first list the affected maps; Cancel leaves the BIN unchanged, Confirm
 * writes.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwWriteReasonAndPromptTest : Med17RealWiringTestBase() {

    @Test
    fun refusedWriteShowsRealReasonPersistsAndLeavesBinUntouched() {
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()

            // Edit one KFZW ignition cell to a value the 8-bit signed storage
            // (eq X*0.75, hand max = 127 * 0.75 = 95.25) cannot encode.
            val cell = onNodeWithTag("kfzw-input_cell_0_0")
            cell.performClick()
            waitForIdle()
            cell.performClick()
            waitForIdle()
            onNode(hasSetTextAction()).performTextReplacement("500")
            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            onNodeWithTag("kfzw-write-button").performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()

            // The writer's real reason, not the bare legacy text.
            val text = nodeText("kfzw-write-status")
            assertTrue(
                text.contains("outside 8-bit signed range"),
                "status must carry the writer's refusal reason, got: $text"
            )

            // Persistence: the error must survive the old 3-second auto-reset.
            mainClock.advanceTimeBy(4000)
            waitForIdle()
            assertTrue(
                nodeText("kfzw-write-status").contains("outside 8-bit signed range"),
                "error status must persist until the next write attempt"
            )
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    @Test
    fun sharedAxisEditPromptsListsSharersAndCancelLeavesBinUntouched() {
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()

            // Edit the last load breakpoint (16-point axis, native 10..260)
            // to 300 — strictly increasing, so the UI accepts it.
            val cell = onNodeWithTag("kfzw-input-x_cell_0_15")
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            onNode(hasSetTextAction()).performTextReplacement("300")
            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            onNodeWithTag("kfzw-write-button").performClick()
            waitForIdle()

            // The prompt lists the other sharers of the axis storage.
            onNodeWithTag("shared-axis-warning").assertExists()
            val warning = nodeText("shared-axis-warning")
            val count = Regex("by (\\d+) other").find(warning)?.groupValues?.get(1)?.toInt() ?: 0
            assertTrue(count >= 60, "expected >= 60 affected maps, prompt said: $warning")
            val list = nodeText("shared-axis-affected-list")
            assertTrue(
                list.contains("Ignition special valve lift x rlzwgru_w(%)") &&
                    list.contains("Ignition closed charge flap x rlzwgru_w(%)"),
                "affected list must name known sharers of 0x9D98D6; got: ${list.take(300)}"
            )

            // Cancel: BIN untouched.
            onNodeWithText("No").performClick()
            waitForIdle()
        }
        assertEquals(preWriteHash, sha256(tempBinFile), "cancelling the shared-axis prompt must not write")

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()
            val cell = onNodeWithTag("kfzw-input-x_cell_0_15")
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            onNode(hasSetTextAction()).performTextReplacement("300")
            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            onNodeWithTag("kfzw-write-button").performClick()
            waitForIdle()
            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            assertTrue(
                nodeText("kfzw-write-status").contains("Written successfully"),
                "confirming the prompt must write"
            )
        }
        assertTrue(sha256(tempBinFile) != preWriteHash, "confirmed write must change the BIN")
    }
}
