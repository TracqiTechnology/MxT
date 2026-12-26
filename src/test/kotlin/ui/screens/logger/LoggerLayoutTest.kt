package ui.screens.logger

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import data.model.EcuPlatform
import replay.FakeFileChooser
import replay.LogsCar
import replay.ReplayTestBase
import replay.RevisionLogsInteractions.tagExists
import replay.showCarApp
import support.runReplayUiTest
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The Logger in a 1100 × 800 window with the rail beside it, and from the keyboard. */
@OptIn(ExperimentalTestApi::class)
class LoggerLayoutTest : ReplayTestBase() {

    private fun logger(test: SkikoComposeUiTest.() -> Unit) {
        LogsCar.install(
            EcuPlatform.ME7,
            File("example/me7/bin/8D0907551M-0002.bin"),
            File("example/me7/xdf/8D0907551M-20190711.xdf"),
        ).use { car ->
            val nav = NavigationState()
            runReplayUiTest(size = Size(1100f, 800f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), nav, fixture = car.fixture)
                runOnUiThread { nav.openCarSection(CarSection.Logger) }
                waitForIdle()
                test()
            }
        }
    }

    private fun SkikoComposeUiTest.press(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.assertInWindow(vararg tags: String) {
        for (tag in tags) {
            val bounds = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(
                bounds.width > 0f && bounds.height > 0f && bounds.left >= 0f && bounds.right <= 1100f && bounds.bottom <= 800f,
                "$tag is not fully in the window: $bounds",
            )
        }
    }

    @Test
    fun `the page and every page under it keep their controls inside a 1100 px window`() = logger {
        assertInWindow("logger-data-line", "logger-edit-signals", "logger-open-connection", "logger-change-revision")

        press("logger-edit-signals")
        assertInWindow("logger-back", "logger-tab-chart", "logger-ecu-choose", "logger-ecu-from-a2l", "logger-ecu-from-bin")

        press("logger-ecu-from-bin")
        assertInWindow("variables-back", "sniffer-reference", "sniffer-reference-bin", "sniffer-target", "sniffer-save")

        press("variables-back")
        press("logger-ecu-from-a2l")
        assertInWindow("variables-back", "a2l-ecu-source", "a2l-ecu-filter", "a2l-ecu-part-number", "a2l-ecu-save")
    }

    private fun SkikoComposeUiTest.key(key: Key) {
        onAllNodes(isRoot())[0].performKeyInput { pressKey(key) }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.focusedTag(): String? =
        onAllNodes(isFocused(), useUnmergedTree = true).fetchSemanticsNodes()
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.TestTag) }

    @Test
    fun `Tab reaches the page's controls in reading order, Enter presses one and Escape closes the revision menu`() = logger {
        val wanted = setOf("logger-edit-signals", "logger-open-connection", "logger-change-revision")
        val order = mutableListOf<String>()
        repeat(60) {
            if (order.size == wanted.size) return@repeat
            key(Key.Tab)
            focusedTag()?.takeIf { it in wanted && it !in order }?.let(order::add)
        }
        assertEquals(listOf("logger-edit-signals", "logger-open-connection", "logger-change-revision"), order)

        // Focus is on Change: Enter opens its menu, Escape closes it.
        key(Key.Enter)
        assertTrue(tagExists("logger-revision-row-0"))
        key(Key.Escape)
        assertTrue(!tagExists("logger-revision-row-0"))
    }
}
