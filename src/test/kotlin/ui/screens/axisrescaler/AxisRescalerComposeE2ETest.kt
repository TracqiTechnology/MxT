package ui.screens.axisrescaler

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import domain.math.map.Map3d
import kotlin.test.Test
import support.runComposeUiTest

@OptIn(ExperimentalTestApi::class)
class AxisRescalerComposeE2ETest {

    @Test
    fun editingOutputAxisAndRescalingRendersExactInterpolatedValues() = runComposeUiTest {
        setContent {
            AxisRescalerScreen(
                preloadedMap = Map3d(
                    xAxis = arrayOf(10.0, 20.0, 30.0),
                    yAxis = arrayOf(1000.0, 2000.0, 3000.0),
                    zAxis = arrayOf(
                        arrayOf(1.0, 2.0, 3.0),
                        arrayOf(4.0, 5.0, 6.0),
                        arrayOf(7.0, 8.0, 9.0)
                    )
                )
            )
        }

        val outputMiddleX = onNodeWithTag("axis-output-x_cell_0_1")
        outputMiddleX.performClick()
        outputMiddleX.performClick()
        val activeEditor = onNode(hasSetTextAction() and isFocused())
        activeEditor.performTextReplacement("15")
        activeEditor.performKeyInput { pressKey(Key.Enter) }
        mainClock.advanceTimeBy(200) // MapAxis commits after a 100 ms debounce
        waitForIdle()

        onNodeWithTag("axis-output-map-cell-0-1").assertTextEquals("1.5")
        onNodeWithTag("axis-output-map-cell-1-1").assertTextEquals("4.5")
        onNodeWithTag("axis-output-map-cell-2-1").assertTextEquals("7.5")
    }

    @Test
    fun editingOutputYAxisAndRescalingRendersExactInterpolatedValues() = runComposeUiTest {
        setContent {
            AxisRescalerScreen(
                preloadedMap = Map3d(
                    xAxis = arrayOf(10.0, 20.0, 30.0),
                    yAxis = arrayOf(1000.0, 2000.0, 3000.0),
                    zAxis = arrayOf(
                        arrayOf(1.0, 2.0, 3.0),
                        arrayOf(4.0, 5.0, 6.0),
                        arrayOf(7.0, 8.0, 9.0)
                    )
                )
            )
        }

        val outputMiddleY = onNodeWithTag("axis-output-y_cell_0_1")
        outputMiddleY.performClick()
        outputMiddleY.performClick()
        val activeEditor = onNode(hasSetTextAction() and isFocused())
        activeEditor.performTextReplacement("1500")
        activeEditor.performKeyInput { pressKey(Key.Enter) }
        mainClock.advanceTimeBy(200) // MapAxis commits after a 100 ms debounce
        waitForIdle()

        onNodeWithTag("axis-output-map-cell-1-0").assertTextEquals("2.5")
        onNodeWithTag("axis-output-map-cell-1-1").assertTextEquals("3.5")
        onNodeWithTag("axis-output-map-cell-1-2").assertTextEquals("4.5")
    }

    @Test
    fun pastingFullTsvMapWithAxesIntoCellZeroZeroImportsAxesAndValues() = runComposeUiTest {
        val clipboard = InMemoryClipboard().also {
            it.setText(AnnotatedString("\t50\t100\t150\t200\n500\t10\t12\t14\t16\n900\t20\t22\t24\t26"))
        }
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                AxisRescalerScreen(
                    preloadedMap = Map3d(
                        xAxis = arrayOf(10.0, 20.0, 30.0),
                        yAxis = arrayOf(1000.0, 2000.0, 3000.0),
                        zAxis = arrayOf(
                            arrayOf(1.0, 2.0, 3.0),
                            arrayOf(4.0, 5.0, 6.0),
                            arrayOf(7.0, 8.0, 9.0)
                        )
                    )
                )
            }
        }

        onNodeWithTag("axis-input-map-cell-0-0").performClick()
        waitForIdle()
        onNodeWithTag("axis-input-map-root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        mainClock.advanceTimeBy(300)
        waitForIdle()

        onNodeWithTag("axis-input-map-error").assertDoesNotExist()
        onNodeWithTag("axis-input-rows").assertTextContains("2")
        onNodeWithTag("axis-input-cols").assertTextContains("4")
        onNodeWithTag("axis-input-x_cell_0_0").assertTextEquals("50.00")
        onNodeWithTag("axis-input-x_cell_0_3").assertTextEquals("200.00")
        onNodeWithTag("axis-input-y_cell_0_0").assertTextEquals("500.00")
        onNodeWithTag("axis-input-y_cell_0_1").assertTextEquals("900.00")
        onNodeWithTag("axis-output-x_cell_0_0").assertTextEquals("50.00")
        // The new axes of a pasted map are its own, at its own size.
        onNodeWithTag("axis-output-x_cell_0_2").assertTextEquals("150.00")
        onNodeWithTag("axis-output-x_cell_0_3").assertTextEquals("200.00")
        onNodeWithTag("axis-output-y_cell_0_0").assertTextEquals("500.00")
        onNodeWithTag("axis-output-y_cell_0_1").assertTextEquals("900.00")
        onNodeWithTag("axis-output-y_cell_0_2").assertDoesNotExist()
        onNodeWithTag("axis-input-map-cell-0-0").assertTextEquals("10")
        onNodeWithTag("axis-input-map-cell-1-3").assertTextEquals("26")
    }

    @Test
    fun pastingOversizedTsvMapAboveMaxDimensionRefusesWithValidationError() = runComposeUiTest {
        val oversizedTsv = buildString {
            appendLine("\t10\t20")
            for (r in 1..55) {
                appendLine("${r * 100}\t1.0\t2.0")
            }
        }
        val clipboard = InMemoryClipboard().also {
            it.setText(AnnotatedString(oversizedTsv))
        }
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                AxisRescalerScreen(
                    preloadedMap = Map3d(
                        xAxis = arrayOf(10.0, 20.0, 30.0),
                        yAxis = arrayOf(1000.0, 2000.0, 3000.0),
                        zAxis = arrayOf(
                            arrayOf(1.0, 2.0, 3.0),
                            arrayOf(4.0, 5.0, 6.0),
                            arrayOf(7.0, 8.0, 9.0)
                        )
                    )
                )
            }
        }

        onNodeWithTag("axis-input-map-cell-0-0").performClick()
        waitForIdle()
        onNodeWithTag("axis-input-map-root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        mainClock.advanceTimeBy(300)
        waitForIdle()

        onNodeWithTag("axis-input-map-error")
            .assertTextContains("exceeds maximum Axis Rescaler dimension", substring = true)
        onNodeWithTag("axis-input-rows").assertTextContains("3")
    }
}
