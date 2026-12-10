package replay

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import data.model.EcuPlatform
import data.preferences.SharedAxisPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Helpers for the W11 session test (Axis Rescaler output pasted into the KFZW screen):
 * where the KFZW lives in each BIN, a decoder written from the XDF (never the app's
 * parser), and the clicks a user makes.
 *
 * The decoder exists to build the clipboard text a user would copy out of TunerPro and
 * to turn hand-derived raw bytes into the numbers the screen must show; it is not
 * used to produce an expected value from what the app computed.
 */
@OptIn(ExperimentalTestApi::class)
object AxisRescalerKfzwSession {

    /** One axis as the XDF stores it: [count] unsigned elements of [width] bytes (little endian), value = raw * [scale]. */
    class Axis(val at: Int, val count: Int, val width: Int, val scale: Double) {
        fun raw(bytes: ByteArray, i: Int): Int =
            (0 until width).fold(0) { acc, k -> acc or ((bytes[at + i * width + k].toInt() and 0xff) shl (8 * k)) }

        fun decode(bytes: ByteArray): Array<Double> = Array(count) { raw(bytes, it) * scale }
    }

    /**
     * A KFZW as the XDF defines it: [rows] rpm breakpoints (y) by [cols] load breakpoints (x),
     * z = signed 8-bit * 0.75, row-major, starting at file offset [zAt].
     */
    class Layout(
        val platform: EcuPlatform,
        val profile: String,
        val rows: Int,
        val cols: Int,
        val zAt: Int,
        val x: Axis,
        val y: Axis
    ) {
        fun zRaw(bytes: ByteArray, r: Int, c: Int): Int = bytes[zAt + r * cols + c].toInt() // signed

        fun z(bytes: ByteArray): Array<Array<Double>> =
            Array(rows) { r -> Array(cols) { c -> zRaw(bytes, r, c) * 0.75 } }
    }

    /**
     * ME7 551M, `8D0907551M-20190711.xdf`, the 8-bit "KFZW" (`Ignition angle map`):
     * z mmedaddress 0x11C72, 16 rows x 12 cols, 8 bit signed, `0.750000 * X`;
     * x (load) 0x100FF, 12 x 8 bit, `0.750000 * X`; y (rpm) 0x100C2, 16 x 8 bit, `40.000000 * X`.
     * No BASEOFFSET, so the addresses are file offsets.
     */
    val ME7 = Layout(
        EcuPlatform.ME7, "/profiles/MBox.mxtprofile.json", rows = 16, cols = 12, zAt = 0x11C72,
        x = Axis(0x100FF, 12, 1, 0.75), y = Axis(0x100C2, 16, 1, 40.0)
    )

    /**
     * MED17 404E, `404E_normal.xdf`, "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0":
     * z 0x9F42C0, 20 rows x 16 cols, 8 bit signed, `X*0.75`; x (load) 0x9D98D6, 16 x 16 bit LSB first,
     * `X*0.0234375`; y (rpm) 0x9D9892, 20 x 16 bit LSB first, `X*0.25`.
     * `BASEOFFSET 9961472 subtract`: file offset = address - 0x980000.
     */
    val MED17 = Layout(
        EcuPlatform.MED17, "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json", rows = 20, cols = 16, zAt = 0x742C0,
        x = Axis(0x598D6, 16, 2, 0.0234375), y = Axis(0x59892, 20, 2, 0.25)
    )

    private val symbols = DecimalFormatSymbols(Locale.ROOT)
    private val tableFormat = DecimalFormat("#.##", symbols)   // MapTable cells, Axis Rescaler copy
    private val axisFormat = DecimalFormat("0.00", symbols)    // MapAxis cells (#187: "0.00", "#.00" showed zero as ".00")

    fun table(v: Double): String = tableFormat.format(v)
    fun axis(v: Double): String = axisFormat.format(v)

    private val profileJson = Json { ignoreUnknownKeys = true }

    /**
     * Opens a session the way the app does: platform first (the parsers read it), the files through
     * the preferences, then the profile the user applies on the Configuration screen.
     */
    fun open(layout: Layout, xdf: File, bin: File, applyProfile: Boolean = true): ReplaySession {
        SharedAxisPreferences.clear()
        EcuPlatformPreference.platform = layout.platform
        val session = DraftSessions.open(xdf, bin)
        if (applyProfile) {
            val stream = ProfileManager::class.java.getResourceAsStream(layout.profile)
                ?: error("Profile not found on classpath: ${layout.profile}")
            ProfileManager.applyProfile(
                profileJson.decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
            )
        }
        return session
    }

    /** The definition the KFZW screen reads, as the profile selected it. */
    fun kfzwDefinition() = KfzwPreferences.getSelectedMap()?.first ?: fail("no KFZW map is selected by the profile")

    /** TSV as TunerPro copies a table: leading tab + x row, then `y<TAB>z...` rows. */
    fun tsv(x: Array<Double>, y: Array<Double>, z: Array<Array<Double>>): String = buildString {
        append("\t").append(x.joinToString("\t"))
        for (r in y.indices) {
            append("\n").append(y[r]).append("\t").append(z[r].joinToString("\t"))
        }
    }

    // ── navigation ────────────────────────────────────────────────────────

    fun ComposeUiTest.openRail(label: String) {
        onNode(hasText(label) and hasClickAction()).performClick()
        waitForIdle()
    }

    fun ComposeUiTest.openTab(label: String) {
        onNode(hasText(label) and hasClickAction()).performClick()
        waitForIdle()
    }

    // ── reading what the screen shows ─────────────────────────────────────

    private fun SemanticsNode.text(): String =
        config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text } ?: ""

    /** Text of every node whose test tag starts with [prefix], in one walk of the tree. */
    fun ComposeUiTest.textsByTag(prefix: String): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        fun walk(n: SemanticsNode) {
            val tag = n.config.getOrNull(SemanticsProperties.TestTag)
            if (tag != null && tag.startsWith(prefix)) found[tag] = n.text()
            n.children.forEach(::walk)
        }
        walk(onRoot().fetchSemanticsNode())
        return found
    }

    /** A MapTable (`prefix-cell-r-c`) as rows of strings. */
    fun ComposeUiTest.grid(prefix: String, rows: Int, cols: Int): List<List<String>> {
        val texts = textsByTag("$prefix-cell-")
        return List(rows) { r ->
            List(cols) { c -> texts["$prefix-cell-$r-$c"] ?: fail("no cell $prefix-cell-$r-$c on screen") }
        }
    }

    /** A MapAxis (`prefix_cell_0_i`) as strings. */
    fun ComposeUiTest.axisTexts(prefix: String, count: Int): List<String> {
        val texts = textsByTag("${prefix}_cell_")
        return List(count) { i -> texts["${prefix}_cell_0_$i"] ?: fail("no cell ${prefix}_cell_0_$i on screen") }
    }

    fun ComposeUiTest.tagText(tag: String): String {
        val node = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        fun collect(n: SemanticsNode): String =
            (listOf(n.text()) + n.children.map { collect(it) }).filter { it.isNotBlank() }.joinToString(" ")
        return collect(node)
    }

    /** First cell that differs, as one readable line; null when equal. */
    fun firstDifference(what: String, expected: List<List<String>>, actual: List<List<String>>): String? {
        for (r in expected.indices) for (c in expected[r].indices) {
            if (expected[r][c] != actual[r][c]) return "$what[$r][$c]: expected '${expected[r][c]}' but the screen shows '${actual[r][c]}'"
        }
        return null
    }

    fun assertGrid(what: String, expected: List<List<String>>, actual: List<List<String>>) {
        assertEquals(expected.size, actual.size, "$what rows")
        firstDifference(what, expected, actual)?.let { fail(it) }
    }

    // ── the Axis Rescaler tab ─────────────────────────────────────────────

    private fun ComposeUiTest.paste(rootTag: String, clipboard: ClipboardManager, text: String) {
        runOnIdle { clipboard.setText(AnnotatedString(text)) }
        onNodeWithTag(rootTag).performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        mainClock.advanceTimeBy(300) // table and axis pastes are debounced by 100 ms
        waitForIdle()
    }

    /**
     * On the Axis Rescaler tab: paste [source] (the stock KFZW as TunerPro copies it), size the output like
     * [targetY] x [targetX], paste both target axes, optionally switch on linear extrapolation, press Rescale
     * and Copy. Returns the clipboard text the Copy button wrote.
     */
    fun ComposeUiTest.rescaleAndCopy(
        clipboard: ClipboardManager,
        sourceTsv: String,
        sourceRows: Int,
        sourceCols: Int,
        targetX: Array<Double>,
        targetY: Array<Double>,
        extrapolate: Boolean,
        statusPart: String? = null
    ): String {
        runOnIdle { clipboard.setText(AnnotatedString(sourceTsv)) }
        onNodeWithTag("axis-paste-map").performClick()
        waitForIdle()
        assertEquals("Pasted ${sourceRows}×${sourceCols} source map", tagText("axis-rescaler-status"))

        onNodeWithTag("axis-output-rows").performTextReplacement(targetY.size.toString())
        onNodeWithTag("axis-output-cols").performTextReplacement(targetX.size.toString())
        waitForIdle()
        for ((prefix, values) in listOf("axis-output-x" to targetX, "axis-output-y" to targetY)) {
            runOnIdle { clipboard.setText(AnnotatedString(values.joinToString("\t"))) }
            onNodeWithTag("${prefix}_cell_0_0").performScrollTo().performClick()
            paste("${prefix}_root", clipboard, values.joinToString("\t"))
        }
        if (extrapolate) onNodeWithTag("axis-extrapolate-switch").performScrollTo().performClick()
        onNodeWithTag("axis-rescale").performScrollTo().performClick()
        waitForIdle()
        statusPart?.let {
            val status = tagText("axis-rescaler-status")
            if (!status.contains(it)) fail("rescale status should contain '$it', got '$status'")
        }
        onNodeWithTag("axis-copy-output").performScrollTo().performClick()
        waitForIdle()
        return runOnIdle { clipboard.getText()!!.text }
    }

    // ── the KFZW tab ──────────────────────────────────────────────────────

    /** Selects the first input cell and presses Ctrl+V on the input table; the clipboard is the test's own. */
    fun ComposeUiTest.pasteIntoKfzwInput(clipboard: ClipboardManager, text: String) {
        onNodeWithTag("kfzw-input-cell-0-0").performClick()
        waitForIdle()
        paste("kfzw-input-root", clipboard, text)
    }

    /** Clicks Write KFZW and returns the dialog's confirm button label ("Yes" or "Write anyway"). */
    fun ComposeUiTest.openWriteDialog(): Boolean {
        onNodeWithTag("kfzw-write-button").performClick()
        waitForIdle()
        return onAllNodesWithTagExists("shared-axis-warning")
    }

    private fun ComposeUiTest.onAllNodesWithTagExists(tag: String): Boolean =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    fun ComposeUiTest.confirmWrite(label: String) {
        onNodeWithText(label).performClick()
        waitForIdle()
    }
}
