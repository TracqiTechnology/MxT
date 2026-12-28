package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.tagText
import replay.RevisionLogsInteractions.importOnTool
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.navigation.NavigationState
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Range in the running app on DAZA and DNWA: import a log, write every axis it runs past into a draft, and find
 * the new axes on the other pages that show those maps.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class RangeReplayTest : ReplayTestBase() {

    @Test
    fun `DAZA stretches every axis the log runs past`() = stretch("404E", "DAZA", sets = 10)

    @Test
    fun `DNWA stretches every axis the log runs past`() = stretch("404H", "DNWA", sets = 6)

    private fun SkikoComposeUiTest.exists(tag: String) =
        onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.await(what: String, condition: () -> Boolean) {
        waitUntil(what, timeoutMillis = 180_000L, condition = condition)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.click(tag: String) {
        onNodeWithTag(tag).performClick()
        waitForIdle()
    }

    /** The texts of the nodes under [container] tagged `…<infix><n>`, by n. */
    private fun SkikoComposeUiTest.headers(container: String, infix: String): List<String> {
        val pattern = Regex(".*$infix(\\d+)")
        val tagged = SemanticsMatcher("tag like $infix") { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.let(pattern::matches) == true
        }
        return onAllNodes(tagged and hasAnyAncestor(hasTestTag(container)), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .sortedBy { pattern.matchEntire(it.config[SemanticsProperties.TestTag])!!.groupValues[1].toInt() }
            .map { node ->
                fun texts(n: androidx.compose.ui.semantics.SemanticsNode): List<String> =
                    n.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty() + n.children.flatMap(::texts)
                texts(node).first()
            }
    }

    private fun List<String>.top() = last().trim().toDouble()

    /** No refusal on the page is about an axis that changed. */
    private fun SkikoComposeUiTest.assertNoAxisRefusal(where: String) {
        val reasons = onAllNodes(hasTestTag("write-target-reason"), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty() }
        assertTrue(reasons.none { "axes" in it || "axis" in it }, "$where refuses: $reasons")
    }

    /**
     * The bytes of the definition's ignition maps on a moved load axis that two unlisted slots of their size follow,
     * not blank, the second equal to the map.
     */
    private fun twinned(definitions: List<TableDefinition>, bin: ByteArray, moved: Set<Int>): List<IntRange> {
        fun bytes(axis: AxisDefinition, count: Int) = axis.address until axis.address + count * axis.sizeBits / 8
        val listed = definitions.flatMap { map ->
            listOfNotNull(map.xAxis, map.yAxis).map { bytes(it, it.indexCount) to it } +
                (bytes(map.zAxis, map.zAxis.rowCount * map.zAxis.columnCount) to map.zAxis)
        }.filter { (range, axis) -> axis.address > 0 && !range.isEmpty() }.map { it.first }
        return definitions.filter { map ->
            map.xAxis?.address in moved && map.zAxis.unit.lowercase().let { "crk" in it || "kw" in it }
        }.map { bytes(it.zAxis, it.zAxis.rowCount * it.zAxis.columnCount) }.distinct().filter { map ->
            val size = map.last - map.first + 1
            val slots = map.last + 1 until map.last + 1 + 2 * size
            val values = bin.copyOfRange(map.first, map.last + 1)
            slots.last < bin.size &&
                listed.none { it.first <= slots.last && slots.first <= it.last } &&
                values.any { it != 0.toByte() } && values.any { it != 0xFF.toByte() } &&
                values.contentEquals(bin.copyOfRange(map.first + 2 * size, map.first + 3 * size))
        }
    }

    private fun stretch(folder: String, engine: String, sets: Int) {
        val bin = PrivateTestData.file("example/med17/$folder/MED17_1_62_STOCK.bin")
        val xdf = PrivateTestData.file("example/med17/$folder/${folder}_normal.xdf")
        val log = PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")
        val logCopy = log.copyTo(File(Files.createTempDirectory("mxt-range-log").toFile(), log.name))
        val definitions: List<TableDefinition> = FileInputStream(xdf).use { XdfParser.parseToList(it).second }

        LogsCar.install(EcuPlatform.MED17, bin, xdf).use { car ->
            val chooser = FakeFileChooser()
            runReplayUiTest(size = Size(1800f, 2200f), testTimeout = 10.minutes) {
                showCarApp(chooser, NavigationState())
                await("maps are read") { car.fixture.tables.isNotEmpty() }
                car.fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T_$engine.mxtprofile.json")
                waitForIdle()

                openStep(CalibrationStepId.RANGE)
                importOnTool(chooser, listOf(logCopy))
                await("the log is read") { exists("range-run-past") && tagText("range-run-past") == "4 of 4 run past" }
                click("draft-create")
                await("the draft is open") {
                    exists("draft-banner") && car.fixture.calibration.state.value.let { !it.isReading && !it.isRereadPending }
                }
                val draft = File(File(car.fixture.store.carDir(car.id), "draft"), "R1.bin")
                val before = draft.readBytes()

                // Before the write: the other pages show the axes the file has.
                openStep(CalibrationStepId.FUEL_TRIM)
                await("Fuel Trim reads the log") { exists("fuel-trim-axis-end") && headers("fuel-trim-grid", "grid-load-").isNotEmpty() }
                val trimBefore = headers("fuel-trim-grid", "grid-load-").top()
                val note = tagText("fuel-trim-axis-end")
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                await("KFZW shows") { headers("torque-timing-map-plate", "-x-").isNotEmpty() }
                val timingBefore = headers("torque-timing-map-plate", "-x-").top()
                openStep(CalibrationStepId.PFI_SHARE)
                click("pfi-share-view-draft")
                await("PFI Share shows") { headers("med17-pfi-share-page", "pfi-share-current-x-").isNotEmpty() }
                val shareBefore = headers("med17-pfi-share-page", "pfi-share-current-x-") to
                    headers("med17-pfi-share-page", "pfi-share-current-y-")

                // Fuel Trim's link leads to Range.
                openStep(CalibrationStepId.FUEL_TRIM)
                click("fuel-trim-open-range")
                await("Range is ready") { exists("range-write-band") && tagText("range-run-past") == "4 of 4 run past" }
                val ids = listOf("fuel-mass-load", "ignition-load", "lambda-target-load", "fuel-mass-rpm")
                ids.forEach { id ->
                    val state = onNodeWithTag("range-tick-$id").fetchSemanticsNode()
                        .config[SemanticsProperties.ToggleableState]
                    assertEquals(ToggleableState.On, state, "$folder $id is ticked")
                }
                val newTops = ids.associateWith { tagText("range-new-$it").toDouble() }
                val button = SemanticsMatcher("the Write button") { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any {
                        it.text.startsWith("Write ") && it.text.endsWith(" to Rev. 1")
                    } == true
                }
                val buttonText = onNode(button).fetchSemanticsNode().config[SemanticsProperties.Text].first().text
                assertTrue(before.contentEquals(draft.readBytes()), "$folder nothing is written before the question")

                onNode(button).performClick()
                await("the question is open") { exists("write-confirm-yes") }
                click("write-confirm-yes")
                await("the draft is re-read") {
                    exists("range-run-past") && tagText("range-run-past") == "0 of 4 run past"
                }

                // The axes whose bytes changed, the definition's maps on them, and, by the handoff's identity rule, the two
                // ignition copies no definition lists straight after a listed map, the second identical to it.
                val after = draft.readBytes()
                fun changed(axis: AxisDefinition) = axis.address != 0 && axis.indexCount > 1 &&
                    (axis.address until axis.address + axis.indexCount * axis.sizeBits / 8).any { before[it] != after[it] }
                val moved = definitions.flatMap { listOf(it.xAxis, it.yAxis) }.filterNotNull().filter(::changed)
                    .map { it.address }.toSet()
                val readers = definitions.filter { it.xAxis?.address in moved || it.yAxis?.address in moved }
                    .map { it.zAxis.address }.toSet()
                assertEquals("Write ${moved.size} axes · ${readers.size + sets * 2} maps to Rev. 1", buttonText, folder)
                val withCopies = twinned(definitions, before, moved)
                assertEquals(sets, withCopies.size, "$folder ignition maps with two copies")
                withCopies.forEach { map ->
                    val at = map.first
                    val size = map.last - map.first + 1
                    assertTrue(map.any { before[it] != after[it] }, "$folder map at $at is written")
                    assertTrue(
                        after.copyOfRange(at, at + size).contentEquals(after.copyOfRange(at + 2 * size, at + 3 * size)),
                        "$folder map at $at and its second copy are equal again",
                    )
                }
                ids.forEach { assertTrue(!exists("range-tick-$it"), "$folder $it is no longer ticked") }

                // A7: the other pages show the new axes without being told. Fuel Trim carries the logged revision's
                // factors onto them.
                openStep(CalibrationStepId.FUEL_TRIM)
                await("Fuel Trim shows the new axis") {
                    headers("fuel-trim-grid", "grid-load-").let { it.isNotEmpty() && it.top() > trimBefore }
                }
                // The grid's headers show one decimal.
                assertEquals(newTops.getValue("fuel-mass-load"), headers("fuel-trim-grid", "grid-load-").top(), 0.05)
                assertNoAxisRefusal("$folder Fuel Trim")
                assertTrue(
                    onAllNodes(hasText("rk_w axes differ", substring = true)).fetchSemanticsNodes().isEmpty(),
                    "$folder Fuel Trim carries the correction across",
                )
                assertTrue(!exists("fuel-trim-axis-end"), "$folder the note is gone")
                assertTrue(note.endsWith(" %") && abs(note.removeSurrounding("Load axis ends at ", " %").toDouble() - trimBefore) < 0.01, note)

                openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                await("KFZW shows the new axis") {
                    headers("torque-timing-map-plate", "-x-").let { it.isNotEmpty() && it.top() > timingBefore }
                }
                assertEquals(newTops.getValue("ignition-load"), headers("torque-timing-map-plate", "-x-").top(), 0.01)
                assertNoAxisRefusal("$folder Torque & Timing")

                // PFI Share's maps sit on axes of their own, which only they read: none of them moves.
                openStep(CalibrationStepId.PFI_SHARE)
                click("pfi-share-view-draft")
                await("PFI Share shows") { headers("med17-pfi-share-page", "pfi-share-current-x-").isNotEmpty() }
                val shareAfter = headers("med17-pfi-share-page", "pfi-share-current-x-") to
                    headers("med17-pfi-share-page", "pfi-share-current-y-")
                assertEquals(shareBefore, shareAfter, "$folder PFI Share headers")
                assertTrue(!exists("med17-missing-definition"), "$folder PFI Share opens")
                assertNoAxisRefusal("$folder PFI Share")
                val shareMaps = definitions.filter { map ->
                    map.xAxis?.indexCount == shareAfter.first.size && map.yAxis?.indexCount == shareAfter.second.size &&
                        "PFI" in map.tableName
                }
                assertTrue(shareMaps.isNotEmpty(), "$folder PFI share maps in the definition")
                val onFile = FileInputStream(draft).use { BinParser.parseToList(it, shareMaps) }
                assertTrue(
                    onFile.any { (_, map) ->
                        shareAfter.first.map { it.toDouble() }.zip(map.xAxis).all { (shown, held) -> abs(shown - held) < 0.01 } &&
                            shareAfter.second.map { it.toDouble() }.zip(map.yAxis).all { (shown, held) -> abs(shown - held) < 0.5 }
                    },
                    "$folder PFI Share headers are the file's own axes",
                )
                shareMaps.flatMap { listOfNotNull(it.xAxis, it.yAxis, it.zAxis) }.filter { it.address != 0 }.forEach { axis ->
                    val bytes = axis.address until axis.address + axis.indexCount * axis.sizeBits / 8
                    assertTrue(bytes.none { before[it] != after[it] }, "$folder PFI share bytes are untouched")
                }
            }
        }
    }
}
