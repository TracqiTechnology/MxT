package ui.screens.med17

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import support.runComposeUiTest
import ui.screens.dualinjection.Med17InjectorsScreen
import ui.screens.dualinjection.Med17PfiShareScreen
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Compose UI tests for MED17 Injectors (`Port Injector`, `Direct Injector`, `Dead Time`) and
 * MED17 PFI Share (`Suggested`, `In Rev. n`, `Change`) with real MED17 404E data.
 */
@OptIn(ExperimentalTestApi::class)
class Med17DualInjectionScreenTest : Med17ScreenTestBase() {

    @Test
    fun injectorsScreenRendersThreeViewPillsAndDualFuelWriteBand() = runComposeUiTest {
        setFixtureContent {
            Med17InjectorsScreen()
        }

        // Three view pills: Direct Injector (first), Port Injector, Dead Time
        onNodeWithTag("med17-injectors-view-direct").assertExists()
        onNodeWithTag("med17-injectors-view-port").assertExists()
        onNodeWithTag("med17-injectors-view-dead-time").assertExists()

        // Engine, Fuel (E0 + E100), and Direct Injector fields
        onNodeWithTag("med17-air-density").assertExists()
        onNodeWithTag("med17-displacement").assertExists()
        onNodeWithTag("med17-cylinders").assertExists()
        onNodeWithTag("med17-e0-density").assertExists()
        onNodeWithTag("med17-e100-density").assertExists()
        onNodeWithTag("med17-injector-flow").assertExists()
        onNodeWithTag("med17-injector-rated-pressure").assertExists()
        // The pressure KRKATE is calibrated at is the ECU's, not an input
        onAllNodesWithTag("med17-injector-ref-pressure").assertCountEquals(0)

        // Dual-fuel WriteBand (all 20 DS1 switch slots, no MapSwitchPicker)
        onNodeWithText("KRKATE").assertExists()
        onAllNodesWithTag("map-switch-picker").assertCountEquals(0)
        onAllNodesWithTag("map-switch-all").assertCountEquals(0)
    }

    @Test
    fun typingNewPortInjectorFlowRecalculatesE0AndE100LiveAndRejectsInvalidInput() = runComposeUiTest {
        setFixtureContent {
            Med17InjectorsScreen()
        }

        onNodeWithTag("med17-injectors-view-port").performClick()
        waitForIdle()
        onNodeWithTag("med17-injector-flow").performTextReplacement("440")
        waitForIdle()
        // 440 cc/min @ 3 bar on EA855 EVO 2.5T (0.7135 g/cc E0, 0.789 g/cc E100) -> E0 = 0.083373, E100 = 0.123145
        onNodeWithText("0.083373").assertExists()
        onNodeWithText("0.123145").assertExists()

        // Invalid flow disables WriteBand and shows inline error
        onNodeWithTag("med17-injector-flow").performTextReplacement("-50")
        waitForIdle()
        onNodeWithTag("med17-injector-error").assertExists()
        onNode(hasText("Write KRKATE_PFI", substring = true) and hasClickAction()).assertIsNotEnabled()
    }

    @Test
    fun directInjectorViewHasNoDeadTimeAndCalculatesGdiConstants() = runComposeUiTest {
        setFixtureContent {
            Med17InjectorsScreen()
        }

        onNodeWithText("KRKATE").assertExists()
        onAllNodesWithTag("med17-tvub-pairs").assertCountEquals(0)
        onNodeWithTag("med17-injector-flow").performTextReplacement("1333")
        waitForIdle()
        // 1333 cc/min @ 100 bar (0.7135 g/cc E0, 0.789 g/cc E100) -> E0 = 0.027520, E100 = 0.040648
        onNodeWithText("0.027520").assertExists()
        onNodeWithText("0.040648").assertExists()
    }

    @Test
    fun deadTimeViewShowsOriginalAndCalculatedTvubPfiAndResetAfterEdit() = runComposeUiTest {
        setFixtureContent {
            Med17InjectorsScreen()
        }

        onNodeWithTag("med17-injectors-view-dead-time").performClick()
        waitForIdle()

        onNodeWithTag("med17-tvub-pairs").assertExists()
        onNodeWithTag("med17-tvub-14v").assertExists()
        onNodeWithTag("med17-tvub-original-root").assertExists()
        onNodeWithTag("med17-tvub-calculated-root").assertExists()
        onNodeWithText("TVUB_PFI").assertExists()

        onNodeWithTag("med17-tvub-pairs").performTextReplacement("10:1.45, 12:1.12, 14:0.88, 16:0.74")
        waitForIdle()
        onAllNodesWithTag("med17-tvub-error").assertCountEquals(0)
    }

    @Test
    fun pfiShareScreenRendersThreeViewsChartAndTargetDiInput() {
        val logFile = File.createTempFile("mxt-pfi-ui-", ".csv")
        logFile.writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%)," +
                        "Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar) (-)," +
                        "Injection time(ti_l) (ms),Map switch(mapswitch) (-)"
                )
                repeat(12) { sample ->
                    val rpm = 3000.0 + sample * 300.0
                    appendLine("${sample / 10.0},$rpm,180,0.25,6.8,2")
                }
            },
        )

        try {
            runComposeUiTest {
                setFixtureContent {
                    Med17PfiShareScreen(preloadedPfiLogFile = logFile)
                }

                onNodeWithTag("pfi-share-view-suggested").assertExists()
                onNodeWithTag("pfi-share-view-draft").assertExists()
                onNodeWithTag("pfi-share-view-change").assertExists()
                onNodeWithTag("pfi-di-chart-title").assertExists()
                onNodeWithTag("pfi-di-ontime-chart").assertExists()
                onNodeWithTag("pfi-target-di-ms").assertExists()

                // Auto-selects logged mapswitch = 2 in MapSwitchPicker
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodesWithText("Map switch 2").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("pfi-share-suggested-root").assertExists()

                // Switching views renders Current and Change tables
                onNodeWithTag("pfi-share-view-draft").performClick()
                waitForIdle()
                onNodeWithTag("pfi-share-current-root").assertExists()

                onNodeWithTag("pfi-share-view-change").performClick()
                waitForIdle()
                onNodeWithTag("pfi-share-change-root").assertExists()

                // Target DI on-time invalid input disables write
                onNodeWithTag("pfi-target-di-ms").performTextReplacement("-1")
                waitForIdle()
                onNode(hasText("Write PFI share", substring = true) and hasClickAction()).assertIsNotEnabled()
            }
        } finally {
            logFile.delete()
        }
    }

    @Test
    fun pfiShareMissingLogFileShowsGracefulErrorAndDisablesWrite() {
        val missingFile = File(System.getProperty("java.io.tmpdir"), "mxt-nonexistent-pfi-${System.nanoTime()}.csv")
        runComposeUiTest {
            setFixtureContent {
                Med17PfiShareScreen(preloadedPfiLogFile = missingFile)
            }
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("pfi-log-error").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(onAllNodesWithTag("pfi-share-progress").fetchSemanticsNodes().isEmpty())
            onNode(hasText("Write PFI share", substring = true) and hasClickAction()).assertIsNotEnabled()
        }
    }

    @Test
    fun mockPfiLogDrivesExactOnTimeAndReverseTableValues() {
        fixture.settings.saveDualInjectionSettings(
            fixture.settings.loadDualInjectionSettings().copy(krkateAlreadyPressureCompensated = true)
        )
        val logFile = File.createTempFile("mxt-pfi-ui-", ".csv")
        logFile.writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Load(rl_w) (%)," +
                        "Tgt dist fac prop port fuel inj(InjSys_facPrtnPfiTar) (-)"
                )
                repeat(10) { sample ->
                    appendLine("${sample / 10.0},5000,160,0.28")
                }
            }
        )

        try {
            runComposeUiTest {
                setFixtureContent {
                    ui.screens.dualinjection.DualInjectionScreen(
                        initialTab = 2,
                        initialKrktePfi = "0.0307",
                        initialKrkteGdi = "0.0320",
                        preloadedPfiLogFile = logFile
                    )
                }

                onNodeWithTag("pfi-on-time-open").performScrollTo().performClick()
                waitUntil(timeoutMillis = 10_000) {
                    runCatching {
                        onNodeWithText("Logged RPM × load").assertIsEnabled()
                    }.isSuccess
                }

                onNodeWithTag("pfi-target-load").performScrollTo().performTextReplacement("160")
                onNodeWithTag("pfi-calculate").performScrollTo().performClick()
                waitForIdle()

                onNodeWithTag("pfi-calculation-result").assertExists()
                onNodeWithText("Port (PFI) on-time:   1.3754 ms").assertExists()
                onNodeWithText("Direct (GDI) on-time: 3.6864 ms").assertExists()
                onNodeWithText(
                    "RPM: 5000  |  PFI Share: 28.0% (LOGGED_SURFACE)  |  " +
                        "Available window: 24.00 ms"
                ).assertExists()

                onNodeWithTag("pfi-reverse-toggle").performScrollTo().performClick()
                // The longest DI on-time the reverse table holds: 5 ms (DNWA)
                onNodeWithTag("pfi-reverse-preset-dnwa").performScrollTo().performClick()
                onNodeWithTag("pfi-reverse-calculate").performScrollTo().performClick()
                waitForIdle()

                onNodeWithTag("pfi-reverse-root").assertExists()
                onNodeWithTag("pfi-reverse-cell-0-0").assertTextEquals("0")
                onNodeWithTag("pfi-reverse-cell-0-9").assertTextEquals("21.88")
            }
        } finally {
            logFile.delete()
        }
    }

    @Test
    fun invalidKrkteIsRejectedInTheRenderedWorkflow() = runComposeUiTest {
        fixture.settings.saveDualInjectionSettings(
            fixture.settings.loadDualInjectionSettings().copy(krkateAlreadyPressureCompensated = true)
        )
        setFixtureContent {
            ui.screens.dualinjection.DualInjectionScreen(
                initialTab = 2,
                initialKrktePfi = "-0.0307",
                initialKrkteGdi = "0.0320"
            )
        }

        onNodeWithTag("pfi-on-time-open").performScrollTo().performClick()
        onNodeWithTag("pfi-calculate").performScrollTo().performClick()
        onNodeWithText("KRKATE_PFI must be positive").assertExists()
        onAllNodesWithTag("pfi-calculation-result").assertCountEquals(0)
    }
}
