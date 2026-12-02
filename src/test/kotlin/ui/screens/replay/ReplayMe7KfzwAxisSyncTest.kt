package ui.screens.replay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import data.preferences.kfzw.KfzwPreferences
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import support.nodeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15 on ME7 551M (KFZW screen), through the app's real wiring.
 *
 * The MED17-only fix must leave ME7 behaviour unchanged: after the KFMIOP
 * 5200 mbar workflow, the KFZW load-axis banner still offers Apply (KFMIOP has
 * 11 load breakpoints, the MBox profile's KFZW 12, so Apply stretches KFZW's
 * own axis as before). The profile's KFZW is the XDF's first 'KFZW': load axis
 * raw 0x100FF, 12 x 8-bit, eq 0.75 * X (8D0907551M-20190711.xdf lines
 * 2741-2753), so it can encode at most 255 * 0.75 = 191.25 % — a ~496 % axis
 * cannot be written. That axis storage is also read by KFZW2 and KFZWMS, so
 * the write first shows the shared-axis prompt; confirming must then show the
 * writer's real reason (Part A) and leave the BIN byte-identical.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayMe7KfzwAxisSyncTest : Me7RealWiringTestBase() {

    @Test
    fun me7KfzwKeepsLoadAxisStretchAndShowsWriterReason() {
        val (kfzwDef, _) = KfzwPreferences.getSelectedMap() ?: error("profile KFZW not resolved")
        val x = kfzwDef.xAxis!!
        assertEquals(0x100FF, x.address, "premise: the profile's KFZW is the 8-bit-load variant")
        assertEquals(8, x.sizeBits)
        assertEquals(12, x.indexCount)
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            var screen by mutableStateOf(0)
            setContent {
                when (screen) {
                    0 -> ui.screens.kfmiop.KfmiopScreen()
                    else -> ui.screens.kfzw.KfzwScreen()
                }
            }
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            screen = 1
            waitForIdle()
            // ME7 unchanged: Apply is offered even though 11 != 12.
            onNodeWithTag("kfzw-sync-x-apply", useUnmergedTree = true).assertExists()
            onNodeWithTag("kfzw-sync-x-reference", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("kfzw-sync-x-apply", useUnmergedTree = true).performClick()
            waitForIdle()

            onNodeWithTag("kfzw-write-button").performClick()
            waitForIdle()
            onNodeWithTag("shared-axis-warning").assertExists()
            val listed = nodeText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }
            assertTrue("KFZW2" in listed && "KFZWMS" in listed, "prompt must list KFZW2 and KFZWMS; got: $listed")

            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            val status = nodeText("kfzw-write-status")
            assertTrue(
                status.contains("Refusing to write 'KFZW'") &&
                    status.contains("outside 8-bit unsigned range") && status.contains("191.25"),
                "status must carry the writer's reason with the encodable maximum, got: $status"
            )
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }
}
