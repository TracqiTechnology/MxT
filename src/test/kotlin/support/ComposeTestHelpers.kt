package support

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag

/** True when at least one node with [tag] exists (polling-friendly). */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.onAllNodesWithTagExists(tag: String): Boolean =
    onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true)
        .fetchSemanticsNodes().isNotEmpty()

/** All text under the node with [tag], including merged/unmerged children. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.nodeText(tag: String): String {
    val root = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
    fun collect(n: SemanticsNode): String {
        val own = n.config.getOrNull(SemanticsProperties.Text)
            ?.joinToString(" ") { it.text } ?: ""
        return (listOf(own) + n.children.map { collect(it) })
            .filter { it.isNotBlank() }
            .joinToString(" ")
    }
    return collect(root)
}
