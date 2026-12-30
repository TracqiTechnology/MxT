package replay

import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import domain.port.CalibrationMapSlot
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import replay.RevisionLogsInteractions.importOnTool
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Knock on a DS1 car that ran on two map switches: the Knock pill takes it out of those switches' tables for both fuels
 * and out of nothing else. What the file should hold is worked out from the definition.
 */
@OptIn(ExperimentalTestApi::class)
@RequiresPrivateTestData
@Tag("replay")
class Ds1KnockSwitchReplayTest : ProjectReplayTest() {

    private fun name(fuel: String, switch: Int) = "Ignition GDI ex cam control/std valve lift (MAIN) $fuel $switch"

    @Test
    fun `a single-value KFMIOP changes nothing on open, knock moves no axis under it, and a new value takes the maps along`() {
        val source = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definition = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val folder = tempDir("mxt-ds1-scalar")
        val bin = source.copyTo(File(folder, source.name))
        definition.copyTo(File(folder, definition.name))
        val xdf = RawXdf(definition)
        fun table(name: String) = xdf.tables.first { it.name == name }
        val every = listOf("Gasoline", "Ethanol").flatMap { fuel -> (0..9).map { name(fuel, it) } }

        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("DS1")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            typeInto("new-car-name", "DS1 404E")
            click("new-car-profile-option-0")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            val definitions = projectFixture!!.calibration.state.value.tableDefinitions
            projectFixture!!.calibration.replaceAllKfzwSwitchMaps(every.map { map -> definitions.first { it.tableName == map } })
            // One number, past the end of the timing maps' load axis.
            projectFixture!!.calibration.selectMap(CalibrationMapSlot.KFMIOP, definitions.first { it.tableName == "Maximum engine torque" })
            val before = draft.readBytes()

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            val pills = listOf("kfmiop", "kfmirl", "kfzwop", "kfzwop2", "kfzw", "kfzw2", "knock", "torque_monitor")
            for (tag in pills.map { "torque-timing-pill-$it" }.filter { exists(it) }) {
                click(tag)
                waitForIdle()
                pageWriteButton().assertDoesNotExist()
            }
            assertContentEquals(before, draft.readBytes())

            val first = name("Gasoline", 2)
            val row = 8
            val column = 10
            val log = File(tempDir("mxt-ds1-log"), "switch2.csv")
            val rpm = table(first).speedAxis(before).values(before).flatten()[row]
            val load = table(first).otherAxis(before).values(before).flatten()[column]
            log.writeText(
                "DS1 firmware:1654-test,TESTCAR,VAG MED17_1_62,Modified,Last flash:test.bin\n" +
                    "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%)\n" +
                    (0 until 10).joinToString("") { "${it / 10.0},$rpm,$load,-3.0,2,40\n" }
            )
            openStep(CalibrationStepId.TORQUE_TIMING, "Knock")
            importOnTool(chooser, listOf(log))
            waitForTag("kfzw-knock-summary")
            writePage("Write 2 maps to Rev. 1")
            val knocked = draft.readBytes()
            val written = listOf("Gasoline", "Ethanol").map { name(it, 2) }
            // Axes and every other table are byte for byte as before.
            val outside = SweepOracles.nonChecksumChangedOffsets(before, knocked)
                .filter { offset -> written.none { offset in table(it).z.bytes!! } }
            assertTrue(outside.isEmpty(), "bytes outside $written changed, first at 0x${outside.firstOrNull()?.toString(16)}")
            for (map in written) {
                val was = table(map).z.values(before)
                val now = table(map).z.values(knocked)
                val expected = was.map { it.toMutableList() }
                expected[row][column] = was[row][column] - 3.0
                for (c in column + 1 until expected[row].size) expected[row][c] = minOf(expected[row][c], expected[row][c - 1])
                for (r in expected.indices) for (c in expected[r].indices) assertEquals(expected[r][c], now[r][c], 1e-6, "$map row $r column $c")
            }

            // The pill is named after the definition picked for it.
            click("torque-timing-pill-kfmiop")
            typeInto("med17-max-load", "300")
            // The timing maps' load axis stops short of the file's one value, so the tuner ticks it.
            onNodeWithTag("med17-ignition-axis-tick").assertIsOff()
            click("med17-ignition-axis-tick")
            onNodeWithTag("med17-ignition-axis-tick").assertIsOn()
            clickPageWrite()
            click("write-confirm-yes")
            awaitPageWritten()
            val after = draft.readBytes()
            for (map in every) assertEquals(300.0, table(map).otherAxis(after).values(after).flatten().last(), 0.5, "$map follows the new value")
        }
    }

    @Test
    fun `knock on map switches 2 and 4 is taken out of those switches' tables for both fuels and no others`() {
        val source = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val definition = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val folder = tempDir("mxt-ds1-knock")
        val bin = source.copyTo(File(folder, source.name))
        definition.copyTo(File(folder, definition.name))
        val xdf = RawXdf(definition)
        fun table(name: String) = xdf.tables.first { it.name == name }
        fun speeds(name: String, image: ByteArray) = table(name).speedAxis(image).values(image).flatten()
        fun loads(name: String, image: ByteArray) = table(name).otherAxis(image).values(image).flatten()

        val store = firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("DS1")
            click("customer-home-new-car")
            chooser.queueOpen(bin)
            click("new-car-choose-bin")
            waitForTag("new-car-detection")
            typeInto("new-car-name", "DS1 404E")
            click("new-car-profile-option-0")
            click("new-car-create")
            waitForTag("revisions-title")
            val car = projectFixture!!.openCar!!
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            val definitions = projectFixture!!.calibration.state.value.tableDefinitions
            projectFixture!!.calibration.replaceAllKfzwSwitchMaps(
                listOf("Gasoline", "Ethanol").flatMap { fuel -> (0..9).map { s -> definitions.first { it.tableName == name(fuel, s) } } }
            )
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            click("kfzw-mode-multi-switch")
            val before = draft.readBytes()

            // Switch 2 knocks by 3 degrees in one cell, switch 4 by 4.5 in another; a half blend reads both fuels.
            val first = name("Gasoline", 2)
            val pulls = mapOf(2 to Triple(8, 10, 3.0), 4 to Triple(10, 12, 4.5))
            val log = File(tempDir("mxt-ds1-log"), "switches.csv")
            log.writeText(
                "DS1 firmware:1654-test,TESTCAR,VAG MED17_1_62,Modified,Last flash:test.bin\n" +
                    "Time(s),Engine speed(nmot_w)(1/min),Load(rl_w)(%),Knock(wkrv_0)(deg),Switch(mapswitch)(-),Ethanol(ethanolpercent)(%)\n" +
                    pulls.entries.joinToString("") { (switch, pull) ->
                        val rpm = speeds(first, before)[pull.first]
                        val load = loads(first, before)[pull.second]
                        (0 until 10).joinToString("") { "${it / 10.0},$rpm,$load,${-pull.third},$switch,40\n" }
                    }
            )
            openStep(CalibrationStepId.TORQUE_TIMING, "Knock")
            // With no logs the view says what the logs line says.
            onNode(hasText(text("tool-logs-label")) and hasAnyAncestor(hasTestTag("kfzw-knock-empty")), useUnmergedTree = true).assertExists()
            importOnTool(chooser, listOf(log))
            waitForTag("kfzw-knock-summary")
            onNodeWithTag("map-switch-picker").assertTextContains("Map switches 2, 4")
            writePage("Write 4 maps to Rev. 1")
            val after = draft.readBytes()
            val written = listOf("Gasoline", "Ethanol").flatMap { fuel -> pulls.keys.map { name(fuel, it) } }
            for ((switch, pull) in pulls) for (fuel in listOf("Gasoline", "Ethanol")) {
                val map = name(fuel, switch)
                val (row, column, pulled) = pull
                val was = table(map).z.values(before)
                val now = table(map).z.values(after)
                // The logged cell gives up the knock; no cell at more load in its row is left with more advance than it.
                val expected = was.map { it.toMutableList() }
                expected[row][column] = was[row][column] - pulled
                for (c in column + 1 until expected[row].size) expected[row][c] = minOf(expected[row][c], expected[row][c - 1])
                for (r in expected.indices) for (c in expected[r].indices) {
                    assertEquals(expected[r][c], now[r][c], 1e-6, "$map row $r column $c")
                }
            }
            val outside = SweepOracles.nonChecksumChangedOffsets(before, after)
                .filter { offset -> written.none { offset in table(it).z.bytes!! } }
            assertTrue(outside.isEmpty(), "bytes outside $written changed, first at 0x${outside.firstOrNull()?.toString(16)}")
        }
    }
}
