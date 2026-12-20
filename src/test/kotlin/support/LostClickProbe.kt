package support

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasTestTag
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Forces the interleaving behind the lost replay clicks (#359, #365, #362) and records what it saw.
 *
 * With the [gate] holding the app's real background work, the pointer's move onto the click's target (what a click
 * does after it resolved its target and before it presses) lets that work finish. The press is delivered to the
 * control where it was; the results are laid out in the 60 ms of test time before the release, which then finds
 * the control somewhere else and is not a click (the release is not consumed). A slow CI runner does the same by
 * chance. Both pointer events are observed on the UI side without being consumed; the trace is what the
 * regression prints (and fails with) so the moved hit area is visible in the test report.
 */
@OptIn(ExperimentalTestApi::class)
class LostClickProbe(private val gate: WorkGate, private val targetTag: String) {
    /** Set to the test scope inside `app { … }`. */
    @Volatile var scope: SkikoComposeUiTest? = null
    val trace = CopyOnWriteArrayList<String>()
    @Volatile private var fired = false

    /** Whether the click's move onto its target let the held work finish. */
    val releasedByClick: Boolean get() = fired

    private val progress = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    private fun targetBounds(): Rect? = runCatching {
        scope!!.onAllNodes(hasTestTag(targetTag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.boundsInRoot
    }.getOrNull()

    private fun progressCount(): Int = runCatching {
        scope!!.onAllNodes(progress, useUnmergedTree = true).fetchSemanticsNodes().size
    }.getOrDefault(-1)

    @Volatile private var armed = false
    @Volatile private var lastPointer: Offset? = null

    /** The next click's move onto its target lets the held work finish. Call after the held state is set up. */
    fun arm() { armed = true }

    val hooks = PointerHooks(
        onMove = { x, y ->
            val here = Offset(x, y)
            val moved = lastPointer != here
            lastPointer = here
            if (armed && !fired && moved && gate.isHolding) {
                // A click has resolved its target and moves the pointer onto it; its press is next. The work the
                // screen waits for finishes now, before the press is delivered.
                fired = true
                trace += "move to ($x, $y): letting the held work finish"
                gate.release()
                gate.awaitQuiescent()
                trace += "work finished; ${gate.events.takeLast(3)}"
            }
        },
        onPress = { x, y, consumed ->
            lastPointer = Offset(x, y)
            trace += "press at ($x, $y) consumedByScreen=$consumed"
        },
        onRelease = { x, y, consumed -> trace += "release at ($x, $y) consumedByScreen=$consumed" },
    )

    /** Records where the target is and whether anything is loading; only from the test thread, never from a pointer hook. */
    fun note(label: String) {
        trace += "$label: $targetTag at ${targetBounds()}, progress indicators ${progressCount()}"
    }

    fun dump(): String = trace.joinToString("\n") + "\n" + gate.events.joinToString("\n")
}
