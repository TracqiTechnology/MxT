package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

/**
 * In the whole app: opens Setup from the rail, replaces each field named by its tag, and returns to Boost
 * Control.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.setInSetup(vararg fields: Pair<String, String>) {
    onNodeWithTag("rail-sub-Setup").performClick()
    waitForIdle()
    for ((tag, text) in fields) {
        waitUntil(timeoutMillis = 60_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(tag).performScrollTo().performTextReplacement(text)
        waitForIdle()
    }
    openStep(CalibrationStepId.BOOST_CONTROL)
}
