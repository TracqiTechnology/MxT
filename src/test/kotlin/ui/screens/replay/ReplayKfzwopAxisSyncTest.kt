package ui.screens.replay

import replay.typeMed17MaxLoad
import support.RealWiringTestBase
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
 * Bug #15 / B2 (404E): the MED17 KFZW screen must not take KFMIOP's 14-point load axis.
 *
 * After a raised Max Load the MED17 KFZW screen offers no Apply (it has no sync banner: the page's one write takes the
 * ignition axis along by its tick), and writing a KFZW cell leaves the shared axis storage byte-identical to stock
 * (KFZWOP: 12x2 bytes of SRLOPUW raw 0x9B5260, shared by 18 XDF tables; KFZW: 16x2 bytes raw 0x9D98D6, shared by
 * 68). Expected stock bytes are read from the untouched stock copy.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwopAxisSyncTest : Med17RealWiringTestBase() {

    @Test
    fun med17KfzwIsNotOfferedKfmiopsLoadAxisAndItsWritePreservesSharedAxes() {
        val kfzwDef = parsedMap(KFZW_TITLE)!!.first
        val kfzwAxisAddr = kfzwDef.xAxis!!.address.toLong()
        val stockKfzwAxis = readBinBytes(stockBinCopy, kfzwAxisAddr, 16 * 2)
        val kfzwopAxisAddr = parsedMap(KFZWOP_TITLE)!!.first.xAxis!!.address.toLong()
        val stockKfzwopAxis = readBinBytes(stockBinCopy, kfzwopAxisAddr, 12 * 2)
        val stockLoad = parsedMap(KFMIOP_TITLE)!!.second.xAxis.last()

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
            waitForIdle()
            typeMed17MaxLoad(stockLoad * 1.10, ignition = false, monitor = false)
            waitForIdle()

            screen = 1
            waitForIdle()
            onNodeWithTag("kfzw-sync-x-reference", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("kfzw-sync-x-apply", useUnmergedTree = true).assertDoesNotExist()

            // Take the Max Load back and write one typed cell: the axis the maps share stays.
            screen = 0
            waitForIdle()
            onNodeWithText("Reset Target").performScrollTo().performClick()
            screen = 1
            waitForIdle()
            onNodeWithTag("torque-timing-map-plate").performScrollTo()
            val cell = "kfzw-calculated-cell-0-0"
            val typed = onNodeWithTag(cell).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }.toDouble() - 0.75
            editCell(cell, "%.2f".format(java.util.Locale.ROOT, typed))
            assertEquals("Write KFZW to Rev. 1", pageWriteLabel())
            pageWriteButton().performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertTrue(pageStatus().contains("Written successfully"), "KFZW write must succeed, got: ${pageStatus()}")
        }

        assertContentEquals(
            stockKfzwopAxis.toList(),
            readBinBytes(tempBinFile, kfzwopAxisAddr, 12 * 2).toList(),
            "the write must leave the shared SRLOPUW axis byte-identical to stock"
        )
        assertContentEquals(
            stockKfzwAxis.toList(),
            readBinBytes(tempBinFile, kfzwAxisAddr, 16 * 2).toList(),
            "KFZW shared axis must stay byte-identical to stock"
        )
    }
}

/**
 * The offer to take KFMIOP's RPM breakpoints for KFZWOP, on MED9, where KFZWOP stands on axis storage of its own
 * (1K090711S.xdf: KFZWOP's RPM axis at 0x1CA902, KFMIOP's at 0x1CD672; both 16 breakpoints). The MED17 page has no KFZWOP.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayMed9KfzwopAxisSyncTest : RealWiringTestBase(
    data.model.EcuPlatform.MED9,
    "example/med9/1K090711S.xdf",
    "example/med9/MED9_STOCK.bin",
    "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json",
    probeTable = "Optimal Ignition Angle (KFZWOP)",
) {

    @Test
    fun rpmAxisSyncStillAppliesWhereLengthsMatch() {
        val zwopRpm = replay.RawXdf(xdfFile).tables.first { "(KFZWOP)" in it.name }.y!!
        val stockRpm = zwopRpm.values(stockBinCopy.readBytes()).flatten()
        val wanted = stockRpm.last() + 200.0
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
            onNode(editor).performTextReplacement("%.0f".format(java.util.Locale.ROOT, wanted))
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
            val sharer = "(KFZWOP2)"
            assertTrue(
                textsContaining(sharer).isNotEmpty(),
                "before writing the shared RPM axis, the prompt must list '$sharer'"
            )
            onNode((hasText("Yes") or hasText("Write anyway")) and hasClickAction()).performClick()
            waitForIdle()

            // On disk: KFZWOP's RPM axis ends at the applied breakpoint.
            assertEquals(
                wanted, zwopRpm.values(tempBinFile.readBytes()).flatten().last(), zwopRpm.oneCount(stockBinCopy.readBytes()) / 2 + 1e-6,
                "the applied rpm breakpoint must be on disk"
            )
            assertTrue(
                pageStatus().contains("Written successfully"),
                "KFZWOP write after RPM sync must succeed, got: ${pageStatus()}"
            )
        }
    }
}
