package ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import support.runComposeUiTest
import support.runReplayUiTest
import ui.screens.axisrescaler.InMemoryClipboard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalTestApi::class)
class MapTableInteractionTest {

    @Test
    fun `scrolling a clipped map cell into view moves both axes`() = runReplayUiTest(testTimeout = 15.seconds) {
        setContent {
            MapTable(
                map = Map3d(
                    Array(20) { 50.0 + it * 10 },
                    Array(20) { 800.0 + it * 250 },
                    Array(20) { row -> Array(20) { column -> 5.0 + row + column / 10.0 } },
                ),
                modifier = Modifier.size(220.dp, 140.dp),
                testTagPrefix = "wide-map",
            )
        }

        val lastTag = "wide-map-cell-19-19"
        val lastCell = onNodeWithTag(lastTag)
        val viewport = onNode(hasScrollAction() and hasAnyDescendant(hasTestTag(lastTag)))
        assertTrue(lastCell.fetchSemanticsNode().boundsInRoot.isEmpty, "last cell starts outside the viewport")

        // A single action must move both axes before relying on Compose's scroll-until-visible loop.
        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> assertTrue(scroll(2000f, 2000f)) }
        val scrolled = lastCell.fetchSemanticsNode()
        assertEquals(scrolled.size.height.toFloat(), scrolled.boundsInRoot.height, 1f, "vertical scroll reveals the whole row")
        assertEquals(scrolled.size.width.toFloat(), scrolled.boundsInRoot.width, 1f, "horizontal scroll reveals the whole column")
        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> assertFalse(scroll(2000f, 2000f)) }

        viewport.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(-2000f, -2000f) }
        assertTrue(lastCell.fetchSemanticsNode().boundsInRoot.isEmpty, "both scroll axes can return to their origin")
        lastCell.performScrollTo()
        val revealed = lastCell.fetchSemanticsNode()
        assertEquals(revealed.size.width.toFloat(), revealed.boundsInRoot.width, 1f)
        assertEquals(revealed.size.height.toFloat(), revealed.boundsInRoot.height, 1f)
    }

    @Test
    fun pasteStartsAtTheFirstSelectedMapCell() = runComposeUiTest {
        val clipboard = InMemoryClipboard().also { it.setText(AnnotatedString("9\t8\n7\t6")) }
        var changed: Map3d? = null
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                MapTable(
                    map = Map3d(
                        arrayOf(10.0, 20.0),
                        arrayOf(1000.0, 2000.0),
                        arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0))
                    ),
                    onMapChanged = { changed = it },
                    testTagPrefix = "paste-map"
                )
            }
        }

        onNodeWithTag("paste-map-cell-0-0").performClick()
        onNodeWithTag("paste-map-root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        mainClock.advanceTimeBy(200)
        waitForIdle()

        assertNotNull(changed)
        assertEquals(9.0, changed!!.zAxis[0][0])
        assertEquals(8.0, changed!!.zAxis[0][1])
        assertEquals(7.0, changed!!.zAxis[1][0])
        assertEquals(6.0, changed!!.zAxis[1][1])
    }

    @Test
    fun pasteStartsAtTheFirstSelectedAxisCell() = runComposeUiTest {
        val clipboard = InMemoryClipboard().also { it.setText(AnnotatedString("11\t22\t33")) }
        var changed: Array<Array<Double>>? = null
        setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                MapAxis(
                    data = arrayOf(arrayOf(10.0, 20.0, 30.0)),
                    onDataChanged = { changed = it },
                    testTagPrefix = "paste-axis"
                )
            }
        }

        onNodeWithTag("paste-axis_cell_0_0").performClick()
        onNodeWithTag("paste-axis_root").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        mainClock.advanceTimeBy(200)
        waitForIdle()

        assertNotNull(changed)
        assertEquals(listOf(11.0, 22.0, 33.0), changed!![0].toList())
    }
}
