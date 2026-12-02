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
import androidx.compose.ui.test.runComposeUiTest
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import data.parser.xdf.XdfParser
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import support.textsContaining
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
 * writes the batch with every listed map kept at its current values on the
 * new breakpoints.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwSwitchMapsPromptTest : Med17RealWiringTestBase() {

    private val switch0 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    private val switch1 = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 1"
    // A DS1 switch map that is NOT in the batch but reads the same axis.
    private val sibling = "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0"

    private fun enterDs1MultiSwitchMode() {
        val defs = XdfParser.tableDefinitions.value
        // DS1 pattern: KFMIOP is a 1x1 scalar. "Maximum engine torque" is an
        // XDFCONSTANT in 404E_normal.xdf, so it parses with no axes.
        KfmiopPreferences.setSelectedMap(defs.first { it.tableName == "Maximum engine torque" })
        KfzwSwitchMapPreferences.clear()
        KfzwSwitchMapPreferences.addMap(defs.first { it.tableName == switch0 })
        KfzwSwitchMapPreferences.addMap(defs.first { it.tableName == switch1 })
    }

    @AfterTest
    fun clearSwitchMaps() {
        KfzwSwitchMapPreferences.clear()
    }

    private fun ComposeUiTest.requestSwitchWrite(targetMaxLoad: String) {
        onNode(hasSetTextAction() and hasText("%")).performTextReplacement(targetMaxLoad)
        waitForIdle()
        onNode(hasText("Write All Switch Maps") and hasClickAction()).performClick()
        waitForIdle()
    }

    @Test
    fun switchMapBatchListsAxisSharersAndConfirmKeepsTheirValues() {
        enterDs1MultiSwitchMode()
        val kfzwDef = parsedMap(switch0)!!.first
        val (siblingDef, siblingStock) = parsedMap(sibling)!!
        val axisAddr = kfzwDef.xAxis!!.address.toLong()
        val siblingZBytes = siblingDef.zAxis.rowCount * siblingDef.zAxis.columnCount * (siblingDef.zAxis.sizeBits / 8)
        val stockSiblingZ = readBinBytes(stockBinCopy, siblingDef.zAxis.address.toLong(), siblingZBytes)
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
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
            assertEquals(64, count, "66 consumers of 0x9D98D6 minus the 2 written; prompt said: $warning")
            val listed = nodeText("shared-axis-affected-list").split("•").map { it.trim() }.filter { it.isNotEmpty() }
            assertEquals(64, listed.size, "one line per affected map; got ${listed.size}")
            assertTrue(sibling in listed, "prompt must list the Ethanol 0 switch map; got: ${listed.take(5)}")
            assertTrue(switch0 !in listed && switch1 !in listed, "maps already in the batch are not listed")

            onNodeWithText("No").performClick()
            waitForIdle()
        }
        assertEquals(preWriteHash, sha256(tempBinFile), "cancelling the shared-axis prompt must not write")

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()
            requestSwitchWrite("300")
            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            val status = nodeText("kfzw-switch-write-status")
            assertTrue(status.contains("Written successfully"), "confirmed switch-map write must succeed, got: $status")
        }

        // On disk: the shared axis' last breakpoint is the 300 % target
        // (16-bit LE, eq X*0.0234375 -> raw 300 / 0.0234375 = 12800).
        val axis = ByteBuffer.wrap(readBinBytes(tempBinFile, axisAddr, 16 * 2)).order(ByteOrder.LITTLE_ENDIAN)
        val lastRaw = (0 until 16).map { java.lang.Short.toUnsignedInt(axis.short) }.last()
        assertEquals(12800, lastRaw, "shared load axis must end at 300 %")
        // The listed sibling keeps its stored values (not resampled).
        assertContentEquals(
            stockSiblingZ.toList(),
            readBinBytes(tempBinFile, siblingDef.zAxis.address.toLong(), siblingZBytes).toList(),
            "a confirmed batch keeps every listed map's current z bytes"
        )

        // After the app's own re-parse the sibling reads the new breakpoints
        // with its unchanged values.
        val reparsed = awaitParsedMap(sibling) { it.xAxis.isNotEmpty() && kotlin.math.abs(it.xAxis.last() - 300.0) < 1e-9 }
        assertTrue(
            reparsed.zAxis.indices.all { r -> reparsed.zAxis[r].contentEquals(siblingStock.zAxis[r]) },
            "re-parsed sibling z must equal its stock values"
        )
    }
}
