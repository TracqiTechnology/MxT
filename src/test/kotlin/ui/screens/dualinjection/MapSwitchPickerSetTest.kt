package ui.screens.dualinjection

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import ui.components.MapSwitchPicker
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** The shared picker's form that ticks several switches. */
@OptIn(ExperimentalTestApi::class)
class MapSwitchPickerSetTest {

    @Test
    fun `the label names one switch or lists several`() = runDesktopComposeUiTest(width = 800, height = 400) {
        var selected by mutableStateOf(setOf(2))
        setContent {
            MxTTheme {
                MapSwitchPicker((0..9).toList(), selected, all = false, onSelect = {}, onAll = {}, allLabel = "All 10 map switches")
            }
        }
        onNodeWithTag("map-switch-picker").assertTextContains("Map switch 2")
        selected = setOf(4, 2)
        waitForIdle()
        onNodeWithTag("map-switch-picker").assertTextContains("Map switches 2, 4")
    }

    @Test
    fun `ticking adds and removes a switch and the last tick stays`() = runDesktopComposeUiTest(width = 800, height = 600) {
        var selected by mutableStateOf(setOf(2))
        val picks = mutableListOf<Set<Int>>()
        setContent {
            MxTTheme {
                MapSwitchPicker(
                    (0..4).toList(), selected, all = false,
                    onSelect = { picks += it; selected = it }, onAll = {}, allLabel = "All 5 map switches",
                )
            }
        }
        onNodeWithTag("map-switch-picker").performClick()
        waitForIdle()
        onNodeWithTag("map-switch-option-2").assertIsSelected()
        onNodeWithTag("map-switch-option-4").assertIsNotSelected().performClick()
        waitForIdle()
        // The menu stays open for the next tick.
        onNodeWithTag("map-switch-option-4").assertIsSelected()
        onNodeWithTag("map-switch-option-2").performClick()
        waitForIdle()
        onNodeWithTag("map-switch-option-4").performClick()
        waitForIdle()

        assertEquals(listOf(setOf(2, 4), setOf(4)), picks)
        onNodeWithTag("map-switch-option-4").assertIsSelected()
    }
}
