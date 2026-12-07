package ui.screens.replay

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import domain.model.fueltrim.FuelTrimBulkApply
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import support.onAllNodesWithTagExists
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bug #15 / A2 (404E): the fuel-trim bulk apply must list EVERY failed table
 * with its reason — master truncated the list to three plus "(+N more)".
 *
 * The failures are genuine BinWriter refusals: the BIN file is truncated
 * after the logs are analyzed, so each selected rk_w write is refused with
 * "Refusing to write '<name>': region ... is outside the N-byte BIN".
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class ReplayFuelTrimBulkFailureListingTest : Med17RealWiringTestBase() {

    private val logFile: File
        get() = support.PrivateTestData.file("example/med17/logs/2024-10-25_17.50.39_log.csv")

    @Test
    fun bulkApplyListsEveryFailedTableWithItsReason() {
        val rkwTables = FuelTrimBulkApply.enumerateRkwTables(
            data.parser.bin.BinParser.mapList.value
        )
        assertTrue(rkwTables.size >= 4, "need >= 4 rk_w tables, got ${rkwTables.size}")
        val selected = rkwTables.take(4)

        replay.CarLogs.open(listOf(logFile))
        runComposeUiTest {
            setContent { ui.screens.fueltrim.FuelTrimScreen() }
            // Log parsing + diagnostics run on Dispatchers.IO; the bulk list
            // is behind the "Show (N tables)" toggle.
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithText("Show (", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Show (", substring = true)[0].performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithTagExists("fuel-trim-bulk-select-${selected[0].metadata.tableName}")
            }

            clearDefaultSelection(rkwTables.size)
            selected.forEach {
                onNodeWithTag("fuel-trim-bulk-select-${it.metadata.tableName}").performScrollTo().performClick()
            }
            waitForIdle()

            // Make every write a genuine BinWriter refusal: truncate the BIN
            // so the rk_w z regions fall outside the file.
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(4096) }

            onNodeWithText("Apply to Selected (4) to R1 draft").performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                runCatching { nodeText("fuel-trim-bulk-status").contains("failed") }.getOrDefault(false)
            }

            val status = nodeText("fuel-trim-bulk-status")
            selected.forEach { table ->
                assertTrue(
                    status.contains(table.metadata.displayLabel),
                    "bulk status must name failed table '${table.metadata.displayLabel}'; got: $status"
                )
            }
            assertTrue(
                status.contains("outside the 4096-byte BIN"),
                "bulk status must carry the writer's reason; got: $status"
            )
            assertTrue(
                !status.contains("more)"),
                "bulk status must not truncate the failure list; got: $status"
            )
        }
    }

    @Test
    fun bulkApplySuccessControlStillReportsAllSuccessAndChangesDisk() {
        val rkwTables = FuelTrimBulkApply.enumerateRkwTables(
            data.parser.bin.BinParser.mapList.value
        )
        val selected = rkwTables.take(4)
        val preHash = sha256(tempBinFile)

        replay.CarLogs.open(listOf(logFile))
        runComposeUiTest {
            setContent { ui.screens.fueltrim.FuelTrimScreen() }
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithText("Show (", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Show (", substring = true)[0].performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithTagExists("fuel-trim-bulk-select-${selected[0].metadata.tableName}")
            }
            clearDefaultSelection(rkwTables.size)
            selected.forEach {
                onNodeWithTag("fuel-trim-bulk-select-${it.metadata.tableName}").performScrollTo().performClick()
            }
            waitForIdle()
            onNodeWithText("Apply to Selected (4) to R1 draft").performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                runCatching { nodeText("fuel-trim-bulk-status").contains("Applied corrections") }
                    .getOrDefault(false)
            }
            assertTrue(nodeText("fuel-trim-bulk-status").contains("✓ Applied corrections to 4 table(s)"))
        }

        assertTrue(sha256(tempBinFile) != preHash, "successful bulk apply must change the BIN on disk")
    }

    /**
     * Bug #6 made every rk_w table the default bulk selection, so ticking the
     * four tables would deselect them. Clear the default with the "Select All"
     * chip first so exactly the four ticked tables are applied.
     */
    private fun ComposeUiTest.clearDefaultSelection(total: Int) {
        waitUntil(timeoutMillis = 45_000) {
            onAllNodesWithText("Apply to Selected ($total) to R1 draft").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Select All").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Apply to Selected (0) to R1 draft").assertExists()
    }
}
