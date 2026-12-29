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
import replay.TunerSession404e.textUnder
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        val calcIdx = texts.indexOfFirst { it.startsWith("Calculated") }
        if (calcIdx < 0) return null
        // The kicker draws its label in capitals, so the unmerged tree lists it twice.
        return texts.drop(calcIdx + 1).firstOrNull { !it.equals(texts[calcIdx], ignoreCase = true) }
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

    fun ComposeUiTest.clickFuelingBandWrite(bandTag: String) {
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

    /** Motronic's table holds FGAT0, a factor without a unit: the read-only value on the primary injector view. */
    fun ComposeUiTest.fgat0Shown(): Double? =
        if (onAllNodes(hasTestTag("fgat0-bin-value"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty()) null
        else onNode(hasTestTag("fgat0-bin-value"), useUnmergedTree = true)
            .fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?.trim()?.toDoubleOrNull()

    fun ComposeUiTest.krkteResultString(): String =
        if (onAllNodes(hasTestTag("krkte-result"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()) {
            onNode(hasTestTag("krkte-result"), useUnmergedTree = true)
                .fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                ?: ""
        } else {
            bandAfter("krkte-write-band") ?: ""
        }

    /**
     * True once the KRKTE write reports success, under `krkte-write-status` (MED17 page) or in the write band.
     * Fails at once, printing the text, when the status reports anything else.
     */
    fun ComposeUiTest.krkteHasWritten(): Boolean {
        val status = textUnder("krkte-write-status")
        if (status.isNotBlank()) {
            assertTrue("Written successfully" in status, "krkte-write-status reads '$status'")
            return true
        }
        val failure = textsInside("krkte-write-band").firstOrNull { it.startsWith("Write failed") }
        assertNull(failure, "krkte-write-band reads '$failure'")
        return bandHasText("krkte-write-band", "Written successfully")
    }
}
