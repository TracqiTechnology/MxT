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
 * Bug #20 near-miss guard: the result labeling must derive from the mode the
 * displayed grid was actually computed with (result.edgeMode), never from the
 * live switch state. Toggling "Extrapolate linearly" WITHOUT clicking Rescale
 * again must not relabel a grid computed under CLAMP — relabeling clamped
 * cells "Extrapolated" is the exact dishonesty this bug is about.
 */
@OptIn(ExperimentalTestApi::class)
class AxisRescalerEdgeLabelStalenessTest {

    @Test
    fun togglingSwitchWithoutRescaleDoesNotRelabelClampedResult() = runSkikoComposeUiTest(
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

        onNodeWithTag("axis-output-rows").performTextReplacement("3")
        onNodeWithTag("axis-output-cols").performTextReplacement("3")
        waitForIdle()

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

        // Rescale with the switch OFF: the grid is computed under CLAMP.
        onNodeWithTag("axis-rescale").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("axis-rescaler-status").assert(hasText("3 clamped", substring = true))
        val clampedChip = hasTestTag("axis-edge-chip")
            .and(hasAnyDescendant(hasText("Clamped:")))
        onNode(clampedChip).assertExists()
        onNodeWithTag("axis-clamp-message").assertExists()

        // Toggle the switch WITHOUT clicking Rescale: the displayed grid is
        // still the CLAMP result and must stay labeled "Clamped".
        onNodeWithTag("axis-extrapolate-switch").performScrollTo().performClick()
        waitForIdle()

        onNode(clampedChip).assertExists()
        onNodeWithTag("axis-clamp-message").assertExists()
        onNodeWithTag("axis-extrapolate-message").assertDoesNotExist()
    }
}
