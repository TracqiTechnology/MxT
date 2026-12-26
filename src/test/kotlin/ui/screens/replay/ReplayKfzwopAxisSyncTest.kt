package ui.screens.replay

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsProperties
import replay.pageWriteLabel
import replay.ComposeInteractions.editCell
import replay.pageWriteButton
import replay.pageStatus
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import support.textsContaining
import support.typeKfmiopTargetBoost
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Bug #15 / B2 + B4 (404E): the MED17 KFZW/KFZWOP screens must no longer take
 * KFMIOP's 14-point load axis.
 *
 * B2: with the KFMIOP 5200 mbar workflow active, the load-axis sync banner is
 * reference-only (no Apply), and writing KFZWOP/KFZW leaves the shared axis
 * storage byte-identical to stock (KFZWOP: 12x2 bytes of SRLOPUW raw
 * 0x9B5260, shared by 18 XDF tables; KFZW: 16x2 bytes raw 0x9D98D6, shared
 * by 68). Expected stock bytes are read from the untouched stock copy.
 *
 * B4: the RPM-axis sync keeps offering Apply where the breakpoint counts match
 * (16 == 16); the subsequent write first lists the maps sharing that RPM axis,
 * then succeeds with the applied value on disk.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwopAxisSyncTest : Med17RealWiringTestBase() {

    @Test
    fun med17LoadAxisSyncIsReferenceOnlyAndWritePreservesSharedAxes() {
        val kfzwopDef = parsedMap(KFZWOP_TITLE)!!.first
        val kfzwDef = parsedMap(KFZW_TITLE)!!.first
        val kfzwopAxisAddr = kfzwopDef.xAxis!!.address.toLong()
        val kfzwAxisAddr = kfzwDef.xAxis!!.address.toLong()
        val stockKfzwopAxis = readBinBytes(stockBinCopy, kfzwopAxisAddr, 12 * 2)
        val stockKfzwAxis = readBinBytes(stockBinCopy, kfzwAxisAddr, 16 * 2)

        runReplayUiTest {
            var screen by mutableStateOf(0)
            setFixtureContent {
                di.ProvideCarScope(ui.navigation.currentCarContext(), scopeKey = "test-car") {
                    ui.screens.torquetiming.TorqueTimingScreen(
                        navState = null,
                        initialPill = when (screen) {
                            0 -> ui.screens.torquetiming.TorqueTimingPill.KFMIOP
                            1 -> ui.screens.torquetiming.TorqueTimingPill.KFZWOP
                            else -> ui.screens.torquetiming.TorqueTimingPill.KFZW
                        }
                    )
                }
            }
            // Drive the KFMIOP 5200 workflow so the 14-pt load axis is emitted.
            typeKfmiopTargetBoost("5200")

            // KFZWOP: banner is reference-only, Apply does not exist.
            screen = 1
            waitForIdle()
            // By banner and button text first, so older code fails on the
            // offered Apply and not on a newer tag.
            assertEquals(1, textsContaining("KFMIOP load axis was recalculated.").size, "premise: load-axis banner shown")
            assertEquals(
                textsContaining("KFMIOP RPM axis was edited.").size,
                onAllNodes(hasText("Apply to KFZWOP") and hasClickAction()).fetchSemanticsNodes().size,
                "the MED17 load-axis banner must be reference only: " +
                    "the only 'Apply to KFZWOP' allowed is the RPM banner's"
            )
            onNodeWithTag("kfzwop-sync-x-reference", useUnmergedTree = true).assertExists()
            onNodeWithTag("kfzwop-sync-x-apply", useUnmergedTree = true).assertDoesNotExist()

            // KFZW: same reference-only banner. Checked before any write —
            // a write invalidates the scoped sync value by design.
            screen = 2
            waitForIdle()
            onNodeWithTag("kfzw-sync-x-reference", useUnmergedTree = true).assertExists()
            onNodeWithTag("kfzw-sync-x-apply", useUnmergedTree = true).assertDoesNotExist()

            // Write KFZWOP — should succeed without touching the shared axis.
            screen = 1
            waitForIdle()
            // The 5200 target is in the page's one write, and torque cannot encode it: KFZWOP is written by itself
            // once the target is taken back, with one cell typed.
            screen = 0
            waitForIdle()
            onNodeWithText("Reset Target").performScrollTo().performClick()
            screen = 1
            waitForIdle()
            onNodeWithTag("torque-timing-map-plate").performScrollTo()
            val cell = "kfzwop-calculated-cell-0-0"
            val typed = onNodeWithTag(cell).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }.toDouble() - 0.75
            editCell(cell, "%.2f".format(java.util.Locale.ROOT, typed))
            assertEquals("Write KFZWOP to Rev. 1", pageWriteLabel())
            pageWriteButton().performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertTrue(
                pageStatus().contains("Written successfully"),
                "KFZWOP write must succeed, got: ${pageStatus()}"
            )
        }

        // The 12-point SRLOPUW axis and the 16-point KFZW axis are untouched.
        assertContentEquals(
            stockKfzwopAxis.toList(),
            readBinBytes(tempBinFile, kfzwopAxisAddr, 12 * 2).toList(),
            "KFZWOP write must leave the shared SRLOPUW axis byte-identical to stock"
        )
        assertContentEquals(
            stockKfzwAxis.toList(),
            readBinBytes(tempBinFile, kfzwAxisAddr, 16 * 2).toList(),
            "KFZW shared axis must stay byte-identical to stock"
        )
    }

    @Test
    fun rpmAxisSyncStillAppliesWhereLengthsMatch() {
        // 404E: KFMIOP and KFZWOP both have 16 RPM breakpoints (KFZW has 20,
        // so its RPM banner is reference-only by design).
        runReplayUiTest {
            var screen by mutableStateOf(0)
            setFixtureContent {
                di.ProvideCarScope(ui.navigation.currentCarContext(), scopeKey = "test-car") {
                    ui.screens.torquetiming.TorqueTimingScreen(
                        navState = null,
                        initialPill = if (screen == 0) ui.screens.torquetiming.TorqueTimingPill.KFMIOP
                        else ui.screens.torquetiming.TorqueTimingPill.KFZWOP
                    )
                }
            }
            waitForIdle()

            // Edit KFMIOP's last RPM breakpoint (16-point axis) upward.
            val cell = onNodeWithTag("kfmiop-output-y_cell_0_15")
            cell.performScrollTo()
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            // The KFMIOP screen also has the two pressure text fields; the
            // axis editor is the focused one.
            val editor = hasSetTextAction() and androidx.compose.ui.test.isFocused()
            onNode(editor).performTextReplacement("7200")
            onNode(editor).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            // KFZWOP: the RPM banner still offers Apply (16 == 16). The RPM
            // banner is the first of the two, so its Apply is the first match.
            screen = 1
            waitForIdle()
            val applies = onAllNodes(hasText("Apply to KFZWOP") and hasClickAction())
            assertTrue(applies.fetchSemanticsNodes().isNotEmpty(), "the RPM banner must offer Apply")
            applies[0].performClick()
            waitForIdle()

            // The RPM breakpoint puts KFMIOP and KFMIRL in the same write as KFZWOP.
            assertEquals("Write 3 maps to Rev. 1", pageWriteLabel())
            pageWriteButton().performClick()
            waitForIdle()
            // The applied axis is shared storage: before it is written, the
            // user must be shown another map that reads it. (Writing the applied
            // value alone already worked on older code; doing it unasked is the bug.)
            val sharer = "Opt model ref ignition of exh cam in data input pos HOM"
            assertTrue(
                textsContaining(sharer).isNotEmpty(),
                "before writing the shared RPM axis, the prompt must list '$sharer'"
            )
            onNode((hasText("Yes") or hasText("Write anyway")) and hasClickAction()).performClick()
            waitForIdle()

            // On disk: the RPM axis (16-bit LE, eq X*0.25) ends at the applied
            // 7200 rpm -> raw 28800.
            val axis = java.nio.ByteBuffer
                .wrap(readBinBytes(tempBinFile, parsedMap(KFZWOP_TITLE)!!.first.yAxis!!.address.toLong(), 16 * 2))
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            assertEquals(
                28800, (0 until 16).map { java.lang.Short.toUnsignedInt(axis.short) }.last(),
                "the applied 7200 rpm breakpoint must be on disk"
            )
            assertTrue(
                pageStatus().contains("Written successfully"),
                "KFZWOP write after RPM sync must succeed, got: ${pageStatus()}"
            )
        }
    }
}
