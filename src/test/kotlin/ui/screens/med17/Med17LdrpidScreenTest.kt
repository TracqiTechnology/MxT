package ui.screens.med17

import androidx.compose.ui.test.*
import data.logs.ImportResult
import domain.port.CalibrationMapSlot
import java.io.File
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end Compose UI test for the LDRPID screen on MED17.
 *
 * Verifies:
 *  - Profile application resolves both KFLDRL and KFLDIMX calibration slots
 *  - Screen renders without "Not configured" when both maps are set
 *  - Write buttons (KFLDRL + KFLDIMX) are present
 *  - Unconfigured state correctly shows "Not configured"
 *
 * Note: LDRPID's canWrite requires nonLinearMap/linearMap to be computed from log data.
 * Without loading log data, the maps default from the BIN file, so write buttons may
 * not be fully enabled until a log is loaded. The configured-state tests still validate
 * the profile resolves and the UI renders correctly.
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

        // When both KFLDRL and KFLDIMX are configured via profile,
        // "Not configured" should NOT appear
        onAllNodesWithText("Not configured").assertCountEquals(0)
    }

    @Test
    fun ldrpidScreenShowsWriteButtons() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onNodeWithText("Write KFLDRL to Rev. 1").assertExists()
        onNodeWithText("Write KFLDIMX to Rev. 1").assertExists()
    }

    @Test
    fun ldrpidWriteKfldrlRequiresMeasuredLogData() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onNodeWithText("Write KFLDRL to Rev. 1").assertIsNotEnabled()
        onAllNodesWithText("Are you sure you want to write KFLDRL to the binary?")
            .assertCountEquals(0)
    }

    @Test
    fun ldrpidWriteKfldimxRequiresMeasuredLogData() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onNodeWithText("Write KFLDIMX to Rev. 1").assertIsNotEnabled()
        onAllNodesWithText("Are you sure you want to write KFLDIMX to the binary?")
            .assertCountEquals(0)
    }

    @Test
    fun ldrpidScreenUnconfiguredShowsNotConfigured() = runComposeUiTest {
        clearMap(CalibrationMapSlot.KFLDRL)
        clearMap(CalibrationMapSlot.KFLDIMX)

        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        val notConfiguredNodes = onAllNodesWithText("Not configured").fetchSemanticsNodes()
        assertTrue(
            notConfiguredNodes.size >= 2,
            "Should show 'Not configured' for both KFLDRL and KFLDIMX"
        )
    }

    @Test
    fun ldrpidScreenShowsTheCarsLogs() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        assertEquals("No logs in Rev. 0 yet", with(replay.RevisionLogsInteractions) { toolLogsLabel() })
        onNodeWithTag("tool-logs-import").assertExists()
        onNodeWithTag("ldrpid-load-logs").assertDoesNotExist()
    }

    @Test
    fun ldrpidScreenShowsBoostTabs() = runComposeUiTest {
        setFixtureContent {
            ui.screens.ldrpid.LdrpidScreen()
        }

        onNodeWithText("Boost tables").assertExists()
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
                onNodeWithTag("ldrpid-write-kfldrl").assertIsEnabled()
                onNodeWithTag("ldrpid-write-kfldimx").assertIsEnabled()

                onNodeWithText("PID analysis").performClick()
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
