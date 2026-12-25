package replay

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.NavigationState
import ui.screens.configuration.ConfigurationScreen
import ui.screens.optimizer.OptimizerScreen

/**
 * The Optimizer's MAP tolerance, KFLDIMX overhead and throttle threshold are typed in Setup. This shows Setup over
 * a mounted Optimizer, so the Optimizer stays open while one of them changes. Use one instance per test, inside the
 * car's `ProvideKoin`.
 */
@OptIn(ExperimentalTestApi::class)
class OptimizerWithSetup {
    private var setupOpen by mutableStateOf(false)

    @Composable
    fun Content() {
        Box {
            OptimizerScreen()
            if (setupOpen) ConfigurationScreen(remember { NavigationState() })
        }
    }

    /** Replaces the Setup field [tag] with [text], then closes Setup again. */
    fun ComposeUiTest.typeInSetup(tag: String, text: String) {
        runOnUiThread { setupOpen = true }
        waitForIdle()
        onNodeWithTag(tag).performTextReplacement(text)
        waitForIdle()
        runOnUiThread { setupOpen = false }
        waitForIdle()
        // Typing in one of the Optimizer's own fields left its page at the top, above its view tabs.
        onNodeWithTag("opt-title").performScrollTo()
        waitForIdle()
    }
}

/**
 * In the whole app: opens Setup from the rail, replaces each field named by its tag, and returns to the Signal
 * chain. The Optimizer is composed afresh there, so its Settings control is closed again.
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
    openStep(CalibrationStepId.SIGNAL_CHAIN)
}
