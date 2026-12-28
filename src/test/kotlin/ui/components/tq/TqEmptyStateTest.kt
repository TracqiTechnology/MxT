package ui.components.tq

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import ui.theme.MxTTheme
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class TqEmptyStateTest {
    @Test
    fun `empty plate can show a single action and optional sentence`() = runComposeUiTest {
        val showCause = mutableStateOf(true)
        setContent {
            MxTTheme {
                if (showCause.value) {
                    TqEmptyState(
                        title = "KFWDKMSN is not in this definition",
                        sentence = "This file needs a matching definition.",
                        actionLabel = "Open Setup",
                        onAction = { showCause.value = false },
                    )
                } else {
                    TqEmptyState(title = "No logs yet")
                }
            }
        }

        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        onNodeWithText("KFWDKMSN is not in this definition").assertExists()
        onNodeWithText("This file needs a matching definition.").assertExists()
        onAllNodes(button).assertCountEquals(1)
        onNodeWithText("Open Setup").performClick()
        onNodeWithText("No logs yet").assertExists()
        onNodeWithText("This file needs a matching definition.").assertDoesNotExist()
        onAllNodes(button).assertCountEquals(0)
    }
}
