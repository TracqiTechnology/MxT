package ui.screens.replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import domain.port.CalibrationMapSlot
import replay.RawXdf
import replay.clickPageWrite
import replay.pageStatus
import replay.pageWriteLabel
import replay.unlistedCopies
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.PrivateTestData
import support.RealWiringTestBase
import support.nodeText
import support.textsContaining
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Bug #15 / B3 on the KFZW screen's DS1 multi-switch mode (404E), through the
 * app's real wiring.
 *
 * DS1 collapses KFMIOP to a scalar; the KFZW screen then rescales the
 * ignition switch maps (IgCtl_agGDIout_GM_0_ Gasoline/Ethanol 0-9) to a new
 * max load and writes them in one batch. Their load axis is the shared
 * storage raw 0x9D98D6, which every one of those switch maps and the other
 * native ignition maps read: the XDF links 68 consumer tables to it, two of
 * them repeat a title the app merges away, so the app holds 66 consumers
 * (hand count from 404E_normal.xdf, resolving type-3 axis links). Writing 2
 * switch maps therefore changes an axis 64 other maps read — the write must
 * list them and need confirmation; Cancel leaves the BIN untouched; Confirm
 * writes the batch with every listed map on the new breakpoints.
 *
 * Changed for #136 (ME7 KFZWOP/KFZWOP2 shared-axis fix): Confirm's
 * SharedAxisBatch.build resamples every listed map onto the new breakpoints
 * instead of keeping its current values, so the listed sibling's re-parsed z
 * must equal the independent oracle's resample of its stock values.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwSwitchMapsPromptTest : Med17RealWiringTestBase() {

    private val switch0 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    private val switch1 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"
    // A DS1 switch map that is NOT in the batch but reads the same axis.
    private val sibling = "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0"

    private fun enterDs1MultiSwitchMode() {
        val defs = fixture.defs
        // DS1 pattern: KFMIOP is a 1x1 scalar. "Maximum engine torque" is an
        // XDFCONSTANT in 404E_normal.xdf, so it parses with no axes.
        selectMap(CalibrationMapSlot.KFMIOP, defs.first { it.tableName == "Maximum engine torque" })
        fixture.calibration.replaceAllKfzwSwitchMaps(
            listOf(
                defs.first { it.tableName == switch0 },
                defs.first { it.tableName == switch1 },
            )
        )
    }

    private fun ComposeUiTest.requestSwitchWrite(targetMaxLoad: String) {
        replay.ComposeInteractions.run { editCell("kfzw-switch-x_cell_0_15", targetMaxLoad) }
        assertEquals("Write 88 maps to Rev. 1", pageWriteLabel(), "the typed load row takes every map on the axis along")
        clickPageWrite()
        waitForIdle()
    }

    @Test
    fun switchMapBatchListsAxisSharersAndConfirmResamplesThem() {
        enterDs1MultiSwitchMode()
        val kfzwDef = parsedMap(switch0)!!.first
        val (siblingDef, siblingStock) = parsedMap(sibling)!!
        val axisAddr = kfzwDef.xAxis!!.address.toLong()
        val siblingZBytes = siblingDef.zAxis.rowCount * siblingDef.zAxis.columnCount * (siblingDef.zAxis.sizeBits / 8)
        val stockSiblingZ = readBinBytes(stockBinCopy, siblingDef.zAxis.address.toLong(), siblingZBytes)
        val preWriteHash = sha256(tempBinFile)
        val definition = RawXdf(PrivateTestData.file(RealWiringTestBase.MED17_XDF))
        val consumers = definition.tables.filter { it.x?.address?.toLong() == axisAddr }.distinctBy { it.z.address }
        val otherMaps = (consumers + unlistedCopies(definition, consumers.filter { it.isIgnitionAngle }, stockBinCopy.readBytes()))
            .filterNot { it.name == switch0 }
        val expectedList = otherMaps.groupBy { it.name }.flatMap { (name, maps) ->
            if (maps.size == 1) listOf(name) else maps.map { "$name (z 0x${it.z.address!!.toString(16)})" }
        }

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
            waitForIdle()
            requestSwitchWrite("300")

            // First by text, with selectors older screens had too: before
            // anything is written the user must be shown who else reads the axis.
            assertTrue(
                textsContaining(sibling).isNotEmpty(),
                "before writing, the prompt must list '$sibling', which reads the axis being changed"
            )
            onNodeWithTag("shared-axis-warning").assertExists()
            val warning = nodeText("shared-axis-warning")
            val count = Regex("by (\\d+) other").find(warning)?.groupValues?.get(1)?.toInt() ?: 0
            assertEquals(65, count, "66 consumers of 0x9D98D6 minus the map on screen; prompt said: $warning")
            val listed = nodeText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }
            assertEquals(expectedList.sorted(), listed.sorted(), "one line per physical map, including the unlisted copies")
            assertTrue(listed.any { it.substringBefore(" (z 0x") == sibling }, "prompt must list the Ethanol 0 switch map")
            assertTrue(switch0 !in listed, "the map on screen is not listed")
            assertTrue(switch1 in listed, "the other switch map follows the typed row and is listed with the sharers")

            onNodeWithText("No").performClick()
            waitForIdle()
        }
        assertEquals(preWriteHash, sha256(tempBinFile), "cancelling the shared-axis prompt must not write")

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFZW) }
            waitForIdle()
            requestSwitchWrite("300")
            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            val status = pageStatus()
            assertTrue(status.contains("Written successfully"), "confirmed switch-map write must succeed, got: $status")
        }

        // On disk: the shared axis' last breakpoint is the 300 % target
        // (16-bit LE, eq X*0.0234375 -> raw 300 / 0.0234375 = 12800).
        val axis = ByteBuffer.wrap(readBinBytes(tempBinFile, axisAddr, 16 * 2)).order(ByteOrder.LITTLE_ENDIAN)
        val lastRaw = (0 until 16).map { java.lang.Short.toUnsignedInt(axis.short) }.last()
        assertEquals(12800, lastRaw, "shared load axis must end at 300 %")
        // The listed sibling's z bytes are rewritten (resampled; #136).
        assertTrue(
            !stockSiblingZ.contentEquals(readBinBytes(tempBinFile, siblingDef.zAxis.address.toLong(), siblingZBytes)),
            "a confirmed batch resamples every listed map's z"
        )

        // After the app's own re-parse the sibling reads the new breakpoints with
        // the oracle's resample of its stock values (within one raw step).
        val reparsed = awaitParsedMap(sibling) { it.xAxis.isNotEmpty() && kotlin.math.abs(it.xAxis.last() - 300.0) < 1e-9 }
        val stockAxis = siblingStock.xAxis.toDoubleArray()
        val expected = siblingStock.zAxis.map { row ->
            reparsed.xAxis.map { x ->
                val extends = x > stockAxis.last()
                support.SharedAxisResampleOracle.interpolateRow(
                    stockAxis, row.toDoubleArray(), x,
                    floor = if (extends) minOf(-13.5, row.min()) else Double.NEGATIVE_INFINITY,
                    holdEdges = !extends,
                )
            }
        }
        fun rawStep(axis: data.parser.xdf.AxisDefinition): Double {
            val range = data.writer.BinWriter.encodableRange(axis)!!
            return (range.endInclusive - range.start) / ((1L shl axis.sizeBits) - 1)
        }
        val zStep = rawStep(siblingDef.zAxis)
        val axisStep = rawStep(siblingDef.xAxis!!)
        for (r in expected.indices) for (c in expected[r].indices) {
            val tol = support.SharedAxisResampleOracle.rowTolerance(
                siblingStock.xAxis.toDoubleArray(), siblingStock.zAxis[r].toDoubleArray(), zStep, axisStep
            )
            assertTrue(
                kotlin.math.abs(expected[r][c] - reparsed.zAxis[r][c]) <= tol,
                "sibling z[$r][$c]: oracle ${expected[r][c]}, re-parsed ${reparsed.zAxis[r][c]}"
            )
        }
    }
}
