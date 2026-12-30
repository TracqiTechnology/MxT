package replay

import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.jupiter.api.Tag
import replay.OptimizerW9Interactions.applyProfile
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import kotlin.test.Test
import kotlin.time.Duration.Companion.minutes

/** Simulate opens on the DS1 bank and map slot the car's log ran. */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class SimulateLogSlotReplayTest {

    @Test
    @RequiresPrivateTestData
    fun `404E Stage 1 Simulate reads the map slot its log ran`() {
        val pair = OptimizerW9.med17Pairs.first()
        var logs: File? = null
        var session: ReplaySession? = null
        try {
            OptimizerW9Interactions.withDefaultParameters {
                val open = DraftSessions.open(PrivateTestData.file(pair.xdf), PrivateTestData.file(pair.bin), family = pair.platform)
                    .also { session = it }
                applyProfile(pair)
                val log = PrivateTestData.file(pair.logs.single { it.endsWith(OptimizerW9.PVDG1_LOG) })
                val directory = OptimizerW9Interactions.logDirectory(listOf(log)).also { logs = it }
                OptimizerW9Interactions.openCarWithLogs(directory)
                runReplayUiTest(testTimeout = 5.minutes) {
                    setContent {
                        val navigation = remember { NavigationState(initialEcuPlatform = pair.platform, initialCarOpen = true) }
                        MxTAppWithCar(navigation, fixture = open.fixture)
                    }
                    onNodeWithTag("rail-sub-Simulate").performClick()
                    waitUntil("Simulate reads the log's slot", timeoutMillis = 120_000) {
                        selected("sim-ds1-bank-ethanol") && selected("sim-ds1-slot-1")
                    }
                }
            }
        } finally {
            try {
                session?.close()
            } finally {
                logs?.deleteRecursively()
            }
        }
    }

    private fun ComposeUiTest.selected(tag: String): Boolean =
        onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().any { it.config.getOrNull(SemanticsProperties.Selected) == true }
}
