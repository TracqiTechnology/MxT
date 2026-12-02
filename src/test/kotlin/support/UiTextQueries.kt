package support

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextReplacement
import kotlin.test.assertEquals

/*
 * Queries by what the user reads (text, field label) instead of by test tag, so
 * a regression test fails on older code at the missing behaviour rather than at
 * a tag that did not exist yet.
 */

/** The text of every node whose text contains [part]. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.textsContaining(part: String): List<String> =
    onAllNodes(hasText(part, substring = true), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .map { node -> node.config[SemanticsProperties.Text].joinToString("") { it.text } }

/** Types into the KFMIOP screen's editable "mbar" MAP sensor max field (the upper one). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeKfmiopMapSensorMax(mbar: String) = typeKfmiopTargetPressure(0, mbar)

/** Types into the KFMIOP screen's editable "mbar" boost field (below the MAP sensor field). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeKfmiopTargetBoost(mbar: String) = typeKfmiopTargetPressure(1, mbar)

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.typeKfmiopTargetPressure(fromTop: Int, mbar: String) {
    val fields = onAllNodes(hasText("mbar") and hasSetTextAction()).fetchSemanticsNodes()
        .sortedBy { it.boundsInRoot.top }
    assertEquals(2, fields.size, "expected the two editable target pressure fields")
    val field = fields[fromTop]
    onNode(SemanticsMatcher("node ${field.id}") { it.id == field.id }).performTextReplacement(mbar)
    waitForIdle()
}
