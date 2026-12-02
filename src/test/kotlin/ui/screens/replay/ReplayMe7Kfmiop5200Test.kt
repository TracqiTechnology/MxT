package ui.screens.replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import support.nodeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * Bug #15 / B1 (ME7 551M) + B3(ii): the KFMIOP 5200 mbar workflow on ME7.
 *
 * On the 551M, KFMIOP, KFZWOP and KFZWOP2 share one axis pair (load raw
 * 0x162E8, rpm raw 0x12B04 — each appears 4x in the XDF, the 4th being the
 * axis-definition table). A KFMIOP boost write therefore changes the load
 * axis those maps read: the new shared-axis prompt must list KFZWOP and
 * KFZWOP2, and confirming must write (ME7 shared-storage behavior itself is
 * unchanged) — after the app's own re-parse KFZWOP's load axis equals
 * KFMIOP's.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayMe7Kfmiop5200Test : Me7RealWiringTestBase() {

    @Test
    fun writerRefusesKfzwopAxisEditWithoutKfmiopAndKfzwop2InBatch() {
        // Admiral rule: a 551M KFZWOP load-axis edit alone must be refused,
        // naming KFMIOP and KFZWOP2 (the other tables on 0x162E8/0x12B04).
        val (kfzwopDef, kfzwopMap) = parsedMap("KFZWOP") ?: error("KFZWOP not parsed")
        val edited = domain.math.map.Map3d(
            kfzwopMap.xAxis.copyOf().also { it[it.lastIndex] = it.last() + 15.0 },
            kfzwopMap.yAxis.copyOf(),
            kfzwopMap.zAxis
        )
        val e = kotlin.test.assertFailsWith<data.writer.SharedAxisWriteRefusedException> {
            data.writer.BinWriter.write(tempBinFile, kfzwopDef, edited)
        }
        val message = e.message ?: ""
        assertTrue(
            message.contains("'KFMIOP'") && message.contains("'KFZWOP2'"),
            "refusal must name KFMIOP and KFZWOP2; got: $message"
        )
        val missingNames = e.missing.map { it.tableName }
        assertTrue(
            missingNames.containsAll(listOf("KFMIOP", "KFZWOP2")),
            "SharedAxisWriteRefusedException.missing must list the absent tables; got: $missingNames"
        )
    }

    @Test
    fun me7Kfmiop5200PromptsWithSharersAndWrites() {
        val preWriteHash = sha256(tempBinFile)

        runComposeUiTest {
            setContent { ui.screens.kfmiop.KfmiopScreen() }
            waitForIdle()
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            onNodeWithTag("kfmiop-write-button").performClick()
            waitForIdle()

            // The shared-axis prompt lists the other maps on 0x162E8/0x12B04.
            onNodeWithTag("shared-axis-warning").assertExists()
            val list = nodeText("shared-axis-affected-list")
            assertTrue(
                list.contains("KFZWOP") && list.contains("KFZWOP2"),
                "ME7 KFMIOP write must list KFZWOP and KFZWOP2, got: $list"
            )

            onNodeWithText("Write anyway").performClick()
            waitForIdle()
            assertTrue(
                nodeText("kfmiop-write-status").contains("Written successfully"),
                "ME7 KFMIOP 5200 write must succeed, got: ${nodeText("kfmiop-write-status")}"
            )
        }

        assertTrue(sha256(tempBinFile) != preWriteHash, "write must change the BIN")

        // Shared storage: after the app's own re-parse KFZWOP reads the axis
        // KFMIOP just wrote.
        val kfmiopX = awaitParsedMap("KFMIOP") { it.xAxis.isNotEmpty() && it.xAxis.last() > 400.0 }.xAxis
        val kfzwopX = awaitParsedMap("KFZWOP") { it.xAxis.isNotEmpty() && it.xAxis.last() > 400.0 }.xAxis
        assertContentEquals(
            kfmiopX.toList(), kfzwopX.toList(),
            "KFZWOP must read the same shared load axis KFMIOP wrote"
        )
    }
}
