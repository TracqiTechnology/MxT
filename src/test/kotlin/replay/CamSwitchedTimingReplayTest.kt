package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import domain.port.CalibrationMapSlot

import agent.MxTAgentEngine
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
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
    private fun log(cam: Boolean, switchedThroughout: Boolean = false) = File(tempDir("mxt-cam-log"), if (cam) "cam.csv" else "nocam.csv").apply {
        val head = listOf("TimeStamp", "nmot", "nmot_w", "wdkba", "rl_w", "rlsol_w", "pus_w", "pvdks_w", "dwkrz_0", "zwout") + if (cam) listOf("fnwue") else emptyList()
        writeText((listOf(head.joinToString(","), head.joinToString(",") { if (it == "TimeStamp") "s" else "-" }) + (0 until 20).map { i ->
            val late = i >= 10
            val rpm = if (late) 6000 else 4000
            (listOf(i * 0.05, rpm, rpm, 100, 150, 155, 1013, 2000, if (late) -4.5 else -3.0, 10) + if (cam) listOf(if (late && !switchedThroughout) 0 else 1) else emptyList()).joinToString(",")
        }).joinToString("\n", postfix = "\n"))
    }

    /** The largest knock in each row of the grid under [tag], rows without any left out. */
    private fun SkikoComposeUiTest.knockRows(tag: String): Map<Int, Double> {
        val cell = Regex("$tag-cell-(\\d+)-(\\d+)")
        return onAllNodes(SemanticsMatcher("a $tag cell") { it.config.getOrNull(SemanticsProperties.TestTag)?.matches(cell) == true })
            .fetchSemanticsNodes()
            .groupBy(
                { cell.matchEntire(it.config[SemanticsProperties.TestTag])!!.groupValues[1].toInt() },
                { it.config[SemanticsProperties.Text].joinToString("") { text -> text.text }.toDouble() },
            )
            .mapValues { it.value.max() }
            .filter { it.value > 0 }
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
        openStep(CalibrationStepId.TORQUE_TIMING, "Knock")
        importOnTool(chooser, listOf(log(cam = true)))
        waitForTag("kfzw-knock-summary")
        assertTrue(!exists("kfzw-knock-no-cam"))
        assertTrue("-4.50" in pageBandText(), "the largest pull: ${pageBandText()}")
        assertEquals(mapOf(row(before, 6000.0) to 4.5), knockRows("kfzw-knock-grid"), "the grid of KFZW")
        assertEquals(mapOf(row(before, 4000.0) to 3.0), knockRows("kfzw2-knock-grid"), "the grid of KFZW2")
        assertEquals("KFZW2", text("kfzw2-knock-maps"))
        writePage("Write 2 maps to Rev. 1")
        val after = draft.readBytes()
        assertEquals(mapOf(row(before, 6000.0) to 4.5), lowered("KFZW", before, after), "KFZW, read at 6000 rpm")
        assertEquals(mapOf(row(before, 4000.0) to 3.0), lowered("KFZW2", before, after), "KFZW2, read at 4000 rpm")
        assertOnly(before, after, "KFZW", "KFZW2")
    }

    @Test
    fun `without the cam in the log both maps give up the timing`() = onDraft { draft, chooser ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "Knock")
        importOnTool(chooser, listOf(log(cam = false)))
        waitForTag("kfzw-knock-no-cam")
        assertEquals("No fnwue in the logs: their knock counts for KFZW and KFZW2.", text("kfzw-knock-no-cam"))
        // One grid where both maps have the same knock in the same cells, under both names.
        assertEquals("KFZW · KFZW2", text("kfzw-knock-maps"))
        assertEquals(mapOf(row(before, 4000.0) to 3.0, row(before, 6000.0) to 4.5), knockRows("kfzw-knock-grid"))
        writePage("Write 2 maps to Rev. 1")
        val after = draft.readBytes()
        val both = mapOf(row(before, 4000.0) to 3.0, row(before, 6000.0) to 4.5)
        for (map in listOf("KFZW", "KFZW2")) assertEquals(both, lowered(map, before, after), map)
        assertOnly(before, after, "KFZW", "KFZW2")
    }

    @Test
    fun `knock logged only with the cam switched is shown and written for KFZW2`() = onDraft { draft, chooser ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "Knock")
        importOnTool(chooser, listOf(log(cam = true, switchedThroughout = true)))
        waitForTag("kfzw2-knock-grid-root")
        assertTrue(!exists("kfzw-knock-empty"), "the logs hold knock")
        assertTrue(!exists("kfzw-knock-grid-root"), "nothing was logged with the cam at rest")
        val both = mapOf(row(before, 4000.0) to 3.0, row(before, 6000.0) to 4.5)
        assertEquals(both, knockRows("kfzw2-knock-grid"))
        writePage("Write KFZW2 to Rev. 1")
        val after = draft.readBytes()
        assertEquals(both, lowered("KFZW2", before, after))
        assertOnly(before, after, "KFZW2")
    }

    @Test
    fun `each map is edited and written by itself`() = onDraft { draft, _ ->
        for ((page, first, second) in listOf(Triple("kfzw", "KFZW", "KFZW2"), Triple("kfzwop", "KFZWOP", "KFZWOP2"))) {
            openStep(CalibrationStepId.TORQUE_TIMING, first)
            val before = draft.readBytes()
            assertCells(first, page, before)
            type(page, 11, 8, table(first).z.values(before)[11][8] - 1.5)
            writePage("Write $first to Rev. 1") { assertEquals("$second stays as it is.", text("torque-timing-untouched-note")) }
            val one = draft.readBytes()
            assertEquals(mapOf(11 to 1.5), lowered(first, before, one))
            assertOnly(before, one, first)

            openStep(CalibrationStepId.TORQUE_TIMING, second)
            assertCells(second, "${page}2", one)
            type("${page}2", 5, 7, table(second).z.values(one)[5][7] - 3.0)
            writePage("Write $second to Rev. 1") { assertTrue(!exists("torque-timing-untouched-note")) }
            val two = draft.readBytes()
            assertEquals(mapOf(5 to 3.0), lowered(second, one, two))
            assertOnly(one, two, second)
            assertCells(second, "${page}2", two)
            openStep(CalibrationStepId.TORQUE_TIMING, first)
            assertCells(first, page, two)
        }
    }

    /** The notice clears itself after three seconds: an earlier write's three seconds must not take a later write's notice. */
    @Test
    fun `a second write's notice is not cleared by the first write's time`() = onDraft { draft, _ ->
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        type("kfzw", 6, 5, table("KFZW").z.values(draft.readBytes())[6][5] - 2.25)
        writePage("Write KFZW to Rev. 1")
        mainClock.advanceTimeBy(2_000)
        type("kfzw", 7, 5, table("KFZW").z.values(draft.readBytes())[7][5] - 2.25)
        writePage("Write KFZW to Rev. 1")
        mainClock.advanceTimeBy(2_000)
        waitForIdle()

        assertEquals("Written successfully", pageStatus())
    }

    @Test
    fun `unified band batches KFZWOP and KFZW together when both are edited`() = onDraft { draft, _ ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        type("kfzwop", 11, 8, table("KFZWOP").z.values(before)[11][8] - 1.5)
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        type("kfzw", 6, 5, table("KFZW").z.values(before)[6][5] - 2.25)

        writePage("Write 2 maps to Rev. 1")
        val both = draft.readBytes()
        assertEquals(mapOf(11 to 1.5), lowered("KFZWOP", before, both))
        assertEquals(mapOf(6 to 2.25), lowered("KFZW", before, both))
        assertOnly(before, both, "KFZWOP", "KFZW")
    }

    /** KFZW needs KFMIOP for its load, KFZWOP doesn't. */
    @Test
    fun `a write that is off says why whichever map is shown`() = onDraft(without = "KFMIOP") { draft, _ ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        type("kfzw", 6, 5, table("KFZW").z.values(before)[6][5] - 2.25)
        assertEquals("Select the KFMIOP map definition.", pageOffReason())
        pageWriteButton().assertIsNotEnabled()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        assertEquals("Select the KFMIOP map definition.", pageOffReason())
        assertContentEquals(before, draft.readBytes())
        click("torque-timing-pill-kfzw")
        click("kfzw-reset")
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
        type("kfzwop", 11, 8, table("KFZWOP").z.values(before)[11][8] - 1.5)
        assertEquals(null, pageOffReason())
        pageWriteButton().assertIsEnabled()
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
            editCell(if (map.startsWith("KFZWOP")) "kfzwop-output-x_cell_0_2" else "kfzw-input-x_cell_0_2", "%.2f".format(Locale.ROOT, moved))
            val left = (loads[3] - moved) / (loads[3] - loads[2])
            fun between(r: Int) = z[r][3] + (z[r][2] - z[r][3]) * left
            // 551M KFZW / KFZWOP z-axis is 0.75° per signed byte count (truncated toward zero by BinWriter; #442).
            fun stored(v: Double) = kotlin.math.truncate(v / 0.75) * 0.75
            assertEquals(stored(z[5][8] - 3.0), shown(5, 8), 0.006, "$map: typed on a breakpoint that stays")
            assertEquals(stored(between(7) - 6.0 * left), shown(7, 2), 0.006, "$map: typed at ${loads[2]} %, now at $moved %")
            assertEquals(stored(between(8)), shown(8, 2), 0.006, "$map: not typed")
            assertContentEquals(before, draft.readBytes(), "$map: typing into the proposal leaves the file untouched")

            type(page, 9, 2, z[9][2] - 4.5)
            // The moved load breakpoints are other maps' too: the question lists maps not already named in it (#446).
            val axis = table(map).otherAxis(before).address
            val twin = if (map == "KFZWOP") "KFZWOP2" else "KFZW2"
            val others = xdf.tables.filter {
                (it.x?.address == axis || it.y?.address == axis) && it.name != map && it.name != twin
            }.distinctBy { it.z.address }
            writePage(answer = if (others.isEmpty()) "Yes" else "Write anyway") {
                if (others.isNotEmpty()) {
                    val listed = with(TunerSession404e) { listedSharers() }.map { it.substringBefore(" (z 0x") }
                    assertEquals(others.map { it.name }.sorted(), listed.sorted(), "$map: the maps resampled with it")
                    val warning = with(TunerSession404e) { textUnder("shared-axis-warning") }
                    assertTrue("shared by ${others.map { it.name }.distinct().size} other map(s)" in warning, "$map: $warning")
                }
            }
            val after = draft.readBytes()
            val written = table(map).z.values(after)
            assertEquals(listOf(z[5][8] - 3.0, z[9][2] - 4.5), listOf(written[5][8], written[9][2]), "$map: as typed")
            assertEquals(moved, table(map).otherAxis(after).values(after).flatten()[2], 0.0235, "$map: the load breakpoint, to a count of KFZWOP's axis")
            assertCells(map, page, after)
        }
    }

    /** With KFMIOP set to a single value, as a torque limit is, nothing has asked the timing maps for another load axis. */
    @Test
    fun `a single-value KFMIOP leaves KFZW and KFZW2 on the file's load axis`() = onDraft { draft, _ ->
        val before = draft.readBytes()
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        val calibration = projectFixture!!.calibration
        val end = table("KFZW").otherAxis(before).values(before).flatten().last()
        val (limit, _) = calibration.state.value.tables.first { (_, map) ->
            map.xAxis.isEmpty() && map.yAxis.isEmpty() && map.zAxis.size == 1 && map.zAxis[0].size == 1 &&
                map.zAxis[0][0] > end + 20 && map.zAxis[0][0] < 1000
        }
        calibration.selectMap(CalibrationMapSlot.KFMIOP, limit)
        for (map in listOf("KFZW", "KFZW2")) {
            openStep(CalibrationStepId.TORQUE_TIMING, map)
            waitForIdle()
            pageWriteButton().assertDoesNotExist()
            assertCells(map, map.lowercase(), before)
        }
        assertContentEquals(before, draft.readBytes())
    }

    /** The monitor (%UFMIST) works torque out with KFZW_UM, its own optimal timing: changing KFZWOP2 brings KFZW_UM in the same batch. */
    @Test
    fun `KFZW_UM follows optimal timing, on the page and on the command line`() = onDraft { draft, _ ->
        openStep(CalibrationStepId.TORQUE_TIMING, "Torque Monitor")
        click("torque-monitor-KFZW_UM")
        assertEquals("KFZW_UM fits.", text("torque-monitor-note"))
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP2")
        val opened = draft.readBytes()
        val optimal = table("KFZWOP2")
        val r = optimal.speedAxis(opened).values(opened).flatten().indexOf(4000.0)
        val loads = optimal.otherAxis(opened).values(opened).flatten()
        for (c in loads.indices.filter { loads[it] > 100 }) type("kfzwop2", r, c, optimal.z.values(opened)[r][c] + 6)
        writePage("Write 2 maps to Rev. 1")
        val after = draft.readBytes()
        assertOnly(opened, after, "KFZWOP2", "KFZW_UM")
        val monitor = table("KFZW_UM")
        val speeds = monitor.speedAxis(after).values(after).flatten()
        val changed = mutableSetOf<Double>()
        monitor.otherAxis(after).values(after).flatten().forEachIndexed { i, load ->
            speeds.forEachIndexed { s, rpm ->
                val best = maxOf(table("KFZWOP").at(after, load, rpm), optimal.at(after, load, rpm))
                assertTrue(monitor.at(after, load, rpm) - best in -0.76..4.51, "KFZW_UM at $load % and $rpm rpm: ${monitor.at(after, load, rpm)}, optimal $best")
                if (monitor.z.values(opened)[i][s] != monitor.z.values(after)[i][s]) changed += rpm
            }
        }
        assertEquals(setOf(4000.0), changed, "only the engine speed that got more timing")
        openStep(CalibrationStepId.TORQUE_TIMING, "Torque Monitor")
        click("torque-monitor-KFZW_UM")
        waitUntil("the monitor fits", timeoutMillis = WAIT_MS) { text("torque-monitor-note") == "KFZW_UM fits." }

        // The command line on a file whose KFZW_UM was left behind: KFZWOP2 as written, KFZW_UM as it was.
        val behind = opened.copyOf().also { image -> table("KFZWOP2").z.bytes!!.forEach { image[it] = after[it] } }
        onCommandLine(behind) { engine, cli ->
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
            z.indices.all { r -> z[r].indices.all { c ->
                text("$page-calculated-cell-$r-$c").toDoubleOrNull()?.let { kotlin.math.abs(it - z[r][c]) < 0.006 } == true
            } }
        }
        onNodeWithTag("$page-original-root").assertDoesNotExist()
    }

    private fun SkikoComposeUiTest.type(page: String, r: Int, c: Int, value: Double) {
        runCatching { onNodeWithTag("$page-calculated-y-$r").performScrollTo() }
        runCatching { onNodeWithTag("$page-calculated-x-$c").performScrollTo() }
        editCell("$page-calculated-cell-$r-$c", "%.2f".format(Locale.ROOT, value))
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
