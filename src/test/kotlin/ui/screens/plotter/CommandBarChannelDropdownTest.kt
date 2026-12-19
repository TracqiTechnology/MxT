package ui.screens.plotter

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.unit.dp
import domain.model.logplotter.ChannelTargetAxis
import domain.model.logplotter.LogChannelCatalog
import domain.model.logplotter.LogChannelCategory
import domain.model.logplotter.PlotPaneConfig
import domain.model.logplotter.PlotParameterDescriptor
import ui.theme.MxTTheme
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Command-bar channel dropdown of the Log Plotter: a trigger that opens a popup with a text filter,
 * every channel grouped by category with a checkbox each, and the `ADD TO` target choice.
 */
@OptIn(ExperimentalTestApi::class)
class CommandBarChannelDropdownTest {

    private fun channel(
        id: String,
        alias: String,
        unit: String,
        category: LogChannelCategory,
    ) = PlotParameterDescriptor(id = id, name = id, alias = alias, unit = unit, category = category)

    // Catalog order differs from the order the dropdown shows: the dropdown follows the category
    // declaration order BOOST_PRESSURE, LOAD_AIRFLOW, ENGINE_SPEED, TEMPERATURES.
    private val tmot = channel("tmot", "Coolant temperature", "°C", LogChannelCategory.TEMPERATURES)
    private val nmot = channel("nmot", "Engine speed", "rpm", LogChannelCategory.ENGINE_SPEED)
    private val mshfm = channel("mshfm_w", "Mass airflow", "kg/h", LogChannelCategory.LOAD_AIRFLOW)
    private val pvdks = channel("pvdks_w", "Boost pressure", "mbar", LogChannelCategory.BOOST_PRESSURE)
    private val tans = channel("tans", "Intake air temperature", "°C", LogChannelCategory.TEMPERATURES)
    private val catalog = listOf(tmot, nmot, mshfm, pvdks, tans)

    private val pulls = listOf(PlotPaneConfig(paneId = 1, leftChannelIds = listOf("nmot")))

    private class Calls {
        val toggles = mutableListOf<Pair<String, ChannelTargetAxis>>()
        val callbacksOffUiThread = mutableListOf<String>()
        var opened = 0

        fun recordCallback(name: String) {
            if (!SwingUtilities.isEventDispatchThread()) {
                callbacksOffUiThread += "$name on ${Thread.currentThread().name}"
            }
        }
    }

    /**
     * Stands in for `LogPlotterViewModel.handleSearchToggle`: a plotted channel is removed, an
     * unplotted one is added to the pane axis it was routed to (or to a new pane).
     */
    private fun applyToggle(panes: List<PlotPaneConfig>, id: String, target: ChannelTargetAxis): List<PlotPaneConfig> {
        val at = LogChannelCatalog.locateChannel(id, panes)
        if (at != null) {
            return panes.mapIndexed { i, p ->
                if (i != at.first) p
                else if (at.second) p.copy(rightChannelIds = p.rightChannelIds - id)
                else p.copy(leftChannelIds = p.leftChannelIds - id)
            }
        }
        return when (target) {
            ChannelTargetAxis.NewPane -> panes + PlotPaneConfig(paneId = panes.size + 1, leftChannelIds = listOf(id))
            is ChannelTargetAxis.PaneAxis -> panes.mapIndexed { i, p ->
                if (i != target.paneIndex) p
                else if (target.useRightAxis) p.copy(rightChannelIds = p.rightChannelIds + id)
                else p.copy(leftChannelIds = p.leftChannelIds + id)
            }
            ChannelTargetAxis.Auto -> panes
        }
    }

    @Composable
    private fun Harness(channels: List<PlotParameterDescriptor>, initialPanes: List<PlotPaneConfig>, calls: Calls) {
        var panes by remember { mutableStateOf(initialPanes) }
        val byId = remember(channels) { channels.associateBy { it.id } }
        MxTTheme {
            Row(Modifier.width(1000.dp)) {
                Box(Modifier.width(700.dp).height(44.dp)) {
                    CommandBarChannelDropdown(
                        catalog = channels,
                        catalogById = byId,
                        paneConfigs = panes,
                        onToggleFromSearch = { descriptor, target ->
                            calls.recordCallback("onToggleFromSearch")
                            calls.toggles += descriptor.id to target
                            panes = applyToggle(panes, descriptor.id, target)
                        },
                        onOpened = {
                            calls.recordCallback("onOpened")
                            calls.opened++
                        },
                    )
                }
                Box(Modifier.width(300.dp).height(44.dp).testTag("outside"))
            }
        }
    }

    private fun dropdownTest(
        channels: List<PlotParameterDescriptor> = catalog,
        panes: List<PlotPaneConfig> = pulls,
        calls: Calls = Calls(),
        block: SkikoComposeUiTest.(Calls) -> Unit,
    ) = runSkikoComposeUiTest(size = Size(1100f, 800f)) {
        runOnUiThread { setContent { Harness(channels, panes, calls) } }
        waitForIdle()
        // Skiko dispatches injected input on the calling thread. Use the AWT event thread
        // so input and snapshot notifications cannot enter the same composition concurrently (#357).
        runOnUiThread { block(calls) }
        assertTrue(
            calls.callbacksOffUiThread.isEmpty(),
            "Dropdown callbacks must run on the AWT event dispatch thread: ${calls.callbacksOffUiThread}",
        )
    }

    private fun SemanticsNodeInteractionsProvider.item(id: String) =
        onNodeWithTag("plotter-channel-dropdown-item-$id")

    private fun SemanticsNodeInteractionsProvider.assertNoItem(id: String) =
        onAllNodesWithTag("plotter-channel-dropdown-item-$id").assertCountEquals(0)

    private fun SemanticsNodeInteractionsProvider.assertNoCategory(category: LogChannelCategory) =
        onAllNodesWithTag("plotter-channel-dropdown-cat-${category.name}").assertCountEquals(0)

    private fun SkikoComposeUiTest.open() {
        onNodeWithTag("plotter-channel-dropdown").performClick()
        waitForIdle()
        onNodeWithTag("plotter-channel-dropdown-popup").assertExists()
    }


    // ── Trigger ───────────────────────────────────────────────────────────────

    @Test
    fun `trigger shows the channels on the plot and the catalog size and starts closed`() = dropdownTest { calls ->
        val trigger = onNodeWithTag("plotter-channel-dropdown")
        trigger.assert(hasText("Channels"))
        trigger.assert(hasText("1 of 5"))
        assertEquals(listOf("Channels, 1 of 5 on plot"), trigger.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription))
        onAllNodesWithTag("plotter-channel-dropdown-popup").assertCountEquals(0)
        assertEquals(0, calls.opened)
    }

    @Test
    fun `trigger counts a channel once however many panes carry it`() {
        val panes = listOf(
            PlotPaneConfig(paneId = 1, leftChannelIds = listOf("nmot", "tmot")),
            PlotPaneConfig(paneId = 2, rightChannelIds = listOf("nmot")),
        )
        dropdownTest(panes = panes) {
            onNodeWithTag("plotter-channel-dropdown").assert(hasText("2 of 5"))
        }
    }

    @Test
    fun `trigger exposes a button role and its expanded state`() = dropdownTest {
        val trigger = onNodeWithTag("plotter-channel-dropdown")
        assertEquals(
            Role.Button,
            trigger.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role),
        )
        assertEquals("Collapsed", trigger.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
        open()
        assertEquals("Expanded", trigger.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription))
    }

    // ── Open: categories and rows ─────────────────────────────────────────────

    @Test
    fun `opening the dropdown lists every category that has channels and each of its channels`() = dropdownTest { calls ->
        open()

        assertEquals(1, calls.opened)
        for (category in listOf(
            LogChannelCategory.BOOST_PRESSURE,
            LogChannelCategory.LOAD_AIRFLOW,
            LogChannelCategory.ENGINE_SPEED,
            LogChannelCategory.TEMPERATURES,
        )) {
            onNodeWithTag("plotter-channel-dropdown-cat-${category.name}").assert(hasText(category.label))
        }
        // Categories without a channel get no header.
        assertNoCategory(LogChannelCategory.TORQUE)
        assertNoCategory(LogChannelCategory.DYNO_AND_CALC)
        for (c in catalog) item(c.id).assertExists()
    }

    @Test
    fun `the filter field takes focus when the dropdown opens`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown-filter").assertIsFocused()
    }

    @Test
    fun `a row shows name, description, unit and where its channel would go`() = dropdownTest {
        open()
        // Pane 1 left carries nmot (rpm); mshfm_w is kg/h, so by the Auto rule it goes to the
        // first pane with an empty right axis: pane 1, right.
        val row = item("mshfm_w")
        row.assert(hasText("mshfm_w"))
        row.assert(hasText("Mass airflow"))
        row.assert(hasText("kg/h"))
        row.assert(hasText("→ P1 · right"))
        row.assertIsOff()
    }

    @Test
    fun `every channel of a large catalog is reachable by scrolling the list`() {
        val many = (0 until 150).map { i ->
            channel("ch_$i", "Synthetic channel $i", "u", LogChannelCategory.entries[i % LogChannelCategory.entries.size])
        }
        dropdownTest(channels = many) {
            open()
            onNodeWithTag("plotter-channel-dropdown-list").performScrollToNode(hasTestTag("plotter-channel-dropdown-item-ch_149"))
            item("ch_149").assertExists()
        }
    }

    // ── Filter ────────────────────────────────────────────────────────────────

    @Test
    fun `typing in the filter narrows the categorized list to the matching channels`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown-filter").performTextInput("tmot")
        waitForIdle()

        item("tmot").assertExists()
        for (other in listOf("nmot", "mshfm_w", "pvdks_w", "tans")) assertNoItem(other)
        onNodeWithTag("plotter-channel-dropdown-cat-TEMPERATURES").assertExists()
        assertNoCategory(LogChannelCategory.ENGINE_SPEED)
        assertNoCategory(LogChannelCategory.LOAD_AIRFLOW)
        assertNoCategory(LogChannelCategory.BOOST_PRESSURE)
    }

    @Test
    fun `the filter matches description, unit and category as well as the symbol`() = dropdownTest {
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        open()

        filter.performTextReplacement("airflow")  // description of mshfm_w
        waitForIdle()
        item("mshfm_w").assertExists()
        assertNoItem("nmot")

        filter.performTextReplacement("rpm")  // unit of nmot
        waitForIdle()
        item("nmot").assertExists()
        assertNoItem("mshfm_w")

        filter.performTextReplacement("temperatures")  // category of tmot and tans
        waitForIdle()
        item("tmot").assertExists()
        item("tans").assertExists()
        assertNoItem("nmot")
    }

    @Test
    fun `clearing the filter brings every channel back`() = dropdownTest {
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performTextInput("tmot")
        waitForIdle()
        assertNoItem("nmot")

        filter.performTextReplacement("")
        waitForIdle()
        for (c in catalog) item(c.id).assertExists()
    }

    @Test
    fun `a filter without matches shows an empty state and no rows or headers`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown-filter").performTextInput("zzzz")
        waitForIdle()

        onNodeWithTag("plotter-channel-dropdown-empty").assert(hasText("No channel matches \"zzzz\"."))
        for (c in catalog) assertNoItem(c.id)
        for (category in LogChannelCategory.entries) assertNoCategory(category)
    }

    @Test
    fun `an empty catalog tells the user to load a log`() = dropdownTest(channels = emptyList()) {
        open()
        onNodeWithTag("plotter-channel-dropdown-empty").assert(hasText("Load a log to browse channels."))
    }

    // ── Checking and unchecking ───────────────────────────────────────────────

    @Test
    fun `a channel on a pane shows checked with its location and the others show unchecked`() {
        val panes = listOf(
            PlotPaneConfig(paneId = 1, leftChannelIds = listOf("nmot")),
            PlotPaneConfig(paneId = 2, rightChannelIds = listOf("tmot")),
        )
        dropdownTest(panes = panes) {
            open()
            item("tmot").assertIsOn()
            item("tmot").assert(hasText("On P2 · right"))
            item("nmot").assertIsOn()
            item("nmot").assert(hasText("On P1 · left"))
            item("mshfm_w").assertIsOff()
            item("pvdks_w").assertIsOff()
        }
    }

    @Test
    fun `checking an unplotted channel toggles it with the target Auto resolved by unit`() {
        // Pane 1 left holds tmot (°C); tans is °C as well, so Auto puts it on pane 1, left
        // (autoTargetAxis rule 1: an axis whose channels all share the unit).
        val panes = listOf(
            PlotPaneConfig(paneId = 1, leftChannelIds = listOf("tmot")),
            PlotPaneConfig(paneId = 2),
        )
        dropdownTest(panes = panes) { calls ->
            open()
            item("tans").assert(hasText("→ P1 · left"))
            item("tans").performClick()
            waitForIdle()

            assertEquals(listOf<Pair<String, ChannelTargetAxis>>("tans" to ChannelTargetAxis.PaneAxis(0, false)), calls.toggles)
            item("tans").assertIsOn()
            item("tans").assert(hasText("On P1 · left"))
        }
    }

    @Test
    fun `checking a channel with no matching unit takes the first pane with an empty right axis`() = dropdownTest { calls ->
        open()
        item("mshfm_w").performClick()
        waitForIdle()

        assertEquals(listOf<Pair<String, ChannelTargetAxis>>("mshfm_w" to ChannelTargetAxis.PaneAxis(0, true)), calls.toggles)
    }

    @Test
    fun `unchecking a plotted channel toggles it and clears its checkbox`() = dropdownTest { calls ->
        open()
        item("nmot").assertIsOn()
        item("nmot").performClick()
        waitForIdle()

        assertEquals("nmot", calls.toggles.single().first)
        item("nmot").assertIsOff()
        onNodeWithTag("plotter-channel-dropdown").assert(hasText("0 of 5"))
    }

    @Test
    fun `an explicit pane axis target routes the checked channel there`() {
        val panes = listOf(PlotPaneConfig(paneId = 1, leftChannelIds = listOf("nmot")), PlotPaneConfig(paneId = 2))
        dropdownTest(panes = panes) { calls ->
            open()
            onNodeWithTag("plotter-target-p1-L").performClick()
            item("pvdks_w").assert(hasText("→ P2 · left"))
            item("pvdks_w").performClick()
            waitForIdle()

            assertEquals(listOf<Pair<String, ChannelTargetAxis>>("pvdks_w" to ChannelTargetAxis.PaneAxis(1, false)), calls.toggles)
        }
    }

    @Test
    fun `the New pane target routes the checked channel to a new pane`() = dropdownTest { calls ->
        open()
        onNodeWithTag("plotter-target-new-pane").performClick()
        item("pvdks_w").assert(hasText("→ New pane"))
        item("pvdks_w").performClick()
        waitForIdle()

        assertEquals(listOf<Pair<String, ChannelTargetAxis>>("pvdks_w" to ChannelTargetAxis.NewPane), calls.toggles)
    }

    @Test
    fun `the popup stays open after a channel is checked so several can be added`() = dropdownTest { calls ->
        open()
        item("mshfm_w").performClick()
        item("pvdks_w").performClick()
        waitForIdle()

        onNodeWithTag("plotter-channel-dropdown-popup").assertExists()
        assertEquals(listOf("mshfm_w", "pvdks_w"), calls.toggles.map { it.first })
    }

    // ── Keyboard and dismissal ────────────────────────────────────────────────

    @Test
    fun `Down moves through the visible rows across category headers and Enter toggles the highlighted one`() = dropdownTest { calls ->
        open()
        // Visible order: pvdks_w, mshfm_w, nmot, tmot, tans. Two Downs from the first row land on nmot.
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performKeyInput { pressKey(Key.DirectionDown) }
        filter.performKeyInput { pressKey(Key.DirectionDown) }
        filter.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals(listOf("nmot"), calls.toggles.map { it.first })
    }

    @Test
    fun `Up moves back and stops at the first row`() = dropdownTest { calls ->
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performKeyInput { pressKey(Key.DirectionDown) }
        filter.performKeyInput { pressKey(Key.DirectionUp) }
        filter.performKeyInput { pressKey(Key.DirectionUp) }
        filter.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals(listOf("pvdks_w"), calls.toggles.map { it.first })
    }

    @Test
    fun `Down stops at the last visible row`() = dropdownTest { calls ->
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        repeat(12) { filter.performKeyInput { pressKey(Key.DirectionDown) } }
        filter.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertEquals(listOf("tans"), calls.toggles.map { it.first })
    }

    @Test
    fun `navigation follows the filtered rows and a new filter restarts at the first row`() = dropdownTest { calls ->
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performKeyInput { pressKey(Key.DirectionDown) }
        filter.performKeyInput { pressKey(Key.DirectionDown) }
        filter.performTextInput("temperature")  // tmot ("Coolant temperature"), tans ("Intake air temperature")
        waitForIdle()
        filter.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        // Both match through their description with the same score and symbol length, so the
        // ranking falls back to symbol order: tans, then tmot. The earlier two Downs would have
        // landed on the second row (tmot) had the new filter not restarted the highlight.
        assertEquals(listOf("tans"), calls.toggles.map { it.first })
    }

    @Test
    fun `keyboard navigation scrolls the highlighted row into view and back to the first header`() {
        val many = (0 until 150).map { i ->
            channel("ch_$i", "Synthetic channel $i", "u", LogChannelCategory.entries[i % LogChannelCategory.entries.size])
        }
        dropdownTest(channels = many) { calls ->
            open()
            val filter = onNodeWithTag("plotter-channel-dropdown-filter")
            // Rows follow category order (11 categories, ids spread i % 11), 14 channels in each of the
            // first seven. Row 60 (0-based) is the fifth channel of category 4: i = 4 + 11 * 4 = 48.
            repeat(60) { filter.performKeyInput { pressKey(Key.DirectionDown) } }
            waitForIdle()
            item("ch_48").assertIsDisplayed()

            filter.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(listOf("ch_48"), calls.toggles.map { it.first })

            repeat(60) { filter.performKeyInput { pressKey(Key.DirectionUp) } }
            waitForIdle()
            onNodeWithTag("plotter-channel-dropdown-cat-DYNO_AND_CALC").assertIsDisplayed()
        }
    }

    @Test
    fun `Space toggles the highlighted row while the filter is empty`() = dropdownTest { calls ->
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performKeyInput { pressKey(Key.DirectionDown) }
        filter.performKeyInput { pressKey(Key.Spacebar) }
        waitForIdle()

        assertEquals(listOf("mshfm_w"), calls.toggles.map { it.first })
        // The key is not also typed into the filter.
        assertEquals("", filter.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
    }

    @Test
    fun `Space inside a typed filter is text and does not toggle`() = dropdownTest { calls ->
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performTextInput("mass")
        filter.performKeyInput { pressKey(Key.Spacebar) }
        waitForIdle()

        assertTrue(calls.toggles.isEmpty(), "Space in a non-empty filter must not toggle: ${calls.toggles}")
    }

    @Test
    fun `Enter with no matching rows toggles nothing`() = dropdownTest { calls ->
        open()
        val filter = onNodeWithTag("plotter-channel-dropdown-filter")
        filter.performTextInput("zzzz")
        waitForIdle()
        filter.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()

        assertTrue(calls.toggles.isEmpty())
    }

    @Test
    fun `Escape closes the dropdown`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown-filter").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()

        onAllNodesWithTag("plotter-channel-dropdown-popup").assertCountEquals(0)
    }

    @Test
    fun `clicking outside the popup closes it`() = dropdownTest {
        open()
        onNodeWithTag("outside").performClick()
        waitForIdle()

        onAllNodesWithTag("plotter-channel-dropdown-popup").assertCountEquals(0)
    }

    @Test
    fun `clicking the trigger while the dropdown is open closes it`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown").performClick()
        waitForIdle()

        onAllNodesWithTag("plotter-channel-dropdown-popup").assertCountEquals(0)
    }

    @Test
    fun `the close control closes the dropdown`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown-close").performClick()
        waitForIdle()

        onAllNodesWithTag("plotter-channel-dropdown-popup").assertCountEquals(0)
    }

    @Test
    fun `reopening starts with an empty filter`() = dropdownTest {
        open()
        onNodeWithTag("plotter-channel-dropdown-filter").performTextInput("tmot")
        waitForIdle()
        onNodeWithTag("plotter-channel-dropdown-filter").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()

        open()
        for (c in catalog) item(c.id).assertExists()
    }

    // ── Accessibility ─────────────────────────────────────────────────────────

    @Test
    fun `category headers are headings and the target cells are radio buttons with descriptions`() {
        val panes = listOf(PlotPaneConfig(paneId = 1, leftChannelIds = listOf("nmot")), PlotPaneConfig(paneId = 2))
        dropdownTest(panes = panes) {
            open()
            val header = onNodeWithTag("plotter-channel-dropdown-cat-TEMPERATURES").fetchSemanticsNode().config
            assertTrue(header.contains(SemanticsProperties.Heading), "category header must be a heading")

            for ((tag, description) in listOf(
                "plotter-target-auto" to "Add to: Auto, by unit",
                "plotter-target-p0-L" to "Add to: pane 1, left axis, rpm",
                "plotter-target-p1-R" to "Add to: pane 2, right axis, empty",
                "plotter-target-new-pane" to "Add to: new pane",
            )) {
                val config = onNodeWithTag(tag).fetchSemanticsNode().config
                assertEquals(Role.RadioButton, config.getOrNull(SemanticsProperties.Role), tag)
                assertEquals(listOf(description), config.getOrNull(SemanticsProperties.ContentDescription), tag)
            }
            // The Auto target starts selected.
            onNodeWithTag("plotter-target-auto").assert(
                SemanticsMatcher("selected") { it.config.getOrNull(SemanticsProperties.Selected) == true },
            )
            onNodeWithTag("plotter-channel-dropdown-filter").assert(
                SemanticsMatcher("labelled") {
                    it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Filter channels")
                },
            )
            val close = onNodeWithTag("plotter-channel-dropdown-close")
            close.assert(hasText("Esc closes"))
            assertEquals(Role.Button, close.fetchSemanticsNode().config.getOrNull(SemanticsProperties.Role))
        }
    }
}
