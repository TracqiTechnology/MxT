package ui.screens.replay

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import replay.clickPageWrite
import replay.pageBandText
import replay.pageStatus
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import support.nodeText
import support.textsContaining
import support.typeKfmiopTargetBoost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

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
        val (kfzwDef, _) = selectedMap(CalibrationMapSlot.KFZW) ?: error("profile KFZW not resolved")
        val x = kfzwDef.xAxis!!
        assertEquals(0x100FF, x.address, "premise: the profile's KFZW is the 8-bit-load variant")
        assertEquals(8, x.sizeBits)
        assertEquals(12, x.indexCount)
        val preWriteHash = sha256(tempBinFile)

        runReplayUiTest {
            var screen by mutableStateOf(0)
            setFixtureContent {
                di.ProvideCarScope(ui.navigation.currentCarContext(), scopeKey = "test-car") {
                    ui.screens.torquetiming.TorqueTimingScreen(
                        navState = null,
                        initialPill = if (screen == 0) ui.screens.torquetiming.TorqueTimingPill.KFMIOP
                        else ui.screens.torquetiming.TorqueTimingPill.KFZW
                    )
                }
            }
            // KFMIOP is in the same write: the sensor target scales the torque reference so that KFMIOP can be encoded.
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("2550")
            typeKfmiopTargetBoost("2550")

            screen = 1
            waitForIdle()
            val newerApply = onAllNodesWithTag("kfzw-sync-x-apply", useUnmergedTree = true).fetchSemanticsNodes().size
            val newerReference =
                onAllNodesWithTag("kfzw-sync-x-reference", useUnmergedTree = true).fetchSemanticsNodes().size
            // The load-axis banner is the last one, so its Apply is the last match.
            val applies = onAllNodes(hasText("Apply to KFZW") and hasClickAction())
            val offered = applies.fetchSemanticsNodes().size
            assertTrue(offered > 0, "the ME7 load-axis banner must offer Apply")
            applies[offered - 1].performClick()
            waitForIdle()

            // The target puts KFMIOP in the page's one write, so KFZW goes into the same batch.
            assertTrue("KFZW" in pageBandText(), "the band names KFZW: ${pageBandText()}")
                clickPageWrite()
            val warned = onAllNodesWithTag("shared-axis-warning").fetchSemanticsNodes().size
            val listed = if (warned == 0) emptyList() else
                nodeText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }
            onNode((hasText("Yes") or hasText("Write anyway")) and hasClickAction()).performClick()
            waitForIdle()

            // The writer's reason first, by text, so older code fails on the
            // missing message and not on a newer tag.
            assertEquals(
                1, textsContaining("Refusing to write 'KFZW'").size,
                "the screen must show the writer's reason for refusing the stretched KFZW load axis"
            )
            // ME7 unchanged: Apply is offered even though 11 != 12.
            assertEquals(1, newerApply, "ME7 load-axis banner keeps Apply")
            assertEquals(0, newerReference)
            assertEquals(1, warned, "the shared-axis prompt must have been shown")
            assertTrue("KFZWMS" in listed && "KFZW2" !in listed, "prompt must list KFZWMS without repeating KFZW2; got: $listed")
            val status = pageStatus()
            assertTrue(
                status.contains("Refusing to write 'KFZW'") &&
                    status.contains("outside 8-bit unsigned range") && status.contains("191.25"),
                "status must carry the writer's reason with the encodable maximum, got: $status"
            )
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }
}
