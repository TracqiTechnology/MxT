package ui.screens.dualinjection

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import data.project.draft.Draft
import data.project.draft.WriteTarget
import ui.components.MapSwitchPicker
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.resolveDefaultMapSwitch
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MapSwitchPickerTest {

    private fun draftTarget(number: Int = 3): WriteTarget.ToDraft = WriteTarget.ToDraft(
        Draft(
            carId = "car-med17",
            number = number,
            parent = (number - 1).coerceAtLeast(1),
            binFile = File("R$number.bin"),
            createdAt = Instant.EPOCH,
        ),
    )

    @Test
    fun `empty switch list emits no picker or all checkbox`() = runDesktopComposeUiTest(
        width = 800,
        height = 160,
    ) {
        setContent {
            MxTTheme {
                MapSwitchPicker(
                    switches = emptyList(),
                    selected = 0,
                    all = false,
                    onSelect = {},
                    onAll = {},
                    allLabel = "All 10 map switches",
                )
            }
        }
        onNodeWithTag("map-switch-picker").assertDoesNotExist()
        onNodeWithTag("map-switch-all").assertDoesNotExist()
        onNodeWithText("All 10 map switches").assertDoesNotExist()
    }

    @Test
    fun `selecting a switch invokes onSelect and closes menu`() = runDesktopComposeUiTest(
        width = 800,
        height = 480,
    ) {
        var selected by mutableStateOf(2)
        val picks = mutableListOf<Int>()
        setContent {
            MxTTheme {
                MapSwitchPicker(
                    switches = (0..9).toList(),
                    selected = selected,
                    all = false,
                    onSelect = {
                        picks += it
                        selected = it
                    },
                    onAll = {},
                    allLabel = "All 10 map switches",
                )
            }
        }

        onNodeWithTag("map-switch-picker").assertIsEnabled()
        onNodeWithText("Map switch 2").assertExists()
        onNodeWithText("All 10 map switches").assertExists()

        onNodeWithTag("map-switch-picker").performClick()
        waitForIdle()
        onNodeWithTag("map-switch-option-7").assertExists().performClick()
        waitForIdle()

        assertEquals(listOf(7), picks)
        onNodeWithText("Map switch 7").assertExists()
        onNodeWithTag("map-switch-option-7").assertDoesNotExist()
    }

    @Test
    fun `toggling all disables single-switch picker and untoggling re-enables it`() = runDesktopComposeUiTest(
        width = 800,
        height = 300,
    ) {
        var all by mutableStateOf(false)
        val allEvents = mutableListOf<Boolean>()
        setContent {
            MxTTheme {
                MapSwitchPicker(
                    switches = (0..9).toList(),
                    selected = 2,
                    all = all,
                    onSelect = {},
                    onAll = {
                        allEvents += it
                        all = it
                    },
                    allLabel = "All 63 tables",
                )
            }
        }

        onNodeWithTag("map-switch-all")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
            .performClick()
        waitForIdle()

        assertEquals(listOf(true), allEvents)
        onNodeWithTag("map-switch-all")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
        onNodeWithTag("map-switch-picker").assertIsNotEnabled()
        onNodeWithTag("map-switch-picker").performClick()
        waitForIdle()
        onNodeWithTag("map-switch-option-0").assertDoesNotExist()

        onNodeWithTag("map-switch-all").performClick()
        waitForIdle()
        assertEquals(listOf(true, false), allEvents)
        onNodeWithTag("map-switch-picker").assertIsEnabled()
    }

    @Test
    fun `keyboard focus and space toggle all checkbox`() = runDesktopComposeUiTest(
        width = 800,
        height = 200,
    ) {
        var all by mutableStateOf(false)
        setContent {
            MxTTheme {
                MapSwitchPicker(
                    switches = listOf(0, 1, 2),
                    selected = 1,
                    all = all,
                    onSelect = {},
                    onAll = { all = it },
                    allLabel = "All 3 map switches",
                )
            }
        }

        onNodeWithTag("map-switch-all").requestFocus()
        waitForIdle()
        onNodeWithTag("map-switch-all").performKeyInput {
            pressKey(Key.Spacebar)
        }
        waitForIdle()
        assertTrue(all, "Spacebar on focused all checkbox should toggle it on")
    }

    @Test
    fun `renders inside WriteBand without clipping at 1100 px in dark and light themes`() {
        for (darkTheme in listOf(true, false)) {
            runDesktopComposeUiTest(width = 1100, height = 800) {
                setContent {
                    MxTTheme(darkTheme = darkTheme) {
                        Row(Modifier.fillMaxSize()) {
                            Box(Modifier.width(232.dp).fillMaxHeight())
                            Box(Modifier.weight(1f).padding(horizontal = 24.dp, vertical = 16.dp)) {
                                WriteBand(
                                    title = "KRKATE_PFI",
                                    what = "KRKATE_PFI",
                                    target = draftTarget(3),
                                    onWrite = {},
                                    modifier = Modifier.testTag("band-$darkTheme"),
                                    values = listOf(
                                        WriteBandValue("E0 in Rev. 3", "0.239083", "0.078787", "ms/%", "-67.0 %"),
                                        WriteBandValue("E100 in Rev. 3", "0.373674", "0.123142", "ms/%", "-67.0 %"),
                                    ),
                                    options = {
                                        MapSwitchPicker(
                                            switches = (0..9).toList(),
                                            selected = 2,
                                            all = false,
                                            onSelect = {},
                                            onAll = {},
                                            allLabel = "All 10 map switches",
                                        )
                                    },
                                )
                            }
                        }
                    }
                }

                val bandBounds = onNodeWithTag("band-$darkTheme").fetchSemanticsNode().boundsInRoot
                val pickerBounds = onNodeWithTag("map-switch-picker").fetchSemanticsNode().boundsInRoot
                val allBounds = onNodeWithTag("map-switch-all").fetchSemanticsNode().boundsInRoot
                val btnBounds = onNode(hasText("Write KRKATE_PFI to Rev. 3") and hasClickAction())
                    .fetchSemanticsNode().boundsInRoot

                assertTrue(pickerBounds.right <= bandBounds.right, "dark=$darkTheme picker fits inside band")
                assertTrue(allBounds.right <= bandBounds.right, "dark=$darkTheme all checkbox fits inside band")
                assertTrue(btnBounds.right <= bandBounds.right, "dark=$darkTheme write button fits inside band")
                assertTrue(allBounds.height >= 44f - 0.5f, "dark=$darkTheme checkbox meets 44 dp touch target")
            }
        }
    }

    @Test
    fun `resolveDefaultMapSwitch prefers logged switch when present in switches`() {
        assertEquals(4, resolveDefaultMapSwitch((0..9).toList(), loggedSwitch = 4))
        assertEquals(0, resolveDefaultMapSwitch((0..9).toList(), loggedSwitch = null))
        assertEquals(2, resolveDefaultMapSwitch(listOf(2, 5, 8), loggedSwitch = 9))
        assertEquals(0, resolveDefaultMapSwitch(emptyList(), loggedSwitch = 3))
    }
}
