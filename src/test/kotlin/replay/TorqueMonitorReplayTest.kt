package replay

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

    @Test
    fun `a rescaled KFMIOP takes KFMI_UM along`() = onDraft({}) { draft ->
        val stock = draft.readBytes()
        assertTrue(!exists("kfmiop-monitor-warning"), "the stock file fits")
        openTab("Torque Monitor")
        for (map in listOf("KFMI_UM", "KFMIZUFIL", "KFMIZUOF")) {
            click("kfmiop-monitor-$map")
            assertEquals("$map fits.", text("kfmiop-monitor-note"))
            assertTrue(!offered(), "$map has nothing to write")
        }

        typeInto("kfmiop-target-map-pressure", "4000")
        typeInto("kfmiop-target-boost-pressure", "3800")
        click("kfmiop-write-button")
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
        waitUntil("the page warns", timeoutMillis = WAIT_MS) { exists("kfmiop-monitor-warning-text") }
        assertEquals("The torque monitor doesn't match this file: KFMI_UM.", text("kfmiop-monitor-warning-text"))
        val rescaled = draft.readBytes()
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
            openSection("Calibration")
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(projectFixture!!.openCar!!.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            openTab("KFMIOP")
            waitForTag("kfmiop-target-map-pressure")
            test(draft)
        }
    }

    private fun SkikoComposeUiTest.offered() = onAllNodes(hasTestTag("kfmiop-monitor-write") and isEnabled()).fetchSemanticsNodes().isNotEmpty()

    private fun SkikoComposeUiTest.write(map: String) {
        assertEquals("Write $map to R1", text("kfmiop-monitor-write"))
        click("kfmiop-monitor-write")
        waitForTag("write-confirm-yes")
        click("write-confirm-yes")
        waitUntil("$map is written", timeoutMillis = WAIT_MS) { exists("kfmiop-monitor-status-$map") && "$map written" in text("kfmiop-monitor-status-$map") }
    }

    private fun assertOnly(before: ByteArray, after: ByteArray, vararg maps: String) {
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> maps.none { o in table(it).z.bytes!! } }
        assertTrue(outside.isEmpty(), "bytes outside ${maps.toList()} changed, first at 0x${outside.firstOrNull()?.toString(16)}")
    }
}
