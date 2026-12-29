package ui.screens.replay

import domain.model.me7.withMapSensorRange

import replay.pageBandText
import replay.pageWriteButton
import replay.pageWriteMatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.onRoot
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.jupiter.api.Tag
import replay.ReplayFixtures
import replay.DraftSessions
import replay.RawXdf
import replay.TimingTaken
import replay.confirmTorqueWrite
import replay.ReplaySession
import replay.ReplayTestBase
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.nodeText
import support.runDesktopComposeUiTest
import ui.screens.med17.BinaryDiffHelper
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * KFMIOP and KFMIRL on the torque page: KFMIRL is worked out from the KFMIOP shown beside it, and one write puts both in the file.
 *
 * Real wiring end to end on [ReplayTestBase] (#127): [DraftSessions] loads private copies of the real XDF + BIN, and the page is
 * driven by test tag and visible text. What was written is read back with [RawXdf], which shares no code with the app, and the
 * stock KFMIOP cell the targets must move is hand-decoded from the BIN bytes at the XDF-declared address.
 */
@OptIn(ExperimentalTestApi::class)
abstract class KfmiopKfmirlHandoffReplayTest : ReplayTestBase() {

    protected abstract val platform: EcuPlatform
    protected abstract val xdfFixture: File
    protected abstract val binFixture: File
    protected abstract val profileResource: String
    /** XDF title of the KFMIOP table. */
    protected abstract val kfmiopTitle: String
    /** Platform display label of the KFMIOP tab ("KFLMIOP" on MED17). */
    protected abstract val kfmiopLabel: String
    protected abstract val kfmirlLabel: String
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
     * those breakpoints, so the KFMIOP write confirmation (#133's single dialog)
     * lists the sharers and the same atomic batch rewrites their z data,
     * resampled onto the new breakpoints.
     */
    protected abstract val kfmiopAxesShared: Boolean

    /** The band after new targets: every map of the one write, and the button that writes them. */
    protected abstract val oneWriteBand: String

    private companion object {
        /**
         * Upper bound for a UI precondition (a write button becoming enabled, a
         * confirm dialog opening). Below runComposeUiTest's own body timeout so
         * a missing precondition fails here, naming what was awaited.
         */
        const val UI_TIMEOUT_MS = 30_000L

        /**
         * Test window for every screen visit. The default 1024x768 is too short
         * for the MED17 screens: their Write button is squeezed to 10 px on
         * macOS and to 0x0 with the larger font metrics of the Linux CI runner
         * (reproduced locally with fontScale 1.15), so the click misses and the
         * confirm dialog never opens. The screens have no scroll container, so
         * performScrollTo cannot reach it; a taller window lays it out in full.
         */
        const val WINDOW_WIDTH = 1280
        const val WINDOW_HEIGHT = 1600
    }

    private lateinit var session: ReplaySession
    private var sharedCarScope: Pair<org.koin.core.scope.Scope, domain.session.CarSession>? = null

    /** The private working copy of the BIN the app is editing. */
    private val tempBinFile: File get() = session.binFile

    /** The untouched source BIN (never written by the harness or the tests). */
    private val stockBinFile: File get() = binFixture

    @BeforeTest
    fun openSession() {
        session = DraftSessions.open(xdfFixture, binFixture, family = platform)
        assertTrue(session.xdfLoaded, "the app never parsed ${xdfFixture.name}")
        session.applyBundledProfile(profileResource)
        val car = session.fixture.openCar!!
        sharedCarScope = di.MxTKoin.openCarScope(
            session.fixture.koin,
            data.project.CarContext.forCar(car),
            keyPrefix = "handoff-car"
        )
    }

    @AfterTest
    fun closeSession() {
        // Let any re-parse a flow's write started finish before its files go.
        if (::session.isInitialized) {
            runBlocking { session.fixture.storeCalibration.parseMutex.withLock { } }
        }
        sharedCarScope?.first?.takeIf { !it.closed }?.close()
        sharedCarScope = null
        if (::session.isInitialized) session.close()
    }

    @Composable
    private fun ProvideSessionCar(content: @Composable () -> Unit) {
        val (scope, carSession) = sharedCarScope!!
        session.fixture.ProvideKoin {
            CompositionLocalProvider(
                di.LocalCarScope provides scope,
                di.LocalCarSession provides carSession,
                ui.navigation.LocalCarContext provides carSession.context,
                content = content,
            )
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────

    /** One app "screen visit" in a test window large enough for every screen. */
    private fun screenVisit(block: suspend ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = WINDOW_WIDTH, height = WINDOW_HEIGHT) { block() }

    private fun ComposeUiTest.textOf(tag: String): String =
        onNodeWithTag(tag).fetchSemanticsNode()
            .config[SemanticsProperties.Text].joinToString("") { it.text }

    private fun ComposeUiTest.awaitNode(matcher: SemanticsMatcher, what: String) {
        try {
            waitUntil(timeoutMillis = UI_TIMEOUT_MS) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Timed out after ${UI_TIMEOUT_MS}ms waiting for $what", e)
        }
    }

    private fun ComposeUiTest.typeRaisedTargets() {
        if (platform == EcuPlatform.ME7) session.fixture.settings.updateHardware { it.withMapSensorRange(4000.0) }
        else onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("4000")
        onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("3300")
        waitForIdle()
    }

    /**
     * Clicks a screen's Write button and its Yes confirmation by test tag.
     * Waits for the real preconditions first: the button is enabled (canWrite)
     * and laid out inside the window (a 0x0 button swallows the click), and
     * the dialog exists before Yes is clicked. No sleeps.
     */
    private fun ComposeUiTest.writeThroughScreen(
        confirm: ComposeUiTest.() -> Unit
    ) {
        awaitNode(pageWriteMatcher and isEnabled(), "the page's write button to be enabled")
        val button = pageWriteButton().fetchSemanticsNode().boundsInRoot
        val window = onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(
            !button.isEmpty && window.contains(button.center),
            "the write button is not laid out inside the ${WINDOW_WIDTH}x$WINDOW_HEIGHT test window " +
                "($button in $window): a click would miss it"
        )
        pageWriteButton().performClick()
        awaitNode(hasTestTag("write-confirm-yes"), "the write confirmation after clicking Write")
        confirm()
    }

    /** A write with nothing to warn of: the confirmation's button says Yes. */
    private fun ComposeUiTest.confirmYes() {
        onNode(hasTestTag("write-confirm-yes") and hasText("Yes")).performClick()
        waitForIdle()
    }

    /**
     * KFMIOP: Write and its confirmation. Where its breakpoints are shared (KFZWOP, KFZWOP2 on 551M) the question lists
     * exactly the sharers, and confirming writes them in the same batch, resampled. Where they are not (404E), the new
     * target still takes KFZWOP and KFZW onto its load ceiling, with the maps on their breakpoints: returns what those
     * took, held to the definition.
     */
    private fun ComposeUiTest.writeKfmiopThroughScreen(): TimingTaken? {
        var taken: TimingTaken? = null
        writeThroughScreen {
            if (kfmiopAxesShared) {
                // #446: on 551M KFMDS, KFZWOP and KFZWOP2 are all calculated and named in the question itself,
                // so they are not repeated as "other map(s)" in the shared-axis warning.
                onNodeWithTag("shared-axis-warning").assertDoesNotExist()
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
            } else {
                taken = confirmTorqueWrite(xdfFixture, { session.fixture.findMap(it)?.first }) { tempBinFile.readBytes() }
            }
        }
        return taken
    }

    /**
     * The tables the KFMIOP write may change: KFMIOP itself plus, where its axes
     * are shared (shared-axis resample fix), the sharers the confirmed batch
     * rewrites — as BinWriter.sharedAxisSiblings returns them.
     */
    private fun kfmiopWriteTables(): List<TableDefinition> =
        listOf(kfmiopDef()) + if (kfmiopAxesShared) {
            data.writer.BinWriter.sharedAxisSiblings(
                kfmiopDef(), session.fixture.tables.map { it.first }
            ) + listOf("MDNORM", "KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP", "KFMI_UM", "KFZW_UM").map { session.shown(it).first } // the torque scale, what is in % of it, and the monitor's copies
        } else emptyList()

    private fun kfmiopDef(): TableDefinition = session.shown(kfmiopTitle).first
    private fun kfmirlDef(): TableDefinition = session.shown(kfmirlTitle).first

    private fun readZBytes(def: TableDefinition): ByteArray {
        val z = def.zAxis
        val length = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
        return BinaryDiffHelper.readBytes(tempBinFile, z.address.toLong(), length)
    }

    private fun ComposeUiTest.view(label: String) {
        onNode(hasText(label) and hasClickAction()).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.editCell(tag: String, value: String) {
        onNodeWithTag(tag).performClick(); waitForIdle()
        onNodeWithTag(tag).performClick(); waitForIdle()
        val editor = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(tag)))
        editor.performTextReplacement(value)
        editor.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        mainClock.advanceTimeBy(300)
        waitForIdle()
    }

    /** Every load KFMIRL asks for within KFMIOP's reach gives, looked up in KFMIOP, the torque it was asked for. */
    private fun assertKfmirlInvertsKfmiop() {
        val xdf = RawXdf(xdfFixture)
        val bin = tempBinFile.readBytes()
        val iop = xdf.tables.first { it.name == kfmiopTitle }
        val irl = xdf.tables.first { it.name == kfmirlTitle }
        val loads = iop.otherAxis(bin).values(bin).flatten()
        val speeds = iop.speedAxis(bin).values(bin).flatten()
        var compared = 0
        for (rpm in irl.speedAxis(bin).values(bin).flatten().filter { it in speeds.first()..speeds.last() }) {
            val reach = iop.at(bin, loads.first(), rpm)..iop.at(bin, loads.last(), rpm)
            for (torque in irl.otherAxis(bin).values(bin).flatten().drop(1).filter { it > reach.start + 0.1 && it < reach.endInclusive - 0.1 }) {
                assertEquals(torque, iop.at(bin, irl.at(bin, torque, rpm), rpm), 0.03, "$kfmirlLabel at $rpm rpm, $torque %")
                compared++
            }
        }
        assertTrue(compared >= 60, "only $compared cells compared")
    }

    // ── (a) one write puts KFMIOP and its inverse in the file ──────────────

    protected fun oneWritePutsBothMapsInTheFileFlow() {
        var kfmiopShown = ""
        var timingTaken: TimingTaken? = null
        screenVisit {
            setContent { ProvideSessionCar { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) } }
            typeRaisedTargets()
            kfmiopShown = textOf("kfmiop-output-cell-0-$lastCol")
            assertTrue(
                abs(kfmiopShown.toDouble() - stockAnchorLastCol) > 0.05,
                "anti-vacuity: calculated $kfmiopShown must differ from hand-decoded stock $stockAnchorLastCol"
            )
            // The band names every map of the one write.
            val band = pageBandText()
            assertEquals(oneWriteBand, band, "the band names every map of the write")
            timingTaken = writeKfmiopThroughScreen()
        }
        val expectedBefore = timingTaken?.let { taken ->
            File.createTempFile("timing_", ".bin").also { it.deleteOnExit(); it.writeBytes(taken.into(stockBinFile.readBytes())) }
        } ?: stockBinFile
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(expectedBefore, tempBinFile, kfmiopWriteTables() + kfmirlDef())
        // The monitor's copies of KFMIOP and of the optimal timing went with it, by the file's own definition.
        if (kfmiopAxesShared) {
            replay.Me7SessionW5.withMonitors(tempBinFile.readBytes(), xdfFixture, stockBinFile.readBytes(), tempBinFile.readBytes())
        }
        // Shared-axis resample fix: on ME7 the confirmed batch rewrote the
        // sharers' z data (resampled onto the moved breakpoints).
        for (written in kfmiopWriteTables().drop(1) + kfmirlDef()) {
            val z = written.zAxis
            val length = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
            assertTrue(
                !BinaryDiffHelper.readBytes(stockBinFile, z.address.toLong(), length).contentEquals(readZBytes(written)),
                "${written.tableName} must be rewritten by the one write"
            )
        }
        assertKfmirlInvertsKfmiop()

        // Bug #13: opened again, the page shows what it wrote, not a second rescale of it.
        session.awaitShownMatchesDisk(listOf(kfmiopDef(), kfmirlDef()))
        screenVisit {
            setContent { ProvideSessionCar { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) } }
            waitForIdle()
            assertEquals(kfmiopShown.toDouble(), textOf("kfmiop-output-cell-0-$lastCol").toDouble(), 0.05, "$kfmiopLabel after its own write")
        }
    }

    // ── (b) load requests of the user's own and their matching torque ──────

    protected fun editedLoadRequestIsWrittenWithItsTorqueRowFlow() {
        screenVisit {
            setContent { ProvideSessionCar { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) } }
            typeRaisedTargets()
            val firstRpm = textOf("kfmiop-output-y_cell_0_0").toDouble() + 24.0
            editCell("kfmiop-output-y_cell_0_0", "%.2f".format(java.util.Locale.ROOT, firstRpm))

            view(kfmirlLabel)
            assertEquals(firstRpm, textOf("kfmirl-output-y_cell_0_0").toDouble(), 0.01, "$kfmirlLabel takes the rpm axis $kfmiopLabel gets")
            editCell("kfmirl-calculated-cell-3-4", "111")
            writeKfmiopThroughScreen()
        }
        val rawTables = RawXdf(xdfFixture).tables
        val irl = rawTables.first { it.name == kfmirlTitle }
        val iop = rawTables.first { it.name == kfmiopTitle }
        fun edited(): Double = tempBinFile.readBytes().let { bin ->
            irl.at(bin, irl.otherAxis(bin).values(bin).flatten()[4], irl.speedAxis(bin).values(bin).flatten()[3])
        }
        assertEquals(111.0, edited(), 0.0235, "the load request typed on the page")
        session.awaitShownMatchesDisk(listOf(kfmiopDef(), kfmirlDef()))

        val before = tempBinFile.copyTo(File.createTempFile("both_", ".bin").also { it.deleteOnExit() }, overwrite = true)
        screenVisit {
            setContent { ProvideSessionCar { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) } }
            view(kfmirlLabel)
            editCell("kfmirl-calculated-cell-3-4", "112")
            assertTrue(kfmirlLabel in pageBandText() && kfmiopLabel in pageBandText(), pageBandText())
            writeThroughScreen {
                onNodeWithTag("shared-axis-affected-list").assertDoesNotExist()
                confirmYes()
            }
        }
        assertEquals(112.0, edited(), 0.0235)
        val monitor = rawTables.firstOrNull { it.name == "KFMI_UM" }
        val original = before.readBytes()
        val written = tempBinFile.readBytes()
        monitor?.assertFollows(iop, original, written, "the typed load request", mustMove = false)
        val allowed = listOfNotNull(irl.z.bytes, iop.z.bytes, monitor?.z?.bytes)
        assertTrue(replay.SweepOracles.nonChecksumChangedOffsets(original, written).all { byte -> allowed.any { byte in it } })
        val iopRowsBefore = iop.z.values(original)
        val iopRowsAfter = iop.z.values(written)
        assertEquals(listOf(3), iopRowsBefore.indices.filter { iopRowsBefore[it] != iopRowsAfter[it] }, "only the edited RPM row follows")
        session.awaitShownMatchesDisk(listOf(kfmiopDef(), kfmirlDef()))
    }

    // ── (c) another BIN takes the load requests typed for this one away ────

    protected fun anotherBinDropsTheEditedLoadRequestsFlow() {
        // The user loads a different BIN file: a byte-identical copy at another path, so only the file changes.
        val otherBin = File.createTempFile("handoff_other_", ".bin")
        try {
            screenVisit {
                setContent { ProvideSessionCar { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) } }
                view(kfmirlLabel)
                val calculated = textOf("kfmirl-calculated-cell-3-4")
                editCell("kfmirl-calculated-cell-3-4", "111")
                onNodeWithTag("kfmirl-reset").assertExists()

                otherBin.writeBytes(tempBinFile.readBytes())
                session.fixture.controller.setWorkingBin(otherBin)
                // The page has no maps while the other file is read: Reset is gone then, and the cell too.
                waitUntil(timeoutMillis = UI_TIMEOUT_MS) {
                    onAllNodesWithTag("kfmirl-reset").fetchSemanticsNodes().isEmpty() && onAllNodesWithTag("kfmirl-calculated-cell-3-4").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(calculated, textOf("kfmirl-calculated-cell-3-4"))
            }
        } finally {
            // The app re-parses the selected file: let it finish before the file goes.
            runBlocking { session.fixture.storeCalibration.parseMutex.withLock { } }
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
    override val xdfFixture get() = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
    override val binFixture get() = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
    override val profileResource = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
    override val kfmiopTitle = "Opt eng tq"
    override val kfmirlTitle = "Tgt filling"
    override val kfmiopLabel = "KFLMIOP"
    override val kfmirlLabel = "KFLMIRL"
    override val lastCol = 13
    override val stockAnchorLastCol = 68.37921142578125
    override val kfmiopAxesShared = false // 404E KFMIOP's axes are not shared
    override val oneWriteBand = "KFLMIOP · KFLMIRL · KFZWOP · KFZW Write 4 maps to Rev. 1 WRITE 4 MAPS TO REV. 1"

    @Test
    fun oneWritePutsBothMapsInTheFile() = oneWritePutsBothMapsInTheFileFlow()

    @Test
    fun editedLoadRequestIsWrittenWithItsTorqueRow() = editedLoadRequestIsWrittenWithItsTorqueRowFlow()

    @Test
    fun anotherBinDropsTheEditedLoadRequests() = anotherBinDropsTheEditedLoadRequestsFlow()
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
    override val kfmirlLabel = "KFMIRL"
    override val lastCol = 10
    override val stockAnchorLastCol = 55.755462
    override val kfmiopAxesShared = true // KFZWOP/KFZWOP2 share 0x162E8 / 0x12B04
    override val oneWriteBand = "KFMIOP · KFMIRL · KFMDS · KFMRES · KFMRESK · KFDMDARO · KFDMDADP · MDNORM · KFMI_UM · " +
        "KFZWOP · KFZWOP2 · KFZW_UM Torque Monitor Write 12 maps to Rev. 1 WRITE 12 MAPS TO REV. 1"

    @Test
    fun oneWritePutsBothMapsInTheFile() = oneWritePutsBothMapsInTheFileFlow()

    @Test
    fun editedLoadRequestIsWrittenWithItsTorqueRow() = editedLoadRequestIsWrittenWithItsTorqueRowFlow()

    @Test
    fun anotherBinDropsTheEditedLoadRequests() = anotherBinDropsTheEditedLoadRequestsFlow()
}
