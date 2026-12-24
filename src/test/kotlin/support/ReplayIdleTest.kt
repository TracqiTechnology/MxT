package support

import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What "idle" means in a replay: the app has finished its background work too. */
@OptIn(ExperimentalTestApi::class)
class ReplayIdleTest {
    private val app = CoroutineScope(Job())
    private val shown = MutableStateFlow("waiting")

    @Test
    fun `waitForIdle returns with the result of background work on the screen`() = runReplayUiTest {
        setContent { val text by shown.collectAsState(); Text(text) }
        app.launch(AppDispatchers.io) {
            Thread.sleep(150)
            val parsed = withContext(AppDispatchers.default) { Thread.sleep(150); "parsed" }
            withContext(AppDispatchers.main) { shown.value = parsed }
        }
        waitForIdle()
        assertEquals("parsed", shown.value)
        onNodeWithText("parsed").assertTextEquals("parsed")
    }

    @Test
    fun `work that a change on the screen starts is waited for as well`() = runReplayUiTest {
        setContent {
            val text by shown.collectAsState()
            LaunchedEffect(text) {
                if (text == "clicked") withContext(AppDispatchers.default) { Thread.sleep(150); shown.value = "computed" }
            }
            Text(text)
        }
        shown.value = "clicked"
        waitForIdle()
        onNodeWithText("computed").assertExists()
    }

    @Test
    fun `work that a gate holds back is not waited for`() {
        val gate = WorkGate()
        val gated = GatedDispatchers(gate)
        runReplayUiTest {
            setContent { val text by shown.collectAsState(); Text(text) }
            gate.hold()
            app.launch(gated.io) { shown.value = "parsed" }
            waitForIdle()
            onNodeWithText("waiting").assertExists()
            gate.release()
            waitForIdle()
            onNodeWithText("parsed").assertExists()
        }
    }
}
