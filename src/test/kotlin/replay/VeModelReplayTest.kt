package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performClick
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import replay.ComposeInteractions.bandWriteButton
import replay.ComposeInteractions.clickBandWrite
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.textUnder
import java.io.File
import java.util.Locale
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * VE Model on a 551M: what its one write puts in the file, and what it leaves out when a map cannot be fitted.
 *
 * The logs are engines of known constants: rl = (pvdks * 1.016 - KFPRG * pus / 1013) * KFURL * ftbr (FR l.54322).
 * A count of KFURL is 0.3 / 65536 %/hPa and a count of KFPRG 10 / 256 hPa (0.0390625), so 0.105 %/hPa is 22938 counts
 * and 70 hPa is 1792.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class VeModelReplayTest : ProjectReplayTest() {

    private val stock = "example/me7/bin/8D0907551M-0002.bin"
    private val xdf = "example/me7/xdf/8D0907551M-20190711.xdf"

    @Test
    fun `one write puts KFURL, KFPRG and KFPBRK in the draft and changes nothing else`() = car(pull(kfurl = 0.105)) { draft, before ->
        waitForTag("vemodel-heatmap")
        click("vemodel-rpm-row-3000")
        waitForTag("vemodel-load-chart")

        click("vemodel-view-kfprg")
        waitForTag("vemodel-kfprg-calculated-cell-0-0")
        val shownKfprg = (0 until 10).map { textUnder("vemodel-kfprg-calculated-cell-0-$it").toDouble() }

        // This engine's KFPBRK is the file's, so VE Model changes KFURL and KFPRG alone; a cell typed over KFPBRK
        // joins the same write.
        click("vemodel-view-kfpbrk")
        waitForTag("vemodel-kfpbrk-calculated-cell-0-0")
        waitUntil("two maps are offered", timeoutMillis = WAIT_MS) {
            onAllNodes(hasText("Write 2 maps to Rev. 1")).fetchSemanticsNodes().isNotEmpty()
        }
        editCell("vemodel-kfpbrk-calculated-cell-0-0", "1.05")

        write(draft, before, "Write 3 maps to Rev. 1")

        val now = draft.readBytes()
        val changed = SweepOracles.nonChecksumChangedOffsets(before, now)
        for ((map, range) in listOf("KFURL" to KFURL, "KFPRG" to KFPRG, "KFPBRK" to KFPBRK)) {
            assertTrue(changed.any { it in range }, "$map was not written")
        }
        val outside = changed.filter { it !in KFURL && it !in KFPRG && it !in KFPBRK }
        assertTrue(outside.isEmpty(), "bytes outside the three maps changed, first at 0x${outside.firstOrNull()?.toString(16)}")

        assertEquals(34406, word(now, KFPBRK.first, 0), "KFPBRK 1.05 in counts of 1/32768")
        for (cell in 0 until 60) {
            if (word(before, KFURL.first, cell) == 0) continue
            val counts = word(now, KFURL.first, cell)
            assertTrue(counts in 22100..23800, "KFURL cell $cell: $counts counts, the engine has 22938")
        }
        for (column in 0 until 10) {
            val hpa = word(now, KFPRG.first, column) * 0.0390625
            assertEquals(shownKfprg[column], hpa, 0.05, "KFPRG column $column is written as shown")
            assertEquals(70.0, hpa, 15.0, "KFPRG column $column: the engine has 70 hPa")
        }
    }

    /**
     * A log with pssol_w, rlsol_w and ldtvm, the usual WOT log: the ECU asked for the load a KFURL of 0.097 gives
     * at the pressure it ran, and the engine, at 0.115, made 1.19 times that. What the write leaves in the draft
     * reproduces the measured load, and KFPBRK, which has nothing left to correct, is as it was.
     */
    @Test
    fun `with setpoints logged, the maps in the draft reproduce the measured load`() =
        car(pull(kfurl = 0.115, requestedKfurl = 0.097)) { draft, before ->
            // Whatever the page offers is written: what the draft then holds is judged, not the button.
            clickBandWrite("vemodel-write-band")
            confirm()
            waitUntil("the draft is written", timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }

            val defs = File(xdf).inputStream().use { XdfParser.parseToList(it) }.second.filter {
                it.tableName in setOf("KFURL", "KFPRG", "KFPBRK") &&
                    "1/2 value" !in it.tableDescription && "2x value" !in it.tableDescription
            }
            val written = draft.inputStream().use { BinParser.parseToList(it, defs) }.associate { it.first.tableName to it.second }
            for (row in rows(kfurl = 0.115)) {
                val kfurl = written.getValue("KFURL").lookup(row.rpm, 0.0)
                val kfprg = written.getValue("KFPRG").lookup(row.rpm, 0.0)
                val kfpbrk = written.getValue("KFPBRK").lookup(row.load, row.rpm)
                val load = (row.pressure * kfpbrk - kfprg) * kfurl * ftbr
                assertEquals(row.load, load, 0.04 * row.load, "load at ${row.rpm.toInt()} rpm, ${row.pressure.toInt()} hPa")
            }
            val changed = SweepOracles.nonChecksumChangedOffsets(before, draft.readBytes())
            assertTrue(changed.none { it in KFPBRK }, "KFPBRK was written")
        }

    /** An engine whose slope is below what the search can reach drives the KFPRG fit to the end of its range. */
    @Test
    fun `a KFPRG fit at the search limit is refused with the reason and KFPRG is left as the file has it`() =
        car(pull(kfurl = 0.030)) { draft, before ->
            click("vemodel-view-kfprg")
            waitForTag("vemodel-kfprg-refusal")
            assertTrue(LIMIT in textUnder("vemodel-kfprg-refusal"), textUnder("vemodel-kfprg-refusal"))
            assertTrue(onAllNodes(bandWriteButton("vemodel-write-band") and isEnabled()).fetchSemanticsNodes().isEmpty())

            click("vemodel-view-kfurl")
            clickBandWrite("vemodel-write-band")
            confirm()
            waitUntil("the other maps are written", timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }

            val changed = SweepOracles.nonChecksumChangedOffsets(before, draft.readBytes())
            assertTrue(changed.none { it in KFPRG }, "a refused KFPRG was written")
        }

    /** #300/#315: Signal Chain offers the maps that fit and says why KFPRG is left out, whatever view VE Model is on. */
    @Test
    fun `Signal Chain's VE row says why KFPRG is left out and writes what VE Model writes, whatever view is open`() {
        var onPage: ByteArray? = null
        car(pull(kfurl = 0.030)) { draft, before ->
            click("vemodel-view-kfurl")
            clickBandWrite("vemodel-write-band")
            confirm()
            waitUntil("VE Model writes the maps that fit", timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }
            onPage = draft.readBytes()
        }
        for (view in listOf("kfprg", "kfurl")) car(pull(kfurl = 0.030)) { draft, before ->
            click("vemodel-view-$view")
            openStep(CalibrationStepId.SIGNAL_CHAIN)
            waitUntil("Signal Chain offers VE Model's maps with the $view view left open", timeoutMillis = WAIT_MS) {
                exists("sc-maps-VE")
            }
            assertEquals("KFURL · KFPBRK", textUnder("sc-maps-VE"), "with the $view view left open")
            assertEquals(LIMIT, textUnder("sc-note-VE"), "with the $view view left open")
            for (step in listOf("TORQUE", "BOOST")) if (exists("sc-tick-$step")) click("sc-tick-$step")
            clickBandWrite("sc-write-band")
            confirm()
            waitUntil("Signal Chain writes the maps that fit", timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }

            val changed = SweepOracles.nonChecksumChangedOffsets(before, draft.readBytes())
            assertTrue(changed.all { it in KFURL || it in KFPBRK }, "more than KFURL and KFPBRK changed, with the $view view left open")
            assertContentEquals(onPage, draft.readBytes(), "Signal Chain and VE Model write the same draft")
        }
    }

    @Test
    fun `paired pressure views keep the stock KFURL available without a Setup assignment`() =
        car(pull(kfurl = 0.105), assignPressureViews = false) { draft, before ->
            waitForTag("vemodel-heatmap")
            val write = bandWriteButton("vemodel-write-band") and isEnabled()
            waitUntil("VE Model can write with the automatically selected pressure view", timeoutMillis = WAIT_MS) {
                onAllNodes(write).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(!exists("vemodel-kfurl-twice"))
            assertContentEquals(before, draft.readBytes(), "nothing is written without the tuner asking")
        }

    @Test
    fun `VE Model keeps its written state after the first write opens the new BIN`() =
        car(pull(kfurl = 0.105), openDraft = false) { draft, before ->
            clickBandWrite("vemodel-write-band")
            confirm()
            waitUntil("the new draft was written", timeoutMillis = WAIT_MS) {
                draft.isFile && !draft.readBytes().contentEquals(before)
            }
            waitForTag("draft-banner")
            waitUntil("VE Model marks these logs as written", timeoutMillis = WAIT_MS) {
                hasTextOnScreen("Written from these logs. Log the car again for a further correction")
            }
        }

    /** A car on the 551M with a draft open on VE Model and [log] picked. */
    private fun car(
        log: String,
        openDraft: Boolean = true,
        assignPressureViews: Boolean = true,
        test: SkikoComposeUiTest.(draft: File, before: ByteArray) -> Unit,
    ) {
        val folder = tempDir("mxt-ve-model")
        val bin = ReplayFixtures.file(stock).copyTo(File(folder, "car.bin"))
        ReplayFixtures.file(xdf).copyTo(File(folder, "car.xdf"))
        val csv = File(folder, "pull.csv").apply { writeText(log) }
        val before = bin.readBytes()
        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Alpha")
            val car = createCar(chooser, bin, "S4")
            openStep(CalibrationStepId.INJECTORS)
            val draft = File(File(store.carDir(car.id), "draft"), "R1.bin")
            val expectedBin = if (openDraft) {
                click("draft-create")
                waitForTag("draft-banner")
                draft
            } else {
                // New Car displays the picked file. The first write copies the matching registered Rev. 0.
                bin
            }
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.calibration.state.value.mapSource?.canonicalFile == expectedBin.canonicalFile
            }
            // Existing assignments still select their original view.
            if (assignPressureViews) for ((slot, name, other) in listOf(
                Triple(CalibrationMapSlot.KFURL, "KFURL", "2x value"), Triple(CalibrationMapSlot.KFPRG, "KFPRG", "1/2 value")
            )) {
                projectFixture!!.selectMap(
                    slot, projectFixture!!.tables.map { it.first }.single { it.tableName == name && other !in it.tableDescription }
                )
            }
            openStep(CalibrationStepId.VE_MODEL)
            importOnTool(chooser, listOf(csv))
            test(draft, before)
        }
    }

    private fun SkikoComposeUiTest.write(draft: File, before: ByteArray, button: String) {
        val node = hasText(button) and hasAnyAncestor(hasTestTag("vemodel-write-band")) and isEnabled()
        waitUntil("'$button' is offered", timeoutMillis = WAIT_MS) { onAllNodes(node).fetchSemanticsNodes().isNotEmpty() }
        onNode(node).performClick()
        confirm()
        waitUntil("the draft is written", timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }
    }

    private fun SkikoComposeUiTest.confirm() {
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
    }

    private fun word(bin: ByteArray, map: Int, cell: Int): Int =
        (bin[map + 2 * cell].toInt() and 0xff) or ((bin[map + 2 * cell + 1].toInt() and 0xff) shl 8)

    companion object {
        private val KFPBRK = 0x1BB4E until 0x1BB4E + 200
        private val KFPRG = 0x1BD2E until 0x1BD2E + 120
        private val KFURL = 0x1BDCA until 0x1BDCA + 120
        private const val LIMIT = "KFPRG fit ended at the 0–400 hPa search limit"

        private class Row(val rpm: Double, val pressure: Double, val load: Double)

        private val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334

        /** 120 full-throttle rows from 1000 to 6000 rpm and 1000 to 2000 hPa at 20 °C, of an engine with [kfurl] and 70 hPa. */
        private fun rows(kfurl: Double) = (0 until 120).map { i ->
            val pressure = 1000.0 + 1000.0 * (i * 7 % 120) / 119
            Row(1000.0 + 5000 * i / 119, pressure, (pressure * 1.016 - 70.0) * kfurl * ftbr)
        }

        /** [rows] as ME7Logger writes them; [requestedKfurl] adds the setpoints an ECU of that KFURL asks with. */
        internal fun pull(kfurl: Double, requestedKfurl: Double? = null): String = buildString {
            append("TIME,nmot,mshfm_w,msdk_w,wdkba,pvdks_w,pus_w,rl_w,tans")
            appendLine(if (requestedKfurl == null) "" else ",pssol_w,rlsol_w,ldtvm")
            rows(kfurl).forEachIndexed { i, row ->
                val mass = 60.0 + 2.0 * i
                val values = listOf(i * 0.05, row.rpm, mass, mass, 90.0, row.pressure, 1013.0, row.load, 20.0) +
                    if (requestedKfurl == null) emptyList()
                    else listOf(row.pressure, (row.pressure * 1.016 - 70.0) * requestedKfurl * ftbr, 60.0)
                appendLine(values.joinToString(",") { String.format(Locale.ROOT, "%.3f", it) })
            }
        }
    }
}
