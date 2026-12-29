package ui.screens.med17

import androidx.compose.ui.test.*
import data.logs.ImportResult
import domain.model.fueltrim.FuelTrimSettings
import domain.port.CalibrationMapSlot
import java.io.File
import replay.awaitTag
import replay.gridCellText
import replay.selectGridCell
import replay.showView
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * End-to-end Compose UI test for the FuelTrim screen on MED17.
 *
 * Verifies the full workflow: rk_w map loaded from BIN (input) →
 * log analysis → corrected rk_w (output) → write to BIN.
 */
@OptIn(ExperimentalTestApi::class)
class Med17FuelTrimScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesRkwPreference() {
        val rkw = selectedMap(CalibrationMapSlot.RKW)
        assertNotNull(rkw, "Profile should resolve rk_w map preference")
        assertTrue(
            rkw.first.tableName.contains("Rel fuel mass", ignoreCase = true),
            "rk_w table name should match, got '${rkw.first.tableName}'"
        )
    }

    @Test
    fun rkwMapIs2d() {
        val selected = selectedMap(CalibrationMapSlot.RKW)!!
        val map = selected.second
        assertTrue(map.xAxis.size > 1 && map.yAxis.size > 1,
            "rk_w should be a 2D map, got x=${map.xAxis.size} y=${map.yAxis.size}")
    }

    @Test
    fun fuelTrimScreenRendersEmptyState() = runComposeUiTest {
        setFixtureContent {
            ui.screens.fueltrim.FuelTrimScreen()
        }

        // The page's views; the tab above names the page
        onNodeWithTag("fuel-trim-views").assertExists()

        // The open car has no log yet: the screen says so and offers the import
        assertEquals("No logs yet", with(replay.RevisionLogsInteractions) { toolLogsLabel() })
        onNodeWithTag("tool-logs-import").assertExists()

        // The grid shows the table as it is, with nothing selected and nothing to explain yet
        onNodeWithTag("fuel-trim-grid").assertExists()
        onNodeWithTag("fuel-trim-inspector-empty").assertExists()

        // Max Load already lets the tuner write the load axis before the first log.
        onNodeWithTag("fuel-trim-axes").assertExists()
        onNode(writeButton).assertIsEnabled()
    }

    @Test
    fun fuelTrimScreenShowsInputTable() = runComposeUiTest {
        setFixtureContent {
            ui.screens.fueltrim.FuelTrimScreen()
        }

        // rk_w is configured via profile, so the missing-definition notice should NOT appear
        onAllNodesWithText("rk_w is not in this definition").assertCountEquals(0)
    }

    @Test
    fun fuelTrimScreenDiscoversTrimTablesWithoutAnAssignedInputTable() = runComposeUiTest {
        clearMap(CalibrationMapSlot.RKW)

        setFixtureContent {
            ui.screens.fueltrim.FuelTrimScreen()
        }

        onNodeWithTag("fuel-trim-grid").assertExists()
        onNodeWithText("rk_w is not in this definition").assertDoesNotExist()
    }

    @Test
    fun mockLogRendersExactTwentyPercentCorrectionInOutputCell() {
        fixture.settings.saveFuelTrimSettings(
            FuelTrimSettings(
                trimThresholdPercent = 3.0,
                minimumSamples = 3,
                outlierTolerancePercent = 5.0, // bug #6: was standardDeviationLimitPercent
                maximumRpmChangePerSecond = 1000.0,
                requireClosedLoopWhenAvailable = true,
                maximumLambdaDeviation = 0.05
            )
        )
        val input = selectedMap(CalibrationMapSlot.RKW)!!.second
        val row = input.yAxis.indices.first { input.yAxis[it] > 0.0 }
        val col = input.xAxis.indices.first { input.xAxis[it] > 0.0 }
        val logFile = File.createTempFile("mxt-fuel-trim-ui-", ".csv")
        logFile.writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%)," +
                        "STFT(frm_w) (-),LTFT(fra_w) (-),Closed loop(B_lr) (-)," +
                        "Lambda request(lamsbg_w) (-)"
                )
                repeat(10) { sample ->
                    appendLine(
                        "${sample / 10.0},${input.yAxis[row]},${input.xAxis[col]}," +
                            "1.20,1.00,1,1.0"
                    )
                }
            }
        )

        try {
            fixture.logLibrary.import(fixture.openCar!!, 0, listOf(logFile)).forEach {
                check(it is ImportResult.Imported) { "Expected log import to succeed, got $it" }
            }
            runComposeUiTest {
                setFixtureContent { ui.screens.fueltrim.FuelTrimScreen() }

                awaitTag("fuel-trim-status", 10_000) { it.startsWith("✓ Loaded") }
                onNodeWithTag("fuel-trim-status")
                    .assertTextEquals("✓ Loaded 1 file(s) — 1 bins with corrections")

                // Admiral ruling 1c (bug #6): the filter summary shows the active
                // operational-constant values and the FR symbol each stands in for.
                showView("samples")
                onNodeWithTag("fuel-trim-filter-stats").performScrollTo()
                onNodeWithText("Fuel cut settle 2.0 s (stands for IMLSALR)", substring = true)
                    .assertExists()
                onNodeWithText("Lambda control settle 2.0 s (stands for TVLRA)", substring = true)
                    .assertExists()

                // The Draft view is what the write would leave in the draft: the cell is 20 % up.
                showView("draft")
                val expected = String.format(java.util.Locale.ROOT, "%.3f", input.zAxis[row][col] * 1.20)
                assertEquals(expected, gridCellText(row, col))
                selectGridCell(row, col)
                onNodeWithTag("fuel-trim-inspector-change").assertTextEquals("+20.0 %")
                onNode(writeButton).assertIsEnabled()
            }
        } finally {
            logFile.delete()
        }
    }

    @Test
    fun reactionThresholdCanBeRaisedThroughUiToSuppressTheSameMockTrim() {
        clearMap(CalibrationMapSlot.KFMIOP)
        fixture.settings.saveFuelTrimSettings(FuelTrimSettings())
        val input = selectedMap(CalibrationMapSlot.RKW)!!.second
        val row = input.yAxis.indices.first { input.yAxis[it] > 0.0 }
        val col = input.xAxis.indices.first { input.xAxis[it] > 0.0 }
        val logFile = File.createTempFile("mxt-fuel-trim-threshold-ui-", ".csv")
        logFile.writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%)," +
                        "STFT(frm_w) (-),LTFT(fra_w) (-),Closed loop(B_lr) (-)," +
                        "Lambda request(lamsbg_w) (-)"
                )
                repeat(10) { sample ->
                    appendLine(
                        "${sample / 10.0},${input.yAxis[row]},${input.xAxis[col]}," +
                            "1.20,1.00,1,1.0"
                    )
                }
            }
        )

        try {
            fixture.logLibrary.import(fixture.openCar!!, 0, listOf(logFile)).forEach {
                check(it is ImportResult.Imported) { "Expected log import to succeed, got $it" }
            }
            runComposeUiTest {
                setFixtureContent { ui.screens.fueltrim.FuelTrimScreen() }
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("fuel-trim-status")
                        .fetchSemanticsNodes().isNotEmpty()
                }

                showView("samples")
                onNodeWithTag("fuel-trim-filter-open").performScrollTo().performClick()
                onNodeWithTag("fuel-trim-threshold").performTextReplacement("25")
                onNodeWithTag("fuel-trim-apply-settings")
                    .performScrollTo()
                    .performClick()
                onNodeWithTag("fuel-trim-filter-dialog-done").performClick()
                waitUntil(timeoutMillis = 5_000) {
                    runCatching {
                        onNodeWithTag("fuel-trim-status").assertTextEquals(
                            "Reanalyzed — no accepted bins exceeded ±25.0%"
                        )
                    }.isSuccess
                }

                onNodeWithTag("fuel-trim-status").assertTextEquals(
                    "Reanalyzed — no accepted bins exceeded ±25.0%"
                )
                showView("draft")
                val expected = String.format(java.util.Locale.ROOT, "%.3f", input.zAxis[row][col])
                assertEquals(expected, gridCellText(row, col))
            }
        } finally {
            logFile.delete()
        }
    }

    private val writeButton = hasClickAction() and hasAnyAncestor(hasTestTag("fuel-trim-write-band")) and
        hasText("Write", substring = true)
}
