package support

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement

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

/** Types into the KFMIOP pill's MAP sensor max field. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeKfmiopMapSensorMax(mbar: String) = typeKfmiopTarget("kfmiop-target-map-pressure", mbar)

/** Types into the KFMIOP pill's boost pressure max field. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.typeKfmiopTargetBoost(mbar: String) = typeKfmiopTarget("kfmiop-target-boost-pressure", mbar)

@OptIn(ExperimentalTestApi::class)
private fun ComposeUiTest.typeKfmiopTarget(tag: String, mbar: String) {
    onNodeWithTag(tag).performTextReplacement(mbar)
    waitForIdle()
}
