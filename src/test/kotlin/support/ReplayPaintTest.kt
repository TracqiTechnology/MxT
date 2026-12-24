package support

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What [runReplayUiTest] leaves out when a replay doesn't need the picture, and what it never leaves out. */
@OptIn(ExperimentalTestApi::class)
class ReplayPaintTest {
    private val window = Size(40f, 30f)

    @Test
    fun `drawing code runs for every frame, painted or not`() {
        for (paint in listOf(false, true)) {
            val shown = mutableIntStateOf(1)
            val drawn = mutableListOf<Int>()
            runReplayUiTest(size = window, paint = paint) {
                setContent { Canvas(Modifier.fillMaxSize()) { drawn += shown.intValue; drawRect(Color.Green) } }
                waitForIdle()
                assertTrue(1 in drawn, "first frame, paint = $paint")
                shown.intValue = 2
                waitForIdle()
                assertTrue(2 in drawn, "frame after a change, paint = $paint")
            }
        }
    }

    @Test
    fun `a mistake in drawing code fails a replay that paints nothing`() {
        val failure = assertFailsWith<IllegalStateException> {
            runReplayUiTest(size = window) {
                setContent { Canvas(Modifier.fillMaxSize()) { error("cannot draw this") } }
                waitForIdle()
            }
        }
        assertEquals("cannot draw this", failure.message)
    }

    @Test
    fun `a replay that asks for the picture gets it`() = runReplayUiTest(size = window, paint = true) {
        assertEquals(setOf(Color.Green), coloursShown())
    }

    @Test
    fun `a replay that forgets to ask cannot take an empty picture for a real one`() = runReplayUiTest(size = window) {
        assertEquals(setOf(Color.Magenta), coloursShown())
    }

    private fun SkikoComposeUiTest.coloursShown(): Set<Color> {
        setContent { Canvas(Modifier.fillMaxSize()) { drawRect(Color.Green) } }
        waitForIdle()
        val picture = captureToImage().toPixelMap()
        assertEquals(40 to 30, picture.width to picture.height)
        return (0 until picture.height).flatMap { y -> (0 until picture.width).map { x -> picture[x, y] } }.toSet()
    }
}
