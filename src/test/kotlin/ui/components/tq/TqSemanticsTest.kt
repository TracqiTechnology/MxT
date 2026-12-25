package ui.components.tq

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import ui.theme.MxTTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Existing tests find nodes by `hasText("Write KFZW") and hasClickAction()`. The Tq components draw
 * upper-case labels, so their accessibility text must stay the source string.
 */
@OptIn(ExperimentalTestApi::class)
class TqSemanticsTest {

    private fun hasRole(role: Role) = SemanticsMatcher("role $role") {
        it.config.getOrNull(SemanticsProperties.Role) == role
    }

    @Test
    fun `disabled primary button keeps its label and is not enabled`() = runComposeUiTest {
        setContent { MxTTheme { TqPrimaryButton("Write KFZW", onClick = {}, enabled = false) } }
        onNode(hasText("Write KFZW") and hasClickAction()).assertIsNotEnabled()
    }

    @Test
    fun `enabled buttons click once and are Role Button`() = runComposeUiTest {
        var primary = 0
        var outline = 0
        setContent {
            MxTTheme {
                Column {
                    TqPrimaryButton("Write KFZW", onClick = { primary++ })
                    TqOutlineButton("Select Map", onClick = { outline++ }, small = true)
                }
            }
        }
        onNode(hasText("Write KFZW") and hasClickAction()).assertIsEnabled().performClick()
        onNode(hasText("Select Map") and hasClickAction() and hasRole(Role.Button)).performClick()
        assertEquals(1, primary)
        assertEquals(1, outline)
    }

    @Test
    fun `kicker and chip text stay the source string`() = runComposeUiTest {
        setContent {
            MxTTheme {
                Column {
                    Kicker("Logs go to", trailing = { TqChip("Beta", ChipKind.Warn) })
                    TqChip("Alpha", ChipKind.Bad, small = true)
                }
            }
        }
        onNodeWithText("Logs go to").assertExists()
        onNodeWithText("Beta").assertExists()
        onNodeWithText("Alpha").assertExists()
    }

    @Test
    fun `tabs select by label, carry Role Tab and report selection`() = runComposeUiTest {
        val labels = listOf("LDRPID", "PLSOL", "KFZW")
        var selected by mutableStateOf(0)
        setContent {
            MxTTheme {
                TqTabStrip {
                    labels.forEachIndexed { i, label -> TqTab(label, selected == i, onClick = { selected = i }) }
                }
            }
        }
        onNode(hasText("LDRPID") and hasClickAction() and hasRole(Role.Tab)).assertIsSelected()
        onNode(hasText("PLSOL") and hasClickAction()).assertIsNotSelected().performClick()
        assertEquals(1, selected)
        onNode(hasText("PLSOL") and hasClickAction()).assertIsSelected()
        onNode(hasText("LDRPID") and hasClickAction()).assertIsNotSelected()
    }

    @Test
    fun `disabled tab cannot be selected`() = runComposeUiTest {
        var clicks = 0
        setContent { MxTTheme { TqTabStrip { TqTab("Locked", selected = false, onClick = { clicks++ }, enabled = false) } } }
        onNode(hasText("Locked") and hasClickAction()).assertIsNotEnabled().performClick()
        assertEquals(0, clicks)
    }

    @Test
    fun `segmented control is a radio group`() = runComposeUiTest {
        val options = listOf("Option A", "Option B")
        var selected by mutableStateOf("Option A")
        setContent {
            MxTTheme { TqSegmented(options, selected, onSelect = { selected = it }, label = { it }) }
        }
        onNode(hasText("Option A") and hasClickAction() and hasRole(Role.RadioButton)).assertIsSelected()
        onNode(hasText("Option B") and hasClickAction()).performClick()
        assertEquals("Option B", selected)
        onNode(hasText("Option B") and hasClickAction()).assertIsSelected()
    }

    @Test
    fun `nav rail items select by label`() = runComposeUiTest {
        var clicked = ""
        setContent {
            MxTTheme {
                Column {
                    NavRailItem("Calibration", selected = true, onClick = { clicked = "item" })
                    NavRailSubItem("Fuel trim", selected = false, onClick = { clicked = "sub" })
                }
            }
        }
        onNode(hasText("Calibration") and hasClickAction()).assertIsSelected()
        onNode(hasText("Fuel trim") and hasClickAction()).performClick()
        assertEquals("sub", clicked)
    }

    @Test
    fun `pill field is editable text`() = runComposeUiTest {
        var value by mutableStateOf("")
        setContent { MxTTheme { TqPillField(value, onValueChange = { value = it }, placeholder = "Search") } }
        onNode(hasSetTextAction()).performTextReplacement("krkte")
        assertEquals("krkte", value)
    }

    @Test
    fun `search field is editable text`() = runComposeUiTest {
        var value by mutableStateOf("")
        setContent { MxTTheme { TqSearchField(value, onValueChange = { value = it }) } }
        onNode(hasSetTextAction()).performTextReplacement("kfzw")
        assertEquals("kfzw", value)
    }

    @Test
    fun `clickable plate is a button carrying its text`() = runComposeUiTest {
        var clicks = 0
        setContent { MxTTheme { Plate(onClick = { clicks++ }) { Text("Card title") } } }
        onNode(hasText("Card title") and hasClickAction() and hasRole(Role.Button)).performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun `links carry Role Button and honour disabled state`() = runComposeUiTest {
        var linkClicks = 0
        var quietClicks = 0
        var disabledClicks = 0
        setContent {
            MxTTheme {
                Column {
                    TqLink("Change logs", onClick = { linkClicks++ })
                    TqQuietLink("Rev. 323", onClick = { quietClicks++ }, underline = true)
                    TqLink("Disabled link", onClick = { disabledClicks++ }, enabled = false)
                    TqQuietLink("Disabled quiet", onClick = { disabledClicks++ }, enabled = false)
                }
            }
        }
        onNode(hasText("Change logs") and hasClickAction() and hasRole(Role.Button)).assertIsEnabled().performClick()
        onNode(hasText("Rev. 323") and hasClickAction() and hasRole(Role.Button)).assertIsEnabled().performClick()
        onNode(hasText("Disabled link") and hasClickAction() and hasRole(Role.Button)).assertIsNotEnabled().performClick()
        onNode(hasText("Disabled quiet") and hasClickAction() and hasRole(Role.Button)).assertIsNotEnabled().performClick()
        assertEquals(1, linkClicks)
        assertEquals(1, quietClicks)
        assertEquals(0, disabledClicks)
    }

    @Test
    fun `picker exposes Role DropdownList current value and honours disabled state`() = runComposeUiTest {
        val choices = listOf("Map switch 1", "Map switch 2", "Map switch 3")
        var selected by mutableStateOf("Map switch 2")
        setContent {
            MxTTheme {
                Column {
                    TqPicker(options = choices, selected = selected, onSelect = { selected = it })
                    TqPicker(options = choices, selected = "Map switch 1", onSelect = {}, enabled = false)
                }
            }
        }
        onNode(hasText("Map switch 2") and hasClickAction() and hasRole(Role.DropdownList))
            .assertIsEnabled()
            .performClick()
        onNodeWithText("Map switch 3").performClick()
        assertEquals("Map switch 3", selected)

        onNode(hasText("Map switch 1") and hasClickAction() and hasRole(Role.DropdownList))
            .assertIsNotEnabled()
            .performClick()
        onNodeWithText("Map switch 2").assertDoesNotExist()
    }

    @Test
    fun `view pills expose Role Tab selection and keep decorative status dots text-free`() = runComposeUiTest {
        val views = listOf("KFMIOP", "KFMIRL", "Torque Monitor")
        var selected by mutableStateOf("KFMIOP")
        setContent {
            MxTTheme {
                TqViewPills(
                    views = views,
                    selected = selected,
                    onSelect = { selected = it },
                    dividerBefore = { it == "Torque Monitor" },
                    status = {
                        when (it) {
                            "KFMIOP" -> TqStepStatus.DONE
                            "KFMIRL" -> TqStepStatus.READY
                            else -> TqStepStatus.NONE
                        }
                    },
                )
            }
        }
        onNode(hasText("KFMIOP") and hasClickAction() and hasRole(Role.Tab)).assertIsSelected()
        onNode(hasText("KFMIRL") and hasClickAction() and hasRole(Role.Tab)).assertIsNotSelected().performClick()
        assertEquals("KFMIRL", selected)
        onNode(hasText("KFMIRL") and hasClickAction() and hasRole(Role.Tab)).assertIsSelected()
        onNode(hasText("Torque Monitor") and hasClickAction() and hasRole(Role.Tab)).assertIsNotSelected()
    }
}
