package ui.screens.med17

import androidx.compose.ui.test.*
import data.logs.ImportResult
import domain.port.CalibrationMapSlot
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import support.runComposeUiTest

/**
 * End-to-end Compose UI test for the LDRPID screen on MED17.
 *
 * Verifies:
 *  - Profile application resolves both KFLDRL and KFLDIMX calibration slots
 *  - Screen renders without "not in this definition" when both maps are set
 *  - The shared KFLDRL and KFLDIMX band has an empty action slot without a measured result
 *  - Unconfigured state says which map is not in the definition
 *
 * Note: LDRPID's canWrite requires nonLinearMap/linearMap to be computed from log data.
 * These tests check that the configured maps and measured diagnostics render, including where
 * the data does not supply a writable batch.
 */
@OptIn(ExperimentalTestApi::class)
class Med17LdrpidScreenTest : Med17ScreenTestBase() {

    @Test
    fun profileResolvesBothPreferences() {
        val kfldrl = selectedMap(CalibrationMapSlot.KFLDRL)
        val kfldimx = selectedMap(CalibrationMapSlot.KFLDIMX)
        assertNotNull(kfldrl, "Profile should resolve KFLDRL map preference")
        assertNotNull(kfldimx, "Profile should resolve KFLDIMX map preference")
        assertTrue(
            kfldrl.first.tableName.contains("linearize boost", ignoreCase = true),
            "KFLDRL table name should match, got '${kfldrl.first.tableName}'"
        )
    }

    @Test
    fun ldrpidScreenConfiguredShowsNoNotConfigured() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onAllNodesWithText("is not in this definition", substring = true).assertCountEquals(0)
    }

    @Test
    fun ldrpidScreenShowsOneBandWithNoWriteForUnmeasuredMaps() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithTag("ldrpid-use-these-logs").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("ldrpid-use-these-logs").performClick()
        onNodeWithText("KFLDRL · KFLDIMX").assertExists()
        onNodeWithText("Write 2 maps to Rev. 1").assertDoesNotExist()
    }

    @Test
    fun ldrpidWriteRequiresMeasuredLogData() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        waitUntil(timeoutMillis = 10_000) {
            onAllNodesWithTag("ldrpid-use-these-logs").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("ldrpid-use-these-logs").performClick()
        onNodeWithText("Write 2 maps to Rev. 1").assertDoesNotExist()
        onAllNodesWithText("Are you sure you want to write", substring = true).assertCountEquals(0)
    }

    @Test
    fun ldrpidScreenUnconfiguredShowsNotConfigured() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFLDRL)
        clearMap(CalibrationMapSlot.KFLDIMX)

        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onNodeWithText("KFLDRL is not in this definition").assertExists()
        onNodeWithText("KFLDIMX is not in this definition").assertExists()
    }

    @Test
    fun ldrpidScreenShowsTheCarsLogs() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        assertEquals("No logs yet", with(replay.RevisionLogsInteractions) { toolLogsLabel() })
        onNodeWithTag("tool-logs-import").assertExists()
        onNodeWithTag("ldrpid-load-logs").assertDoesNotExist()
    }

    @Test
    fun ldrpidScreenShowsBoostTabs() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onNodeWithText("Measured").assertExists()
        assertTrue(
            onAllNodesWithText("KFLDRL", substring = true).fetchSemanticsNodes().isNotEmpty()
        )
        assertTrue(
            onAllNodesWithText("KFLDIMX", substring = true).fetchSemanticsNodes().isNotEmpty()
        )
    }

    @Test
    fun mockWotLogRendersMeasuredBoostAndIndependentDiagnostics() {
        val kfldrl = selectedMap(CalibrationMapSlot.KFLDRL)!!.second
        val row = kfldrl.yAxis.indices.first { kfldrl.yAxis[it] >= 2000.0 }
        val col = kfldrl.xAxis.indices.first { kfldrl.xAxis[it] > 0.0 }
        val logDir = File.createTempFile("mxt-ldrpid-ui-", "")
        logDir.delete()
        logDir.mkdirs()
        val logFile = File(logDir, "synthetic-wot.csv")
        logFile.writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%)," +
                        "Baro(pu_w) (hPa),WGDC(tvldste_w) (%)," +
                        "Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa)"
                )
                repeat(10) { sample ->
                    appendLine(
                        "${sample / 10.0},${kfldrl.yAxis[row]},95," +
                            "1000,${kfldrl.xAxis[col]},2000,1900"
                    )
                }
            }
        )

        try {
            val car = fixture.openCar!!
            val rev = fixture.logLibrary.defaultRevision(car)!!.number
            val logFiles = logDir.listFiles()!!.filter { it.isFile }.sortedBy { it.name }
            val imported = fixture.logLibrary.import(car, rev, logFiles)
            assertTrue(imported.all { it is ImportResult.Imported }, "Expected WOT log import to succeed: $imported")

            runComposeUiTest {
                setFixtureContent {
                    ui.screens.ldrpid.LdrpidScreen()
                }

                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithTag("ldrpid-nonlinear-cell-$row-$col")
                        .fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("ldrpid-nonlinear-cell-$row-$col")
                    .assertTextEquals("14.5")
                onNodeWithTag("ldrpid-use-these-logs").performClick()
                // This single measured cell supplies diagnostics but no writable map.
                onNodeWithText("Write 2 maps to Rev. 1").assertDoesNotExist()

                onNodeWithText("Tracking").performClick()
                waitForIdle()
                val rpm = kfldrl.yAxis[row].toInt()
                onNodeWithTag("ldrpid-diagnostic-$rpm-samples")
                    .assertTextEquals("10")
                onNodeWithTag("ldrpid-diagnostic-$rpm-duty-cells")
                    .assertTextEquals("1")
                onNodeWithTag("ldrpid-diagnostic-$rpm-avg-error")
                    .assertTextEquals("100.0 mbar")
                onNodeWithTag("ldrpid-diagnostic-$rpm-overshoot")
                    .assertTextEquals("100.0 mbar")
                onNodeWithTag("ldrpid-diagnostic-$rpm-within-tolerance")
                    .assertTextEquals("0%")
            }
        } finally {
            logDir.deleteRecursively()
        }
    }
}
