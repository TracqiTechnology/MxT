package ui.screens.closedloop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.me7log.ClosedLoopLogParser
import data.preferences.closedloopfueling.ClosedLoopFuelingLogPreferences
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import replay.DraftSessions
import replay.ReplayHarness
import replay.ReplaySession
import ui.screens.med17.BinaryDiffHelper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Real-wiring reproduction of the closed-loop sum-vs-product bug.
 *
 * fr_w (STFT) and fra_w (LTFT) are multiplicative factors on the same fuel mass
 * (ME7 Funktionsrahmen, me7-internal/me7/me7-raw.txt: fr_w at 158184-158185; fra_w
 * at 158188-158189), so the combined correction error is stft·ltft − 1. The manager used to compute the sum
 * (stft−1)+(ltft−1), which understates the correction by the cross term.
 *
 * The test drives the app's own wiring, the way Main.kt does: XdfParser.init() and
 * BinParser.init() running, XDF/BIN selected through the file preferences, the MBox
 * profile applied through ProfileManager, the Closed Loop screen composed for real,
 * the write done through the screen's Write MLHFM button, and the result verified on
 * disk AND after the app's own re-parse (BinParser's writeEvents collector). No
 * setMapListForTesting/setTableDefinitionsForTesting anywhere. The core path uses
 * only UI that existed before this change, so with the fix reverted the first
 * failing assertion is the displayed MLHFM value; the new filter UI (reports, flag,
 * dialog typed by test tag) is checked after the core checks.
 *
 * The only seam: the screen's Load Logs button opens an AWT FileDialog, which a
 * Compose test cannot drive, so the test calls what that dialog's OK handler calls —
 * ClosedLoopLogParser.loadDirectory(dir) — on a temp dir holding only the chosen log.
 *
 * Expected constants are hand-derived OFFLINE (Python, committed at
 * src/test/resources/closedloop/derive_closedloop_expected.py), never by running MxT
 * code: the stock MLHFM is decoded straight from the BIN bytes using the XDF address
 * (0x14254, 16-bit LE, 0.027778·X g/s — see the note on table resolution below), the
 * log is filtered to B_lr == 1 with the same
 * filter values the test sets (tps > 0, rpm > 0, dMAFv/dt < 1000), per-sample error
 * = (stft·ltft − 1)·v/v_bin, then the documented aggregation (mean+mode average per
 * bin with > 5 samples, 5-point interior smoothing, orig·(1+err)).
 *
 * Log example/me7/logs/me7/log_typical_20190105_094614.csv: fr_w avg 0.9687,
 * fra_w avg 1.1486 over 14 397 closed-loop samples, so sum vs product differ by
 * ≈ 0.47% of airflow — several display ULPs and ≥ 2 BIN LSBs at the chosen bins.
 * On the pre-fix code the displayed values are 7.47 / 15.2 / 22.23 and the raw
 * words 268 / 547 / 800, so the assertions below fail (red) without the fix.
 *
 * Table resolution note: the XDF holds two tables titled MLHFM over the same bytes
 * at 0x14254 (kg/h, 0.1·X; and g/s, 0.027778·X). The real wiring
 * (BinParser.mergeDefinitions) dedupes tables by name and keeps the first after
 * XdfParser's sort — the g/s one — so the MBox profile's kg/h selection can never
 * resolve through the production pipeline (pre-existing finding, reported to the
 * Admiral; the golden test only passes because setMapListForTesting bypasses the
 * dedupe). The test therefore selects the MLHFM the app actually exposes, through
 * the app's own mechanism (MlhfmPreferences.setSelectedMap, what the Configuration
 * screen calls), and asserts its address/equation up front so a resolution change
 * fails loudly.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ClosedLoopReplayE2ETest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        private val LOG_FILE = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190105_094614.csv")

        private const val MLHFM_Z_ADDRESS = 0x14254
        private const val EQUATION_GS = "0.027778 * X"
        private const val EQUATION_KGH = "0.100000 * X"

        /**
         * bin index → (expected display per resolved MLHFM definition, expected raw
         * word). The XDF defines two same-named MLHFM tables over the same bytes at
         * 0x14254 (kg/h 0.1·X and g/s 0.027778·X); which one resolves will change
         * when the ME7 KFZWOP task fixes the dedupe, so the assertions are
         * definition-independent: the raw word is the same under both equations for
         * every chosen bin (checked offline), and the displayed text is asserted
         * against the hand-derived constant for whichever definition resolved.
         * Offline derivation (derive_closedloop_expected.py):
         *   bin  79 (0.7715 V, stock word 226): corrected g/s 7.506419014605709,
         *        kg/h 27.022892269442394 → word 270
         *   bin 123 (1.2012 V, stock word 457): g/s 15.286546221972086,
         *        kg/h 55.03112615009031 → word 550
         *   bin 154 (1.5040 V, stock word 685): g/s 22.284405318618095,
         *        kg/h 80.22321736128625 → word 802
         */
        private data class ExpectedBin(val displayGs: String, val displayKgh: String, val word: Int)
        private val EXPECTED = mapOf(
            79 to ExpectedBin("7.51", "27.02", 270),
            123 to ExpectedBin("15.29", "55.03", 550),
            154 to ExpectedBin("22.28", "80.22", 802)
        )

        private const val AWAIT_MS = 300_000L
    }

    private lateinit var globalState: support.GlobalTestStateSnapshot
    private lateinit var savedFilter: Triple<Double, Double, Double>
    private val stockValues = mutableMapOf<Int, Double>()
    private lateinit var session: ReplaySession
    private lateinit var tempBin: File
    private lateinit var stockCopy: File
    private lateinit var logDir: File

    @BeforeTest
    fun setUp() {
        assertTrue(XDF_FILE.isFile, "XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.isFile, "BIN fixture missing: ${BIN_FILE.absolutePath}")
        assertTrue(LOG_FILE.isFile, "Log fixture missing: ${LOG_FILE.absolutePath}")

        globalState = support.GlobalTestStateSnapshot.capture()
        savedFilter = Triple(
            ClosedLoopFuelingLogPreferences.minThrottleAngle,
            ClosedLoopFuelingLogPreferences.minRpm,
            ClosedLoopFuelingLogPreferences.maxDerivative
        )
        EcuPlatformPreference.platform = EcuPlatform.ME7

        stockCopy = File.createTempFile("me7_cl_replay_stock_", ".bin")
        BIN_FILE.copyTo(stockCopy, overwrite = true)
        logDir = kotlin.io.path.createTempDirectory("me7_cl_replay_logs_").toFile()
        LOG_FILE.copyTo(File(logDir, LOG_FILE.name))

        // The app's own wiring, through the replay harness (#125): XdfParser.init()
        // and BinParser.init() run once per replay JVM, as Main.kt does, and stay
        // running across classes. open() selects private copies of the XDF and BIN
        // through the file preferences and waits until the app shows exactly these
        // files — the XDF's table names and the BIN's decoded maps — so a map list
        // left behind by an earlier class can never stand in for this load.
        session = DraftSessions.open(XDF_FILE, BIN_FILE)
        assertTrue(session.xdfLoaded, "XDF never loaded through the app's wiring")
        tempBin = session.binFile

        val stream = ProfileManager::class.java.getResourceAsStream("/profiles/MBox.mxtprofile.json")
            ?: error("MBox profile not found")
        val profile = Json { ignoreUnknownKeys = true }.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)

        // Resolution must survive the ME7 KFZWOP task's dedupe fix: prefer the
        // profile's own resolution; when the dedupe has collapsed the two MLHFM
        // tables (today's behavior) fall back to selecting the single exposed one
        // through the app's own mechanism. Assert only the address — never which
        // unit/equation resolved.
        if (MlhfmPreferences.getSelectedMap() == null) {
            val mlhfmDef = BinParser.mapList.value
                .map { it.first }
                .singleOrNull { it.tableName == "MLHFM" }
                ?: fail("MLHFM not resolved by the profile and not unique in the merged map list")
            MlhfmPreferences.setSelectedMap(mlhfmDef)
        }
        val selected = MlhfmPreferences.getSelectedMap() ?: fail("MLHFM preference not resolved")
        assertEquals(MLHFM_Z_ADDRESS, selected.first.zAxis.address, "MLHFM z address")
        for (bin in EXPECTED.keys) {
            stockValues[bin] = selected.second.zAxis[bin][0]
        }
    }

    @AfterTest
    fun tearDown() {
        // The collectors belong to the replay JVM (ReplayHarness.ensureStarted) and
        // keep running for the next class; stopping them here would leave later
        // harness sessions waiting on a re-parse that never comes. The next
        // session's open() waits for its own files, so nothing published after
        // this restore can stand in for its load.
        ClosedLoopFuelingLogPreferences.minThrottleAngle = savedFilter.first
        ClosedLoopFuelingLogPreferences.minRpm = savedFilter.second
        ClosedLoopFuelingLogPreferences.maxDerivative = savedFilter.third
        globalState.restore()
        session.close()
        stockCopy.delete()
        logDir.deleteRecursively()
    }

    private fun awaitTrue(what: String, timeoutMs: Long = AWAIT_MS, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(50)
        }
        fail("Timed out waiting for: $what")
    }

    private fun readWord(file: File, binIndex: Int): Int {
        val bytes = file.readBytes()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return java.lang.Short.toUnsignedInt(buf.getShort(MLHFM_Z_ADDRESS + 2 * binIndex))
    }

    @Test
    fun `closed loop correction through the screen combines trims as a product`() = runComposeUiTest {
        // CORE PATH — uses only what the screen already had before this change (tab
        // titles, MapTable's default map-cell tags, the filter preferences the dialog
        // writes), so that with the fix reverted the first assertion to fail is the
        // displayed MLHFM value (sum vs product), not a missing test tag.
        //
        // Filter values the offline derivation uses (tps > 0, rpm > 0, dMAFv/dt <
        // 1000): set through ClosedLoopFuelingLogPreferences, the store the filter
        // dialog's OK writes. The dialog itself is driven by test tag at the end.
        ClosedLoopFuelingLogPreferences.minThrottleAngle = 0.0
        ClosedLoopFuelingLogPreferences.minRpm = 0.0
        ClosedLoopFuelingLogPreferences.maxDerivative = 1000.0

        setContent { ClosedLoopScreen() }

        // The screen's only log-load path is an AWT FileDialog; call what its OK
        // handler calls (the documented seam).
        ClosedLoopLogParser.loadDirectory(logDir)

        // 12 MB log parse + correction run on IO/Default dispatchers; the MLHFM tab
        // enables once the correction lands.
        val mlhfmTab = hasText("MLHFM") and hasClickAction()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodes(mlhfmTab and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        onNode(mlhfmTab).performClick()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodesWithTag("map-cell-0-0").fetchSemanticsNodes().isNotEmpty()
        }

        // 1) The shown output: corrected airflow at low/mid/high bins equals the
        // hand-derived product value at the table's 2-decimal display precision,
        // for whichever MLHFM definition resolved (both variants hand-derived).
        // Without the fix this is the first assertion that fails (7.47 vs 7.51).
        val resolvedEquation = MlhfmPreferences.getSelectedMap()!!.first.zAxis.equation
        for ((bin, expected) in EXPECTED) {
            val display = when (resolvedEquation) {
                EQUATION_GS -> expected.displayGs
                EQUATION_KGH -> expected.displayKgh
                else -> fail("Unexpected MLHFM equation: $resolvedEquation")
            }
            onNodeWithTag("map-cell-$bin-0").assertTextEquals(display)
        }

        // 2) Write through the screen and confirm (by test tag). Write success is
        // asserted from the bytes on disk and the app's own re-parse below — the
        // write-status text belongs to the write-failure-reasons task (#15).
        onNodeWithTag("cl-mlhfm-write").performClick()
        waitForIdle()
        onNodeWithTag("cl-write-confirm-yes").performClick()
        waitForIdle()
        awaitTrue("BIN bytes to change after the write") {
            !stockCopy.readBytes().contentEquals(tempBin.readBytes())
        }

        // 3) Bytes on disk: only the MLHFM region changed, and the raw words at the
        // chosen bins hold the product values (BinWriter truncates the raw value,
        // so allow ±1 LSB).
        val selected = MlhfmPreferences.getSelectedMap() ?: fail("MLHFM preference not resolved")
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockCopy, tempBin, selected.first)
        for ((bin, expected) in EXPECTED) {
            val word = readWord(tempBin, bin)
            assertTrue(abs(word - expected.word) <= 1,
                "Raw MLHFM word at bin $bin: expected ~${expected.word}, got $word — " +
                    "the pre-fix sum formula stores a word ≥ 2 LSB lower " +
                    "(expected word is equation-independent; checked offline for both)")
        }

        // 4) The app's own re-parse: BinParser.init()'s writeEvents collector
        // re-parses the written BIN; the screen re-resolves its input MLHFM from
        // that mapList (rememberMlhfmMap → MlhfmPreferences.getSelectedMap()).
        // Definition-independent check: the re-parsed engineering value decodes
        // from the written raw word, i.e. value_after / value_before equals
        // word_after / word_before within 1 LSB regardless of the equation.
        awaitTrue("BinParser re-parse after write to publish the written curve") {
            val pair = MlhfmPreferences.getSelectedMap() ?: return@awaitTrue false
            val z = pair.second.zAxis
            EXPECTED.all { (bin, expected) ->
                if (bin >= z.size) return@all false
                val stockWord = readWord(stockCopy, bin)
                val before = stockValues[bin] ?: return@all false
                val ratioExpected = expected.word.toDouble() / stockWord
                abs(z[bin][0] / before - ratioExpected) <= 2.0 / stockWord
            }
        }

        // FEATURE UI (scope addition), after the core checks. The real log carries
        // none of the sample-quality filter channels and no rka_w: every filter
        // must report "not applied: channel missing" and the low-load bins must be
        // flagged uncorrected for additive adaptation — never silently used.
        onNodeWithTag("cl-tab-0").performClick()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodesWithTag("cl-filter-report-B_te").fetchSemanticsNodes().isNotEmpty()
        }
        for (channel in listOf("B_te", "B_vl", "B_kh", "rkukg_w", "B_sa")) {
            val text = onNodeWithTag("cl-filter-report-$channel")
                .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                .joinToString { it.text }
            assertTrue(text.endsWith("not applied: channel missing"),
                "filter report for $channel should say the channel is missing, got: $text")
        }
        run {
            val flag = onNodeWithTag("cl-additive-adaptation-flag")
                .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                .joinToString { it.text }
            assertTrue(Regex("^[1-9]\\d* low-load bins uncorrected for additive adaptation \\(rka_w not logged\\)$").matches(flag),
                "idle-bin flag must name a non-zero bin count, got: $flag")
        }

        // The filter dialog, typed and applied by test tag: the typed values land in
        // the preferences the correction reads.
        onNodeWithTag("cl-configure-filter").performClick()
        onNodeWithTag("cl-filter-tps").performTextReplacement("1.5")
        onNodeWithTag("cl-filter-rpm").performTextReplacement("700.0")
        onNodeWithTag("cl-filter-maxdt").performTextReplacement("900.0")
        onNodeWithTag("cl-filter-apply").performClick()
        waitForIdle()
        assertEquals(1.5, ClosedLoopFuelingLogPreferences.minThrottleAngle)
        assertEquals(700.0, ClosedLoopFuelingLogPreferences.minRpm)
        assertEquals(900.0, ClosedLoopFuelingLogPreferences.maxDerivative)
    }
}
