package ui.screens.axisrescaler

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import kotlin.test.Test
import support.runSkikoComposeUiTest

/**
 * Bug #20 near-miss guard: the labels name the mode the displayed cells were computed with. The result follows the
 * choice at once, so label and cells change together.
 */
@OptIn(ExperimentalTestApi::class)
class AxisRescalerEdgeLabelStalenessTest {

    @Test
    fun choosingTheSlopeChangesLabelAndCellsTogether() = runSkikoComposeUiTest(
        size = Size(1600f, 3000f)
    ) {
        val clipboard = InMemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) { AxisRescalerScreen() }
        }

        // 3×3 source map, X=[10,20,30], Y=[1000,2000,3000].
        val tsv = "\t10\t20\t30\n1000\t1\t2\t3\n2000\t4\t5\t6\n3000\t7\t8\t9"
        runOnIdle { clipboard.setText(AnnotatedString(tsv)) }
        onNodeWithTag("axis-paste-map").performClick()
        waitForIdle()
        onNodeWithTag("axis-rescaler-status").assertTextEquals("Pasted 3×3 source map")

        // Target X extends beyond the source range (30 → 40): 3 clamped cells.
        runOnIdle { clipboard.setText(AnnotatedString("10\t20\t40")) }
        onNodeWithTag("axis-output-x_cell_0_0").performScrollTo().performClick()
        onNodeWithTag("axis-output-x_root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        mainClock.advanceTimeBy(200) // MapAxis paste debounce is 100 ms
        waitForIdle()

        onNodeWithTag("axis-rescaler-status").assert(hasText("3 clamped", substring = true))
        val chip = { label: String -> hasTestTag("axis-edge-chip").and(hasAnyDescendant(hasText(label))) }
        onNode(chip("Clamped:")).assertExists()
        onNodeWithTag("axis-clamp-message").assertExists()
        onNodeWithTag("axis-output-map-cell-0-2").assertTextEquals("3")

        // Row 0 steps 1 per 10 of load, so 40 holds 4 once the slope is followed.
        onNodeWithTag("axis-past-slope").performScrollTo().performClick()
        waitForIdle()

        onNodeWithTag("axis-rescaler-status").assert(hasText("3 extrapolated", substring = true))
        onNode(chip("Extrapolated:")).assertExists()
        onNode(chip("Clamped:")).assertDoesNotExist()
        onNodeWithTag("axis-clamp-message").assertDoesNotExist()
        onNodeWithTag("axis-extrapolate-message").assertExists()
        onNodeWithTag("axis-output-map-cell-0-2").assertTextEquals("4")
    }
}
