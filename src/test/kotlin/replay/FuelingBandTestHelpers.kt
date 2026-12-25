package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * Helpers for reading values, status notices, and write buttons rendered inside a pinned
 * `WriteBand` (`krkte-write-band`, `fkkvs-write-band`, `cl-write-band`, `ol-write-band`).
 */
@OptIn(ExperimentalTestApi::class)
internal object FuelingBandTestHelpers {

    private fun ComposeUiTest.textsInside(bandTag: String): List<String> =
        onAllNodes(hasAnyAncestor(hasTestTag(bandTag)), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { t -> t.text } }

    fun ComposeUiTest.hasBand(bandTag: String): Boolean =
        onAllNodes(hasTestTag(bandTag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** The value shown right before "→" inside [bandTag], or null when absent. */
    fun ComposeUiTest.bandBefore(bandTag: String): String? {
        val texts = textsInside(bandTag)
        val arrowIdx = texts.indexOf("→")
        return if (arrowIdx > 0) texts[arrowIdx - 1] else null
    }

    /** The calculated value shown right after "Calculated" inside [bandTag], or null when absent. */
    fun ComposeUiTest.bandAfter(bandTag: String): String? {
        val texts = textsInside(bandTag)
        val calcIdx = texts.indexOf("Calculated")
        return if (calcIdx >= 0 && calcIdx + 1 < texts.size) texts[calcIdx + 1] else null
    }

    /** Returns true when [bandTag] displays [text] (e.g. `"Written successfully"`). */
    fun ComposeUiTest.bandHasText(bandTag: String, text: String): Boolean =
        onAllNodes(hasAnyAncestor(hasTestTag(bandTag)) and hasText(text), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .isNotEmpty()

    fun writeButtonMatcher(bandTag: String): SemanticsMatcher =
        hasAnyAncestor(hasTestTag(bandTag)) and hasClickAction() and hasText("Write ", substring = true)

    fun ComposeUiTest.isBandWriteEnabled(bandTag: String): Boolean =
        onAllNodes(writeButtonMatcher(bandTag) and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    fun ComposeUiTest.clickBandWrite(bandTag: String) {
        onNode(writeButtonMatcher(bandTag)).performClick()
        waitForIdle()
    }

    fun ComposeUiTest.krkteBinNumber(): Double? =
        if (onAllNodes(hasTestTag("krkte-bin-value"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
            onNode(hasTestTag("krkte-bin-value"), useUnmergedTree = true)
                .fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                ?.substringAfter("In BIN:")?.substringBefore("ms/%")?.trim()?.toDoubleOrNull()
        } else {
            bandBefore("krkte-write-band")?.toDoubleOrNull()
        }

    fun ComposeUiTest.krkteResultString(): String =
        if (onAllNodes(hasTestTag("krkte-result"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
            onNode(hasTestTag("krkte-result"), useUnmergedTree = true)
                .fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                ?: ""
        } else {
            bandAfter("krkte-write-band") ?: ""
        }

    fun ComposeUiTest.krkteHasWritten(): Boolean =
        onAllNodes(hasTestTag("krkte-write-status") and hasText("Written successfully"), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty() ||
            bandHasText("krkte-write-band", "Written successfully")

    fun ComposeUiTest.krkteWriteStatusText(): String =
        when {
            onAllNodes(hasTestTag("krkte-write-status"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() ->
                onNode(hasTestTag("krkte-write-status"), useUnmergedTree = true)
                    .fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: ""
            bandHasText("krkte-write-band", "Written successfully") -> "Written successfully"
            else -> ""
        }

    fun ComposeUiTest.scrollClickWrite(label: String) {
        onNode(hasText(label) and hasClickAction()).performScrollTo().performClick()
        waitForIdle()
    }
}
