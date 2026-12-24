package replay

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo

/**
 * Clicks the tab [label]. "KFMIRL" and "KFZW" are views of the pages "KFMIOP / KFMIRL" and "KFZWOP / KFZW": the page opens
 * first. Motronic's torque page is "KFMDOPT", as its first view is.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openCalibrationTab(label: String) {
    val named = hasText(label) and hasClickAction()
    val page = SemanticsMatcher("a page with $label on it") { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { " / " in it.text && label in it.text.split(" / ") }
    } and hasClickAction()
    fun count(tab: SemanticsMatcher) = onAllNodes(tab).fetchSemanticsNodes().size
    fun open(tab: SemanticsMatcher, index: Int) {
        val node = onAllNodes(tab)[index]
        runCatching { node.performScrollTo() } // the calibration tabs scroll in a narrow window, the tabs inside a screen do not
        node.performClick()
        waitForIdle()
    }
    if (count(page) > 0) {
        open(page, 0)
        if (count(named) == 0) return // a car whose KFMIOP is a single value has no views
    }
    open(named, 0)
    if (count(named) > 1) open(named, 1)
}
