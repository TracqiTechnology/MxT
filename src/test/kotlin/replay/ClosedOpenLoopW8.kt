package replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.preferences.MapPreferenceManager
import data.preferences.closedloopfueling.ClosedLoopFuelingLogPreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
import replay.AxisRescalerKfzwSession.tagText
import java.awt.FileDialog
import java.awt.Window
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W8, closed loop then open loop MAF correction, on the two platforms the ME7 tests do not cover:
 * the files, the expected values with their derivations, and the helpers of [ClosedOpenLoopW8ReplayTest].
 */
object ClosedOpenLoopW8 {

    // ── Motronic M3.8.3 ───────────────────────────────────────────────────
    //
    // No Motronic datalog exists. The logs are public ME7 logs (M3.8.3 logs the same quantities under the
    // profile's channel names, which nobody has checked against a real Motronic log), so these numbers show
    // what the app does with this BIN and these samples, not a calibration for this engine.

    const val MOTRONIC_XDF = "example/motronic/06A906018CG.xdf"
    const val MOTRONIC_BIN = "example/motronic/06A906018CG.bin"
    const val MOTRONIC_PROFILE = "/profiles/Motronic_18T_AGU.mxtprofile.json"

    /** Reaches 1.7 V in closed loop, into the voltages the pulls cover, so open loop works on written cells. */
    const val CLOSED_LOOP_LOG = "example/me7/logs/me7/log_typical_20190120_150427.csv"
    const val OPEN_LOOP_LOG = "example/me7/logs/me7/log_typical_20190105_094614.csv"
    const val AFR_LOG = "example/me7/logs/ziet/zeitronix.csv"

    /**
     * MLHFM: 256 x 16 bit little endian at 0x7554, kg/h = 0.125 x word - 200, row i = i x 0.01953125 V.
     * WinOLS KP me7-internal/m_3_5/06A906018CG.kp, the "MLHFM" record whose name is at byte 334389 of the
     * `intern` member: factor 0.125 (double at 334536), offset -200.0 (334544), address 0x7554 (334552),
     * "Luftmassen-Durchsatzes, 16 Bit, mit Offset". `xxd -s 0x7540 -l 24`: ten zero words, then `40 06`
     * (1600 = 0 kg/h); the last word, at 0x7752, is `4b 1b` (6987 = 673.375 kg/h).
     * Voltage step: me7-internal motronic/Motronic-3.8.x-5.9.x.md, uhfm_w 0.01953125 V.
     */
    const val MLHFM = 0x7554
    const val ROWS = 256
    const val VOLTS_PER_ROW = 0.01953125

    /** Rows 0..11 hold 1600 (0 kg/h); a percentage correction of nothing is nothing. */
    val ZERO_ROWS = 0 until 12

    /**
     * One MLHFM row through the session. All numbers come from
     * `src/test/resources/closedloop/derive_w8_motronic_expected.py` (no MxT code): the documented
     * aggregation over the logs, with the profile's filters, error = fr_w x fra_w - 1 (a product, as the
     * ME7 FR me7-raw.txt 158173-158191 applies the two factors; the M38x/M592 Function Datasheet likewise
     * lists a multiplicative lambda adaptation; these logs carry no rka_w), raw = (kg/h + 200) x 8.
     * Bins were picked so that the fraction of the raw value is 0.05..0.45: truncating and rounding agree.
     *
     * [afterClosed] / [afterOpen] are what the screen recomputes once the app has re-read its own write
     * (the same logs on the new curve); [reopened] is the closed-loop screen on the finally written BIN.
     */
    class Row(
        val bin: Int,
        val stockWord: Int,
        val closedShown: String,
        val closedWord: Int,
        val afterClosed: String,
        val openShown: String,
        val openWord: Int,
        val afterOpen: String,
        val reopened: String
    )

    val ROWS_CHECKED = listOf(
        // 0.8203 V, 142 closed-loop samples, no pull. Stock 12.25. CL 13.389053855067381 -> 1707 = 13.375.
        // (fr + fra - 1, the old sum formula, would store 1706.) OL leaves it: 13.375 shows "13.38" (half even).
        Row(42, 1698, "13.39", 1707, "14.62", "13.38", 1707, "13.38", "14.62"),
        // 1.3281 V, 202 samples. Stock 32.875. CL 34.296687912138275 -> 1874 = 34.25 (sum: 1875).
        Row(68, 1863, "34.3", 1874, "35.73", "34.25", 1874, "34.25", "35.73"),
        // 1.5820 V, 40 samples. Stock 48.375. CL 47.679348497252896 -> 1981 = 47.625 (sum: 1982).
        Row(81, 1987, "47.68", 1981, "46.94", "47.62", 1981, "47.62", "46.94"),
        // 1.8555 V, 16 CL and 18 pull samples. CL 68.92559549614728 -> 2151; OL on that curve
        // 77.40124580857638 -> 2219 = 77.375. (OL on the stock curve would show 77.96: the chain matters.)
        Row(95, 2155, "68.93", 2151, "68.43", "77.4", 2219, "86.95", "76.87"),
        // 1.9531 V, 8 and 8 samples. CL 78.66670617384486 -> 2229; OL 86.1785940701339 -> 2289 = 86.125
        // (on the stock curve: 85.77).
        Row(100, 2226, "78.67", 2229, "79.04", "86.18", 2289, "94.4", "86.58"),
        // 3.6914 V, no closed-loop sample, 20 pull samples. OL 354.89198296734554 -> 4439 = 354.875.
        Row(189, 4408, "351", 4408, "351", "354.89", 4439, "358.81", "354.88")
    )

    /** Words each write changes (derivation script): closed loop 73 in rows 37..110, open loop 168 in 86..255. */
    val CLOSED_CHANGED = Triple(37, 110, 73)
    val OPEN_CHANGED = Triple(86, 255, 168)

    fun kgh(word: Int): Double = word * 0.125 - 200.0

    fun word(bytes: ByteArray, row: Int): Int =
        (bytes[MLHFM + 2 * row].toInt() and 0xff) or ((bytes[MLHFM + 2 * row + 1].toInt() and 0xff) shl 8)

    // ── MED9 ──────────────────────────────────────────────────────────────

    const val MED9_PROFILE = "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json"
    const val MED9_OPEN_LOOP_LOG = "example/med9/logs/open_loop_log.csv"
    const val MSHFMTPH = "MAF Mass Flow vs Period (MSHFMTPH)"

    /**
     * MED9 has no MLHFM: D915A_N43J050.A2L declares MSHFMTPH, "Massenstrom aus HFM in Abhängigkeit von
     * Periodendauer", and no MLHFM (me7-internal med9/med9-gap-analysis.md).
     */
    const val MED9_REASON = "MLHFM correction is not available on MED9. This ECU linearises its air mass meter " +
        "with MSHFMTPH, a mass flow curve over the sensor's signal period, not an MLHFM curve over voltage, " +
        "so MxT cannot calculate or write a correction here."

    /**
     * 1K090711S.xdf: MSHFMTPH z at 0x1C4E2C, 256 x 16 bit signed big endian, kg/h = 0.1 x word.
     * `xxd example/med9/MED9_STOCK.bin`: 0x1C4E54 `0d b4`, 0x1C4EAC `00 a6`, 0x1C502A `00 19`.
     */
    class Mshfm(val index: Int, val at: Int, val high: Int, val low: Int, val kgh: Double)

    val MSHFMTPH_CHECKED = listOf(
        Mshfm(20, 0x1C4E54, 0x0d, 0xb4, 350.8),
        Mshfm(64, 0x1C4EAC, 0x00, 0xa6, 16.6),
        Mshfm(255, 0x1C502A, 0x00, 0x19, 2.5)
    )

    // ── session state ─────────────────────────────────────────────────────

    private val profileJson = Json { ignoreUnknownKeys = true }

    /** Runs [block] on [platform] and puts back the preferences a profile and this session change. */
    fun onPlatform(platform: EcuPlatform, block: () -> Unit) {
        val platformBefore = EcuPlatformPreference.platform
        val profileBefore = ProfileManager.exportCurrentProfile("w8-before")
        val mapsBefore = MapPreferenceManager.snapshot()
        val headersBefore = Me7LogFileContract.Header.entries.associateWith { LogHeaderPreference.getHeader(it) }
        val directoryBefore = ClosedLoopFuelingLogPreferences.lastDirectory
        EcuPlatformPreference.platform = platform
        try {
            block()
        } finally {
            EcuPlatformPreference.platform = platformBefore
            ProfileManager.applyProfile(profileBefore)
            headersBefore.forEach { (header, value) -> LogHeaderPreference.setHeader(header, value) }
            MapPreferenceManager.restore(mapsBefore)
            ClosedLoopFuelingLogPreferences.lastDirectory = directoryBefore
        }
    }

    /** The files through the preferences, then the profile the user applies on the Configuration screen. */
    fun open(xdf: File, bin: File, profile: String): ReplaySession {
        val session = ReplayHarness.open(xdf, bin)
        assertTrue(session.xdfLoaded, "the app never finished loading ${xdf.name}")
        val stream = ProfileManager::class.java.getResourceAsStream(profile) ?: error("Profile not found: $profile")
        ProfileManager.applyProfile(
            profileJson.decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
        )
        return session
    }

    /** A private copy of [log] in its own directory, as a user's log folder holds it. */
    fun logCopy(log: String): File {
        val source = File(log)
        ReplayFixtures.require(source)
        val dir = Files.createTempDirectory("mxt-w8-logs").toFile().also { it.deleteOnExit() }
        return File(dir, source.name).also {
            source.copyTo(it)
            it.deleteOnExit()
        }
    }

    // ── the screen ────────────────────────────────────────────────────────

    /**
     * Clicks a button that asks for a file. A native AWT dialog would block the click for ever and is not the
     * seam a test can answer, so one that appears is closed and fails the test.
     */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.clickForFile(tag: String) {
        val native = AtomicReference<String>()
        val done = AtomicBoolean(false)
        val watchdog = thread(isDaemon = true, name = "native-dialog-watchdog") {
            while (!done.get()) {
                Window.getWindows().filterIsInstance<FileDialog>().filter { it.isVisible }.forEach {
                    native.set(it.title)
                    it.dispose()
                }
                Thread.sleep(100)
            }
        }
        try {
            onNodeWithTag(tag).performClick()
            waitForIdle()
        } finally {
            done.set(true)
            watchdog.join()
        }
        native.get()?.let { fail("the screen opened a native file dialog (\"$it\") instead of asking LocalFileChooser") }
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.exists(tag: String): Boolean =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.textExists(text: String): Boolean =
        onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    /** Waits for work on the app's background threads to reach the screen; false on timeout. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.waitFor(timeoutMs: Long = 120_000, condition: ComposeUiTest.() -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    /** Waits for the tab [tag] to become available, opens it and waits for its MLHFM table. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.openMlhfmTab(tag: String) {
        val enabled = waitFor { onAllNodes(hasTestTag(tag) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(enabled, "the MLHFM tab never became available: no correction was calculated")
        onNodeWithTag(tag).performClick()
        assertTrue(waitFor { exists("map-cell-0-0") }, "the MLHFM tab shows no table")
    }

    /** The MLHFM table cells of the checked rows, `bin=text`. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.shownRows(): List<String> = ROWS_CHECKED.map { "${it.bin}=${tagText("map-cell-${it.bin}-0")}" }

    fun expectedRows(text: (Row) -> String): List<String> = ROWS_CHECKED.map { "${it.bin}=${text(it)}" }
}
