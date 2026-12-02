package ui.screens.replay

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import org.junit.jupiter.api.Tag
import androidx.compose.ui.test.runComposeUiTest
import support.Med17RealWiringTestBase
import support.nodeText
import support.textsContaining
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #15 / A1 + B3(i) on the 404E KFZW screen, through the app's real wiring.
 *
 * A1: a write the writer refuses must show the writer's actual reason on
 * screen (selectable, persistent), not the bare "Write failed", and must
 * leave the BIN byte-identical.
 *
 * B3(i): a write that changes the KFZW load axis — raw storage 0x9D98D6,
 * which 68 XDF tables reference (grep mmedaddress="0x9D98D6" = 68) — must
 * first list the affected maps; Cancel leaves the BIN unchanged, Confirm
 * writes.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayKfzwWriteReasonAndPromptTest : Med17RealWiringTestBase() {

    private fun ComposeUiTest.clickWriteKfzw() {
        onNode(hasText("Write KFZW") and hasClickAction()).performClick()
        waitForIdle()
    }

    @Test
    fun writerRefusesSharedAxisChangeOutsideFullBatchListingAllSiblings() {
        // Admiral rule: BinWriter itself refuses an axis change on shared
        // storage when the batch does not include every table on that axis.
        val (kfzwDef, kfzwMap) = parsedMap(KFZW_TITLE)!!
        val edited = domain.math.map.Map3d(
            kfzwMap.xAxis.copyOf().also { it[it.lastIndex] = it.last() + 40.0 },
            kfzwMap.yAxis.copyOf(),
            kfzwMap.zAxis
        )
        val preWriteHash = sha256(tempBinFile)
        val e = kotlin.test.assertFailsWith<IllegalArgumentException> {
            data.writer.BinWriter.write(tempBinFile, kfzwDef, edited)
        }
        val message = e.message ?: ""
        assertTrue(message.contains("shared by 65 other map(s)"), "got: $message")
        assertTrue(
            message.contains("Ignition special valve lift") &&
                message.contains("Ignition closed charge flap"),
            "refusal must name the missing sibling tables; got: ${message.take(400)}"
        )
        assertEquals(preWriteHash, sha256(tempBinFile), "refused write must leave the BIN byte-identical")
    }

    @Test
    fun refusedWriteShowsRealReasonPersistsAndLeavesBinUntouched() {
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()

            // Edit one KFZW ignition cell to a value the 8-bit signed storage
            // (eq X*0.75, hand max = 127 * 0.75 = 95.25) cannot encode.
            val cell = onNodeWithTag("kfzw-input-cell-0-0")
            cell.performClick()
            waitForIdle()
            cell.performClick()
            waitForIdle()
            onNode(hasSetTextAction()).performTextReplacement("500")
            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            clickWriteKfzw()
            onNode(hasText("Yes") and hasClickAction()).performClick()
            waitForIdle()

            // The writer's real reason, not the bare legacy text. Found by
            // text first, so older code fails here and not on a newer tag.
            assertEquals(
                1, textsContaining("outside 8-bit signed range").size,
                "the screen must show the writer's refusal reason, 'outside 8-bit signed range'"
            )
            val text = nodeText("kfzw-write-status")
            assertTrue(
                text.contains("outside 8-bit signed range") && text.contains("'$KFZW_TITLE'"),
                "status must carry the writer's refusal reason naming the table, got: $text"
            )

            // Persistence: the error must survive the old 3-second auto-reset.
            mainClock.advanceTimeBy(4000)
            waitForIdle()
            assertTrue(
                nodeText("kfzw-write-status").contains("outside 8-bit signed range"),
                "error status must persist until the next write attempt"
            )
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    @Test
    fun sharedAxisEditPromptsListsSharersAndCancelLeavesBinUntouched() {
        val preWriteHash = sha256(tempBinFile)
        val kfzwDef = parsedMap(KFZW_TITLE)!!.first
        // A sibling on the same load-axis storage that is NOT being written.
        val siblingTitle = "Ignition special valve lift"
        val (siblingDef, siblingStock) = parsedMap(siblingTitle)!!
        val siblingZLen = siblingDef.zAxis.rowCount * siblingDef.zAxis.columnCount * (siblingDef.zAxis.sizeBits / 8)
        val stockSiblingZ = readBinBytes(stockBinCopy, siblingDef.zAxis.address.toLong(), siblingZLen)

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()

            // Edit the last load breakpoint (16-point axis, native 10..260)
            // to 300 — strictly increasing, so the UI accepts it.
            val cell = onNodeWithTag("kfzw-input-x_cell_0_15")
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            onNode(hasSetTextAction()).performTextReplacement("300")
            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            clickWriteKfzw()

            // The prompt lists the other sharers of the axis storage. Names
            // first, by text, so older code fails here and not on a newer tag.
            for (name in listOf("Ignition special valve lift", "Ignition closed charge flap")) {
                assertTrue(
                    textsContaining(name).isNotEmpty(),
                    "before writing, the prompt must list '$name', which reads the axis being changed"
                )
            }
            onNodeWithTag("shared-axis-warning").assertExists()
            val warning = nodeText("shared-axis-warning")
            val count = Regex("by (\\d+) other").find(warning)?.groupValues?.get(1)?.toInt() ?: 0
            // 68 XDF consumer maps link their load axis to storage 0x9D98D6
            // (the 68 "x rlzwgru_w(%)" tables are axis-definition views and
            // excluded). Two consumer titles are case-insensitive duplicates
            // the app merges away, so the parsed list holds 66 consumers:
            // KFZW itself plus 65 siblings.
            assertEquals(65, count, "expected exactly 65 affected maps, prompt said: $warning")
            val list = nodeText("shared-axis-affected-list")
            assertTrue(
                list.contains("Ignition special valve lift") &&
                    list.contains("Ignition closed charge flap"),
                "affected list must name known sharers of 0x9D98D6; got: ${list.take(300)}"
            )

            // Cancel: BIN untouched.
            onNodeWithText("No").performClick()
            waitForIdle()
        }
        assertEquals(preWriteHash, sha256(tempBinFile), "cancelling the shared-axis prompt must not write")

        runComposeUiTest {
            setContent { ui.screens.kfzw.KfzwScreen() }
            waitForIdle()
            val cell = onNodeWithTag("kfzw-input-x_cell_0_15")
            cell.performClick(); waitForIdle()
            cell.performClick(); waitForIdle()
            onNode(hasSetTextAction()).performTextReplacement("300")
            onNode(hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            mainClock.advanceTimeBy(300)
            waitForIdle()

            clickWriteKfzw()
            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            assertTrue(
                nodeText("kfzw-write-status").contains("Written successfully"),
                "confirming the prompt must write"
            )
        }
        assertTrue(sha256(tempBinFile) != preWriteHash, "confirmed write must change the BIN")

        // On disk: the shared load axis (16 x 16-bit LE, eq X*0.0234375) now
        // ends at the typed 300 % -> raw 300 / 0.0234375 = 12800.
        val axis = java.nio.ByteBuffer.wrap(readBinBytes(tempBinFile, kfzwDef.xAxis!!.address.toLong(), 16 * 2))
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(12800, (0 until 16).map { java.lang.Short.toUnsignedInt(axis.short) }.last())
        // The listed sibling keeps its stored z bytes (not resampled) ...
        assertEquals(
            stockSiblingZ.toList(),
            readBinBytes(tempBinFile, siblingDef.zAxis.address.toLong(), siblingZLen).toList(),
            "a confirmed batch keeps every listed map's current z bytes"
        )
        // ... and after the app's own re-parse reads the new breakpoints.
        val reparsed = awaitParsedMap(siblingTitle) { it.xAxis.isNotEmpty() && kotlin.math.abs(it.xAxis.last() - 300.0) < 1e-9 }
        assertTrue(
            reparsed.zAxis.indices.all { r -> reparsed.zAxis[r].contentEquals(siblingStock.zAxis[r]) },
            "re-parsed sibling z must equal its stock values"
        )
        assertEquals(300.0, awaitParsedMap(KFZW_TITLE) { it.xAxis.isNotEmpty() && it.xAxis.last() == 300.0 }.xAxis.last())
    }
}
