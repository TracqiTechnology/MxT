package ui.screens.replay

import replay.awaitFuelTrimWrite
import replay.fuelTrimWriteButton
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.performClick
import domain.model.fueltrim.FuelTrimBulkApply
import org.junit.jupiter.api.Tag
import support.Med17RealWiringTestBase
import support.nodeText
import support.onAllNodesWithTagExists
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runReplayUiTest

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
        val rkwTables = FuelTrimBulkApply.enumerateRkwTables(fixture.tables)
        // The log ran on map switch 2: the picker opens on it, and a write covers its tables.
        val selected = rkwTables.filter { it.metadata.mapSwitchIndex == 2 }
        assertEquals(6, selected.size, "404E map switch 2 rk_w tables")

        replay.CarLogs.open(listOf(logFile), fixture = fixture)
        runReplayUiTest {
            setFixtureContent { ui.screens.fueltrim.FuelTrimScreen() }
            // Log parsing + diagnostics run on Dispatchers.IO.
            awaitFuelTrimWrite()

            // Make every write a genuine BinWriter refusal: truncate the BIN
            // so the rk_w z regions fall outside the file.
            RandomAccessFile(tempBinFile, "rw").use { it.setLength(4096) }

            onNode(fuelTrimWriteButton("Write 6 tables to Rev. 1")).performClick()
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
        val preHash = sha256(tempBinFile)

        replay.CarLogs.open(listOf(logFile), fixture = fixture)
        runReplayUiTest {
            setFixtureContent { ui.screens.fueltrim.FuelTrimScreen() }
            awaitFuelTrimWrite()
            onNode(fuelTrimWriteButton("Write 6 tables to Rev. 1")).performClick()
            waitUntil(timeoutMillis = 45_000) {
                runCatching { nodeText("fuel-trim-bulk-status").contains("Applied corrections") }
                    .getOrDefault(false)
            }
            assertTrue(nodeText("fuel-trim-bulk-status").contains("✓ Applied corrections to 6 table(s)"))
        }

        assertTrue(sha256(tempBinFile) != preHash, "successful bulk apply must change the BIN on disk")
    }
}
