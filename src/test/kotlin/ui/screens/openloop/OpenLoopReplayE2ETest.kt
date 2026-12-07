package ui.screens.openloop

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
import data.parser.afrlog.AfrLogParser
import data.parser.bin.BinParser
import data.parser.me7log.OpenLoopLogParser
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.openloopfueling.OpenLoopFuelingLogFilterPreferences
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
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Real-wiring reproduction of the open-loop sum-vs-product bug (scope addition).
 *
 * The ME7 GK fuel chain multiplies the lambda controller fr_w and the
 * multiplicative adaptation fra_w into the relative fuel mass (ME7 FR,
 * me7-internal/me7/me7-raw.txt: rk_w chain 158173-158191, fr_w 158184-158185,
 * fra_w 158188-158189, restated 180022), so the lambda the base calibration alone
 * would produce is the measured lambda times the chain's total factor
 * (Me7FuelChain; this log has no rk_w/rka_w, so that is fr · fra):
 *   rawAfr = afr · fr · fra
 * The code used to compute afr / (1 − ((fr−1)+(fra−1))) — a sum of the trim
 * deviations. On the chosen log the pulls run with fra ≈ 1.03, where the two
 * differ by up to ~5% of airflow at the affected bins — far beyond display
 * precision and BIN quantization.
 *
 * Wiring mirrors ClosedLoopReplayE2ETest (real XdfParser/BinParser.init(),
 * file preferences, MBox profile, g/s MLHFM selected through the app's own
 * mechanism — see that test's KDoc for the duplicate-MLHFM dedupe note). The
 * screen's two load buttons open AWT FileDialogs, which a Compose test cannot
 * drive; the test calls what their OK handlers call — OpenLoopLogParser.loadFile
 * and AfrLogParser.load (the documented seams).
 *
 * Expected constants are derived OFFLINE by the committed script
 * (src/test/resources/closedloop/derive_closedloop_expected.py, open_loop()
 * section) — stock curve decoded from the BIN bytes, pulls extracted and the
 * documented aggregation reimplemented from the FR semantics; no MxT code
 * produced an expected number. On the pre-fix code the displayed values are
 * 31.97 / 33.57 / 37.35 (words 1150 / 1208 / 1344), so the assertions below
 * fail (red) without the fix.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class OpenLoopReplayE2ETest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        private val ME7_LOG = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20190105_094614.csv")
        private val AFR_LOG = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")

        private const val MLHFM_Z_ADDRESS = 0x14254
        private const val EQUATION_GS = "0.027778 * X"
        private const val EQUATION_KGH = "0.100000 * X"

        /**
         * bin index → (display per resolved MLHFM definition, raw word). Assertions
         * are definition-independent (see ClosedLoopReplayE2ETest): the expected raw
         * word is the same under the kg/h (0.1·X) and g/s (0.027778·X) equations for
         * every chosen bin (checked offline). Offline derivation, open_loop():
         *   bin 190 (1.8555 V, stock word 1041): g/s 31.20422210596111,
         *        kg/h 112.33430090705275 → word 1123
         *   bin 194 (1.8946 V, stock word 1089): g/s 32.8260599600624,
         *        kg/h 118.17287047326087 → word 1181
         *   bin 203 (1.9825 V, stock word 1206): g/s 36.83979311957644,
         *        kg/h 132.62219425292116 → word 1326
         */
        private data class ExpectedBin(val displayGs: String, val displayKgh: String, val word: Int)
        private val EXPECTED = mapOf(
            190 to ExpectedBin("31.2", "112.33", 1123),
            194 to ExpectedBin("32.83", "118.17", 1181),
            203 to ExpectedBin("36.84", "132.62", 1326)
        )

        private const val AWAIT_MS = 300_000L
    }

    private lateinit var globalState: support.GlobalTestStateSnapshot
    private lateinit var savedFilter: List<Double>
    private val stockValues = mutableMapOf<Int, Double>()
    private lateinit var session: ReplaySession
    private lateinit var tempBin: File
    private lateinit var stockCopy: File

    @BeforeTest
    fun setUp() {
        assertTrue(XDF_FILE.isFile, "XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.isFile, "BIN fixture missing: ${BIN_FILE.absolutePath}")
        assertTrue(ME7_LOG.isFile, "ME7 log fixture missing: ${ME7_LOG.absolutePath}")
        assertTrue(AFR_LOG.isFile, "Zeitronix fixture missing: ${AFR_LOG.absolutePath}")

        globalState = support.GlobalTestStateSnapshot.capture()
        savedFilter = listOf(
            OpenLoopFuelingLogFilterPreferences.minThrottleAngle,
            OpenLoopFuelingLogFilterPreferences.minRpm,
            OpenLoopFuelingLogFilterPreferences.minMe7Points.toDouble(),
            OpenLoopFuelingLogFilterPreferences.minAfrPoints.toDouble(),
            OpenLoopFuelingLogFilterPreferences.maxAfr
        )
        EcuPlatformPreference.platform = EcuPlatform.ME7

        stockCopy = File.createTempFile("me7_ol_replay_stock_", ".bin")
        BIN_FILE.copyTo(stockCopy, overwrite = true)

        // The app's own wiring through the replay harness (#125); see
        // ClosedLoopReplayE2ETest.setUp for why open() rather than awaiting a
        // non-empty map list.
        session = DraftSessions.open(XDF_FILE, BIN_FILE)
        assertTrue(session.xdfLoaded, "XDF never loaded through the app's wiring")
        tempBin = session.binFile

        val stream = ProfileManager::class.java.getResourceAsStream("/profiles/MBox.mxtprofile.json")
            ?: error("MBox profile not found")
        ProfileManager.applyProfile(
            Json { ignoreUnknownKeys = true }.decodeFromString(
                ConfigurationProfile.serializer(), stream.bufferedReader().readText()
            )
        )
        // Survives the ME7 KFZWOP task's dedupe fix: prefer the profile's own
        // resolution, fall back to the single exposed MLHFM; assert address only.
        if (MlhfmPreferences.getSelectedMap() == null) {
            val mlhfmDef = BinParser.mapList.value.map { it.first }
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
        OpenLoopFuelingLogFilterPreferences.minThrottleAngle = savedFilter[0]
        OpenLoopFuelingLogFilterPreferences.minRpm = savedFilter[1]
        OpenLoopFuelingLogFilterPreferences.minMe7Points = savedFilter[2].toInt()
        OpenLoopFuelingLogFilterPreferences.minAfrPoints = savedFilter[3].toInt()
        OpenLoopFuelingLogFilterPreferences.maxAfr = savedFilter[4]
        globalState.restore()
        session.close()
        stockCopy.delete()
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
        val buf = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return java.lang.Short.toUnsignedInt(buf.getShort(MLHFM_Z_ADDRESS + 2 * binIndex))
    }

    @Test
    fun `open loop correction through the screen multiplies the trims into raw lambda`() = runComposeUiTest {
        // CORE PATH — only what the screen had before this change (tab titles,
        // MapTable's default map-cell tags, the filter preferences the dialog writes),
        // so that with the fix reverted the first assertion to fail is the displayed
        // MLHFM value (sum vs product), not a missing test tag.
        //
        // Filter values the offline derivation uses (80 / 2000 / 75 / 150 / 16), set
        // through OpenLoopFuelingLogFilterPreferences, the store the dialog's OK
        // writes. The dialog itself is driven by test tag at the end.
        OpenLoopFuelingLogFilterPreferences.minThrottleAngle = 80.0
        OpenLoopFuelingLogFilterPreferences.minRpm = 2000.0
        OpenLoopFuelingLogFilterPreferences.minMe7Points = 75
        OpenLoopFuelingLogFilterPreferences.minAfrPoints = 150
        OpenLoopFuelingLogFilterPreferences.maxAfr = 16.0

        setContent { OpenLoopScreen() }

        // The documented FileDialog seams.
        OpenLoopLogParser.loadFile(ME7_LOG)
        AfrLogParser.load(AFR_LOG)

        val mlhfmTab = hasText("MLHFM") and hasClickAction()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodes(mlhfmTab and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        onNode(mlhfmTab).performClick()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodesWithTag("map-cell-0-0").fetchSemanticsNodes().isNotEmpty()
        }

        // 1) The shown output at the affected bins equals the hand-derived
        // product-formula value at display precision, for whichever MLHFM
        // definition resolved (both variants hand-derived). Without the fix this is
        // the first assertion that fails.
        val resolvedEquation = MlhfmPreferences.getSelectedMap()!!.first.zAxis.equation
        for ((bin, expected) in EXPECTED) {
            val display = when (resolvedEquation) {
                EQUATION_GS -> expected.displayGs
                EQUATION_KGH -> expected.displayKgh
                else -> fail("Unexpected MLHFM equation: $resolvedEquation")
            }
            onNodeWithTag("map-cell-$bin-0").assertTextEquals(display)
        }

        // 2) Write through the screen by test tag (the open-loop MLHFM tab writes
        // without a confirmation dialog), then verify the bytes on disk.
        onNodeWithTag("ol-mlhfm-write").performClick()
        waitForIdle()

        val selected = MlhfmPreferences.getSelectedMap() ?: fail("MLHFM preference not resolved")
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockCopy, tempBin, selected.first)
        for ((bin, expected) in EXPECTED) {
            val word = readWord(tempBin, bin)
            assertTrue(abs(word - expected.word) <= 1,
                "Raw MLHFM word at bin $bin: expected ~${expected.word}, got $word — " +
                    "the pre-fix sum formula stores a word ≥ 18 LSB higher at these bins " +
                    "(expected word is equation-independent; checked offline for both)")
        }

        // 3) The app's own re-parse publishes the written curve
        // (definition-independent ratio check, see ClosedLoopReplayE2ETest).
        awaitTrue("BinParser re-parse after write") {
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

        // FEATURE UI (scope addition), after the core checks. The real log has no
        // rkukg_w channel: the screen must say the transient filter is not applied,
        // never silently guess.
        onNodeWithTag("ol-tab-0").performClick()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodesWithTag("ol-filter-report-rkukg_w").fetchSemanticsNodes().isNotEmpty()
        }
        run {
            val text = onNodeWithTag("ol-filter-report-rkukg_w")
                .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text]
                .joinToString { it.text }
            assertTrue(text.endsWith("not applied: channel missing"),
                "transient filter report should say the channel is missing, got: $text")
        }

        // The filter dialog, typed and applied by test tag: the typed values land in
        // the preferences the correction reads.
        onNodeWithTag("ol-configure-filter").performClick()
        onNodeWithTag("ol-filter-tps").performTextReplacement("85.0")
        onNodeWithTag("ol-filter-rpm").performTextReplacement("2500.0")
        onNodeWithTag("ol-filter-me7pts").performTextReplacement("60")
        onNodeWithTag("ol-filter-afrpts").performTextReplacement("120")
        onNodeWithTag("ol-filter-maxafr").performTextReplacement("15.5")
        onNodeWithTag("ol-filter-apply").performClick()
        waitForIdle()
        assertEquals(85.0, OpenLoopFuelingLogFilterPreferences.minThrottleAngle)
        assertEquals(2500.0, OpenLoopFuelingLogFilterPreferences.minRpm)
        assertEquals(60, OpenLoopFuelingLogFilterPreferences.minMe7Points)
        assertEquals(120, OpenLoopFuelingLogFilterPreferences.minAfrPoints)
        assertEquals(15.5, OpenLoopFuelingLogFilterPreferences.maxAfr)
    }
}
