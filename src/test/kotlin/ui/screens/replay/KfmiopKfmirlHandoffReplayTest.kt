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
import replay.ReplayFixtures
import support.RealWiringTestBase
import support.RequiresPrivateTestData
import ui.screens.med17.BinaryDiffHelper
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.test.Test
import org.junit.jupiter.api.Tag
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
// The @Test methods live in the concrete @Tag("replay") classes below; the
// scenario bodies stay here as shared check* helpers. #127's verify gate
// reports a @Test declared in an abstract base as BROKEN (it cannot attribute
// the subclasses' results to it). Moved for the KFZWOP/KFZWOP2 shared-axis fix.
@OptIn(ExperimentalTestApi::class)
abstract class KfmiopKfmirlHandoffReplayTest : RealWiringTestBase() {

    /** Platform display label of the KFMIOP tab ("KFLMIOP" on MED17). */
    protected abstract val kfmiopLabel: String
    /** XDF title of the KFMIRL table (for byte-level write verification). */
    protected abstract val kfmirlTitle: String
    /** Last (highest-load) column index of the KFMIOP table. */
    protected abstract val lastCol: Int
    /** Stock KFMIOP z[0][lastCol], hand-decoded from BIN bytes + XDF equation. */
    protected abstract val stockAnchorLastCol: Double
    /**
     * Changed for the KFZWOP/KFZWOP2 shared-axis resample fix: true when this
     * XDF stores KFMIOP's breakpoints in storage other maps share (ME7 551M:
     * KFZWOP/KFZWOP2 on load 0x162E8 and rpm 0x12B04). Raising the targets moves
     * those breakpoints, so the KFMIOP write now goes through the shared-axis
     * confirmation and the same atomic batch rewrites the sharers' z data.
     */
    protected abstract val kfmiopAxesShared: Boolean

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
    private fun kfmirlDef(): TableDefinition = mapListEntry(kfmirlTitle).first

    private fun readZBytes(def: TableDefinition): ByteArray {
        val z = def.zAxis
        val length = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
        return BinaryDiffHelper.readBytes(tempBinFile, z.address.toLong(), length)
    }

    private fun readKfmiopZBytes(): ByteArray = readZBytes(kfmiopDef())

    /** KFMIOP screen: types raised targets, writes through the screen's own
     *  Write button and its Yes confirmation — by test tag. */
    private fun ComposeUiTest.writeKfmiopThroughScreen() {
        onNodeWithTag("kfmiop-write-button").performClick()
        waitForIdle()
        onNodeWithTag("kfmiop-write-confirm").performClick()
        waitForIdle()
        // Shared-axis resample fix: where KFMIOP's breakpoints are shared, the
        // screen lists the sharers and writes only after Write All.
        if (kfmiopAxesShared) {
            onNodeWithTag("kfmiop-shared-list").assertExists()
            onNodeWithTag("kfmiop-shared-confirm").performClick()
            waitForIdle()
        } else {
            onNodeWithTag("kfmiop-shared-list").assertDoesNotExist()
        }
    }

    /**
     * The tables the KFMIOP write may change: KFMIOP itself plus, where its axes
     * are shared (shared-axis resample fix), the sharers the confirmed batch
     * rewrites — as BinWriter.sharedAxisSiblings returns them.
     */
    private fun kfmiopWriteTables(): List<TableDefinition> =
        listOf(kfmiopDef()) + if (kfmiopAxesShared) {
            data.writer.BinWriter.sharedAxisSiblings(
                kfmiopDef(), data.parser.bin.BinParser.mapList.value.map { it.first }
            )
        } else emptyList()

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

    protected fun checkCalculatedKfmiopSurvivesItsOwnWriteAndReachesKfmirl() {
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
                writeKfmiopThroughScreen()
            }
        } finally {
            parseLock.unlock()
        }

        // Bytes on disk: only the KFMIOP table's regions changed (plus the
        // shared-axis sharers' regions where KFMIOP's axes are shared).
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinFile, tempBinFile, kfmiopWriteTables())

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

    // ── (b) KFMIOP Write/Yes, then a screen-driven unrelated write ──────────

    /**
     * The Admiral's binding sequence: KFMIOP calculate → KFMIOP Write → Yes →
     * an unrelated write driven through another screen's Write → Yes (here the
     * KFMIRL table write on the KFMIRL tab, which never touches the KFMIOP
     * bytes) → the KFMIRL hand-off banner still offers the result and Use
     * applies it. Every write goes through a production screen by test tag.
     */
    protected fun checkCalculatedKfmiopSurvivesAnUnrelatedWrite() {
        ageBin()
        var capturedText = ""

        // Visit 1: KFMIOP tab — type targets, edit the RPM (Y) axis through
        // the screen (pins the axis-sync flow KFZW/KFZWOP also rely on), then
        // write KFMIOP through the screen's Write → Yes. The parse lock is
        // held through the visit so the app's re-parse cannot re-publish the
        // workspace before the screen is closed (navigation-before-re-parse,
        // the user flow Balazs reported).
        val parseLock = replay.ReplayHarness.parseMutex()
            ?: fail("BinParser parse lock not reachable")
        kotlinx.coroutines.runBlocking { parseLock.lock() }
        try {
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
                writeKfmiopThroughScreen()
            }
        } finally {
            parseLock.unlock()
        }

        // Bytes on disk: only the KFMIOP table's regions changed so far (plus
        // the shared-axis sharers' regions where KFMIOP's axes are shared).
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockBinFile, tempBinFile, kfmiopWriteTables())
        // Let the app's own re-parse of the written BIN finish.
        session.awaitShownMatchesDisk(listOf(kfmiopDef()))

        val kfmiopBytesAfterOwnWrite = readKfmiopZBytes()
        val kfmirlBytesBefore = readZBytes(kfmirlDef())
        val modifiedBefore = tempBinFile.lastModified()

        // Visit 2: KFMIRL tab — the unrelated write, driven through this
        // screen's own Write → Yes (writes the KFMIRL table; KFMIOP bytes
        // untouched), then the surviving banner is used.
        runComposeUiTest {
            setContent { ui.screens.kfmirl.KfmirlScreen() }
            waitForIdle()

            onNodeWithTag("kfmirl-write-button").performClick()
            waitForIdle()
            onNodeWithTag("kfmirl-write-confirm").performClick()
            waitForIdle()

            assertTrue(
                onAllNodesWithTag("kfmirl-use-kfmiop").fetchSemanticsNodes().isNotEmpty(),
                "the calculated $kfmiopLabel hand-off banner must survive an unrelated MxT write"
            )
            // The RPM-axis sync (same survival mechanism KFZW/KFZWOP rely on).
            onNodeWithText("$kfmiopLabel RPM axis was edited.").assertExists()

            onNodeWithTag("kfmirl-use-kfmiop").performClick()
            waitForIdle()
            // No re-publish was possible (KFMIOP screen closed before its
            // re-parse, KFMIOP bytes untouched by the KFMIRL write), so the
            // transfer must be text-exact.
            assertEquals(
                capturedText, textOf("kfmirl-input-cell-0-$lastCol"),
                "KFMIRL must consume exactly the value the $kfmiopLabel screen displayed"
            )
        }

        // The unrelated write committed: lastModified moved, the KFMIRL region
        // changed on disk, and the KFMIOP bytes are untouched.
        assertTrue(
            tempBinFile.lastModified() != modifiedBefore,
            "the unrelated write must change the BIN's lastModified"
        )
        assertTrue(
            !kfmirlBytesBefore.contentEquals(readZBytes(kfmirlDef())),
            "the unrelated write must change the KFMIRL bytes on disk"
        )
        assertTrue(
            kfmiopBytesAfterOwnWrite.contentEquals(readKfmiopZBytes()),
            "the unrelated write must leave the KFMIOP bytes untouched"
        )
        // And the screen state after the app's own re-parse matches the disk.
        session.awaitShownMatchesDisk(listOf(kfmirlDef()))
    }

    // ── (c) external modification → dropped with a visible reason ──────────

    protected fun checkExternalBinModificationDropsTheResultWithAVisibleReason() {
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

    // ── (d) different BIN selected → dropped with a visible reason ──────────

    /**
     * Bug #13, expected behaviour 2: selecting a different BIN while a
     * calculated KFMIOP is waiting must not silently clear it — KFMIRL shows
     * the reason, with no Use button.
     */
    protected fun checkSelectingADifferentBinDropsTheResultWithAVisibleReason() {
        // Visit 1: KFMIOP tab — publish a calculated result.
        runComposeUiTest {
            setContent { ui.screens.kfmiop.KfmiopScreen() }
            typeRaisedTargets()
        }

        // Between visits: the user loads a different BIN file (a byte-identical
        // copy at another path — only the path/identity changes).
        val otherBin = File.createTempFile("handoff_other_", ".bin")
        try {
            otherBin.writeBytes(tempBinFile.readBytes())
            data.preferences.bin.BinFilePreferences.setFile(otherBin)

            // Visit 2: KFMIRL tab — dropped with the reason, no Use button.
            runComposeUiTest {
                setContent { ui.screens.kfmirl.KfmirlScreen() }
                waitForIdle()
                onNodeWithTag("kfmirl-workspace-status").assertExists()
                assertEquals(
                    "The calculated $kfmiopLabel result was discarded: a different BIN file is loaded.",
                    textOf("kfmirl-workspace-status")
                )
                assertEquals(
                    0, onAllNodesWithTag("kfmirl-use-kfmiop").fetchSemanticsNodes().size,
                    "a dropped result must not offer the Use button"
                )
            }
        } finally {
            otherBin.delete()
        }
    }
}

/**
 * MED17 404E variant (private fixtures from me7-internal, installed by Gradle;
 * skipped when absent, required in same-repo CI). Stock anchor: XDF 'Opt eng tq'
 * z at 0x9CFCFA − baseoffset 0x980000 = file offset 0x4FCFA, 16-bit LSB-first,
 * equation X*0.00152587890625; z[0][13] at file 0x4FD14 holds bytes 0d af →
 * raw 0xAF0D = 44813 → 68.37921142578125 % (row 0 decodes LE as a
 * monotonically increasing torque row: 0, 2053, 3263, …, 41863, 44813).
 */
@RequiresPrivateTestData
@Tag("replay")
class Med17KfmiopKfmirlHandoffReplayTest : KfmiopKfmirlHandoffReplayTest() {
    override val platform = EcuPlatform.MED17
    override val xdfFixture get() = ReplayFixtures.MED17_404E_XDF
    override val binFixture get() = ReplayFixtures.MED17_404E_BIN
    override val profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    override val kfmiopTitle = "Opt eng tq"
    override val kfmirlTitle = "Tgt filling"
    override val kfmiopLabel = "KFLMIOP"
    override val lastCol = 13
    override val stockAnchorLastCol = 68.37921142578125
    override val kfmiopAxesShared = false // 404E KFMIOP's axes are not shared

    @Test
    fun calculatedKfmiopSurvivesItsOwnWriteAndReachesKfmirl() { checkCalculatedKfmiopSurvivesItsOwnWriteAndReachesKfmirl() }

    @Test
    fun calculatedKfmiopSurvivesAnUnrelatedWrite() { checkCalculatedKfmiopSurvivesAnUnrelatedWrite() }

    @Test
    fun externalBinModificationDropsTheResultWithAVisibleReason() { checkExternalBinModificationDropsTheResultWithAVisibleReason() }

    @Test
    fun selectingADifferentBinDropsTheResultWithAVisibleReason() { checkSelectingADifferentBinDropsTheResultWithAVisibleReason() }
}

/**
 * ME7 551M variant (public fixtures, still in this repository). Stock anchor:
 * XDF 'KFMIOP' z at 0x16186 (baseoffset 0), 16-bit LE, equation 0.001526*X;
 * z[0][10] bytes b9 8e → raw 0x8EB9 = 36537 → 55.755462 %.
 */
@Tag("replay")
class Me7KfmiopKfmirlHandoffReplayTest : KfmiopKfmirlHandoffReplayTest() {
    override val platform = EcuPlatform.ME7
    override val xdfFixture get() = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    override val binFixture get() = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    override val profileResource = "/profiles/MBox.mxtprofile.json"
    override val kfmiopTitle = "KFMIOP"
    override val kfmirlTitle = "KFMIRL"
    override val kfmiopLabel = "KFMIOP"
    override val lastCol = 10
    override val stockAnchorLastCol = 55.755462
    override val kfmiopAxesShared = true // KFZWOP/KFZWOP2 share 0x162E8 / 0x12B04

    @Test
    fun calculatedKfmiopSurvivesItsOwnWriteAndReachesKfmirl() { checkCalculatedKfmiopSurvivesItsOwnWriteAndReachesKfmirl() }

    @Test
    fun calculatedKfmiopSurvivesAnUnrelatedWrite() { checkCalculatedKfmiopSurvivesAnUnrelatedWrite() }

    @Test
    fun externalBinModificationDropsTheResultWithAVisibleReason() { checkExternalBinModificationDropsTheResultWithAVisibleReason() }

    @Test
    fun selectingADifferentBinDropsTheResultWithAVisibleReason() { checkSelectingADifferentBinDropsTheResultWithAVisibleReason() }
}
