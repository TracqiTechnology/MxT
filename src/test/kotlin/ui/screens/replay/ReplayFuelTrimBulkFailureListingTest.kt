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
import domain.model.fueltrim.RkwTableWithData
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

    /**
     * Master's bug #6 makes "every rk_w table" the default bulk selection; clear it with
     * the "Select All" quick-select toggle so exactly the four tables the test ticks are
     * applied ("Apply to Selected (4)").
     */
    private fun ComposeUiTest.clearDefaultSelection(rkwTables: List<RkwTableWithData>) {
        val all = FuelTrimBulkApply.selectAll(rkwTables).size
        waitUntil(timeoutMillis = 45_000) {
            onAllNodesWithText("Apply to Selected ($all)").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Select All").performScrollTo().performClick()
        waitUntil(timeoutMillis = 45_000) {
            onAllNodesWithText("Apply to Selected (0)").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun bulkApplyListsEveryFailedTableWithItsReason() {
        val rkwTables = FuelTrimBulkApply.enumerateRkwTables(
            data.parser.bin.BinParser.mapList.value
        )
        assertTrue(rkwTables.size >= 4, "need >= 4 rk_w tables, got ${rkwTables.size}")
        val selected = rkwTables.take(4)

        runComposeUiTest {
            setContent { ui.screens.fueltrim.FuelTrimScreen(preloadedLogFiles = listOf(logFile)) }
            // Log parsing + diagnostics run on Dispatchers.IO; the bulk list
            // is behind the "Show (N tables)" toggle.
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithText("Show (", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Show (", substring = true)[0].performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithTagExists("fuel-trim-bulk-select-${selected[0].metadata.tableName}")
            }
            clearDefaultSelection(rkwTables)

            selected.forEach {
                onNodeWithTag("fuel-trim-bulk-select-${it.metadata.tableName}").performScrollTo().performClick()
            }
            waitForIdle()

            // Make every write a genuine BinWriter refusal: truncate the BIN
            // so the rk_w z regions fall outside the file.
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(4096) }

            onNodeWithText("Apply to Selected (4)").performScrollTo().performClick()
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

        runComposeUiTest {
            setContent { ui.screens.fueltrim.FuelTrimScreen(preloadedLogFiles = listOf(logFile)) }
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithText("Show (", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Show (", substring = true)[0].performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                onAllNodesWithTagExists("fuel-trim-bulk-select-${selected[0].metadata.tableName}")
            }
            clearDefaultSelection(rkwTables)
            selected.forEach {
                onNodeWithTag("fuel-trim-bulk-select-${it.metadata.tableName}").performScrollTo().performClick()
            }
            waitForIdle()
            onNodeWithText("Apply to Selected (4)").performScrollTo().performClick()
            waitUntil(timeoutMillis = 45_000) {
                runCatching { nodeText("fuel-trim-bulk-status").contains("Applied corrections") }
                    .getOrDefault(false)
            }
            assertTrue(nodeText("fuel-trim-bulk-status").contains("✓ Applied corrections to 4 table(s)"))
        }

        assertTrue(sha256(tempBinFile) != preHash, "successful bulk apply must change the BIN on disk")
    }
}
