package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import ui.components.ChartSeriesKey
import ui.components.MapCellTypedKey
import replay.ComposeInteractions.editCell
import replay.RevisionLogsInteractions.importOnTool
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Intake Temp tab on the public stock 551M and a log of 5 to 14 °C pulls, from the import to the simulator.
 *
 * Expected KFTARX values, worked out from the BIN's bytes with BGSRM's formula (IntakeTempCalibratorTest has the numbers):
 * at 5000 rpm the 1570.3 hPa that LDRXN's 135.00 % need at 20.25 °C fill 145.25 % at -20.25 °C, a factor of 1.0759. The
 * log has 18 full-pedal rows within 400 rpm of 6000 below 15.25 °C, 8 of them with 3° or more of knock retard, so there
 * nothing is added; no other engine speed has any.
 *
 * The tables are written together, so one button takes KFTARX, its companion KFTARXZK and LDIATA.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class IntakeTempReplayTest : ProjectReplayTest() {

    private val xdf = RawXdf(ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf"))
    private val kftarx = xdf.tables.first { it.name == "KFTARX" }
    private val ldiata = xdf.tables.first { it.name == "LDIATA" }
    private val companion = xdf.tables.first { it.name == "KFTARXZK" }

    /** Row and column of an engine speed and a temperature in KFTARX. */
    private val rows = listOf(1000, 1500, 2000, 2500, 3000, 4000, 5000, 6000)
    private fun factor(bin: ByteArray, rpm: Int, column: Int) = kftarx.z.values(bin)[rows.indexOf(rpm)][column]

    @Test
    fun `cold air gets the boost of mild air up to the car's limits, in the file and in the simulator`() {
        val stock = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        val bytes = stock.readBytes()
        assertEquals(rows.map { it.toDouble() }, kftarx.y!!.values(bytes).flatten(), "the rows this test names")
        val folder = tempDir("mxt-cold")
        val bin = stock.copyTo(File(folder, "stock.bin"))
        val definition = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(folder, "2019.xdf"))
        val log = ReplayFixtures.file("example/me7/logs/me7/me7logger.csv").copyTo(File(folder, "cold.csv"))
        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Cold")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            typeInto("new-car-name", "S4")
            assertTrue(definition.name in text("new-car-detection"), "New car picks the definition beside the BIN up: ${text("new-car-detection")}")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            openStep(CalibrationStepId.INTAKE_TEMP)
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }

            waitForTag("iat-KFTARX-cell-0-0")
            assertTrue("No logs" in text("iat-note"), text("iat-note"))
            assertTrue(exists("iat-knock-chart-empty"), "nothing is logged yet, and the page says so")
            importOnTool(chooser, listOf(log))
            waitUntil("the log is read", timeoutMillis = WAIT_MS) { "full-pedal samples" in text("iat-note") && !exists("iat-progress") }
            assertTrue(exists("iat-knock-chart"), "the logged knock is drawn")

            assertEquals(1.0759, shown("iat-KFTARX", 6, 0), 5e-4)
            assertEquals(1.0, shown("iat-KFTARX", 7, 0), 1e-9)

            // Typed: over the limit is warned about, Reset takes it back, and cold cells follow a mild one.
            type(5000, 2, "0.8889")
            waitUntil("cold cells follow the mild cell", timeoutMillis = WAIT_MS) {
                abs(shown("iat-KFTARX", 6, 0) * 135.003 - 129.3) < 0.1 && exists("iat-KFTARX-by-hand")
            }
            assertEquals("1 by hand", text("iat-KFTARX-by-hand"))
            assertEquals(true, onNodeWithTag("iat-KFTARX-cell-6-2").fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
            assertNull(onNodeWithTag("iat-KFTARX-cell-6-0").fetchSemanticsNode().config.getOrNull(MapCellTypedKey))
            click("iat-KFTARX-reset")
            waitUntil("Reset clears it", timeoutMillis = WAIT_MS) {
                !exists("iat-KFTARX-by-hand") && abs(shown("iat-KFTARX", 6, 0) - 1.0759) < 5e-4
            }
            type(5000, 0, "1.1111")
            waitUntil("150 % is over the limit", timeoutMillis = WAIT_MS) { exists("iat-over-limit") }
            assertEquals("5000 rpm, -20 °C (-4 °F): 150.0 % is over its limit of 145.2 % (same boost).", text("iat-over-limit"))
            click("iat-KFTARX-reset")
            waitUntil("the proposal is back", timeoutMillis = WAIT_MS) { !exists("iat-over-limit") && !exists("iat-KFTARX-reset") && offered() }

            // For a gearbox good for 137 %: LDRXN asks 135.003 % at 5000 rpm and 139.011 % at 3000.
            click("iat-options-toggle")
            typeInto("iat-peak", "137")
            waitUntil("the peak holds 5000 rpm", timeoutMillis = WAIT_MS) { !exists("iat-progress") && abs(shown("iat-KFTARX", 6, 0) * 135.003 - 137) < 0.1 }
            write(draft)
            var now = draft.readBytes()
            assertEquals(137.0 / 135.003, factor(now, 5000, 0), 6e-5)
            assertEquals(137.0 / 139.011, factor(now, 3000, 0), 6e-5)
            assertEquals(1.0, factor(now, 6000, 0), 1e-9)
            assertOnly(bytes, now, kftarx, companion, ldiata)

            // Back to the tune's own peak, 145.808 %: the next write starts from the one before.
            typeInto("iat-peak", "")
            waitUntil("the tune's own peak is back", timeoutMillis = WAIT_MS) { !exists("iat-progress") && abs(shown("iat-KFTARX", 6, 0) - 1.0759) < 5e-4 }
            write(draft)
            now = draft.readBytes()
            assertEquals(1.0759, factor(now, 5000, 0), 5e-4)
            assertEquals(1.0353, factor(now, 5000, 1), 5e-4)
            assertEquals(145.808 / 143.511, factor(now, 2000, 0), 5e-4)
            assertEquals(1.0164, factor(now, 3000, 0), 5e-4)
            assertEquals(1.0, factor(now, 6000, 0), 1e-9)
            for (rpm in rows) for (c in 2..7) assertEquals(factor(bytes, rpm, c), factor(now, rpm, c), 0.0, "$rpm rpm, warm column $c")
            for (c in 0..7) for (rpm in listOf(1000, 1500)) assertEquals(factor(bytes, rpm, c), factor(now, rpm, c), 0.0, "$rpm rpm, column $c")
            val trim = ldiata.z.values(now).flatten()
            // -5.48 and -2.93 % in steps of 0.64, rounded to the nearest count (-8.56 -> -9, -4.58 -> -5; #452).
            assertEquals(-9 * 0.64, trim[0], 1e-9)
            assertEquals(-5 * 0.64, trim[1], 1e-9)
            assertEquals(ldiata.z.values(bytes).flatten().drop(2), trim.drop(2))
            assertOnly(bytes, now, kftarx, companion, ldiata)

            // Simulate a pull at 20.25 °C and one at -20 °C, the coldest the simulator takes: the ECU asks for the loads the page showed.
            openSection("Simulate")
            waitUntil("the simulator is done", timeoutMillis = 120_000) { exists("sim-kpi-load") || exists("sim-error") }
            assertTrue(!exists("sim-error"), "the simulator failed")
            typeInto("sim-iat-input", "20.25")
            waitUntil("mild air asks for LDRXN's 135.0 %", timeoutMillis = 120_000) { abs(requestedLoad(5000.0) - 135.0) < 0.3 }
            typeInto("sim-iat-input", "-20")
            waitUntil("cold air asks for 145.2 %", timeoutMillis = 120_000) { abs(requestedLoad(5000.0) - 145.2) < 0.3 }
            for (map in listOf("KFTARX", "KFTARXZK", "LDIATA")) assertTrue(map in text("sim-changed-maps"), text("sim-changed-maps"))
        }
    }

    /** The load the draft asks for at [rpm], from the curve the simulator draws. */
    private fun SkikoComposeUiTest.requestedLoad(rpm: Double): Double {
        fun find(n: SemanticsNode): List<Pair<Double, Double>>? =
            n.config.getOrNull(ChartSeriesKey)?.firstOrNull { it.name == "Candidate rlsol" }?.points ?: n.children.firstNotNullOfOrNull { find(it) }
        val curve = onAllNodes(hasTestTag("sim-chart-load"), useUnmergedTree = true).fetchSemanticsNodes().firstNotNullOfOrNull { find(it) }
        return curve?.minByOrNull { abs(it.first - rpm) }?.second ?: Double.NaN
    }

    private fun SkikoComposeUiTest.type(rpm: Int, column: Int, factor: String) {
        onNodeWithTag("iat-KFTARX-y-${rows.indexOf(rpm)}").performScrollTo()
        onNodeWithTag("iat-KFTARX-x-$column").performScrollTo()
        editCell("iat-KFTARX-cell-${rows.indexOf(rpm)}-$column", factor)
    }

    private fun SkikoComposeUiTest.offered(): Boolean =
        onAllNodes(
            androidx.compose.ui.test.hasText("Write ", substring = true) and androidx.compose.ui.test.hasClickAction() and isEnabled()
        ).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.write(draft: File) {
        waitUntil("the tables can be written", timeoutMillis = WAIT_MS) { offered() }
        val before = draft.readBytes()
        onNode(androidx.compose.ui.test.hasText("Write ", substring = true) and androidx.compose.ui.test.hasClickAction())
            .performClick()
        waitUntil("they are written and read again", timeoutMillis = WAIT_MS) {
            !draft.readBytes().contentEquals(before) && !offered() && !exists("iat-progress")
        }
    }

    private fun assertOnly(before: ByteArray, after: ByteArray, vararg tables: RawXdf.Table) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> tables.none { o in it.z.bytes!! } }
        assertTrue(outside.isEmpty(), "bytes outside ${tables.map { it.name }} changed, first at 0x${outside.firstOrNull()?.toString(16)}")
    }

    private fun SkikoComposeUiTest.shown(prefix: String, r: Int, c: Int): Double = cell("$prefix-cell-$r-$c").replace(",", "").toDouble()

    /** What a cell says, wherever it is in the scrolled tables. */
    private fun SkikoComposeUiTest.cell(tag: String): String {
        fun all(n: SemanticsNode): String = n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty() +
            n.config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty() + n.children.joinToString("") { all(it) }
        fun find(n: SemanticsNode): SemanticsNode? =
            if (n.config.getOrNull(SemanticsProperties.TestTag) == tag) n else n.children.firstNotNullOfOrNull { find(it) }
        return onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().firstNotNullOfOrNull { find(it) }?.let { all(it) }.orEmpty()
    }
}
