package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick

/*
 * The one write band of the Torque & Timing page, as the tests of its maps reach it.
 */

private const val BAND_WAIT_MS = 60_000L
private val inBand = hasAnyAncestor(hasTestTag("torque-timing-write-band"))
private val bandButton = inBand and hasClickAction() and hasText("Write", substring = true)

/** The page's write button. It is there in every state, disabled where there is nothing to write. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.pageWriteButton(): SemanticsNodeInteraction = onNode(bandButton)

/** What the write button says, e.g. "Write KFZW to Rev. 1". */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.pageWriteLabel(): String =
    pageWriteButton().fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString("") { it.text }

/** Everything the band reads: the maps it writes, why it is off, and what came of a write. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.pageBandText(): String =
    onAllNodes(inBand and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .joinToString(" ") { node -> node.config[SemanticsProperties.Text].joinToString(" ") { it.text } }

/** Why the band cannot write, or null where it says nothing. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.pageOffReason(): String? =
    onAllNodes(hasTestTag("write-target-reason"), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }

/** Waits for the band to say that the write went through. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.awaitPageWritten() {
    waitUntil("the page says it wrote: ${pageBandText()}", timeoutMillis = BAND_WAIT_MS) { "Written successfully" in pageBandText() }
}

/** Presses the band's button, lets [dialog] read the question, answers yes and waits for the write. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.writePage(label: String? = null, dialog: () -> Unit = {}) {
    if (label != null) {
        waitUntil("the button says \"$label\", not \"${pageWriteLabel()}\"", timeoutMillis = BAND_WAIT_MS) { pageWriteLabel() == label }
    }
    pageWriteButton().performClick()
    waitUntil("the question to write", timeoutMillis = BAND_WAIT_MS) {
        onAllNodes(hasTestTag("write-confirm-yes")).fetchSemanticsNodes().isNotEmpty()
    }
    dialog()
    onNode(hasTestTag("write-confirm-yes")).performClick()
    waitForIdle()
    awaitPageWritten()
}
