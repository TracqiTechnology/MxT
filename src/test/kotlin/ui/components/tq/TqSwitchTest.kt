package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ui.theme.MxTTheme
import ui.theme.TqTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TqSwitchTest {
    @Test
    fun `switch announces its state and toggles by click Space and Enter`() = runDesktopComposeUiTest {
        val checked = mutableStateOf(false)
        setContent {
            MxTTheme {
                Row {
                    BasicTextField("before", {}, Modifier.testTag("before"), singleLine = true)
                    TqSwitch(checked.value, { checked.value = it }, Modifier.testTag("switch"))
                }
            }
        }

        val switch = onNodeWithTag("switch")
        switch.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertIsOff()
        switch.performClick().assertIsOn()
        val field = onNodeWithTag("before")
        field.performClick()
        field.performKeyInput { pressKey(Key.Tab) }
        switch.assertIsFocused()
        switch.performKeyInput { pressKey(Key.Spacebar) }
        switch.assertIsOff()
        switch.performKeyInput { pressKey(Key.Enter) }
        switch.assertIsOn()
    }

    @Test
    fun `changed track edge and focus ring draw in both themes and disabled fades the control`() {
        for (dark in listOf(true, false)) {
            runDesktopComposeUiTest(width = 350, height = 90) {
                val checked = mutableStateOf(false)
                val enabled = mutableStateOf(true)
                setContent {
                    MxTTheme(darkTheme = dark) {
                        Row(Modifier.background(TqTheme.colors.plate1).padding(8.dp)) {
                            BasicTextField("before", {}, Modifier.testTag("before"), singleLine = true)
                            Box {
                                TqSwitch(
                                    checked.value,
                                    { checked.value = it },
                                    Modifier.testTag("switch"),
                                    enabled = enabled.value,
                                    changed = true,
                                )
                            }
                        }
                    }
                }
                val switch = onNodeWithTag("switch")
                val field = onNodeWithTag("before")
                field.performClick()
                field.performKeyInput { pressKey(Key.Tab) }
                switch.assertIsFocused()
                val pixels = switch.captureToImage().toPixelMap()
                val stroke = if (dark) Color(0xFFF9B925) else Color(0xFFC98A00)
                val focus = if (dark) Color(0xFFF7F3FF) else Color(0xFF15121D)
                val plate = if (dark) Color(0xFF0E0B18) else Color.White
                fun assertColor(expected: Color, actual: Color) {
                    assertTrue(abs(expected.red - actual.red) < 0.06f)
                    assertTrue(abs(expected.green - actual.green) < 0.06f)
                    assertTrue(abs(expected.blue - actual.blue) < 0.06f)
                }
                assertColor(stroke, pixels[22, 10])
                assertColor(focus, pixels[22, 6])

                runOnIdle { enabled.value = false }
                switch.assertIsNotEnabled()
                switch.performTouchInput { click() }
                switch.assertIsOff()
                val faded = switch.captureToImage().toPixelMap()
                assertColor(Color(
                    plate.red * 0.55f + stroke.red * 0.45f,
                    plate.green * 0.55f + stroke.green * 0.45f,
                    plate.blue * 0.55f + stroke.blue * 0.45f,
                ), faded[22, 10])
                assertColor(plate, faded[22, 6])
            }
        }
    }
}
