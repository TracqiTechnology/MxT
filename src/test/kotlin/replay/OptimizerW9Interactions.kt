package replay

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.preferences.optimizer.OptimizerPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.min
import kotlin.test.assertTrue

/** Screen steps of the Optimizer real-app workflow (W9), kept out of the shared replay helpers. */
object OptimizerW9Interactions {

    private const val TIMEOUT_MS = 180_000L

    /** The platform preference and the profile the user applies on the Configuration screen. */
    fun applyProfile(pair: OptimizerW9.Pair) {
        val stream = ProfileManager::class.java.getResourceAsStream(pair.profile) ?: error("no profile ${pair.profile}")
        EcuPlatformPreference.platform = pair.platform
        ProfileManager.applyProfile(
            Json { ignoreUnknownKeys = true }
                .decodeFromString(ConfigurationProfile.serializer(), stream.bufferedReader().readText())
        )
    }

    /** Runs [block] with the Optimizer's own parameters at their defaults, then puts the user's back. */
    fun <T> withDefaultParameters(block: () -> T): T {
        val tolerance = OptimizerPreferences.mapToleranceMbar
        val ldrxn = OptimizerPreferences.ldrxnTarget
        val overhead = OptimizerPreferences.kfldimxOverheadPercent
        val throttle = OptimizerPreferences.minThrottleAngle
        val kfurl = OptimizerPreferences.kfurl
        val directory = OptimizerPreferences.lastDirectory
        try {
            OptimizerPreferences.mapToleranceMbar = 30.0
            OptimizerPreferences.ldrxnTarget = 191.0
            OptimizerPreferences.kfldimxOverheadPercent = 8.0
            OptimizerPreferences.minThrottleAngle = 80.0
            OptimizerPreferences.kfurl = 0.106
            OptimizerPreferences.lastDirectory = ""
            return block()
        } finally {
            OptimizerPreferences.mapToleranceMbar = tolerance
            OptimizerPreferences.ldrxnTarget = ldrxn
            OptimizerPreferences.kfldimxOverheadPercent = overhead
            OptimizerPreferences.minThrottleAngle = throttle
            OptimizerPreferences.kfurl = kfurl
            OptimizerPreferences.lastDirectory = directory
        }
    }

    /** A temporary directory holding copies of [logs]: what the user picks in "Load Log Directory". */
    fun logDirectory(logs: List<File>): File {
        val dir = Files.createTempDirectory("mxt-w9-logs").toFile()
        for (log in logs) log.copyTo(File(dir, log.name))
        return dir
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.loadLogDirectory(chooser: FakeFileChooser, dir: File) {
        chooser.queueOpen(dir)
        onNodeWithTag("opt-load-dir").performScrollTo().performClick()
        waitForIdle()
    }

    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.awaitAnalysis(wotRows: Int) {
        val expected = "Analysis: $wotRows WOT data points"
        awaitTag("opt-analysis-summary", TIMEOUT_MS) { it == expected }
    }

    /** The text drawn under [tag] (table headers do not merge their text into the tagged node). */
    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.number(tag: String): Double? {
        fun texts(node: SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)
        val node = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull() ?: return null
        return texts(node).joinToString("").toDoubleOrNull()
    }

    /** Every cell text of the KFLDIMX table under [prefix]. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.kfldimxTexts(prefix: String): List<String?> =
        List(OptimizerW9.ROWS * OptimizerW9.COLS) { textOfTag("$prefix-cell-${it / OptimizerW9.COLS}-${it % OptimizerW9.COLS}") }

    /** The KFLDIMX axis headers against the breakpoints derived from the BIN's words. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertKfldimxAxes(prefix: String, pair: OptimizerW9.Pair) {
        pair.xWords.forEachIndexed { c, word ->
            val expected = word * pair.xFactor
            val shown = number("$prefix-x-$c")
            assertTrue(shown != null && abs(shown - expected) <= 0.011, "$prefix x[$c]: shows $shown, BIN holds $expected hPa")
        }
        pair.rpm.forEachIndexed { r, expected ->
            val shown = number("$prefix-y-$r")
            assertTrue(shown == expected.toDouble(), "$prefix y[$r]: shows $shown, BIN holds $expected rpm")
        }
    }

    /** The asserted cells of the table under [prefix] show [expected] (% duty), to the two shown decimals. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.assertKfldimxCells(
        what: String,
        prefix: String,
        pair: OptimizerW9.Pair,
        expected: (OptimizerW9.Cell) -> Double
    ) {
        val wrong = pair.cells.mapNotNull { cell ->
            val shown = number("$prefix-cell-${cell.row}-${cell.col}")
            val want = expected(cell)
            if (shown != null && abs(shown - want) <= 0.006) null
            else "(${cell.row},${cell.col}) ${pair.rpm[cell.row]} rpm / x[${cell.col}] shows $shown, expected $want"
        }
        assertTrue(wrong.isEmpty(), "$what:\n${wrong.joinToString("\n")}")
    }

    fun suggestedDuty(cell: OptimizerW9.Cell, overheadPercent: Double): Double =
        min(cell.duty * (1.0 + overheadPercent / 100.0), 100.0)

    /** Clicks "Write KFLDIMX" and fails with the screen's own reason when the write is refused. */
    @OptIn(ExperimentalTestApi::class)
    fun ComposeUiTest.writeKfldimx() {
        onNodeWithTag("opt-kfldimx-write").performScrollTo().performClick()
        waitForIdle()
        val inStatus = hasAnyAncestor(hasTestTag("opt-kfldimx-write-status"))
        waitUntil(timeoutMillis = 30_000) { onAllNodes(inStatus, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val refusals = onAllNodes(inStatus and hasText("Write failed", substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
        assertTrue(refusals.isEmpty(), "Write KFLDIMX was refused: ${screenText().lines().filter { "Write failed" in it }}")
        onNode(inStatus and hasText("Written successfully"), useUnmergedTree = true).assertExists()
    }
}
