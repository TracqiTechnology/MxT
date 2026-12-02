package ui.screens.fueltrim

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import domain.model.fueltrim.RkwTableWithData
import org.junit.jupiter.api.Tag
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Bug #6 real-wiring end-to-end tests for the Fuel Trim screen on the 404E
 * stock BIN (wiring, oracle and the core apply-to-all flow: see
 * [FuelTrimRealWiringE2EBase]).
 *
 * Containment: the replay tag runs these in #125's `replayTest` JVM, never in
 * `./gradlew test`. The tuned-BIN run of the same flow (E2E-4) needs the
 * private corpus root, which only `internalFixtureTest` forwards, so it lives in
 * [FuelTrimTunedBinE2ETest] under the internal-fixture tag.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@RequiresPrivateTestData
class FuelTrimScreenReplayE2ETest : FuelTrimRealWiringE2EBase() {

    private companion object {
        // Oracle v2 corrections (%) for 2023-05-19_21.31.12 on the rk_w axes
        // (the oracle also detects activeMapSwitch = 1 for this log).
        val CORR_2023_2131: Map<Pair<Int, Int>, Double> = mapOf(
            (4 to 7) to -3.134219, (5 to 7) to -3.558451, (5 to 8) to -6.418767,
            (5 to 9) to -4.74937, (6 to 7) to -3.27375, (6 to 8) to -3.425805,
            (7 to 11) to -3.157852, (13 to 15) to -4.377591, (14 to 15) to -6.74008,
            (15 to 15) to -8.394939
        )

        // Oracle v2 corrections (%) for 2026-03-22_18.13.11 on the rk_w axes.
        val CORR_2026: Map<Pair<Int, Int>, Double> = mapOf(
            (3 to 0) to -7.952419, (4 to 0) to -7.952419, (4 to 11) to -8.273778,
            (5 to 11) to -3.567947, (7 to 12) to -4.175585,
            (12 to 1) to -7.952419, (12 to 2) to -7.952419,
            (13 to 1) to -7.947981, (13 to 2) to -7.818413,
            (14 to 1) to -7.882839, (14 to 2) to -7.226248
        )

        // rk_w z conversion in 404E_normal.xdf: value = raw × 0.000030517578125 (2^-15).
        const val RKW_LSB = 0.000030517578125
    }

    // ── E2E-1: product + filters + outliers, apply to all (red on master) ──

    @Test
    fun `E2E-1 2023 log - filters reported, outlier-kept idle cells corrected, apply to all rkw tables`() {
        wireApp(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"))
        runCoreApplyToAllFlow()
    }

    // ── E2E-2: active map switch only ────────────────────────────────

    @Test
    fun `E2E-2 2024 log - active map switch only writes exactly that switch's tables`() {
        wireApp(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"))

        runComposeUiTest {
            setContent { FuelTrimScreen(preloadedLogFiles = listOf(logFile("2024-10-25_17.50.39_log.csv"))) }
            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-status").fetchSemanticsNodes().isNotEmpty()
            }

            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            onNodeWithTag("fuel-trim-select-mode-active-switch").performScrollTo().performClick()
            // The log's mapswitch channel reads 2 — the UI names the source.
            onNodeWithTag("fuel-trim-active-switch-source").performScrollTo()
                .assertTextEquals("Active map switch: switch 2 (from log)")

            val switch2 = rkwTables.filter { it.metadata.mapSwitchIndex == 2 }
            val others = rkwTables.filter { it.metadata.mapSwitchIndex != 2 }
            assertTrue(switch2.isNotEmpty(), "404E must have switch-2 rk_w tables")
            assertTrue(others.isNotEmpty())

            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                .assertTextEquals("Apply to Selected (${switch2.size})")
            onNodeWithTag("fuel-trim-bulk-apply").performClick()
            waitUntil(timeoutMillis = 300_000) {
                onAllNodesWithTag("fuel-trim-bulk-status").fetchSemanticsNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)
                        ?.any { it.text.startsWith("✓ Applied corrections to") } == true
                }
            }
            onNodeWithTag("fuel-trim-bulk-status")
                .assertTextEquals("✓ Applied corrections to ${switch2.size} table(s)")
        }

        // On disk: exactly the mapSwitchIndex == 2 tables changed; every other
        // rk_w table byte-identical (delta 0.0 on re-decoded values).
        val after = decodeRkwTablesFromDisk()
        var changedSwitch2 = 0
        for (table in rkwTables) {
            val readBack = after.getValue(table.metadata.tableName)
            var changed = false
            for (r in table.map.zAxis.indices) for (c in table.map.zAxis[r].indices) {
                if (abs(table.map.zAxis[r][c] - readBack.zAxis[r][c]) > 1e-12) changed = true
            }
            if (table.metadata.mapSwitchIndex == 2) {
                if (changed) changedSwitch2++
            } else {
                assertTrue(!changed, "${table.metadata.tableName} (switch ${table.metadata.mapSwitchIndex}) must be untouched")
            }
        }
        assertTrue(changedSwitch2 > 0, "switch-2 tables must actually change")
    }

    // ── E2E-3: longft1_w fallback (no rka, no double count) ──────────

    @Test
    fun `E2E-3 2026 longft1-only log - frm times longft1 corrections, missing channels listed`() {
        wireApp(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"))
        val rkw = rkwTables.first {
            it.metadata.tableName == "Rel fuel mass fac inj type corr HO1 Gasoline 0"
        }
        val input = rkw.map
        // Stock raw words (input data from the BIN; the XDF conversion is
        // value = raw × 2^-15, 16-bit unsigned, little-endian).
        assertEquals(31857, rawWord(tempBin.readBytes(), rkw.tableDefinition, 7, 12), "stock raw (7,12)")
        assertEquals(31154, rawWord(tempBin.readBytes(), rkw.tableDefinition, 14, 2), "stock raw (14,2)")
        assertEquals(31857 * RKW_LSB, input.zAxis[7][12], 0.0, "decoded stock (7,12)")
        assertEquals(31154 * RKW_LSB, input.zAxis[14][2], 0.0, "decoded stock (14,2)")

        runComposeUiTest {
            setContent { FuelTrimScreen(preloadedLogFiles = listOf(logFile("2026-03-22_18.13.11_log.csv"))) }
            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-status").fetchSemanticsNodes().isNotEmpty()
            }

            // Corrections = frm·longft1 − 1 from the oracle; no rka applied.
            // On this log no shown cell tells the product from master's sum at
            // "#.##" (largest gap: (5,11) 0.9798 vs 0.9826, both "0.98"), so the
            // written bytes below carry the bug (review ruling R3 (ii)).
            onNodeWithText("Output: Corrected rk_w").performScrollTo()
            for ((cell, corr) in listOf(
                (3 to 0) to CORR_2026.getValue(3 to 0),
                (12 to 1) to CORR_2026.getValue(12 to 1)
            )) {
                val (r, c) = cell
                val expected = cellFormat.format(input.zAxis[r][c] * (1.0 + corr / 100.0))
                onNodeWithTag("fuel-trim-output-cell-$r-$c").performScrollTo().assertTextEquals(expected)
            }

            // Write through the screen's own "Write rk_w" (tag and dialog exist on
            // master too) and read the bytes back. In (7,12) and (14,2) the product
            // and the sum of frm_w and longft1_w encode to different raw words
            // (BinWriter truncates a fractional raw value, BinWriter.kt:376-401):
            //   (7,12) product −4.175585 %: 31857 × 0.95824415 = 30526.78 → 30526
            //          sum     −4.063828 %: 31857 × 0.95936172 = 30562.38 → 30562
            //   (14,2) product −7.226248 %: 31154 × 0.92773752 = 28902.73 → 28902
            //          sum     −7.190407 %: 31154 × 0.92809593 = 28913.90 → 28913
            // (sum = the oracle's rules with (frm−1)+(longft1−1); master's own
            // rules give the same two sums in these cells.)
            onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
            onNodeWithText("Yes").performClick()
            waitUntil(timeoutMillis = 60_000) {
                rawWord(tempBin.readBytes(), rkw.tableDefinition, 7, 12) != 31857
            }
            val written = tempBin.readBytes()
            assertEquals(30526, rawWord(written, rkw.tableDefinition, 7, 12), "written raw (7,12): frm × longft1")
            assertEquals(28902, rawWord(written, rkw.tableDefinition, 14, 2), "written raw (14,2): frm × longft1")

            // No ORA-mark assertion here: this log never reaches the ORA range
            // (lowest logged nmot_w 1537.5 rpm > ORA_MAX_RPM 1200), so it could
            // not fail. The longft1_w no-mark rule is covered by
            // FuelTrimBug6Test#`rka channel absent with longft1 LTFT makes no
            // mark` (the oralongft mutant fails it).
            // The missing-channel list is still shown and now includes rka_w.
            onNodeWithTag("fuel-trim-missing-channels").performScrollTo().assertTextEquals(
                "Add to DS1 log config for full filtering: B_lr, B_sa, B_te, B_vl, B_lamkh, B_ukg, B_lamsmn, rka_w"
            )
        }
    }

    // ── E2E-5: active map switch only follows a newly loaded log ─────

    /**
     * Bug #6 review: "Active map switch only" must re-target the selection when
     * a log with another switch is loaded, and Apply must write that switch.
     *
     * Two of Balazs's six real 404E logs, picked by their detected switch (the
     * `mapswitch` channel, counted over every logged row):
     *  - 2024-10-25_17.50.39_log.csv — mapswitch = 2 on all 1378 rows;
     *  - 2023-05-19_21.31.12_log.csv — mapswitch = 1 on all 543 rows.
     * Expected corrections for the second log come from the independent oracle
     * on the 404E rk_w axes ([CORR_2023_2131]).
     */
    @Test
    fun `E2E-5 active map switch only re-targets the selection when a log with another switch is loaded`() {
        wireApp(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"))
        val switch1 = rkwTables.filter { it.metadata.mapSwitchIndex == 1 }
        val switch2 = rkwTables.filter { it.metadata.mapSwitchIndex == 2 }
        assertTrue(switch1.isNotEmpty() && switch2.isNotEmpty(), "404E must have switch-1 and switch-2 rk_w tables")
        val inputBin = tempBin.readBytes()
        val logs = mutableStateOf(listOf(logFile("2024-10-25_17.50.39_log.csv")))

        runComposeUiTest {
            setContent { FuelTrimScreen(preloadedLogFiles = logs.value) }
            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-status").fetchSemanticsNodes().isNotEmpty()
            }

            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            onNodeWithTag("fuel-trim-select-mode-active-switch").performScrollTo().performClick()
            onNodeWithTag("fuel-trim-active-switch-source").performScrollTo()
                .assertTextEquals("Active map switch: switch 2 (from log)")
            assertEquals(switch2.names(), tickedTables(), "ticked tables for the switch-2 log")

            // Load the switch-1 log into the same screen session.
            logs.value = listOf(logFile("2023-05-19_21.31.12_log.csv"))
            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-active-switch-source").fetchSemanticsNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)
                        ?.any { it.text == "Active map switch: switch 1 (from log)" } == true
                }
            }
            waitForIdle()
            assertEquals(switch1.names(), tickedTables(), "ticked tables after loading the switch-1 log")

            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo()
                .assertTextEquals("Apply to Selected (${switch1.size})")
            onNodeWithTag("fuel-trim-bulk-apply").performClick()
            waitUntil(timeoutMillis = 300_000) {
                onAllNodesWithTag("fuel-trim-bulk-status").fetchSemanticsNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)
                        ?.any { it.text.startsWith("✓ Applied corrections to") } == true
                }
            }
            onNodeWithTag("fuel-trim-bulk-status")
                .assertTextEquals("✓ Applied corrections to ${switch1.size} table(s)")
        }

        // The written BIN read back from disk: every switch-1 rk_w table holds
        // the corrected values, every other rk_w table is unchanged ...
        verifyBinAgainstOracle(CORR_2023_2131, appliedTables = switch1, untouchedTables = rkwTables - switch1.toSet())
        // ... and every switch-2 table's bytes are identical to the input BIN.
        val written = tempBin.readBytes()
        for (table in switch2) {
            val region = zRegion(table.tableDefinition)
            assertTrue(
                inputBin.copyOfRange(region.first, region.last + 1)
                    .contentEquals(written.copyOfRange(region.first, region.last + 1)),
                "${table.metadata.tableName} (switch 2) must be byte-identical to the input BIN"
            )
        }
    }

    // ── E2E-6: active map switch only, nothing to target, table list changes ──

    /**
     * Bug #6 review: with "Active map switch only" on and nothing to target (the
     * log has no `mapswitch` channel and no index is typed) the selection is
     * empty. When the app re-parses the BIN after a write and publishes a new
     * rk_w table list, the selection must stay empty — ticking every rk_w table
     * would make "Apply to Selected" write every map switch.
     *
     * DERIVED input: a temp copy of Balazs's real 2025-01-21_16.24.32 log with
     * its `mapswitch` column removed (header and every row); every other column
     * is his data unchanged. The table list changes through the screen's own
     * "Write rk_w" (the corrected HO1 Gasoline 0 table; this log corrects 16
     * cells per the oracle), followed by the app's own re-parse.
     */
    @Test
    fun `E2E-6 DERIVED 2025-01-21 log without mapswitch - active map switch only stays empty after the app re-parses a written rk_w table`() {
        wireApp(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin"))
        val inputBin = tempBin.readBytes()
        val writtenName = "Rel fuel mass fac inj type corr HO1 Gasoline 0"
        val inputZ = rkwTables.first { it.metadata.tableName == writtenName }.map.zAxis
        val log = withoutMapSwitchColumn(logFile("2025-01-21_16.24.32_log(1).csv"))

        runComposeUiTest {
            setContent { FuelTrimScreen(preloadedLogFiles = listOf(log)) }
            waitUntil(timeoutMillis = 120_000) {
                onAllNodesWithTag("fuel-trim-status").fetchSemanticsNodes().isNotEmpty()
            }

            onNodeWithText("Show (", substring = true).performScrollTo().performClick()
            onNodeWithTag("fuel-trim-select-mode-active-switch").performScrollTo().performClick()
            waitForIdle()
            assertTrue(
                onAllNodesWithTag("fuel-trim-active-switch-source").fetchSemanticsNodes().isEmpty(),
                "the DERIVED log has no mapswitch channel"
            )
            assertEquals(emptySet(), tickedTables(), "no switch detected, no index typed")
            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo().assertTextEquals("Apply to Selected (0)")

            // The screen's own "Write rk_w"; the app re-parses the BIN and
            // publishes a new rk_w table list.
            val inputCellsBefore = inputCellTexts()
            assertTrue(inputCellsBefore.isNotEmpty(), "the Input rk_w table must be shown")
            onNodeWithTag("fuel-trim-write").performScrollTo().performClick()
            onNodeWithText("Yes").performClick()
            waitUntil(timeoutMillis = 60_000) {
                val reparsed = BinParser.mapList.value.firstOrNull { it.first.tableName == writtenName }?.second
                reparsed != null && !reparsed.zAxis.contentDeepEquals(inputZ)
            }
            // The screen has taken the new table list once its Input table shows
            // the written values (both come from the same map list).
            waitUntil(timeoutMillis = 60_000) { inputCellTexts() != inputCellsBefore }
            // The new rk_w input also restarts the screen's log reload
            // (LaunchedEffect(preloadedLogFiles, inputRkw): output hidden,
            // progress bar, parse on Dispatchers.IO, which waitForIdle does not
            // track). Read the selection once that reload has finished.
            waitUntil(timeoutMillis = 120_000) {
                onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                    .fetchSemanticsNodes().isEmpty() &&
                    onAllNodesWithText("Output: Corrected rk_w").fetchSemanticsNodes().isNotEmpty()
            }
            waitForIdle()

            assertEquals(emptySet(), tickedTables(), "selection after the table list changed")
            onNodeWithTag("fuel-trim-bulk-apply").performScrollTo().assertTextEquals("Apply to Selected (0)")
            onNodeWithTag("fuel-trim-bulk-apply").performClick()
            waitForIdle()
        }

        // Only "Write rk_w" wrote: every other rk_w table is byte-identical.
        val written = tempBin.readBytes()
        for (table in rkwTables.filter { it.metadata.tableName != writtenName }) {
            val region = zRegion(table.tableDefinition)
            assertTrue(
                inputBin.copyOfRange(region.first, region.last + 1)
                    .contentEquals(written.copyOfRange(region.first, region.last + 1)),
                "${table.metadata.tableName} (switch ${table.metadata.mapSwitchIndex}) must not be written"
            )
        }
    }

    /** DERIVED temp copy of a real log with the `mapswitch` column removed (header and every row). */
    private fun withoutMapSwitchColumn(source: File): File {
        val lines = source.readLines()
        val headerIndex = lines.indexOfFirst { it.contains("(mapswitch)") }
        assertTrue(headerIndex >= 0, "${source.name} must carry a mapswitch column")
        val column = lines[headerIndex].split(',').indexOfFirst { it.contains("(mapswitch)") }
        val out = lines.mapIndexed { i, line ->
            if (i < headerIndex) line else {
                val cells = line.split(',')
                if (cells.size > column) (cells.take(column) + cells.drop(column + 1)).joinToString(",") else line
            }
        }
        assertTrue(out.none { it.contains("(mapswitch)") }, "the DERIVED copy must not carry mapswitch")
        val dir = Files.createTempDirectory("bug6-derived-log").toFile().also { tempDirs += it }
        return File(dir, source.name).apply { writeText(out.joinToString("\n") + "\n") }
    }

    /** Displayed text of every Input rk_w cell, keyed by its test tag (one semantics snapshot). */
    private fun SemanticsNodeInteractionsProvider.inputCellTexts(): Map<String, String> =
        onAllNodes(SemanticsMatcher("Input rk_w cell") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("fuel-trim-input-cell-") == true
        }).fetchSemanticsNodes().associate { node ->
            node.config[SemanticsProperties.TestTag] to
                (node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: "")
        }

    private fun List<RkwTableWithData>.names(): Set<String> = map { it.metadata.tableName }.toSet()

    /** Raw 16-bit z word of cell (r, c) of a packed table, as stored in [bin]. */
    private fun rawWord(bin: ByteArray, def: TableDefinition, r: Int, c: Int): Int {
        val z = def.zAxis
        assertEquals(16, z.sizeBits, "${def.tableName}: 16-bit z words expected")
        assertTrue(!z.isColumnMajor, "${def.tableName}: row-major z expected")
        val at = zRegion(def).first + 2 * (r * max(z.columnCount, 1) + c)
        val lo = bin[at].toInt() and 0xFF
        val hi = bin[at + 1].toInt() and 0xFF
        return if (z.lsbFirst) (hi shl 8) or lo else (lo shl 8) or hi
    }

    /** Byte range of a table's packed z data in the BIN. */
    private fun zRegion(def: TableDefinition): IntRange {
        val z = def.zAxis
        assertTrue(z.majorStrideBits == 0 && z.minorStrideBits == 0, "${def.tableName}: packed z data expected")
        return z.address until z.address + max(z.rowCount, 1) * max(z.columnCount, 1) * (z.sizeBits / 8)
    }

    /**
     * Names of the rk_w tables ticked in the bulk-apply list. Each row is a
     * checkbox immediately followed by the table's display label; in the
     * unmerged semantics tree they are consecutive siblings. One snapshot, no
     * layout positions, so a layout change during the read cannot mis-pair them.
     */
    private fun SemanticsNodeInteractionsProvider.tickedTables(): Set<String> {
        val rows = onAllNodes(isToggleable(), useUnmergedTree = true).fetchSemanticsNodes().mapNotNull { box ->
            val siblings = box.parent?.children ?: return@mapNotNull null
            val next = siblings.getOrNull(siblings.indexOfFirst { it.id == box.id } + 1) ?: return@mapNotNull null
            val label = next.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                ?: return@mapNotNull null
            label to (box.config.getOrNull(SemanticsProperties.ToggleableState) == ToggleableState.On)
        }
        val ticked = mutableSetOf<String>()
        for ((label, tables) in rkwTables.groupBy { it.metadata.displayLabel }) {
            val on = rows.filter { it.first == label }.map { it.second }
            assertEquals(tables.size, on.size, "bulk-apply rows labelled '$label'")
            when {
                on.all { it } -> ticked += tables.map { it.metadata.tableName }
                on.any { it } -> ticked += "'$label': ${on.count { it }} of ${tables.size} rows ticked"
            }
        }
        return ticked
    }
}
