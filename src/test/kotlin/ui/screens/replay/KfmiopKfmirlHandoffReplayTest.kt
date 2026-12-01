package ui.screens.replay

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.preferences.kfzw.KfzwPreferences
import domain.math.map.Map3d
import replay.ReplayFixtures
import support.RealWiringTestBase
import support.RequiresPrivateTestData
import ui.screens.med17.BinaryDiffHelper
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Bug #13 reproduction (Balazs, Apr/Jul/Dec: "KFLMIOP calculated doesn't
 * transfer over to KFMIRL"): the calculated KFMIOP published by the KFMIOP
 * screen must still reach KFMIRL after MxT's own writes to the same BIN, and
 * must be dropped with a visible reason when the BIN changes outside MxT.
 *
 * Real wiring end to end: real XDF + BIN loaded via the preference flows with
 * the parser collectors running, screens driven by test tag / visible text.
 * Each flow uses one compose block per app "screen visit"; the write and the
 * app's own asynchronous re-parse complete between the visits, exactly like a
 * user writing on the KFMIOP tab and then opening the KFMIRL tab.
 *
 * Expected transfer values are screen-to-screen displayed values (FR
 * MED17.1.62 ~1847119-1847120 / 1847415: KFMIRL is populated as the inverse of
 * KFMIOP, so what KFMIOP shows is what KFMIRL must consume). The anti-vacuity
 * anchor is the stock KFMIOP cell hand-decoded from the BIN bytes at the
 * XDF-declared address — never computed by MxT code.
 */
@OptIn(ExperimentalTestApi::class)
abstract class KfmiopKfmirlHandoffReplayTest : RealWiringTestBase() {

    /** Platform display label of the KFMIOP tab ("KFLMIOP" on MED17). */
    protected abstract val kfmiopLabel: String
    /** Last (highest-load) column index of the KFMIOP table. */
    protected abstract val lastCol: Int
    /** Stock KFMIOP z[0][lastCol], hand-decoded from BIN bytes + XDF equation. */
    protected abstract val stockAnchorLastCol: Double

    private val writeKfmiopButton get() = "Write $kfmiopLabel"

    // ── helpers ────────────────────────────────────────────────────────────

    private fun ComposeUiTest.textOf(tag: String): String =
        onNodeWithTag(tag).fetchSemanticsNode()
            .config[SemanticsProperties.Text].joinToString("") { it.text }

    private fun ComposeUiTest.typeRaisedTargets() {
        onNodeWithTag("kfmiop-target-map").performTextReplacement("4000")
        onNodeWithTag("kfmiop-target-boost").performTextReplacement("3300")
        waitForIdle()
    }

    /** Ages the temp BIN so any subsequent write visibly changes lastModified. */
    private fun ageBin() {
        assertTrue(
            tempBinFile.setLastModified(tempBinFile.lastModified() - 60_000),
            "could not age the temp BIN"
        )
    }

    private fun kfmiopDef(): TableDefinition = mapListEntry(kfmiopTitle).first

    private fun readKfmiopZBytes(): ByteArray {
        val z = kfmiopDef().zAxis
        val length = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
        return BinaryDiffHelper.readBytes(tempBinFile, z.address.toLong(), length)
    }

    /** Opens the KFMIRL screen, asserts the hand-off banner, applies it. */
    private fun ComposeUiTest.openKfmirlAndUseResult() {
        setContent { ui.screens.kfmirl.KfmirlScreen() }
        waitForIdle()
        assertTrue(
            onAllNodesWithTag("kfmirl-use-kfmiop").fetchSemanticsNodes().isNotEmpty(),
            "the calculated $kfmiopLabel hand-off banner must be offered on KFMIRL"
        )
        onNodeWithTag("kfmirl-use-kfmiop").performClick()
        waitForIdle()
    }

    // ── (a) KFMIOP calculate → Write → KFMIRL shows and uses the result ────

    @Test
    fun calculatedKfmiopSurvivesItsOwnWriteAndReachesKfmirl() {
        ageBin()
        var capturedText = ""

        // Visit 1: KFMIOP tab — type raised targets, write to the BIN. The
        // app's background re-parse is held back (parse lock) until the screen
        // is closed, pinning the user flow where navigation happens before the
        // re-parse — the exact window Balazs's reports describe.
        val parseLock = replay.ReplayHarness.parseMutex()
            ?: fail("BinParser parse lock not reachable")
        kotlinx.coroutines.runBlocking { parseLock.lock() }
        try {
            runComposeUiTest {
                setContent { ui.screens.kfmiop.KfmiopScreen() }
                typeRaisedTargets()
                capturedText = textOf("kfmiop-output-cell-0-$lastCol")
                assertTrue(
                    abs(capturedText.toDouble() - stockAnchorLastCol) > 0.05,
                    "anti-vacuity: calculated $capturedText must differ from hand-decoded stock $stockAnchorLastCol"
                )
                onNodeWithText(writeKfmiopButton).performClick()
                waitForIdle()
                onNodeWithText("Yes").performClick()
                waitForIdle()
            }
        } finally {
            parseLock.unlock()
        }

        // Bytes on disk: only the KFMIOP table's regions changed.
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinFile, tempBinFile, kfmiopDef())

        // Let the app's own re-parse of the written BIN finish.
        session.awaitShownMatchesDisk(listOf(kfmiopDef()))

        // Visit 2: KFMIRL tab — the result survived MxT's own write.
        runComposeUiTest {
            openKfmirlAndUseResult()
            val applied = textOf("kfmirl-input-cell-0-$lastCol").toDouble()
            assertTrue(
                abs(applied - capturedText.toDouble()) <= 0.05,
                "KFMIRL must consume the displayed $kfmiopLabel result: got $applied, " +
                    "expected $capturedText (±0.05 display quantum)"
            )
        }
    }

    // ── (b) unrelated MxT write in between — deterministic red on master ───

    @Test
    fun calculatedKfmiopSurvivesAnUnrelatedWrite() {
        ageBin()
        var capturedText = ""

        // Visit 1: KFMIOP tab — type targets and edit the RPM (Y) axis through
        // the screen so the axis-sync flow (also consumed by KFZW/KFZWOP) is
        // pinned across the write. No write from this screen.
        runComposeUiTest {
            setContent { ui.screens.kfmiop.KfmiopScreen() }
            typeRaisedTargets()

            val yCellTag = "kfmiop-output-y_cell_0_0"
            val originalY0 = textOf(yCellTag).toDouble()
            onNodeWithTag(yCellTag).performClick(); waitForIdle()
            onNodeWithTag(yCellTag).performClick(); waitForIdle()
            val editor = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(yCellTag)))
            editor.performTextReplacement("%.2f".format(originalY0 + 24.0))
            editor.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            capturedText = textOf("kfmiop-output-cell-0-$lastCol")
        }

        // Between visits: an unrelated write through the production path —
        // change one KFZW cell to another cell's (encodable) value and commit.
        val unrelated = KfzwPreferences.getSelectedMap()
            ?: fail("KFZW map not resolved by the profile")
        val modified = Map3d(unrelated.second)
        val cell = findDifferingNeighborCell(modified)
        modified.zAxis[cell.first][cell.second] = modified.zAxis[cell.third][cell.second]

        val kfmiopBytesBefore = readKfmiopZBytes()
        val modifiedBefore = tempBinFile.lastModified()
        // Writes through the production BinWriter and waits for the app's own re-parse.
        session.write(unrelated.first, modified)

        assertTrue(
            tempBinFile.lastModified() != modifiedBefore,
            "the unrelated write must change the BIN's lastModified"
        )
        assertTrue(
            kfmiopBytesBefore.contentEquals(readKfmiopZBytes()),
            "the unrelated write must leave the KFMIOP bytes untouched"
        )
        // Bytes on disk changed, and only inside the unrelated table's regions.
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinFile, tempBinFile, unrelated.first)

        // Visit 2: KFMIRL tab — the result and the axis sync both survived.
        runComposeUiTest {
            setContent { ui.screens.kfmirl.KfmirlScreen() }
            waitForIdle()
            assertTrue(
                onAllNodesWithTag("kfmirl-use-kfmiop").fetchSemanticsNodes().isNotEmpty(),
                "the calculated $kfmiopLabel hand-off banner must survive an unrelated MxT write"
            )
            // The RPM-axis sync (same survival mechanism KFZW/KFZWOP rely on).
            onNodeWithText("$kfmiopLabel RPM axis was edited.").assertExists()

            onNodeWithTag("kfmirl-use-kfmiop").performClick()
            waitForIdle()
            // No re-publish was possible (KFMIOP bytes untouched, screen closed),
            // so the transfer must be text-exact.
            assertEquals(
                capturedText, textOf("kfmirl-input-cell-0-$lastCol"),
                "KFMIRL must consume exactly the value the $kfmiopLabel screen displayed"
            )
        }
    }

    /** Finds (row, col, otherRow) where z[row][col] != z[otherRow][col]. */
    private fun findDifferingNeighborCell(map: Map3d): Triple<Int, Int, Int> {
        for (r in 0 until map.zAxis.size - 1) {
            for (c in map.zAxis[r].indices) {
                if (map.zAxis[r][c] != map.zAxis[r + 1][c]) return Triple(r, c, r + 1)
            }
        }
        fail("unrelated table has no two differing cells to swap")
    }

    // ── (c) external modification → dropped with a visible reason ──────────

    @Test
    fun externalBinModificationDropsTheResultWithAVisibleReason() {
        ageBin()

        // Visit 1: KFMIOP tab — publish a calculated result.
        runComposeUiTest {
            setContent { ui.screens.kfmiop.KfmiopScreen() }
            typeRaisedTargets()
        }

        // Between visits: modify the BIN outside MxT — flip the last byte and
        // force a different lastModified (avoids same-millisecond flakiness).
        RandomAccessFile(tempBinFile, "rw").use { raf ->
            raf.seek(raf.length() - 1)
            val b = raf.read()
            raf.seek(raf.length() - 1)
            raf.write(b xor 0x01)
        }
        assertTrue(tempBinFile.setLastModified(tempBinFile.lastModified() + 5_000))

        // Visit 2: KFMIRL tab — dropped, with the reason visible, no Use button.
        runComposeUiTest {
            setContent { ui.screens.kfmirl.KfmirlScreen() }
            waitForIdle()
            onNodeWithTag("kfmirl-workspace-status").assertExists()
            assertEquals(
                "The calculated $kfmiopLabel result was discarded: the BIN was modified outside MxT.",
                textOf("kfmirl-workspace-status")
            )
            assertEquals(
                0, onAllNodesWithTag("kfmirl-use-kfmiop").fetchSemanticsNodes().size,
                "a dropped result must not offer the Use button"
            )
        }
    }
}

/**
 * MED17 404E variant (private fixtures from me7-internal, installed by Gradle;
 * skipped when absent, required in same-repo CI). Stock anchor: XDF 'Opt eng tq'
 * z at 0x9CFCFA − baseoffset 0x980000 = file offset 0x4FCFA, 16-bit LE,
 * equation X*0.00152587890625; z[0][13] bytes af 0d → raw 0x0DAF = 3503 →
 * 5.34515380859375 %.
 */
@RequiresPrivateTestData
class Med17KfmiopKfmirlHandoffReplayTest : KfmiopKfmirlHandoffReplayTest() {
    override val platform = EcuPlatform.MED17
    override val xdfFixture get() = ReplayFixtures.MED17_404E_XDF
    override val binFixture get() = ReplayFixtures.MED17_404E_BIN
    override val profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    override val kfmiopTitle = "Opt eng tq"
    override val kfmiopLabel = "KFLMIOP"
    override val lastCol = 13
    override val stockAnchorLastCol = 5.34515380859375
}

/**
 * ME7 551M variant (public fixtures, still in this repository). Stock anchor:
 * XDF 'KFMIOP' z at 0x16186 (baseoffset 0), 16-bit LE, equation 0.001526*X;
 * z[0][10] bytes b9 8e → raw 0x8EB9 = 36537 → 55.755462 %.
 */
class Me7KfmiopKfmirlHandoffReplayTest : KfmiopKfmirlHandoffReplayTest() {
    override val platform = EcuPlatform.ME7
    override val xdfFixture get() = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    override val binFixture get() = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    override val profileResource = "/profiles/MBox.mxtprofile.json"
    override val kfmiopTitle = "KFMIOP"
    override val kfmiopLabel = "KFMIOP"
    override val lastCol = 10
    override val stockAnchorLastCol = 55.755462
}
