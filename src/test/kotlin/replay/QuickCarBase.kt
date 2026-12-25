package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.filterToOne
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import data.project.Car
import data.project.ProjectStore
import java.io.File
import kotlin.test.assertTrue

/** What the quick-car replay tests share: the public fixtures and the clicks that start a car. */
@OptIn(ExperimentalTestApi::class)
abstract class QuickCarBase : ProjectReplayTest() {

    protected val me7Bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    protected val me7Xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    protected val med9Bin = File(PROJECT_ROOT, "example/med9/MED9_STOCK.bin")
    protected val me7Log = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv")
    protected val zeitronixLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")

    // Hashes taken from the committed files with `shasum -a 256`, not from MxT.
    protected val me7BinSha = "630841ee0f26224d5e7e25e786e5071ba9cd88f063b1c16d74ed50a95fb26c13"
    protected val med9BinSha = "7f2480ddbb0398386d3122192f64736afb9285207f76843c1809a16f0bea818c"

    /** The user's own folder: the BIN, with its XDF beside it when asked. */
    protected fun userFolder(bin: File = me7Bin, withXdf: Boolean = true): File {
        val dir = tempDir("mxt-user-folder")
        assertTrue(bin.isFile, "fixture missing: ${bin.path}")
        bin.copyTo(File(dir, bin.name))
        if (withXdf) me7Xdf.copyTo(File(dir, me7Xdf.name))
        return dir
    }

    protected fun SkikoComposeUiTest.openBin(chooser: FakeFileChooser, bin: File) {
        chooser.queueOpen(bin)
        click("quick-open-bin")
    }

    protected fun SkikoComposeUiTest.openLog(chooser: FakeFileChooser, log: File) {
        chooser.queueOpen(log)
        click("quick-open-log")
    }

    protected fun SkikoComposeUiTest.hasText(text: String): Boolean =
        onAllNodesWithTextCount(text) > 0

    private fun SkikoComposeUiTest.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().size

    /**
     * The Plotter has [logId] selected and has read it: the Full log list shows the log ticked ("1 of 1 selected"),
     * and the channel list holds at least the [minSignals] signals of the file's own header (the Plotter adds
     * derived channels on top). An empty Plotter has the same panel, so the panel alone proves nothing.
     */
    protected fun SkikoComposeUiTest.assertPlotterHasLog(logId: String, minSignals: Int) {
        waitForTag("plotter-data-panel")
        click("plotter-mode-FULL_LOG")
        waitForTag("plotter-log-row-$logId")
        waitUntil(timeoutMillis = WAIT_MS) { channelTotal() >= minSignals }
        assertTrue(channelTotal() >= minSignals, "channels read: ${channelTotal()}, the file has $minSignals signals")
        assertTrue(text("plotter-fulllog-rev--1").contains("1 of 1 selected"), text("plotter-fulllog-rev--1"))
        onNodeWithTag("plotter-log-row-$logId", useUnmergedTree = true)
            .onChildren().filterToOne(androidx.compose.ui.test.isToggleable()).assertIsOn()
    }

    private fun SkikoComposeUiTest.channelTotal(): Int = onAllNodes(
        androidx.compose.ui.test.SemanticsMatcher("channel count") { node ->
            node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
                ?.any { Regex("""\d+ of \d+""").matches(it.text) } == true
        }
    ).fetchSemanticsNodes().firstNotNullOfOrNull { node ->
        node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)
            ?.firstNotNullOfOrNull { Regex("""\d+ of (\d+)""").matchEntire(it.text)?.groupValues?.get(1)?.toInt() }
    } ?: 0

    /** The number of signal names in the ME7Logger file's own header row (hand count, not MxT's). */
    protected fun signalsIn(log: File): Int {
        val header = log.readLines().first { it.startsWith("TimeStamp") }
        return header.split(',').count { it.isNotBlank() } - 1
    }

    /** The colour just inside the top edge of [tag], above its text and clear of any outline (a filled button's fill). */
    protected fun SkikoComposeUiTest.fillOf(tag: String, atX: (Int) -> Int = { it / 2 }, atY: Int = 5): Int {
        runCatching { onNodeWithTag(tag).performScrollTo() }
        val image = onNodeWithTag(tag).captureToImage().toAwtImage()
        val colour = image.getRGB(atX(image.width), atY) and 0xFFFFFF
        check(colour != 0xFF00FF) { "this replay paints nothing: start it with app(paint = true)" }
        return colour
    }

    /** The outline colour of [tag]: the top edge pixel at its horizontal midpoint. */
    protected fun SkikoComposeUiTest.outlineOf(tag: String): Int =
        fillOf(tag, atY = 0)

    /** How far apart two colours are: the largest difference of any channel. */
    protected fun colourDistance(a: Int, b: Int): Int =
        listOf(16, 8, 0).maxOf { shift -> kotlin.math.abs(((a shr shift) and 0xFF) - ((b shr shift) and 0xFF)) }

    /** How coloured [rgb] is: 0 for a grey. */
    protected fun chroma(rgb: Int): Int {
        val channels = intArrayOf((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
        return channels.max() - channels.min()
    }

    /** True when [tag] is drawn filled on the bar [barTag] (its fill differs from the bar's own colour), false when it is a link or outline. */
    protected fun SkikoComposeUiTest.isFilledOn(tag: String, barTag: String): Boolean =
        colourDistance(fillOf(tag), fillOf(barTag, atX = { 4 }, atY = 3)) > 60

    protected fun carsOf(store: ProjectStore): List<Car> = store.cars.value

    protected fun unfiledRecord(root: File) = File(root, "customers/unfiled.json")
}
