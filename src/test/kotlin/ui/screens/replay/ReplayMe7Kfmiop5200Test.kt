package ui.screens.replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import org.junit.jupiter.api.Tag
import support.Me7RealWiringTestBase
import support.nodeText
import support.textsContaining
import support.typeKfmiopMapSensorMax
import support.typeKfmiopTargetBoost
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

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
 *
 * Bug #15 follow-up (refuse, do not clamp): torque is stored 16-bit unsigned,
 * 0.001526 * X, so at most 100.006410 %. With the MBox profile's 2550 mbar MAP
 * sensor, a 5200 mbar boost target calculates 77 cells above that (peak
 * 206.857160 %) and the screen must refuse the write. The write path needs a
 * sensor scale that reaches the boost target. Values from the offline
 * derivation src/test/resources/kfmiop/derive_kfmiop_me7_5200_refusal.py.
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
            fixture.binWriter.writeBatchToFile(tempBinFile, listOf(kfzwopDef to edited))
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
    fun me7Kfmiop5200WithProfileMapSensorRefusesAndNamesTheCells() {
        assertEquals(2550.0, fixture.settings.loadKfmiopSettings().maxMapPressure, "premise: the MBox profile's MAP sensor max")
        val preWriteHash = sha256(tempBinFile)

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithTag("kfmiop-desired-map-pressure").performTextReplacement("2550")
            onNodeWithTag("kfmiop-desired-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            val shown = textsContaining("exceeds the maximum encodable")
            assertEquals(1, shown.size, "the screen must refuse the 2550/5200 mbar KFMIOP and say why")
            val reason = shown.single()
            assertTrue("100.006 %" in reason, "reason must give the 551M maximum: $reason")
            assertTrue("77 cell(s)" in reason, reason)
            assertTrue("(440 rpm, 378.2 % load) = 107.759 %" in reason, "first cell above the maximum: $reason")
            assertTrue("(5000 rpm, 505.2 % load) = 206.857 %" in reason, "peak cell: $reason")
            assertTrue("MDNORM" in reason && "reduce the target" in reason, reason)
            onNodeWithText("Write", substring = true).assertIsNotEnabled()
        }

        assertEquals(preWriteHash, sha256(tempBinFile), "a refused write must leave the BIN byte-identical")
    }

    @Test
    fun me7Kfmiop5200PromptsWithSharersAndWrites() {
        val preWriteHash = sha256(tempBinFile)

        runReplayUiTest {
            setFixtureContent { ui.screens.torquetiming.TorqueTimingScreen(navState = null, initialPill = ui.screens.torquetiming.TorqueTimingPill.KFMIOP) }
            waitForIdle()
            onNodeWithTag("kfmiop-desired-map-pressure").performTextReplacement("5200")
            onNodeWithTag("kfmiop-desired-boost-pressure").performTextReplacement("5200")
            waitForIdle()

            onNodeWithText("Write", substring = true).performClick()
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
            onNodeWithText("Written successfully").assertExists()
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
