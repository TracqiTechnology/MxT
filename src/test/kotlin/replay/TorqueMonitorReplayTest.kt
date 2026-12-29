package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isEnabled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * KFMIOP's Torque Monitor tab on the public stock 551M, from the import to the bytes of the draft. KFMI_UM is compared with
 * KFMIOP by [RawXdf], which reads both from the BIN's bytes; the limits are KFMPED_UM's and KFMDZOF_UM's own bytes.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class TorqueMonitorReplayTest : ProjectReplayTest() {

    private val definition = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
    private val xdf = RawXdf(definition)
    private fun table(name: String) = xdf.tables.first { it.name == name }

    /** The maps that hold a torque in % of MDNORM. */
    private val inPercent = arrayOf("KFMDS", "KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP")

    @Test
    fun `a rescaled KFMIOP takes KFMI_UM along`() = onDraft({}) { draft ->
        val stock = draft.readBytes()
        assertTrue(!exists("kfmiop-monitor-warning"), "the stock file fits")
        openStep(CalibrationStepId.TORQUE_TIMING, "Torque Monitor")
        for (map in listOf("KFMI_UM", "KFMIZUFIL", "KFMIZUOF")) {
            click("torque-monitor-$map")
            assertEquals("$map fits.", text("torque-monitor-note"))
            assertTrue(!offered(), "$map has nothing to write")
        }

        setSensorRange("4000")
        typeInto("kfmiop-target-boost-pressure", "3800")
        onNodeWithText("Write", substring = true).performClick()
        waitForTag("write-confirm-yes")
        assertTrue(Regex("Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0\\.\\d{3}, MDNORM 600 → \\d+ Nm\\.").containsMatchIn(screen()), screen())
        click("write-confirm-yes")
        waitUntil("written", timeoutMillis = WAIT_MS) { !exists("write-confirm-yes") }
        val rescaled = draft.readBytes()
        assertReference(stock, rescaled)
        // Requirement 3: KFMI_UM (and KFZW_UM) follow automatically in the same atomic batch.
        table("KFMI_UM").assertFollows(table("KFMIOP"), stock, rescaled, "R1")
        assertOnly(stock, rescaled, "KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2", "MDNORM", "KFMI_UM", "KFZW_UM", *inPercent)
        assertTrue(!exists("kfmiop-monitor-warning"), "the monitor still fits")
        assertTrue(table("KFMI_UM").at(rescaled, 120.0, 4000.0) < 44, "${table("KFMI_UM").at(rescaled, 120.0, 4000.0)}")
    }

    @Test
    fun `MDNORM and KFMDS follow another sensor when the boost limit stays`() = onDraft({}) { draft ->
        val stock = draft.readBytes()
        setSensorRange("3000")
        val rail = hasTestTag("rail-sub-Torque & Timing")
        val ready = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready to write")
        waitUntil("Torque & Timing waits for the sensor change", timeoutMillis = WAIT_MS) {
            onAllNodes(rail and ready).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Write", substring = true).performClick()
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
        waitUntil("KFMIOP is written", timeoutMillis = WAIT_MS) { !exists("write-confirm-yes") && exists("torque-timing-write-band") }
        val written = draft.readBytes()
        for ((was, now) in table("KFMIOP").otherAxis(stock).values(stock).flatten().zip(table("KFMIOP").otherAxis(stock).values(written).flatten())) assertEquals(was, now, 0.05, "the load axis stays")
        assertReference(stock, written)

        // The file is on the typed sensor's scale now: another write has nothing left to scale.
        val done = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Written")
        waitUntil("Torque & Timing has written the new sensor scale", timeoutMillis = WAIT_MS) {
            onAllNodes(rail and done).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(!offered(), "nothing to write after the write")
        assertContentEquals(written, draft.readBytes())
    }

    /** Each cell stands for the Nm per load it stood for, and the drag torque takes as many Nm as before. */
    private fun assertReference(before: ByteArray, after: ByteArray) {
        val iop = table("KFMIOP"); val drag = table("KFMDS"); val norm = table("MDNORM").z
        val old = norm.values(before)[0][0]; val new = norm.values(after)[0][0]
        assertEquals(600.0, old)
        assertTrue(new > 700, "$new Nm")
        fun nmPerLoad(bin: ByteArray, nm: Double) = iop.z.values(bin).map { row -> row.zip(iop.otherAxis(bin).values(bin).flatten()) { t, load -> t / 100 * nm / load } }
        nmPerLoad(before, old).zip(nmPerLoad(after, new)).forEachIndexed { r, (was, now) ->
            for (c in was.indices) assertEquals(was[c], now[c], was[c] * 0.01, "KFMIOP[$r][$c] in Nm per load")
        }
        for (rpm in listOf(1500.0, 3000.0, 5000.0)) for (load in listOf(20.0, 100.0, 180.0)) {
            val lost = drag.at(before, load, rpm) / 100 * old
            assertEquals(lost, drag.at(after, load, rpm) / 100 * new, lost * 0.02, "drag torque at $load % load and $rpm rpm")
        }
        // Idle reserve and anti-jerk stand on axes of their own: each cell keeps its Nm, to half a count of 0.098 or 0.0015 % and MDNORM's 5 Nm.
        for (map in inPercent.drop(1)) table(map).z.let { z ->
            for ((was, now) in z.values(before).flatten().zip(z.values(after).flatten()))
                assertEquals(was / 100 * old, now / 100 * new, z.oneCount(before) / 200 * new + was / 100 * 5.5, "$map: $was % of $old Nm")
            assertTrue(z.values(before) != z.values(after), "$map stayed as it was")
        }
    }

    private fun SkikoComposeUiTest.screen() = onAllNodes(androidx.compose.ui.test.hasText("Written with it", substring = true)).fetchSemanticsNodes()
        .flatMap { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() } }.joinToString(" ") { it.text }

    @Test
    fun `the monitor switch adds the proposed offset to the batch and retains a typed cell`() = onDraft({ bin ->
        for (name in listOf("KFMIZUFIL", "KFMIZUOF")) for (at in table(name).z.bytes!!) bin[at] = 0xFC.toByte()
    }) { draft ->
        val before = draft.readBytes()
        val switch = "torque-monitor-include-offset"
        onNode(hasTestTag(switch) and androidx.compose.ui.test.isOff()).assertExists()
        onNodeWithTag("torque-monitor-kfmizuof-calculated-root").assertDoesNotExist()
        click(switch)
        waitForTag("torque-monitor-kfmi_um-calculated-root")
        waitForTag("torque-monitor-kfmizuof-calculated-root")
        onNodeWithTag("torque-monitor-kfmizuof-calculated-root").performScrollTo()
        onNodeWithTag("torque-monitor-kfmizuof-calculated-cell-0-1").assertIsDisplayed()
        with(ComposeInteractions) { editCell("torque-monitor-kfmizuof-calculated-cell-0-1", "10.15625") }
        assertEquals("1 by hand", text("torque-monitor-kfmizuof-by-hand"))
        writePage("Write KFMIZUOF to Rev. 1")
        val after = draft.readBytes()
        assertOnly(before, after, "KFMIZUOF")
        assertEquals(26L, table("KFMIZUOF").z.raw(after, 0, 1))
    }

    @Test
    fun `an opened request limit goes back below the monitor's`() = onDraft({ bin ->
        for (name in listOf("KFMIZUFIL", "KFMIZUOF")) for (at in table(name).z.bytes!!) bin[at] = 0xFC.toByte()
    }) { draft ->
        val opened = draft.readBytes()
        assertEquals("The torque monitor doesn't match this file: KFMIZUFIL, KFMIZUOF.", text("kfmiop-monitor-warning-text"))
        click("kfmiop-monitor-show")
        for (map in listOf("KFMIZUFIL", "KFMIZUOF")) {
            click("torque-monitor-$map")
            write(map)
        }
        val now = draft.readBytes()
        assertOnly(opened, now, "KFMIZUFIL", "KFMIZUOF")
        // The full-pedal row was at 98.4 %, below the monitor's 99.6 %, and stays. So does the 1000 rpm column: the tolerance there is 99.6 %.
        for ((map, monitor) in listOf("KFMIZUFIL" to "KFMPED_UM", "KFMIZUOF" to "KFMDZOF_UM")) {
            val limit = table(monitor).z.values(opened)
            val was = table(map).z.values(opened)
            assertEquals(limit.indices.map { r -> limit[r].indices.map { c -> if (c == 0) was[r][c] else minOf(limit[r][c], was[r][c]) } }, table(map).z.values(now), map)
        }
        waitUntil("the warning is gone", timeoutMillis = WAIT_MS) { !exists("kfmiop-monitor-warning") }
    }

    private fun SkikoComposeUiTest.setSensorRange(value: String) {
        openStep(CalibrationStepId.MAP_SENSOR)
        typeInto("map-wizard-range", value)
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
        waitForTag("kfmiop-target-map-pressure")
        assertEquals(value, text("kfmiop-target-map-pressure"))
        onNode(hasTestTag("kfmiop-target-map-pressure") and hasSetTextAction()).assertDoesNotExist()
    }

    /** Imports the stock 551M as [change] leaves it, creates the draft and opens KFMIOP. */
    private fun onDraft(change: (ByteArray) -> Unit, test: SkikoComposeUiTest.(File) -> Unit) {
        val folder = tempDir("mxt-monitor")
        val bin = File(folder, "stock.bin").apply { writeBytes(ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin").readBytes().also(change)) }
        definition.copyTo(File(folder, "2019.xdf"))
        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Monitor")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            typeInto("new-car-name", "S4")
            click("new-car-create")
            waitForTag("revisions-title")
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(projectFixture!!.openCar!!.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            waitForTag("kfmiop-target-map-pressure")
            test(draft)
        }
    }

    private fun SkikoComposeUiTest.offered() = onAllNodes(pageWriteMatcher and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.write(map: String) {
        writePage("Write $map to Rev. 1")
    }

    private fun assertOnly(before: ByteArray, after: ByteArray, vararg maps: String) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> maps.none { map -> table(map).run { listOfNotNull(z.bytes, x?.bytes, y?.bytes) }.any { o in it } } }
        assertTrue(outside.isEmpty(), "bytes outside ${maps.toList()} changed, first at 0x${outside.firstOrNull()?.toString(16)}")
    }
}
