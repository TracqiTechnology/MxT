package ui.screens.plsol

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import replay.ComposeInteractions.bandWriteButton

/** What the Boost Request screen tests read and do on the page. */

@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.text(tag: String): String =
    onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)
        ?.joinToString("") { it.text }.orEmpty()

/** Commits [value] in a cell through its editor, also where the cell already shows it. */
@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.retype(cellTag: String, value: String) {
    onNodeWithTag(cellTag).performClick()
    waitForIdle()
    onNodeWithTag(cellTag).performClick()
    waitForIdle()
    val editor = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cellTag)))
    editor.performTextReplacement("")
    editor.performTextReplacement(value)
    editor.performKeyInput { pressKey(Key.Enter) }
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.writeButton() = onNode(bandWriteButton("plsol-write-band"))

@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.confirm() {
    onNodeWithTag("write-confirm-yes").performClick()
    waitForIdle()
}

@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.click(tag: String) {
    runCatching { onNodeWithTag(tag).performScrollTo() }
    onNodeWithTag(tag).performClick()
    waitForIdle()
}

internal fun SemanticsNodeInteraction.fieldText(): String {
    fun find(node: SemanticsNode): String? =
        node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: node.children.firstNotNullOfOrNull(::find)
    return find(fetchSemanticsNode()).orEmpty()
}

@OptIn(ExperimentalTestApi::class)
internal fun SkikoComposeUiTest.bandText(): String {
    val found = StringBuilder()
    fun walk(node: SemanticsNode) {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { found.append(it.text).append('\n') }
        node.children.forEach(::walk)
    }
    walk(onNodeWithTag("plsol-write-band", useUnmergedTree = true).fetchSemanticsNode())
    return found.toString()
}
