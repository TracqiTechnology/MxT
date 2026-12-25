package ui.screens.kfmiop

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runSkikoComposeUiTest
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import data.project.CarDefinitions
import ui.screens.me7.Me7TestBase
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** The Torque Monitor tab while the file or the definition under it changes. */
@OptIn(ExperimentalTestApi::class)
class KfmiopMonitorTabTest : Me7TestBase() {

    /** KFMIOP with all torque [share] as high, as a rescale leaves it, written to the draft past the screen. */
    private fun writeKfmiop(share: Double) {
        val (definition, map) = selectedMap(CalibrationMapSlot.KFMIOP)!!
        val scaled = Map3d(map).apply { for (row in zAxis) for (c in row.indices) row[c] *= share }
        assertEquals(BinWriteOutcome.Success, fixture.koin.get<BinWriteGateway>().writeToDraft(definition, scaled))
    }

    private fun onMonitorTab(test: SkikoComposeUiTest.() -> Unit) = runSkikoComposeUiTest(size = Size(1800f, 1400f)) {
        setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.TORQUE_MONITOR) }
        waitForIdle()
        onAllNodesWithTag("torque-timing-write-band").assertCountEquals(1)
        test()
    }

    @Test
    fun `a definition without the monitor's maps takes the open tab away`() = onMonitorTab {
        val without = File.createTempFile("mxt-no-monitor", ".xdf")
        try {
            without.writeText(File(PROJECT_ROOT, STOCK_XDF_REL).readText(Charsets.ISO_8859_1)
                .replace(Regex("<title>(KFMI_UM|KFMIZUFIL|KFMIZUOF)</title>"), "<title>OTHER</title>"), Charsets.ISO_8859_1)
            val car = fixture.openCar!!
            val added = fixture.controller.addDefinition(car.id, CarDefinitions(xdf = without.absolutePath))
            fixture.controller.selectActiveDefinition(added.id)
            fixture.awaitTables { tables -> tables.isNotEmpty() && tables.none { it.first.tableName == "KFMI_UM" } }
            waitForIdle()
            onAllNodesWithText("Torque Monitor").assertCountEquals(0)
            // The torque map's view is what comes back.
            onNodeWithTag("kfmiop-target-map-pressure").assertExists()
        } finally {
            without.delete()
        }
    }

    @Test
    fun `a write the file has moved past is not done`() = onMonitorTab {
        writeKfmiop(0.8)
        waitForIdle()
        onNodeWithText("Write", substring = true).performClick()
        waitForIdle()
        onAllNodesWithTag("write-confirm-yes").assertCountEquals(1)
        writeKfmiop(0.9)
        waitForIdle()
        val before = tempBinFile.readBytes()
        onAllNodesWithTag("write-confirm-yes").assertCountEquals(0)
        assertContentEquals(before, tempBinFile.readBytes())
    }
}
