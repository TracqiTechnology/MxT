package ui.screens.me7.replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import domain.port.CalibrationMapSlot
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Tag
import ui.screens.closedloop.ClosedLoopScreen
import replay.ReplayTestBase
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.STOCK_XDF
import ui.screens.me7.replay.Me7ReplayWorkspace.Companion.STOCK_BIN
import support.runReplayUiTest

/**
 * Reproduction (MBox MLHFM, found with the KFZW variant fix): the 551M 2019 XDF
 * defines two MLHFM tables over the same 512 x u16 at 0x14254, "Linearization of MAF
 * voltage" (kg/h, 0.100000 * X) and "Linearization of MAF voltage (g/sec)"
 * (g/sec, 0.027778 * X). The name-only merge kept only the g/sec one, so the MBox
 * profile's kg/h MLHFM reference never reached the app's map list and the MLHFM
 * screen did not show the kg/h table the profile names. After the fix the screen
 * shows the profile's own kg/h table.
 *
 * Expected values are decoded by hand from the stock BIN (example/me7/bin/
 * 8D0907551M-0002.bin): raw u16 LE at 0x14254 + 2*511 = 12131 -> 12131 * 0.1 =
 * 1213.1 kg/h (the g/sec table would read 12131 * 0.027778 = 336.97); raw at
 * index 5 = 3 -> 0.3 kg/h.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Me7MboxMlhfmReplayTest : ReplayTestBase() {

    private val workspace = Me7ReplayWorkspace()

    @kotlin.test.AfterTest
    fun closeWorkspace() = workspace.close()

    @Test
    fun `2019 XDF + stock BIN - MBox MLHFM screen shows the kg-h table`() {
        workspace.load(STOCK_XDF, STOCK_BIN)
        // Independent of the fix: some MLHFM is parsed either way.
        workspace.awaitMapList(what = "2019 XDF parse with an MLHFM") { maps -> maps.any { it.first.tableName == "MLHFM" } }
        workspace.applyMBoxProfile()

        runReplayUiTest {
            setContent { workspace.fixture.ProvideKoin { ClosedLoopScreen() } }
            waitForIdle()
            onNodeWithTag("cl-tab-0").assertExists()
            onNodeWithText("MLHFM is not in this definition").assertDoesNotExist()
            onNodeWithTag("tool-logs-label").assertTextEquals("No logs yet")
        }

        val selected = assertNotNull(workspace.fixture.findMap(CalibrationMapSlot.MLHFM), "MLHFM selection")
        assertEquals("kg/h", selected.first.zAxis.unit)
        assertEquals(0x14254, selected.first.zAxis.address)
        val z = selected.second.zAxis
        assertEquals(512, z.size)
        assertTrue(abs(z[511][0] - 1213.1) < 1e-6, "MLHFM[511] = ${z[511][0]} kg/h, expected 1213.1")
        assertTrue(abs(z[5][0] - 0.3) < 1e-6, "MLHFM[5] = ${z[5][0]} kg/h, expected 0.3")
    }
}
