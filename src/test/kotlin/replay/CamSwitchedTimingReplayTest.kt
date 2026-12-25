package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import agent.MxTAgentEngine
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import java.io.File
import java.util.Locale
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An ME7 fires from KFZW2 while the intake cam is switched, and takes its optimal timing from KFZWOP2 (%ZWGRU, %MDBAS).
 * Both pages show both maps, and knock goes to the one that made it. On the public stock 551M; every value is read from the bytes.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CamSwitchedTimingReplayTest : ProjectReplayTest() {

    private val definition = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val stock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
    private val xdf = RawXdf(definition)
    private fun table(name: String) = xdf.tables.first { it.name == name }

    /** Full pedal at 150 % load: 3° of knock at 4000 rpm with the cam switched, 4.5° at 6000 rpm with it back at rest. */
    private fun log(cam: Boolean) = File(tempDir("mxt-cam-log"), if (cam) "cam.csv" else "nocam.csv").apply {
        val head = listOf("TimeStamp", "nmot", "nmot_w", "wdkba", "rl_w", "rlsol_w", "pus_w", "pvdks_w", "dwkrz_0", "zwout") + if (cam) listOf("fnwue") else emptyList()
        writeText((listOf(head.joinToString(","), head.joinToString(",") { if (it == "TimeStamp") "s" else "-" }) + (0 until 20).map { i ->
            val late = i >= 10
            val rpm = if (late) 6000 else 4000
            (listOf(i * 0.05, rpm, rpm, 100, 150, 155, 1013, 2000, if (late) -4.5 else -3.0, 10) + if (cam) listOf(if (late) 0 else 1) else emptyList()).joinToString(",")
        }).joinToString("\n", postfix = "\n"))
    }

    private fun row(bin: ByteArray, rpm: Double) = table("KFZW").speedAxis(bin).values(bin).flatten().let { speeds -> speeds.indices.minBy { kotlin.math.abs(speeds[it] - rpm) } }

    /** By how much each row's cells went down, as the largest change of the row. */
    private fun lowered(map: String, before: ByteArray, after: ByteArray): Map<Int, Double> {
        val z = table(map).z
        assertTrue(z.values(before).flatten().zip(z.values(after).flatten()).all { (was, now) -> now <= was }, "$map never goes up")
        return z.values(before).zip(z.values(after)).mapIndexed { r, (was, now) -> r to was.zip(now).maxOf { (a, b) -> a - b } }.filter { it.second > 0 }.toMap()
    }

    @Test
    fun `knock is taken out of the map the cam had switched to`() = onDraft { draft, chooser ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        click("kfzw-tab-knock-overlay")
        importOnTool(chooser, listOf(log(cam = true)))
        waitForTag("kfzw-knock-summary")
        assertTrue(!exists("kfzw-knock-no-cam"))
        click("kfzw-apply-knock-retard")
        assertTrue(Regex("Applied safe knock retard to 1 cell\\(s\\) of KFZW and 1 of KFZW2 \\(max pull 4\\.50°\\)").matches(text("kfzw-knock-applied-status")), text("kfzw-knock-applied-status"))
        write("kfzw", "Write KFZW and KFZW2 to Rev. 1")
        val after = draft.readBytes()
        assertEquals(mapOf(row(before, 6000.0) to 4.5), lowered("KFZW", before, after), "KFZW, read at 6000 rpm")
        assertEquals(mapOf(row(before, 4000.0) to 3.0), lowered("KFZW2", before, after), "KFZW2, read at 4000 rpm")
        assertOnly(before, after, "KFZW", "KFZW2")
    }

    @Test
    fun `without the cam in the log both maps give up the timing`() = onDraft { draft, chooser ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        click("kfzw-tab-knock-overlay")
        importOnTool(chooser, listOf(log(cam = false)))
        waitForTag("kfzw-knock-no-cam")
        assertEquals("No fnwue in the logs: their knock counts for KFZW and KFZW2.", text("kfzw-knock-no-cam"))
        click("kfzw-apply-knock-retard")
        write("kfzw", "Write KFZW and KFZW2 to Rev. 1")
        val after = draft.readBytes()
        val both = mapOf(row(before, 4000.0) to 3.0, row(before, 6000.0) to 4.5)
        for (map in listOf("KFZW", "KFZW2")) assertEquals(both, lowered(map, before, after), map)
        assertOnly(before, after, "KFZW", "KFZW2")
    }

    @Test
    fun `each map is edited and written by itself`() = onDraft { draft, _ ->
        for ((page, first, second) in listOf(Triple("kfzw", "KFZW", "KFZW2"), Triple("kfzwop", "KFZWOP", "KFZWOP2"))) {
            openStep(CalibrationStepId.TORQUE_TIMING, first)
            val before = draft.readBytes()
            assertCells(first, page, before)
            type(page, 11, 8, table(first).z.values(before)[11][8] - 1.5)
            write(page, "Write $first to Rev. 1") { assertEquals("$second stays as it is.", text("$page-untouched")) }
            val one = draft.readBytes()
            assertEquals(mapOf(11 to 1.5), lowered(first, before, one))
            assertOnly(before, one, first)

            click("$page-map-switched")
            assertCells(second, page, one)
            type(page, 5, 7, table(second).z.values(one)[5][7] - 3.0)
            write(page, "Write $second to Rev. 1") { assertTrue(!exists("$page-untouched")) }
            val two = draft.readBytes()
            assertEquals(mapOf(5 to 3.0), lowered(second, one, two))
            assertOnly(one, two, second)
            assertCells(second, page, two)
            click("$page-map-at-rest")
            assertCells(first, page, two)
        }
    }

    @Test
    fun `both write buttons work whichever map is shown, and one write leaves the other map's edit waiting`() = onDraft { draft, _ ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        type("kfzwop", 11, 8, table("KFZWOP").z.values(before)[11][8] - 1.5)
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        type("kfzw", 6, 5, table("KFZW").z.values(before)[6][5] - 2.25)

        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        write("kfzw", "Write KFZW to Rev. 1")
        val timing = draft.readBytes()
        assertEquals(mapOf(6 to 2.25), lowered("KFZW", before, timing))
        assertOnly(before, timing, "KFZW")

        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        assertCells("KFZW", "kfzw", timing)
        write("kfzwop", "Write KFZWOP to Rev. 1")
        val both = draft.readBytes()
        assertEquals(mapOf(11 to 1.5), lowered("KFZWOP", timing, both))
        assertOnly(timing, both, "KFZWOP")
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        assertCells("KFZWOP", "kfzwop", both)
    }

    /** KFZW needs KFMIOP for its load, KFZWOP doesn't. */
    @Test
    fun `a write that is off says why whichever map is shown`() = onDraft(without = "KFMIOP") { draft, _ ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        assertEquals("Select the KFMIOP map definition.", text("kfzw-write-off"))
        onNodeWithTag("kfzw-write-button").assertIsNotEnabled()
        assertTrue(!exists("kfzwop-write-off"))
        onNodeWithTag("kfzwop-write-button").assertIsEnabled()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        assertEquals("Select the KFMIOP map definition.", text("kfzw-write-off"))
        assertContentEquals(before, draft.readBytes())
    }

    /**
     * The calculated table is the one that is typed into. The third load breakpoint moves from 27 to 33 % (the fourth is x3): a
     * cell typed at 27 % then counts for as much of itself as 33 lies short of x3, and a cell typed at 33 % for all of it.
     */
    @Test
    fun `typed cells keep their load when the axis moves, are written as typed, and Reset takes them back`() = onDraft { draft, _ ->
        for ((page, map) in listOf("kfzw" to "KFZW", "kfzwop" to "KFZWOP")) {
            openStep(CalibrationStepId.TORQUE_TIMING, map)
            val before = draft.readBytes()
            val z = table(map).z.values(before)
            val loads = table(map).otherAxis(before).values(before).flatten()
            fun shown(r: Int, c: Int) = text("$page-calculated-cell-$r-$c").toDouble()

            type(page, 3, 5, z[3][5] - 6)
            click("$page-reset")
            assertCells(map, page, before)
            assertTrue(!exists("$page-reset"), "nothing left to take back")

            type(page, 5, 8, z[5][8] - 3.0)
            type(page, 7, 2, z[7][2] - 6.0)
            val moved = loads[2] + 6
            editCell(if (page == "kfzw") "kfzw-input-x_cell_0_2" else "kfzwop-output-x_cell_0_2", "%.2f".format(Locale.ROOT, moved))
            val left = (loads[3] - moved) / (loads[3] - loads[2])
            fun between(r: Int) = z[r][3] + (z[r][2] - z[r][3]) * left
            assertEquals(z[5][8] - 3.0, shown(5, 8), 0.006, "$map: typed on a breakpoint that stays")
            assertEquals(between(7) - 6.0 * left, shown(7, 2), 0.006, "$map: typed at ${loads[2]} %, now at $moved %")
            assertEquals(between(8), shown(8, 2), 0.006, "$map: not typed")
            assertEquals(z[7][2], text("$page-original-cell-7-2").toDouble(), 0.006, "$map: the file's own cell")

            type(page, 9, 2, z[9][2] - 4.5)
            write(page, "Write $map to Rev. 1")
            val after = draft.readBytes()
            val written = table(map).z.values(after)
            assertEquals(listOf(z[5][8] - 3.0, z[9][2] - 4.5), listOf(written[5][8], written[9][2]), "$map: as typed")
            assertEquals(moved, table(map).otherAxis(after).values(after).flatten()[2], 0.0235, "$map: the load breakpoint, to a count of KFZWOP's axis")
            assertCells(map, page, after)
        }
    }

    /** The monitor (%UFMIST) works torque out with KFZW_UM, its own optimal timing: more timing in KFZWOP2 alone makes it read too much. */
    @Test
    fun `KFZW_UM follows optimal timing, on the page and on the command line`() = onDraft { draft, _ ->
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        assertTrue(!exists("kfzwop-monitor-warning"), "the stock file fits")
        openView("Torque Monitor")
        assertEquals("KFZW_UM fits.", text("kfzwop-monitor-note"))
        openView("Tables")
        click("kfzwop-map-switched")
        val opened = draft.readBytes()
        val optimal = table("KFZWOP2")
        val r = optimal.speedAxis(opened).values(opened).flatten().indexOf(4000.0)
        val loads = optimal.otherAxis(opened).values(opened).flatten()
        for (c in loads.indices.filter { loads[it] > 100 }) type("kfzwop", r, c, optimal.z.values(opened)[r][c] + 6)
        write("kfzwop", "Write KFZWOP2 to Rev. 1")
        waitUntil("the page warns", timeoutMillis = WAIT_MS) { exists("kfzwop-monitor-warning-text") }
        assertEquals("The torque monitor doesn't match this file: KFZW_UM.", text("kfzwop-monitor-warning-text"))
        val before = draft.readBytes()
        assertOnly(opened, before, "KFZWOP2")

        click("kfzwop-monitor-show")
        assertEquals("Write KFZW_UM to Rev. 1", text("kfzwop-monitor-write"))
        click("kfzwop-monitor-write")
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
        waitUntil("KFZW_UM is written", timeoutMillis = WAIT_MS) { exists("kfzwop-monitor-status-KFZW_UM") && "KFZW_UM written" in text("kfzwop-monitor-status-KFZW_UM") }
        val after = draft.readBytes()
        assertOnly(before, after, "KFZW_UM")
        val monitor = table("KFZW_UM")
        val speeds = monitor.speedAxis(after).values(after).flatten()
        val changed = mutableSetOf<Double>()
        monitor.otherAxis(after).values(after).flatten().forEachIndexed { i, load ->
            speeds.forEachIndexed { s, rpm ->
                val best = maxOf(table("KFZWOP").at(after, load, rpm), optimal.at(after, load, rpm))
                assertTrue(monitor.at(after, load, rpm) - best in -0.76..4.51, "KFZW_UM at $load % and $rpm rpm: ${monitor.at(after, load, rpm)}, optimal $best")
                if (monitor.z.values(before)[i][s] != monitor.z.values(after)[i][s]) changed += rpm
            }
        }
        assertEquals(setOf(4000.0), changed, "only the engine speed that got more timing")
        waitUntil("the warning is gone", timeoutMillis = WAIT_MS) { !exists("kfzwop-monitor-warning") }

        onCommandLine(before) { engine, cli ->
            val answer = engine.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "torque_monitor"); put("apply_to_draft", true) })
            assertTrue("KFZW_UM is up to" in "$answer", "$answer")
            assertEquals(monitor.z.values(after), monitor.z.values(cli.readBytes()))
        }
    }

    @Test
    fun `the command line takes the knock out of the same maps`() = onCommandLine(stock.readBytes()) { engine, draft ->
        engine.callTool("mxt_logs", buildJsonObject { put("action", "load"); put("path", log(cam = true).path) })
        val before = draft.readBytes()
        val answer = engine.callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", "kfzw"); put("apply_knock_retard", true); put("apply_to_draft", true) })
        assertEquals(listOf(1, 1), listOf("knock_cells_pulled", "knock_cells_pulled_kfzw2").map { answer[it]!!.jsonPrimitive.int }, "$answer")
        val after = draft.readBytes()
        assertEquals(mapOf(row(before, 6000.0) to 4.5), lowered("KFZW", before, after))
        assertEquals(mapOf(row(before, 4000.0) to 3.0), lowered("KFZW2", before, after))
        assertOnly(before, after, "KFZW", "KFZW2")
    }

    private fun onCommandLine(image: ByteArray, test: (MxTAgentEngine, File) -> Unit) {
        val folder = tempDir("mxt-cam-cli")
        val bin = File(folder, "car.bin").apply { writeBytes(image) }
        val draft = File(folder, "draft.bin")
        val engine = MxTAgentEngine(storeRoot = File(folder, "store"))
        try {
            engine.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", definition.copyTo(File(folder, "2019.xdf")).path); put("bin_path", bin.path); put("platform", "ME7")
                put("create_draft", true); put("draft_path", draft.path)
            })
            test(engine, draft)
        } finally {
            engine.close()
        }
    }

    private fun SkikoComposeUiTest.assertCells(map: String, page: String, bin: ByteArray) {
        val z = table(map).z.values(bin)
        waitUntil("$page shows $map of the file", timeoutMillis = WAIT_MS) {
            listOf("original", "calculated").all { side ->
                z.indices.all { r -> z[r].indices.all { c -> text("$page-$side-cell-$r-$c").toDoubleOrNull()?.let { kotlin.math.abs(it - z[r][c]) < 0.006 } == true } }
            }
        }
    }

    private fun SkikoComposeUiTest.type(page: String, r: Int, c: Int, value: Double) {
        runCatching { onNodeWithTag("$page-calculated-y-$r").performScrollTo() }
        runCatching { onNodeWithTag("$page-calculated-x-$c").performScrollTo() }
        editCell("$page-calculated-cell-$r-$c", "%.2f".format(Locale.ROOT, value))
    }

    private fun SkikoComposeUiTest.write(page: String, label: String, dialog: () -> Unit = {}) {
        assertEquals(label, text("$page-write-button"))
        click("$page-write-button")
        waitForTag("write-confirm-yes")
        dialog()
        click("write-confirm-yes")
        waitUntil("$label: written", timeoutMillis = WAIT_MS) { exists("$page-write-status") && "Written successfully" in text("$page-write-status") }
    }

    private fun assertOnly(before: ByteArray, after: ByteArray, vararg maps: String) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> maps.none { map -> o in table(map).z.bytes!! } }
        assertTrue(outside.isEmpty(), "bytes outside ${maps.toList()} changed, first at 0x${outside.firstOrNull()?.toString(16)}")
    }

    /** Imports the stock 551M, creates the draft and opens Calibration. */
    private fun onDraft(without: String? = null, test: SkikoComposeUiTest.(File, FakeFileChooser) -> Unit) {
        val folder = tempDir("mxt-cam")
        val bin = File(folder, "stock.bin").apply { writeBytes(stock.readBytes()) }
        File(folder, "2019.xdf").writeText(definition.readText().replace("<title>$without</title>", "<title>Unnamed</title>"))
        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Cam")
            val car = createCar(chooser, bin, "S4")
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            test(draft, chooser)
        }
    }
}
