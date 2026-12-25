package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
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
        openView("Torque Monitor")
        for (map in listOf("KFMI_UM", "KFMIZUFIL", "KFMIZUOF")) {
            click("kfmiop-monitor-$map")
            assertEquals("$map fits.", text("kfmiop-monitor-note"))
            assertTrue(!offered(), "$map has nothing to write")
        }

        typeInto("kfmiop-target-map-pressure", "4000")
        typeInto("kfmiop-target-boost-pressure", "3800")
        click("kfmiop-write-button")
        waitForTag("write-confirm-yes")
        assertTrue(Regex("Written with it: KFMDS, KFMRES, KFMRESK, KFDMDARO and KFDMDADP × 0\\.\\d{3}, MDNORM 600 → \\d+ Nm\\.").containsMatchIn(screen()), screen())
        click("write-confirm-yes")
        waitUntil("the page warns", timeoutMillis = WAIT_MS) { exists("kfmiop-monitor-warning-text") }
        assertEquals("The torque monitor doesn't match this file: KFMI_UM.", text("kfmiop-monitor-warning-text"))
        val rescaled = draft.readBytes()
        assertReference(stock, rescaled)
        assertOnly(stock, rescaled, "KFMIOP", "KFMIRL", "KFZWOP", "KFZWOP2", "MDNORM", *inPercent)
        assertEquals(table("KFMI_UM").z.values(stock), table("KFMI_UM").z.values(rescaled), "writing KFMIOP leaves the monitor alone")

        click("kfmiop-monitor-show")
        write("KFMI_UM")
        val now = draft.readBytes()
        table("KFMI_UM").assertFollows(table("KFMIOP"), rescaled, now, "R1")
        // Stock reads 66 % of torque at 120 % load and 4000 rpm; a 4 bar scale has less than two thirds of that there.
        assertTrue(table("KFMI_UM").at(now, 120.0, 4000.0) < 44, "${table("KFMI_UM").at(now, 120.0, 4000.0)}")
        assertOnly(rescaled, now, "KFMI_UM")
        waitUntil("the warning is gone", timeoutMillis = WAIT_MS) { !exists("kfmiop-monitor-warning") }
    }

    @Test
    fun `MDNORM and KFMDS follow another sensor when the boost limit stays`() = onDraft({}) { draft ->
        val stock = draft.readBytes()
        typeInto("kfmiop-target-map-pressure", "3000")
        // rl(2012.2) is 191.25 %, where the stock load axis ends (2012.2 mbar is also what the page analyzes there).
        typeInto("kfmiop-target-boost-pressure", "2012.2")
        click("kfmiop-write-button")
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
        waitUntil("KFMIOP is written", timeoutMillis = WAIT_MS) { exists("kfmiop-write-status") && "ritten" in text("kfmiop-write-status") }
        val written = draft.readBytes()
        for ((was, now) in table("KFMIOP").otherAxis(stock).values(stock).flatten().zip(table("KFMIOP").otherAxis(stock).values(written).flatten())) assertEquals(was, now, 0.05, "the load axis stays")
        assertReference(stock, written)

        // The file is on the typed sensor's scale now: another write has nothing left to scale.
        click("kfmiop-write-button")
        waitForTag("write-confirm-yes")
        assertEquals("", screen())
        click("write-confirm-yes")
        waitUntil("KFMIOP is written again", timeoutMillis = WAIT_MS) { !exists("write-confirm-yes") && exists("kfmiop-write-status") && "ritten" in text("kfmiop-write-status") }
        for (map in listOf("MDNORM", *inPercent)) assertEquals(table(map).z.values(written), table(map).z.values(draft.readBytes()), map)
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
    fun `an opened request limit goes back below the monitor's`() = onDraft({ bin ->
        for (name in listOf("KFMIZUFIL", "KFMIZUOF")) for (at in table(name).z.bytes!!) bin[at] = 0xFC.toByte()
    }) { draft ->
        val opened = draft.readBytes()
        assertEquals("The torque monitor doesn't match this file: KFMIZUFIL, KFMIZUOF.", text("kfmiop-monitor-warning-text"))
        click("kfmiop-monitor-show")
        for (map in listOf("KFMIZUFIL", "KFMIZUOF")) {
            click("kfmiop-monitor-$map")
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

    private fun SkikoComposeUiTest.offered() = onAllNodes(hasTestTag("kfmiop-monitor-write") and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.write(map: String) {
        assertEquals("Write $map to Rev. 1", text("kfmiop-monitor-write"))
        click("kfmiop-monitor-write")
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
        waitUntil("$map is written", timeoutMillis = WAIT_MS) { exists("kfmiop-monitor-status-$map") && "$map written" in text("kfmiop-monitor-status-$map") }
    }

    private fun assertOnly(before: ByteArray, after: ByteArray, vararg maps: String) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> maps.none { map -> table(map).run { listOfNotNull(z.bytes, x?.bytes, y?.bytes) }.any { o in it } } }
        assertTrue(outside.isEmpty(), "bytes outside ${maps.toList()} changed, first at 0x${outside.firstOrNull()?.toString(16)}")
    }
}
