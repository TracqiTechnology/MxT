package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runSkikoComposeUiTest
import data.model.EcuPlatform
import data.preferences.mlhfm.MlhfmPreferences
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.openTab
import replay.AxisRescalerKfzwSession.tagText
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.toolLogsLabel
import replay.ClosedOpenLoopW8.exists
import replay.ClosedOpenLoopW8.textExists
import replay.ClosedOpenLoopW8.waitFor
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * MED9 Open Loop with the MLHFM slot pointed at MSHFMTPH (a shared profile can do that) and a log that
 * carries its own wideband channel: the screen must still refuse, offer no correction tab and write nothing.
 */
@Tag("replay")
@OptIn(ExperimentalTestApi::class)
class ClosedOpenLoopW8Med9OpenLoopGuardTest {

    @Test
    fun `MED9 Open Loop stays refused when the MLHFM slot points at MSHFMTPH and a log is loaded`() {
        ClosedOpenLoopW8.onPlatform(EcuPlatform.MED9) {
            val log = ClosedOpenLoopW8.logCopy(ClosedOpenLoopW8.MED9_OPEN_LOOP_LOG)
            ClosedOpenLoopW8.open(ReplayFixtures.MED9_XDF, ReplayFixtures.MED9_BIN, ClosedOpenLoopW8.MED9_PROFILE).use { s ->
                val stock = s.bytes()
                MlhfmPreferences.setSelectedMap(s.shown(ClosedOpenLoopW8.MSHFMTPH).first)
                val chooser = FakeFileChooser()
                val navState = NavigationState()
                runSkikoComposeUiTest(size = Size(1800f, 2000f), testTimeout = 10.minutes) {
                    setContent {
                        CompositionLocalProvider(
                            LocalClipboardManager provides InMemoryClipboard(),
                            LocalFileChooser provides chooser
                        ) { MxTAppWithCar(navState) }
                    }
                    waitForIdle()
                    openRail("Calibration")
                    openTab("Open Loop")
                    assertEquals(ClosedOpenLoopW8.MED9_REASON, tagText("ol-platform-unavailable"))
                    importOnTool(chooser, listOf(log))
                    assertTrue(waitFor { toolLogsLabel() == "1 log from R0" }, "the car never took the log: ${toolLogsLabel()}")
                    waitFor(8_000) { false } // time for a correction to appear, if the screen were to make one
                    assertTrue(!exists("ol-log-problem"), "the MED9 log was read: " +
                        (if (exists("ol-log-problem")) tagText("ol-log-problem") else ""))
                    assertEquals(ClosedOpenLoopW8.MED9_REASON, tagText("ol-platform-unavailable"))
                    onNodeWithTag("ol-tab-1").assertIsNotEnabled()
                    onNodeWithTag("ol-tab-2").assertIsNotEnabled()
                    onNodeWithText("Write MLHFM to R1").assertDoesNotExist()
                }
                assertContentEquals(stock, s.bytes(), "nothing was written")
            }
        }
    }
}
