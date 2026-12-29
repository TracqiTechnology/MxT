package ui.screens.openloop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.DraftSessions
import replay.ReplaySession
import support.runComposeUiTest
import ui.screens.med17.BinaryDiffHelper
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import replay.FuelingBandTestHelpers.writeButtonMatcher
import ui.screens.maf.MafScreen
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
 * deviations. In the pulls of the real log fr = 1 and fra is 1.006 to 1.013, where
 * the two agree, so the test reads a copy of the log with fr = 1.02 and fra = 1.05
 * in every row: there they differ by 0.45 %, 18 to 23 raw words at the bins below.
 *
 * Wiring mirrors ClosedLoopReplayE2ETest (real XdfParser/BinParser.init(),
 * file preferences, MBox profile, g/s MLHFM selected through the app's own
 * mechanism — see that test's KDoc for the duplicate-MLHFM dedupe note). The
 * screen reads the logs of the open car's R0 (one ME7 log, one Zeitronix export)
 * with no dialog.
 *
 * Expected constants are derived OFFLINE by the committed script
 * (src/test/resources/closedloop/derive_closedloop_expected.py, open_loop()
 * section) — stock curve decoded from the BIN bytes, pulls extracted and the
 * documented aggregation reimplemented from the FR semantics; no MxT code
 * produced an expected number. The pre-fix formula shows 127.47 / 150.36 / 165.86
 * g/s (words 4588 / 5412 / 5970), so the assertions below fail (red) without the fix.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class OpenLoopReplayE2ETest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        private val ME7_LOG = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20181230_101420.csv")
        private val AFR_LOG = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")

        private const val MLHFM_Z_ADDRESS = 0x14254
        private const val EQUATION_GS = "0.027778 * X"
        private const val EQUATION_KGH = "0.100000 * X"

        /**
         * bin index → (display per resolved MLHFM definition, raw word). Assertions
         * are definition-independent (see ClosedLoopReplayE2ETest): the expected raw
         * word is the same under the kg/h (0.1·X) and g/s (0.027778·X) equations for
         * every chosen bin (checked offline). Offline derivation, open_loop():
         *   bin 338 (3.3009 V): g/s 126.96418872190553, kg/h 457.06742285947706 → word 4570
         *   bin 360 (3.5158 V): g/s 149.75939771747846, kg/h 539.1295187467725 → word 5391
         *   bin 375 (3.6623 V): g/s 165.2022679518845, kg/h 594.7234068395295 → word 5947
         */
        private data class ExpectedBin(val displayGs: String, val displayKgh: String, val word: Int)
        private val EXPECTED = mapOf(
            338 to ExpectedBin("126.96", "457.07", 4570),
            360 to ExpectedBin("149.76", "539.13", 5391),
            375 to ExpectedBin("165.2", "594.72", 5947)
        )

        private const val AWAIT_MS = 300_000L

        /** A copy of [log] with [values] in the named columns of every data row. */
        private fun withColumns(log: File, values: Map<String, String>): File {
            val lines = log.readLines(Charsets.ISO_8859_1)
            val header = lines.indexOfFirst { it.startsWith("TimeStamp") }
            val columns = lines[header].split(",").map(String::trim)
            val replace = values.mapKeys { (name, _) -> columns.indexOf(name).also { assertTrue(it >= 0, "${log.name} has no $name") } }
            val dataRow = Regex("""\s*\d+\.\d+\s*,.*""")
            val copy = File(kotlin.io.path.createTempDirectory("mxt-ol-trims").toFile().also { it.deleteOnExit() }, log.name)
            copy.writeText(
                lines.mapIndexed { i, line ->
                    if (i <= header || !dataRow.matches(line)) line
                    else line.split(",").mapIndexed { c, cell -> replace[c] ?: cell }.joinToString(",")
                }.joinToString("\n"),
                Charsets.ISO_8859_1,
            )
            return copy.also { it.deleteOnExit() }
        }
    }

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

        stockCopy = File.createTempFile("me7_ol_replay_stock_", ".bin")
        BIN_FILE.copyTo(stockCopy, overwrite = true)

        session = DraftSessions.open(XDF_FILE, BIN_FILE, family = EcuPlatform.ME7)
        assertTrue(session.xdfLoaded, "XDF never loaded through the app's wiring")
        tempBin = session.binFile

        session.applyBundledProfile("/profiles/MBox.mxtprofile.json")
        // Survives the ME7 KFZWOP task's dedupe fix: prefer the profile's own
        // resolution, fall back to the single exposed MLHFM; assert address only.
        if (session.fixture.findMap(CalibrationMapSlot.MLHFM) == null) {
            val mlhfmDef = session.fixture.tables.map { it.first }
                .singleOrNull { it.tableName == "MLHFM" }
                ?: fail("MLHFM not resolved by the profile and not unique in the merged map list")
            session.fixture.selectMap(CalibrationMapSlot.MLHFM, mlhfmDef)
        }
        val selected = session.fixture.findMap(CalibrationMapSlot.MLHFM) ?: fail("MLHFM preference not resolved")
        assertEquals(MLHFM_Z_ADDRESS, selected.first.zAxis.address, "MLHFM z address")
        for (bin in EXPECTED.keys) {
            stockValues[bin] = selected.second.zAxis[bin][0]
        }
    }

    @AfterTest
    fun tearDown() {
        if (::session.isInitialized) session.close()
        if (::stockCopy.isInitialized) stockCopy.delete()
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
        // through the car's settings repository, the store the dialog's OK writes.
        // The dialog itself is driven by test tag at the end.
        session.fixture.settings.saveOpenLoopSettings(
            session.fixture.settings.loadOpenLoopSettings().copy(
                minThrottleAngle = 80.0,
                minRpm = 2000.0,
                minMe7Points = 75,
                minAfrPoints = 150,
                maxAfr = 16.0,
            )
        )

        // The ME7 log and the Zeitronix export are the open car's R0 logs: the screen reads them with no dialog.
        val me7Log = withColumns(ME7_LOG, mapOf("fr_w" to "1.02", "fra_w" to "1.05"))
        replay.CarLogs.open(listOf(me7Log, AFR_LOG), fixture = session.fixture)
        setContent { session.fixture.ProvideKoin { MafScreen() } }

        val mlhfmTab = hasText("MLHFM") and hasClickAction()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodes(mlhfmTab and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        onNode(mlhfmTab).performClick()
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodesWithTag("mlhfm-calculated-cell-0-0").fetchSemanticsNodes().isNotEmpty()
        }
        // The file's curve stands in the table until the logs are read; the card states the correction once they are.
        waitUntil(timeoutMillis = AWAIT_MS) {
            onAllNodes(hasTestTag("maf-open-percent") and hasText("%", substring = true)).fetchSemanticsNodes().isNotEmpty() &&
                onAllNodes(writeButtonMatcher("maf-write-band") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }

        // 1) The shown output at the affected bins equals the hand-derived
        // product-formula value at display precision, for whichever MLHFM
        // definition resolved (both variants hand-derived). Without the fix this is
        // the first assertion that fails.
        val resolvedEquation = session.fixture.findMap(CalibrationMapSlot.MLHFM)!!.first.zAxis.equation
        for ((bin, expected) in EXPECTED) {
            val display = when (resolvedEquation) {
                EQUATION_GS -> expected.displayGs
                EQUATION_KGH -> expected.displayKgh
                else -> fail("Unexpected MLHFM equation: $resolvedEquation")
            }
            onNodeWithTag("mlhfm-calculated-cell-$bin-0").assertTextEquals(display)
        }

        // 2) Write through the page's one WriteBand button, then verify the bytes on disk.
        onNode(writeButtonMatcher("maf-write-band")).performClick()
        waitForIdle()

        val selected = session.fixture.findMap(CalibrationMapSlot.MLHFM) ?: fail("MLHFM preference not resolved")
        // The page writes MLHFM with KFKHFM and the two airflow limits, and no other map.
        val others = listOf("KFKHFM", "KFMLDMX", "MLMAX").map { name ->
            session.fixture.tables.map { it.first }.first { it.tableName == name }
        }
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(stockCopy, tempBin, listOf(selected.first) + others)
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
            val pair = session.fixture.findMap(CalibrationMapSlot.MLHFM) ?: return@awaitTrue false
            val z = pair.second.zAxis
            EXPECTED.all { (bin, expected) ->
                if (bin >= z.size) return@all false
                val stockWord = readWord(stockCopy, bin)
                val before = stockValues[bin] ?: return@all false
                val ratioExpected = expected.word.toDouble() / stockWord
                abs(z[bin][0] / before - ratioExpected) <= 2.0 / stockWord
            }
        }

        // The Logs tab keeps the action bar clean without inline sample-quality filter clutter.
        onNodeWithTag("maf-tab-2").performClick()
        waitForIdle()
        assertTrue(
            onAllNodesWithTag("ol-filter-report-rkukg_w").fetchSemanticsNodes().isEmpty(),
            "inline transient filter report should not clutter the Logs tab"
        )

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
        val afterFilter = session.fixture.settings.loadOpenLoopSettings()
        assertEquals(85.0, afterFilter.minThrottleAngle)
        assertEquals(2500.0, afterFilter.minRpm)
        assertEquals(60, afterFilter.minMe7Points)
        assertEquals(120, afterFilter.minAfrPoints)
        assertEquals(15.5, afterFilter.maxAfr)
    }
}
