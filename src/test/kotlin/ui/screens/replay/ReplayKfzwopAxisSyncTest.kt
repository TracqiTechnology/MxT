package ui.screens.replay

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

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
 * B4 (regression control): the RPM-axis sync keeps offering Apply where the
 * breakpoint counts match (16 == 16), and the subsequent write succeeds.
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

        runComposeUiTest {
            var screen by mutableStateOf(0)
            setContent {
                when (screen) {
                    0 -> ui.screens.kfmiop.KfmiopScreen()
                    1 -> ui.screens.kfzwop.KfzwopScreen()
                    else -> ui.screens.kfzw.KfzwScreen()
                }
            }
            // Drive the KFMIOP 5200 workflow so the 14-pt load axis is emitted.
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            // KFZWOP: banner is reference-only, Apply does not exist.
            screen = 1
            waitForIdle()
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
            onNodeWithTag("kfzwop-write-button").performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertTrue(
                nodeText("kfzwop-write-status").contains("Written successfully"),
                "KFZWOP write must succeed, got: ${nodeText("kfzwop-write-status")}"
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
        runComposeUiTest {
            var screen by mutableStateOf(0)
            setContent {
                when (screen) {
                    0 -> ui.screens.kfmiop.KfmiopScreen()
                    else -> ui.screens.kfzwop.KfzwopScreen()
                }
            }
            waitForIdle()

            // Edit KFMIOP's last RPM breakpoint (16-point axis) upward.
            val cell = onNodeWithTag("kfmiop-output-y_cell_0_15")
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

            // KFZWOP: the RPM banner still offers Apply (16 == 16).
            screen = 1
            waitForIdle()
            onNodeWithTag("kfzwop-sync-y-apply", useUnmergedTree = true).assertExists()
            onNodeWithTag("kfzwop-sync-y-apply", useUnmergedTree = true).performClick()
            waitForIdle()

            onNodeWithTag("kfzwop-write-button").performClick()
            waitForIdle()
            onNodeWithTag("write-confirm-yes").performClick()
            waitForIdle()
            assertTrue(
                nodeText("kfzwop-write-status").contains("Written successfully"),
                "KFZWOP write after RPM sync must succeed, got: ${nodeText("kfzwop-write-status")}"
            )
        }
    }
}
