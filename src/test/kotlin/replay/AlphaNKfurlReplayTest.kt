package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import domain.model.optimizer.KfprgSolver
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import ui.components.MapCellRingedKey
import replay.ComposeInteractions.bandWriteButton
import replay.ComposeInteractions.editCell
import replay.ComposeInteractions.pasteBlock
import replay.RevisionLogsInteractions.importOnTool
import replay.RevisionLogsInteractions.tagExists
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.File
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The KFURL that VE Model writes, in the ECU's own counts, whichever scale the definition shows it in.
 *
 * The log is an engine with KFURL 0.105 %/hPa: rl = (pvdks * 1.016 - 70 * pus / 1013) * 0.105 * ftbr (FR l.54322) at 20 °C.
 * A count of KFURL is 0.3 / 65536 %/hPa, so a stock ECU needs 0.105 * 65536 / 0.3 = 22938 counts. With a 5120 hPa sensor
 * the ECU sees half the pressure, which is what it logs, and needs twice that, 45875. The file's KFPBRK is 1.0 to 1.0234
 * (32768 to 33536 / 32768) where the log has 1.016, so a cell may be 1.6 % off, and one step of the search is 1 % more.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class AlphaNKfurlReplayTest : ProjectReplayTest() {

    private val stock = "example/me7/bin/8D0907551M-0002.bin"
    private val sensor5120 = "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"
    private val xdf2019 = "example/me7/xdf/8D0907551M-20190711.xdf"
    private val xdf2017 = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"

    /** The 2017 XDF has KFURL for the 5120 sensor alone, at half the ECU's scale. */
    @Test
    fun `a stock file with a definition for the 5120 sensor gets the stock counts`() = writes(stock, xdf2017, 22938)

    @Test
    fun `a 5120 file with a definition for the 5120 sensor gets twice the stock counts`() = writes(sensor5120, xdf2017, 45875)

    /** The 2019 XDF has both views. VE Model uses the one that matches the BIN. */
    @Test
    fun `a stock BIN with a dual definition uses the stock view`() = writes(stock, xdf2019, 22938)

    @Test
    fun `a 5120 BIN with a dual definition uses the 5120 view`() = writes(sensor5120, xdf2019, 45875)

    @Test
    fun `typing after a VE Model write puts only KFURL back in the write band`() =
        writes(stock, xdf2019, 22938, editAfter = true)

    @Test
    fun `declines survive KFURL readback with the public ME7 logs`() {
        val folder = tempDir("mxt-ve-readback")
        val bin = ReplayFixtures.file(stock).copyTo(File(folder, "car.bin"))
        ReplayFixtures.file(xdf2019).copyTo(File(folder, "car.xdf"))
        val logs = listOf("log_typical_20200922_105012.csv", "log_typical_20180722_131032.csv", "me7logger.csv")
            .map { ReplayFixtures.file("example/me7/logs/me7/$it") }
        val store = firstStart()
        val chooser = FakeFileChooser()
        clipboard = InMemoryClipboard()
        app(chooser) {
            addCustomer("Alpha")
            val car = createCar(chooser, bin, "S4")
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            val calibration = checkNotNull(projectFixture).calibration
            waitUntil(timeoutMillis = WAIT_MS) { calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            val before = draft.readBytes()
            openStep(CalibrationStepId.VE_MODEL)
            importOnTool(chooser, logs)
            val three = hasText("Write 3 maps to Rev. 1") and hasClickAction() and isEnabled()
            waitUntil("all three maps are offered from the public logs", timeoutMillis = WAIT_MS) {
                onAllNodes(three).fetchSemanticsNodes().size == 1
            }

            keepFile("kfprg")
            keepFile("kfpbrk")
            click("vemodel-view-kfurl")
            val single = hasText("Write KFURL to Rev. 1") and hasClickAction() and isEnabled()
            val priorRead = calibration.state.value.readCommit
            onNode(single).performClick()
            waitUntil("the write question is shown", timeoutMillis = WAIT_MS) { shows("Yes") }
            onNode(hasText("Yes") and hasClickAction()).performClick()
            waitUntil("the changed KFURL is read back", timeoutMillis = WAIT_MS) {
                calibration.state.value.readCommit > priorRead && !calibration.state.value.isRereadPending
            }
            val changed = SweepOracles.nonChecksumChangedOffsets(before, draft.readBytes())
            assertTrue(changed.isNotEmpty() && changed.all { it in KFURL until KFURL + 120 })
            waitForIdle()
            onNode(bandWriteButton("vemodel-write-band")).assertDoesNotExist()
        }
    }

    private fun writes(binPath: String, xdfPath: String, expected: Int, editAfter: Boolean = false) {
        val folder = tempDir("mxt-alpha-n")
        val bin = ReplayFixtures.file(binPath).copyTo(File(folder, "car.bin"))
        ReplayFixtures.file(xdfPath).copyTo(File(folder, "car.xdf"))
        val log = File(folder, "pull.csv").apply { writeText(pull(halved = binPath == sensor5120)) }
        val before = bin.readBytes()
        val store = firstStart()
        val chooser = FakeFileChooser()
        clipboard = InMemoryClipboard()
        app(chooser) {
            addCustomer("Alpha")
            val car = createCar(chooser, bin, "S4")
            openStep(CalibrationStepId.INJECTORS)
            click("draft-create")
            waitForTag("draft-banner")
            val draft = File(store.carDir(car.id), "draft/R1.bin")
            waitUntil(timeoutMillis = WAIT_MS) { projectFixture!!.calibration.state.value.mapSource?.canonicalFile == draft.canonicalFile }
            openStep(CalibrationStepId.VE_MODEL)
            importOnTool(chooser, listOf(log))
            if (binPath == sensor5120) {
                waitUntil(timeoutMillis = WAIT_MS) {
                    onAllNodes(hasText("1 on the wrong .ecu")).fetchSemanticsNodes().isNotEmpty()
                }
                click("tool-logs-change")
                val halfPressure = "change-logs-0-stock_ecu-check"
                waitForTag(halfPressure)
                onNodeWithTag(halfPressure).assertIsOff()
                click(halfPressure)
                click("change-logs-apply")
            }
            // The same log suggests KFPRG and KFPBRK as well. Pasting the file's own table over them leaves KFURL the only
            // changed map, and the band writes changed maps only.
            click("vemodel-view-kfurl")
            waitForTag("vemodel-kfurl-calculated-cell-0-0")
            keepFile("kfprg")
            keepFile("kfpbrk")
            click("vemodel-view-kfurl")
            val button = hasText("Write KFURL to Rev. 1") and hasClickAction() and isEnabled()
            waitUntil("a KFURL is suggested", timeoutMillis = WAIT_MS) { onAllNodes(button).fetchSemanticsNodes().isNotEmpty() }
            val readBefore = projectFixture!!.calibration.state.value.readCommit
            onNode(button).performClick()
            waitUntil("the question is asked", timeoutMillis = WAIT_MS) { shows("Yes") }
            onNode(hasText("Yes") and hasClickAction()).performClick()
            waitUntil("KFURL is written", timeoutMillis = WAIT_MS) { !draft.readBytes().contentEquals(before) }

            val now = draft.readBytes()
            val cells = (0 until 60).filter { count(before, it) != 0 }
            assertEquals(30, cells.size, "premise: half of the cells of KFURL are empty")
            for (cell in cells) {
                assertTrue(count(now, cell) in (expected * 0.974).toInt()..(expected * 1.026).toInt(), "cell $cell: ${count(now, cell)} counts, not $expected")
            }
            val outside = SweepOracles.nonChecksumChangedOffsets(before, now).filter { it !in KFURL until KFURL + 120 }
            assertTrue(outside.isEmpty(), "bytes outside KFURL changed, first at 0x${outside.firstOrNull()?.toString(16)}")
            if (editAfter) {
                waitUntil("the first KFURL write is read back", timeoutMillis = WAIT_MS) {
                    projectFixture!!.calibration.state.value.readCommit != readBefore &&
                        onAllNodes(button).fetchSemanticsNodes().isEmpty()
                }
                waitForIdle()
                onNode(bandWriteButton("vemodel-write-band")).assertDoesNotExist()
                click("vemodel-view-kfurl")
                editCell("vemodel-kfurl-calculated-cell-0-0", "0.1875")
                onNodeWithTag("vemodel-kfurl-by-hand").assertTextEquals("1 by hand")
                val edited = onNodeWithTag("vemodel-kfurl-calculated-cell-0-0")
                assertEquals(true, edited.fetchSemanticsNode().config.getOrNull(MapCellRingedKey))
                waitUntil("only KFURL is offered again", timeoutMillis = WAIT_MS) {
                    onAllNodes(button).fetchSemanticsNodes().size == 1
                }
                click("vemodel-kfurl-reset")
                onNode(bandWriteButton("vemodel-write-band")).assertDoesNotExist()
                assertTrue(edited.fetchSemanticsNode().config.getOrNull(MapCellRingedKey) != true)
                editCell("vemodel-kfurl-calculated-cell-0-0", "0.1875")
                onNode(button).performClick()
                waitUntil("the second KFURL write is asked", timeoutMillis = WAIT_MS) { shows("Yes") }
                onNode(hasText("Yes") and hasClickAction()).performClick()
                // The plain 2019 KFURL table stores 0.3/65536 %/hPa per count. 0.1875 = 0xA000 at 0x1BDCA.
                waitUntil("the hand-edited KFURL is written", timeoutMillis = WAIT_MS) { count(draft.readBytes(), 0) == 0xA000 }
                assertTrue(SweepOracles.nonChecksumChangedOffsets(now, draft.readBytes()).all { it in KFURL until KFURL + 2 })
                waitUntil("the typed KFURL is read back", timeoutMillis = WAIT_MS) {
                    onAllNodes(hasTestTag("vemodel-kfurl-original-cell-0-0") and hasText("0.19")).fetchSemanticsNodes().size == 1
                }
            }
        }
    }

    /**
     * Pastes the file's table of [map] over its calculated one, where the page offers one: the fits of all three
     * maps are made together, so once KFURL shows its own, a map without one is not offered (KFPRG listed twice
     * when the active definition and BIN do not identify a matching view).
     */
    private fun SkikoComposeUiTest.keepFile(map: String) {
        click("vemodel-view-$map")
        waitForIdle()
        if (!tagExists("vemodel-$map-calculated-cell-0-0")) return
        val calibration = projectFixture!!
        val table = if (map == "kfprg") {
            KfprgSolver.selectKfprg(calibration.tables, calibration.findMap(CalibrationMapSlot.KFPRG)).table
        } else calibration.findMap(CalibrationMapSlot.KFPBRK)
        val text = table!!.second.zAxis.joinToString("\n") { row -> row.joinToString("\t") }
        pasteBlock(clipboard!!, "vemodel-$map-calculated-root", "vemodel-$map-calculated-cell-0-0", text)
    }

    private fun SkikoComposeUiTest.shows(text: String): Boolean =
        onAllNodes(hasText(text) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()

    /** The word of a KFURL cell; the map is 6 x 10 words at 0x1BDCA. */
    private fun count(bin: ByteArray, cell: Int): Int =
        (bin[KFURL + 2 * cell].toInt() and 0xff) or ((bin[KFURL + 2 * cell + 1].toInt() and 0xff) shl 8)

    /** 120 full-throttle rows from 1000 to 6000 rpm and 1000 to 2000 hPa; msdk_w reads 20 % low, so there is something to correct. */
    private fun pull(halved: Boolean): String = buildString {
        val ftbr = 273.0 / (20.0 + 76.0 * 0.02 + 273.0) * (20.0 + 673.425) / 731.334
        val sensor = if (halved) 0.5 else 1.0
        appendLine("TIME,nmot,mshfm_w,msdk_w,wdkba,pvdks_w,pus_w,rl_w,tans")
        for (i in 0 until 120) {
            val rpm = 1000 + 5000 * i / 119
            val pressure = 1000.0 + 1000.0 * (i * 7 % 120) / 119
            val load = (pressure * 1.016 - 70.0) * 0.105 * ftbr
            val mass = 60.0 + 2.0 * i
            appendLine(listOf(i * 0.05, rpm.toDouble(), mass, mass * 0.8, 90.0, pressure * sensor, 1013.0 * sensor, load, 20.0).joinToString(",") { String.format(Locale.ROOT, "%.3f", it) })
        }
    }

    private companion object {
        const val KFURL = 0x1BDCA
    }
}
