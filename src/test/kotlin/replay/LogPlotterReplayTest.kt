package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.logger.MockLoggerProcess
import data.logs.RevisionLogStore
import data.model.EcuPlatform
import data.project.CarDefinitions
import domain.model.logplotter.VehicleDynoProfile
import org.junit.jupiter.api.Tag
import replay.LoggerInteractions.awaitLoggerSaved
import replay.LoggerInteractions.backToLoggerPage
import replay.LoggerInteractions.openLoggerConnection
import support.PrivateTestData
import ui.components.LocalFileChooser
import ui.components.MultiPaneTraceCountKey
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.logger.LocalLoggerManager
import ui.theme.MxTTheme
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Comprehensive end-to-end Compose UI replay tests for:
 *  1. Logger live recording → WOT pull detection → save into R0 → 1-click "Plot in Dyno →"
 *  2. WOT pull detection & filtering (cruise exclusion, G2/G3/G4 segmentation, gear & Good-only filters, overlay deltas)
 *  3. Virtual Dyno live physics recalculation (curb weight, drag Cd, tire size, final drive, individual gear ratio, Imperial/Metric)
 *  4. Arbitrary ET speed & RPM ranges (60–90 mph, 60–130 mph across shift, add custom 50–100 mph & 80–160 km/h, remove)
 *  5. SAE J1349 logged-data gating (skips when baro missing, applies when logged, manual override) & Wheel ↔ Crank loss %
 *  6. Real ME7Logger fixture workflow (presets, gearing, custom ETs, CSV & PNG export, RevisionLogs → Plot)
 *  7. Aggregate Sets multi-log cohort comparison (2.7T vs 2.8T folders, ±1σ bands, Raw Pulls, ETs, Welch p, SAE & Crank toggles, CSV)
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@Tag("replay-windows")
class LogPlotterReplayTest : ProjectReplayTest() {

    @Test
    fun `Logger records live WOT pull, detects pull in Logger, saves to R0, and jumps 1-click into Plotter Virtual Dyno`() {
        val root = tempDir("mxt-logger-to-plotter")
        val store = firstStart(File(root, "store"))
        val fx = projectFixture!!
        val customer = store.addCustomer("Logger Dyno Shop")
        val car = store.createCarWithoutBin(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = "8D0907551M",
        )
        val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
        store.importRevision(car.id, stockBin, name = "Stock", flashedOn = null, onTheCar = true)
        fx.controller.openCar(car.id)

        // Build a 3-row-header ME7Logger CSV containing a realistic 430 WHP 3rd-gear WOT pull
        val replayLog = writeMe7LoggerPullCsv(
            dir = root,
            name = "live_wot_pull.csv",
            targetWhp = 430.0,
            baroMbar = 1005.0,
            ambientC = 20.0,
            gear = 3,
        )
        val ecuFile = File("example/me7/ME7_06A906012AE.ecu")
        assertTrue(ecuFile.isFile, "Expected bundled ME7 .ecu fixture")

        val mockLogger = MockLoggerProcess(replayDelayMs = 2L)
        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            setContent {
                fx.ProvideKoin {
                    MxTTheme {
                        CompositionLocalProvider(
                            LocalFileChooser provides FakeFileChooser(),
                            LocalLoggerManager provides mockLogger,
                        ) {
                            MxTApp(nav)
                        }
                    }
                }
            }
            waitForIdle()

            // Open Logger from left rail
            click("rail-sub-Logger")
            waitForTag("logger-state", timeoutMs = 15_000)

            // Configure mock replay & record live pull
            openLoggerConnection()
            onNode(hasSetTextAction() and hasContentDescription("ME7Logger.exe")).performScrollTo().performTextReplacement("C:\\ME7Logger\\ME7Logger.exe")
            onNode(hasSetTextAction() and hasContentDescription(".ecu File")).performScrollTo().performTextReplacement(ecuFile.absolutePath)
            onNode(hasSetTextAction() and hasContentDescription(".cfg File")).performScrollTo().performTextReplacement(replayLog.absolutePath)
            waitForIdle()
            onNodeWithText("Connect").performScrollTo().performClick()
            awaitText("Connected", timeoutMs = 15_000)
            onNodeWithText("Start logging").performScrollTo().performClick()
            backToLoggerPage()

            // Wait for recording to complete, detect the WOT pull inside Logger, and save into R0
            awaitLoggerSaved()
            waitForTag("logger-pull-1", timeoutMs = 15_000)
            waitForTag("logger-plot-saved", timeoutMs = 10_000)

            // 1-click "Plot in Dyno →" opens Plotter straight onto the recorded log!
            click("logger-plot-saved")
            waitForTag("plotter-kpi-power", timeoutMs = 20_000)
            waitForTag("plotter-et-results-bar", timeoutMs = 15_000)

            val recordedWhp = parsePowerKpiValue()
            assertTrue(recordedWhp in 395.0..465.0, "Expected recorded live pull ~430 WHP in Plotter, got $recordedWhp")
            assertShows("60–90 mph")
        }
    }

    @Test
    fun `WOT detection and pull filtering ignore cruise, segment G2-G3-G4 pulls, filter by gear and Good-only, and compute overlay deltas`() {
        val root = tempDir("mxt-plotter-wot")
        val car = openBlankS4Car(root, "WOT Tester")
        val multiPullCsv = writeMultiPullWithCruiseCsv(root, "multi_gear_cruise_and_pulls.csv")
        projectFixture!!.logLibrary.import(car, 0, listOf(multiPullCsv))

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            mountApp(nav, FakeFileChooser())

            click("rail-sub-Plotter")
            waitForTag("plotter-chart-container", timeoutMs = 20_000)

            // Cruise section MUST be ignored; exactly 3 pulls (short G2 + good G3 + good G4) detected in R0
            awaitText("1 log · 3 pulls", timeoutMs = 15_000)
            assertShows("2nd")
            assertShows("3rd")
            assertShows("4th")

            // Gear filter 3rd keeps only the 3rd-gear pull
            click("plotter-gear-filter-3")
            awaitText("1 log · 1 pull", timeoutMs = 10_000)
            awaitText("2 other pulls hidden by the filters", timeoutMs = 10_000)

            // Gear filter 4th keeps only the 4th-gear pull
            click("plotter-gear-filter-4")
            awaitText("1 log · 1 pull", timeoutMs = 10_000)

            // Clear gear filter -> back to all 3 pulls
            click("plotter-gear-filter-all")
            awaitText("1 log · 3 pulls", timeoutMs = 10_000)

            // Good-only filter drops the short 2nd-gear pull, keeping 3rd + 4th
            click("plotter-good-only")
            awaitText("1 log · 2 pulls", timeoutMs = 10_000)
            awaitText("1 other pull hidden by the filters", timeoutMs = 10_000)

            // Select both good pulls to verify multi-pull overlay comparison & baseline/delta table
            click("plotter-pulls-clear")
            click("plotter-pull-R0/multi_gear_cruise_and_pulls.csv#P2")
            click("plotter-pull-R0/multi_gear_cruise_and_pulls.csv#P3")
            waitForTag("plotter-comparison-table", timeoutMs = 10_000)
            awaitText("PULL (2)", timeoutMs = 10_000)
            awaitText("Baseline", timeoutMs = 10_000)
            assertShows("whp")
        }
    }

    @Test
    fun `Virtual Dyno recalculates live for curb weight, drag Cd, tire size, final drive, individual gear ratio, and Imperial-Metric switch`() {
        val root = tempDir("mxt-plotter-dyno-physics")
        val car = openBlankS4Car(root, "Dyno Physics Tester")
        // Omit vfil_w so RPM + Gearing drives speed and every tire/gear/FD edit changes WHP directly!
        val csv = writeConstantWhpPullCsv(
            dir = root,
            name = "analytical_400whp_rpm_only.csv",
            targetWhp = 400.0,
            baroMbar = 1000.0,
            ambientC = 20.0,
            includeVss = false,
            includeAtmosphere = true,
        )
        projectFixture!!.logLibrary.import(car, 0, listOf(csv))

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            mountApp(nav, FakeFileChooser())

            click("rail-sub-Plotter")
            waitForTag("plotter-kpi-power", timeoutMs = 20_000)

            val baseWhp = parsePowerKpiValue()
            assertTrue(baseWhp in 388.0..415.0, "Baseline analytical 400 WHP pull should read ~400 WHP, got $baseWhp")

            // Open right-side Dyno Setup slide-over drawer
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)

            // 1. Increase Curb Weight (3594 -> 4300 lb) -> required acceleration force & WHP MUST jump up
            onNodeWithTag("plotter-curb-weight").performScrollTo().performTextReplacement("4300")
            waitForIdle()
            val heavierWhp = parsePowerKpiValue()
            assertTrue(heavierWhp > baseWhp + 50.0, "Heavier curb weight must raise WHP (> ${baseWhp + 50}), got $heavierWhp")

            // 2. Increase Drag Cd (0.31 -> 0.60) -> aerodynamic drag power & WHP MUST jump up further
            onNodeWithTag("plotter-drag-cd").performScrollTo().performTextReplacement("0.60")
            waitForIdle()
            val highDragWhp = parsePowerKpiValue()
            assertTrue(highDragWhp > heavierWhp + 15.0, "Higher drag Cd must raise WHP (> ${heavierWhp + 15}), got $highDragWhp")

            // 3. Larger Tire Size (225/45R17 -> 255/40R19 = 686.6 mm) -> higher road speed per RPM -> WHP jumps
            onNodeWithTag("plotter-tire-size").performScrollTo().performTextReplacement("255/40R19")
            waitForIdle()
            awaitText("27.0 in", timeoutMs = 10_000)
            val bigTireWhp = parsePowerKpiValue()
            assertTrue(bigTireWhp > highDragWhp + 40.0, "Larger tire diameter must raise WHP (> ${highDragWhp + 40}), got $bigTireWhp")

            // 4. Expand Gear ratios editor, set Taller Final Drive (4.111 -> 3.500) + taller G3 (1.231 -> 1.100)
            onNodeWithTag("plotter-gears-edit").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("plotter-final-drive").performScrollTo().performTextReplacement("3.500")
            onNodeWithTag("plotter-gear-ratio-3").performScrollTo().performTextReplacement("1.100")
            waitForIdle()
            awaitText("G3 overall ratio: 1.100 × 3.500 = 3.850:1", timeoutMs = 10_000)
            val tallGearWhp = parsePowerKpiValue()
            assertTrue(tallGearWhp > bigTireWhp + 100.0, "Taller final drive & G3 ratio must raise WHP, got $tallGearWhp")

            // 5. Imperial <-> Metric switch inside Readout converts whp/lb-ft -> wkw/nm cleanly
            onNodeWithTag("plotter-units-metric").performScrollTo().performClick()
            waitForIdle()
            awaitText("wkw", timeoutMs = 10_000)
            assertShows("nm")
            onNodeWithTag("plotter-units-imperial").performScrollTo().performClick()
            waitForIdle()
            awaitText("whp", timeoutMs = 10_000)
            click("plotter-setup-done")
        }
    }

    @Test
    fun `Dyno setup saves a field when it is left, keeps what is being typed, and reverts a refused value`() {
        val root = tempDir("mxt-plotter-dyno-fields")
        val car = openBlankS4Car(root, "Dyno Field Tester")
        val fx = projectFixture!!
        fun saved() = fx.store.cars.value.first { it.id == car.id }.setup.dynoProfile

        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            mountApp(NavigationState(), FakeFileChooser())
            click("rail-sub-Plotter")
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)
            fun text(tag: String) =
                onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            click("plotter-gears-edit")

            // "1" is a ratio a car can have, so the field must not rewrite it as 1.000 while it is being typed.
            onNodeWithTag("plotter-gear-ratio-3").performScrollTo().performTextReplacement("1")
            waitForIdle()
            assertEquals("1", text("plotter-gear-ratio-3"))
            assertNull(saved(), "a half-typed number was saved")

            onNodeWithTag("plotter-gear-ratio-3").performTextReplacement("12")
            onNodeWithTag("plotter-curb-weight").performScrollTo().performTextReplacement("4300")
            waitForIdle()
            assertEquals("1.231", text("plotter-gear-ratio-3"))

            // Closing the drawer finishes the field still being typed in.
            click("plotter-setup-done")
            waitForIdle()
            assertEquals(4300.0, saved()!!.curbWeightLb, 0.5)
            assertEquals(1.231, saved()!!.gearRatios[3])
        }
    }

    @Test
    fun `Arbitrary ET speed and RPM ranges compute exact times in UI including multi-gear shift continuation, add, and remove`() {
        val root = tempDir("mxt-plotter-ets")
        val car = openBlankS4Car(root, "ET Range Tester")
        val shiftCsv = writeMultiGearShiftCsv(root, "shift_3_to_4_60_130.csv")
        projectFixture!!.logLibrary.import(car, 0, listOf(shiftCsv))

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            mountApp(nav, FakeFileChooser())

            click("rail-sub-Plotter")
            waitForTag("plotter-et-results-bar", timeoutMs = 20_000)

            // Default 60–90 mph (30 mph @ 18 km/h/s = 2.68s) and multi-gear 60–130 mph (~7.8s across shift!) must render
            assertShows("60–90 mph")
            assertShows("60–130 mph")
            val barText = tagContent("plotter-et-results-bar")
            assertTrue(
                Regex("""60–90 mph\s+2\.6[0-9]|60–90 mph\s+2\.7[0-5]""").containsMatchIn(barText),
                "Expected ~2.68s 60–90 mph ET in bar, got: $barText"
            )

            // Open Dyno Setup drawer -> Times -> add custom 50–100 mph range
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)
            onNodeWithTag("plotter-et-add-toggle").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("plotter-et-start").performScrollTo().performTextReplacement("50")
            onNodeWithTag("plotter-et-end").performScrollTo().performTextReplacement("100")
            onNodeWithTag("plotter-et-add").performScrollTo().performClick()
            onNodeWithTag("plotter-et-chip-speed_mph_50_100").performScrollTo().assertIsDisplayed()
            awaitText("50–100 mph", timeoutMs = 10_000)

            // Switch unit pill to km/h and add custom 80–160 km/h range (exact 80 / 18 = 4.44s)
            onNodeWithTag("plotter-et-kind-SPEED_KMH").performScrollTo().performClick()
            onNodeWithTag("plotter-et-start").performScrollTo().performTextReplacement("80")
            onNodeWithTag("plotter-et-end").performScrollTo().performTextReplacement("160")
            onNodeWithTag("plotter-et-add").performScrollTo().performClick()
            onNodeWithTag("plotter-et-chip-speed_kmh_80_160").performScrollTo().assertIsDisplayed()
            awaitText("80–160 km/h", timeoutMs = 10_000)
            val barWithKmh = tagContent("plotter-et-results-bar")
            assertTrue(
                Regex("""80–160 km/h\s+4\.4[0-9]|80–160 km/h\s+4\.5[0-5]""").containsMatchIn(barWithKmh),
                "Expected ~4.44s 80–160 km/h ET in bar, got: $barWithKmh"
            )

            // Remove the custom 80–160 km/h range and verify chip disappears
            onNodeWithTag("plotter-et-remove-speed_kmh_80_160").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("plotter-et-chip-speed_kmh_80_160").fetchSemanticsNodes().isEmpty()
            }
            click("plotter-setup-done")
        }
    }

    @Test
    fun `SAE J1349 logged-data gating and Wheel-to-Crank conversion work live in UI with and without baro data`() {
        val root = tempDir("mxt-plotter-sae-crank")
        val car = openBlankS4Car(root, "SAE & Crank Tester")
        val withBaroCsv = writeConstantWhpPullCsv(
            dir = root,
            name = "a_altitude_with_baro.csv",
            targetWhp = 400.0,
            baroMbar = 835.0,
            ambientC = 32.0,
            includeVss = false,
            includeAtmosphere = true,
        )
        val noBaroCsv = writeConstantWhpPullCsv(
            dir = root,
            name = "b_missing_baro.csv",
            targetWhp = 400.0,
            baroMbar = 1013.25,
            ambientC = 20.0,
            includeVss = false,
            includeAtmosphere = false,
        )
        projectFixture!!.logLibrary.import(car, 0, listOf(withBaroCsv, noBaroCsv))

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            mountApp(nav, FakeFileChooser())

            click("rail-sub-Plotter")
            waitForTag("plotter-chart-container", timeoutMs = 20_000)

            // Select ONLY pull A (altitude baro present) directly from the Pulls panel
            click("plotter-pulls-clear")
            click("plotter-pull-R0/a_altitude_with_baro.csv#P1")
            waitForTag("plotter-kpi-power", timeoutMs = 15_000)

            val uncBaroWhp = parsePowerKpiValue()
            assertTrue(uncBaroWhp in 388.0..415.0, "Uncorrected altitude pull should be ~400 WHP, got $uncBaroWhp")

            // Open Dyno Setup drawer -> select SAE correction -> MUST lift log A to ~488 WHP (CF ~1.22x at 835 mbar / 32C)
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)
            click("plotter-corr-SAE_J1349")
            awaitText("SAE J1349", timeoutMs = 10_000)
            awaitText("Wheel · SAE · Imperial", timeoutMs = 10_000)
            val saeBaroWhp = parsePowerKpiValue()
            assertTrue(saeBaroWhp > uncBaroWhp + 70.0, "SAE J1349 at 835 mbar/32C must lift WHP (> ${uncBaroWhp + 70}), got $saeBaroWhp")

            // Wheel -> Crank conversion (20% drivetrain loss -> BHP = WHP / 0.80)
            click("plotter-basis-crank")
            awaitText("Crank · SAE · Imperial", timeoutMs = 10_000)
            val crank20 = parsePowerKpiValue()
            assertTrue(abs(crank20 - saeBaroWhp / 0.80) < 3.0, "20% loss Crank BHP should be ${saeBaroWhp / 0.80}, got $crank20")

            // Change drivetrain loss from 20% -> 15% -> BHP drops to WHP / 0.85
            onNodeWithTag("plotter-drivetrain-loss").performScrollTo().performTextReplacement("15")
            waitForIdle()
            val crank15 = parsePowerKpiValue()
            assertTrue(abs(crank15 - saeBaroWhp / 0.85) < 3.0, "15% loss Crank BHP should be ${saeBaroWhp / 0.85}, got $crank15")

            // Turn Crank back off -> close drawer -> select pull B (missing baro) while SAE J1349 is STILL ON!
            click("plotter-basis-wheel")
            click("plotter-setup-done")
            click("plotter-pulls-clear")
            click("plotter-pull-R0/b_missing_baro.csv#P1")
            waitForTag("plotter-kpi-power", timeoutMs = 15_000)

            // With requireLoggedDataForSae = ON (default), SAE MUST be skipped on missing_baro.csv!
            awaitText("SAE J1349 skipped", timeoutMs = 10_000)
            val skippedWhp = parsePowerKpiValue()
            assertTrue(skippedWhp in 388.0..415.0, "Missing-baro pull must stay uncorrected (~400 WHP), got $skippedWhp")

            // Open Dyno Setup -> disable logged-baro gating and enter manual fallback baro 850 mbar -> SAE applies manually!
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)
            onNodeWithTag("plotter-sae-require-logged").performScrollTo().performClick()
            onNodeWithTag("plotter-fallback-baro").performScrollTo().performTextReplacement("850")
            waitForIdle()
            val manualSaeWhp = parsePowerKpiValue()
            assertTrue(manualSaeWhp > skippedWhp + 55.0, "Manual SAE fallback at 850 mbar must lift WHP, got $manualSaeWhp")
            click("plotter-setup-done")
        }
    }

    @Test
    fun `Log Plotter loads real ME7 logs, edits dyno gearing and custom ETs, toggles Crank and SAE, and exports CSV and PNG`() {
        val logFixture = File("example/me7/logs/me7/log_typical_20190105_094614.csv")
        assertTrue(logFixture.isFile, "Expected bundled ME7 log fixture")

        val root = tempDir("mxt-plotter")
        val car = openBlankS4Car(root, "Plotter Tester")
        projectFixture!!.logLibrary.import(car, 0, listOf(logFixture))

        val csvOut = File(root, "exported_pulls.csv")
        val pngOut = File(root, "exported_dyno.png")
        val chooser = FakeFileChooser(saveAnswers = listOf(csvOut, pngOut))

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes, paint = true) {
            mountApp(nav, chooser)

            // Navigate via left rail "Plotter"
            click("rail-sub-Plotter")
            waitForTag("plotter-chart-container", timeoutMs = 20_000)

            val dynoNode = onNodeWithTag("plotter-chart-container").fetchSemanticsNode()
            val traceCount = dynoNode.config[MultiPaneTraceCountKey]
            assertTrue(traceCount >= 2, "Expected at least WHP + WTQ traces on Dyno preset, got $traceCount")

            val shotDir = File("build/reports/ui-verification-screenshots").apply { mkdirs() }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_pulls_1440x900_dark.png"))

            // Verify collapsible left data panel collapses to 44dp strip and expands back cleanly
            click("plotter-panel-toggle")
            waitForTag("plotter-data-panel-collapsed", timeoutMs = 5_000)
            click("plotter-panel-toggle")
            waitForTag("plotter-data-panel", timeoutMs = 5_000)

            // Switch through Boost, Fueling, Ignition, and back to Dyno view tabs
            click("plotter-preset-BOOST_SPOOL")
            click("plotter-preset-FUELING_AFR")
            click("plotter-preset-IGNITION_KNOCK")
            click("plotter-preset-DYNO")

            // Open right-side 380dp Dyno Setup slide-over drawer & capture screenshot!
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_setup_1440x900_dark.png"))

            // Toggle Crank + SAE/STD inside Dyno Setup drawer, edit Final Drive & G3, add 50–100 mph ET
            click("plotter-basis-crank")
            assertShows("bhp")
            click("plotter-corr-SAE_J1349")
            assertShows("SAE")
            click("plotter-corr-UNCORRECTED")
            click("plotter-basis-wheel")

            onNodeWithTag("plotter-gears-edit").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("plotter-final-drive").performScrollTo().performTextReplacement("3.889")
            onNodeWithTag("plotter-gear-ratio-3").performScrollTo().performTextReplacement("1.300")
            waitForIdle()

            onNodeWithTag("plotter-et-add-toggle").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("plotter-et-start").performScrollTo().performTextReplacement("50")
            onNodeWithTag("plotter-et-end").performScrollTo().performTextReplacement("100")
            onNodeWithTag("plotter-et-add").performScrollTo().performClick()
            onNodeWithTag("plotter-et-chip-speed_mph_50_100").performScrollTo().assertIsDisplayed()
            click("plotter-setup-done")

            // Export Summary CSV and Chart PNG via EXPORT menu
            click("plotter-export-menu")
            click("plotter-export-csv")
            waitUntil(timeoutMillis = 15_000) { csvOut.isFile && csvOut.length() > 20 }
            val csvText = csvOut.readText()
            assertTrue(csvText.contains("Peak_WHP"), "Exported CSV should contain Peak_WHP header: $csvText")
            assertTrue(csvText.contains("ET_50_100_mph_s"), "Exported CSV should include custom 50–100 mph ET column: $csvText")

            click("plotter-export-menu")
            click("plotter-export-png")
            waitUntil(timeoutMillis = 20_000) { pngOut.isFile && pngOut.length() > 1000 }
            val pngHeader = pngOut.readBytes().take(4)
            assertTrue(
                pngHeader == listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()),
                "Exported file must be a valid PNG"
            )

            // Verify RevisionLogs -> "Plot" jump link opens Plotter cleanly
            nav.openCarSection(CarSection.RevisionLogs(0))
            waitForIdle()
            onNodeWithTag("revision-log-plot-R0/${logFixture.name}").assertIsDisplayed().performClick()
            waitForTag("log-plotter-screen", timeoutMs = 10_000)
        }
    }

    @Test
    fun `Aggregate Sets compares 2_7T and 2_8T multi-log folders with shaded bands, raw pulls toggle, custom ETs, SAE toggle, Crank toggle, presets, and CSV export`() {
        val root = tempDir("mxt-plotter-agg")
        openBlankS4Car(root, "Aggregate Tester", importStockRev = false)

        // Generate 5 synthetic logs per engine cohort (2.7T @ ~420 WHP sea level vs 2.8T @ ~495 WHP @ 900 mbar)
        val dir27t = File(root, "logs_2_7t").apply { mkdirs() }
        val dir28t = File(root, "logs_2_8t").apply { mkdirs() }
        listOf(412.0, 418.0, 421.0, 425.0, 430.0).forEachIndexed { idx, hp ->
            writeSyntheticPull(dir27t, "s4_27t_$idx.csv", hp, baroMbar = 1005.0, ambientC = 20.0)
        }
        listOf(485.0, 492.0, 496.0, 502.0, 508.0).forEachIndexed { idx, hp ->
            writeSyntheticPull(dir28t, "s4_28t_$idx.csv", hp, baroMbar = 900.0, ambientC = 26.0)
        }

        val aggCsvOut = File(root, "aggregate_27t_vs_28t.csv")
        val chooser = FakeFileChooser(
            directoryAnswers = listOf(dir27t, dir28t),
            saveAnswers = listOf(aggCsvOut),
        )

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes, paint = true) {
            mountApp(nav, chooser)

            click("rail-sub-Plotter")
            waitForTag("log-plotter-screen", timeoutMs = 15_000)

            // Switch to Aggregate Sets mode via left-panel segmented pill
            click("plotter-mode-AGGREGATE_SETS")
            waitForTag("plotter-cohort-card-0", timeoutMs = 10_000)

            // Rename Set 0 -> 2.7T Engine and attach dir27t via Edit sources
            click("plotter-cohort-0-rename")
            onNodeWithTag("plotter-cohort-name-0").performTextReplacement("2.7T Engine")
            click("plotter-cohort-0-rename")
            click("plotter-cohort-0-edit-sources")
            onNodeWithTag("plotter-cohort-0-add-folder").performScrollTo().performClick()
            click("plotter-cohort-0-edit-sources")

            // Rename Set 1 -> 2.8T Engine and attach dir28t via Edit sources
            onNodeWithTag("plotter-cohort-1-rename").performScrollTo().performClick()
            onNodeWithTag("plotter-cohort-name-1").performScrollTo().performTextReplacement("2.8T Engine")
            onNodeWithTag("plotter-cohort-1-rename").performScrollTo().performClick()
            onNodeWithTag("plotter-cohort-1-edit-sources").performScrollTo().performClick()
            onNodeWithTag("plotter-cohort-1-add-folder").performScrollTo().performClick()
            onNodeWithTag("plotter-cohort-1-edit-sources").performScrollTo().performClick()
            waitForIdle()

            // Wait for asynchronous cohort loading & aggregation table to render both sets
            waitForTag("plotter-aggregate-table", timeoutMs = 20_000)
            awaitText("2.7T Engine", timeoutMs = 15_000)
            awaitText("2.8T Engine", timeoutMs = 15_000)
            awaitText("5 logs · 5 pulls used", timeoutMs = 15_000)
            assertShows("p < 0.001 · significant")
            assertShows("faster")
            assertShows("Locked while comparing sets")

            // Verify chart rendered mean traces across panes for both cohorts
            val meanTraceCount = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
            assertTrue(meanTraceCount >= 4, "Expected at least 4 mean traces across panes for 2 cohorts, got $meanTraceCount")

            // Capture screenshot of Aggregate Sets comparison
            val shotDir = File("build/reports/ui-verification-screenshots").apply { mkdirs() }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_sets_1440x900_dark.png"))

            // Toggle Every pull behind it ON -> trace count jumps to include individual member pull overlays
            click("plotter-show-individual-pulls")
            waitForIdle()
            val withRawTraceCount = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
            assertTrue(withRawTraceCount > meanTraceCount, "Raw pulls overlay should add individual traces ($withRawTraceCount vs $meanTraceCount)")
            click("plotter-show-individual-pulls")
            waitForIdle()

            // Toggle SAE J1349 & Crank via Dyno Setup drawer and verify logged-baro SAE coverage updates immediately
            click("plotter-setup-toggle")
            waitForTag("plotter-setup-drawer", timeoutMs = 10_000)
            click("plotter-corr-SAE_J1349")
            awaitText("SAE data 5/5", timeoutMs = 10_000)
            click("plotter-basis-crank")
            awaitText("Crank · SAE · Imperial", timeoutMs = 10_000)
            click("plotter-setup-done")

            // Switch view tabs in Aggregate mode
            click("plotter-preset-BOOST_SPOOL")
            click("plotter-preset-FUELING_AFR")
            click("plotter-preset-IGNITION_KNOCK")
            click("plotter-preset-DYNO")

            // Add a 3rd cohort via + Add set and verify card renders
            onNodeWithTag("plotter-add-cohort").performScrollTo().performClick()
            waitForTag("plotter-cohort-card-2", timeoutMs = 10_000)

            // Export Aggregate Comparison CSV via EXPORT menu and validate contents
            click("plotter-export-menu")
            click("plotter-export-csv")
            waitUntil(timeoutMillis = 15_000) { aggCsvOut.isFile && aggCsvOut.length() > 40 }
            val csvText = aggCsvOut.readText()
            assertTrue(csvText.contains("2.7T Engine"), "Aggregate CSV should contain 2.7T Engine: $csvText")
            assertTrue(csvText.contains("2.8T Engine"), "Aggregate CSV should contain 2.8T Engine: $csvText")
            assertTrue(csvText.contains("Mean_WHP"), "Aggregate CSV should contain Mean_WHP: $csvText")
            assertTrue(csvText.contains("ET_60_90_mph_Mean_s"), "Aggregate CSV should contain 60–90 mph ET stats: $csvText")
        }
    }

    @Test
    fun `MED17 dropdown toggles a late wheel speed channel in a 205-column DS1 log`() {
        val log = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        assertTrue(log.isFile, "Missing MED17 DS1 log fixture")
        val store = firstStart()
        val car = store.createCarWithoutBin(
            customerId = store.addCustomer("DS1 plotter").id, name = "RS3",
            family = EcuPlatform.MED17, workingBin = null, definitions = CarDefinitions(),
            profileName = null, partNumber = null,
        )
        val fixture = projectFixture!!
        fixture.logLibrary.import(car, RevisionLogStore.UNASSIGNED_REVISION, listOf(log))
        fixture.controller.openCar(car.id)
        app(FakeFileChooser()) {
            click("rail-sub-Plotter")
            click("plotter-mode-FULL_LOG")
            click("plotter-channel-dropdown")
            val filter = "plotter-channel-dropdown-filter"
            waitForTag(filter)
            onNodeWithTag(filter).performTextReplacement("VehV_vWhlRrR")
            // DS1 includes the measurement description in the channel ID.
            val wheel = SemanticsMatcher("right rear wheel speed in the dropdown") {
                val tag = it.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
                tag.startsWith("plotter-channel-dropdown-item-") && tag.contains("VehV_vWhlRrR")
            }
            waitUntil(timeoutMillis = WAIT_MS) { onAllNodes(wheel).fetchSemanticsNodes().isNotEmpty() }
            onNode(wheel).assertIsOff().performClick()
            onNode(wheel).assertIsOn()
        }
    }

    @Test
    fun `Categorized checkbox spinners, command-bar channel dropdown, X-axis channel picker, and extra panes plot ALL logged ME7 parameters`() {
        val me7Fixture = File("example/me7/logs/me7/log_typical_20190105_094614.csv")
        assertTrue(me7Fixture.isFile, "Missing ME7 log fixture")

        val root = tempDir("mxt-plotter-all-params")
        val car = openBlankS4Car(root, "All-Params Tester")
        projectFixture!!.logLibrary.import(car, 0, listOf(me7Fixture))

        val nav = NavigationState()
        runReplayUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes, paint = true) {
            mountApp(nav, FakeFileChooser())

            click("rail-sub-Plotter")
            waitForTag("plotter-chart-container", timeoutMs = 20_000)
            waitForTag("plotter-pane-header-2", timeoutMs = 15_000)

            val shotDir = File("build/reports/ui-verification-screenshots").apply { mkdirs() }
            val initialTraces = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]

            // 1. Open Pane 3 Right axis two-column channel picker, select Ignition & knock, expand dwkrz_1–6 cylinder family!
            click("plotter-axis-spinner-p2-R")
            waitForTag("plotter-picker-popup", timeoutMs = 10_000)
            click("plotter-picker-cat-IGNITION_KNOCK")
            waitForTag("plotter-picker-fam-expand-dwkrz", timeoutMs = 10_000)
            click("plotter-picker-fam-expand-dwkrz")
            waitForTag("plotter-picker-item-dwkrz_1", timeoutMs = 10_000)

            // Capture screenshot of open two-column Channel Picker with expanded cylinder family & sparklines!
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_picker_1440x900_dark.png"))

            // Filter inside picker to rkrn_w_1–6 cylinder family, toggle all 6 on, and close -> edited indicator + Reset appear
            onNodeWithTag("plotter-picker-search").performTextReplacement("rkrn")
            waitForTag("plotter-picker-fam-rkrn_w", timeoutMs = 10_000)
            click("plotter-picker-fam-rkrn_w")
            click("plotter-picker-done")
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("plotter-picker-popup").fetchSemanticsNodes().isEmpty()
            }
            waitForTag("plotter-reset-view", timeoutMs = 10_000)

            val afterPickerTraces = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
            assertTrue(
                afterPickerTraces >= initialTraces + 6,
                "Checking rkrn_w family (6 cyls) via two-column picker must add 6 traces ($afterPickerTraces vs $initialTraces)"
            )

            // 2. Command-bar channel dropdown: categorized checkbox list, filter, and live `Add to` Auto-by-unit matrix!
            click("plotter-channel-dropdown")
            waitForTag("plotter-channel-dropdown-popup", timeoutMs = 10_000)
            waitForTag("plotter-target-auto", timeoutMs = 5_000)
            waitForTag("plotter-target-p0-R", timeoutMs = 5_000)

            // Unfiltered, the dropdown lists the whole catalog under category headers, each channel with a checkbox
            val categoryHeaders = SemanticsMatcher("category header") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("plotter-channel-dropdown-cat-") == true
            }
            val channelRows = SemanticsMatcher("channel row") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("plotter-channel-dropdown-item-") == true
            }
            waitUntil(timeoutMillis = 10_000) { onAllNodes(categoryHeaders).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(onAllNodes(channelRows).fetchSemanticsNodes().size > 1, "Unfiltered dropdown must list the catalog's channels")
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_channel_dropdown_1440x900_dark.png"))

            // Filter narrows the categorized list down to the matching channel under its category
            onNodeWithTag("plotter-channel-dropdown-filter").performTextReplacement("mshfm_w")
            waitForTag("plotter-channel-dropdown-item-mshfm_w", timeoutMs = 10_000)
            waitForTag("plotter-channel-dropdown-cat-LOAD_AIRFLOW", timeoutMs = 5_000)
            onNodeWithTag("plotter-channel-dropdown-item-mshfm_w").assertIsOff()
            ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_channel_dropdown_filtered_1440x900_dark.png"))

            click("plotter-channel-dropdown-item-mshfm_w")
            onNodeWithTag("plotter-channel-dropdown-item-mshfm_w").assertIsOn()
            click("plotter-channel-dropdown-close")
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("plotter-channel-dropdown-popup").fetchSemanticsNodes().isEmpty()
            }

            val afterDropdownTraces = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
            assertTrue(
                afterDropdownTraces > afterPickerTraces,
                "Checking mshfm_w via the command-bar channel dropdown must auto-route and plot it ($afterDropdownTraces vs $afterPickerTraces)"
            )

            // Unchecking it in the dropdown takes it off the plot again
            click("plotter-channel-dropdown")
            waitForTag("plotter-channel-dropdown-popup", timeoutMs = 10_000)
            onNodeWithTag("plotter-channel-dropdown-filter").performTextReplacement("mshfm_w")
            waitForTag("plotter-channel-dropdown-item-mshfm_w", timeoutMs = 10_000)
            onNodeWithTag("plotter-channel-dropdown-item-mshfm_w").assertIsOn()
            click("plotter-channel-dropdown-item-mshfm_w")
            onNodeWithTag("plotter-channel-dropdown-item-mshfm_w").assertIsOff()
            onNodeWithTag("plotter-channel-dropdown-filter").performKeyInput { pressKey(Key.Escape) }
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("plotter-channel-dropdown-popup").fetchSemanticsNodes().isEmpty()
            }
            val afterUncheckTraces = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
            assertTrue(
                afterUncheckTraces < afterDropdownTraces,
                "Unchecking mshfm_w in the channel dropdown must remove its trace ($afterUncheckTraces vs $afterDropdownTraces)"
            )

            // Reset view restores clean 3-pane preset
            click("plotter-reset-view")
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("plotter-reset-view").fetchSemanticsNodes().isEmpty()
            }

            // 3. Switch X-axis via centered Footer X-Axis spinner to a raw logged parameter (uhfm_w MAF voltage!)
            click("plotter-xaxis-spinner")
            waitForTag("plotter-xaxis-popup", timeoutMs = 10_000)
            onNodeWithTag("plotter-xaxis-search").performTextReplacement("uhfm")
            waitForIdle()
            click("plotter-xaxis-ch-uhfm_w")
            waitUntil(timeoutMillis = 10_000) {
                onAllNodesWithTag("plotter-xaxis-popup").fetchSemanticsNodes().isEmpty()
            }
            assertShows("uhfm_w")
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun openBlankS4Car(root: File, customerName: String, importStockRev: Boolean = true): data.project.Car {
        val store = firstStart(File(root, "store"))
        val customer = store.addCustomer(customerName)
        val car = store.createCarWithoutBin(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = "8D0907551M",
        )
        if (importStockRev) {
            val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
            store.importRevision(car.id, stockBin, name = "Stock", flashedOn = null, onTheCar = true)
        }
        val refreshed = store.cars.value.first { it.id == car.id }
        projectFixture!!.controller.openCar(refreshed.id)
        return refreshed
    }

    private fun SkikoComposeUiTest.mountApp(nav: NavigationState, chooser: FakeFileChooser) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        setContent {
            active.ProvideKoin {
                MxTTheme {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        MxTApp(nav)
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun SkikoComposeUiTest.tagContent(tag: String): String {
        val node = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val out = mutableListOf<String>()
        fun walk(n: androidx.compose.ui.semantics.SemanticsNode) {
            n.config.getOrNull(SemanticsProperties.Text)?.forEach { out += it.text }
            n.children.forEach(::walk)
        }
        walk(node)
        return out.joinToString(" ")
    }

    private fun SkikoComposeUiTest.parsePowerKpiValue(): Double {
        val text = tagContent("plotter-kpi-power")
        val match = Regex("""(\d+(?:\.\d+)?)\s*(?:whp|bhp|wkw|kw)""", RegexOption.IGNORE_CASE).find(text)
            ?: error("Could not find power value in plotter-kpi-power text: \"$text\"")
        return match.groupValues[1].toDouble()
    }

    private fun writeMe7LoggerPullCsv(
        dir: File,
        name: String,
        targetWhp: Double,
        baroMbar: Double,
        ambientC: Double,
        gear: Int,
    ): File {
        val profile = VehicleDynoProfile.B5_S4
        val ratio = profile.totalRatioForGear(gear)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val effMass = profile.totalMassKg * profile.rotatingInertiaFactor
        val airDensity = (baroMbar * 100.0) / (287.058 * (ambientC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * profile.totalMassKg * 9.80665
        var v = (2400.0 / (60.0 * ratio)) * circM
        var t = 0.0
        val sb = StringBuilder()
        sb.appendLine("Logfile created by ME7-Logger v1.20")
        sb.appendLine("PartNumber  = 8D0907551M")
        sb.appendLine("TimeStamp,nmot,wdkba,rl_w,pvdks_w,plsol_w,pus_w,tumg_w,gangi,vfil_w,zwout,dwkrz_1,ldtvm,tmot")
        sb.appendLine("sec,rpm,%,%,mbar,mbar,mbar,C,gear,km/h,deg,deg,%,C")
        sb.appendLine("\"TIME\",\"EngineSpeed\",\"ThrottleAngle\",\"Load\",\"BoostActual\",\"BoostRequested\",\"Baro\",\"Ambient\",\"Gear\",\"Speed\",\"Timing\",\"Knock1\",\"WGDC\",\"Coolant\"")
        for (step in 0 until 240) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 6900.0) break
            val spool = ((rpm - 2100.0) / 1700.0).coerceIn(0.38, 1.0)
            val norm = (rpm - 6200.0) / 2600.0
            val whpAtRpm = targetWhp * spool * (1.0 - 0.14 * norm * norm).coerceAtLeast(0.45)
            val watts = whpAtRpm * 745.699872
            sb.appendLine(
                String.format(
                    Locale.ROOT,
                    "%.3f,%.1f,99.6,185.0,2450.0,2450.0,%.1f,%.1f,%d,%.2f,14.5,0.0,78.0,90.0",
                    t, rpm, baroMbar, ambientC, gear, v * 3.6
                )
            )
            val a = (watts / v.coerceAtLeast(1.0) - aeroK * v * v - rollF) / effMass
            v += a * 0.05
            t += 0.05
        }
        return File(dir, name).apply { writeText(sb.toString()) }
    }

    private fun writeMultiPullWithCruiseCsv(dir: File, name: String): File {
        val profile = VehicleDynoProfile.B5_S4
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val effMass = profile.totalMassKg * profile.rotatingInertiaFactor
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,gangi,vfil_w,zwout,dwkrz_1,lamsoni_w")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,gear,km/h,deg,deg,lambda")
        var t = 0.0

        // 1. Steady cruise (wdkba = 28%) — MUST produce zero WOT pulls
        repeat(40) {
            sb.appendLine(String.format(Locale.ROOT, "%.3f,2800.0,28.0,950.0,950.0,1000.0,4,95.0,28.0,0.0,1.00", t))
            t += 0.05
        }

        fun emitPull(gear: Int, startRpm: Double, endRpm: Double, whp: Double) {
            val ratio = profile.totalRatioForGear(gear)!!
            val watts = whp * 745.699872
            var v = (startRpm / (60.0 * ratio)) * circM
            for (step in 0 until 220) {
                val rpm = (v / circM) * 60.0 * ratio
                if (rpm > endRpm) break
                sb.appendLine(String.format(Locale.ROOT, "%.3f,%.1f,99.5,2450.0,2450.0,1000.0,%d,%.2f,13.5,0.0,0.82", t, rpm, gear, v * 3.6))
                val a = (watts / v.coerceAtLeast(1.0)) / effMass
                v += a * 0.05
                t += 0.05
            }
            repeat(12) {
                sb.appendLine(String.format(Locale.ROOT, "%.3f,2600.0,10.0,650.0,650.0,1000.0,%d,60.0,22.0,0.0,1.00", t, gear))
                t += 0.05
            }
        }

        // 2. Short partial G2 pull (3000 -> 4300 RPM: classified SHORT/INCOMPLETE)
        emitPull(gear = 2, startRpm = 3000.0, endRpm = 4300.0, whp = 360.0)
        // 3. Full GOOD G3 pull (~400 WHP)
        emitPull(gear = 3, startRpm = 2500.0, endRpm = 7000.0, whp = 400.0)
        // 4. Full GOOD G4 pull (~445 WHP)
        emitPull(gear = 4, startRpm = 2600.0, endRpm = 6900.0, whp = 445.0)

        return File(dir, name).apply { writeText(sb.toString()) }
    }

    private fun writeConstantWhpPullCsv(
        dir: File,
        name: String,
        targetWhp: Double,
        baroMbar: Double,
        ambientC: Double,
        includeVss: Boolean,
        includeAtmosphere: Boolean,
    ): File {
        val profile = VehicleDynoProfile.B5_S4
        val ratio = profile.totalRatioForGear(3)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val effMass = profile.totalMassKg * profile.rotatingInertiaFactor
        val airDensity = (baroMbar * 100.0) / (287.058 * (ambientC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * profile.totalMassKg * 9.80665
        val targetWatts = targetWhp * 745.699872
        val dt = 0.05
        var v = (2500.0 / (60.0 * ratio)) * circM
        var t = 0.0

        val cols = mutableListOf("TimeStamp", "nmot", "wdkba", "pvdks_w", "plsol", "gangi", "zwout", "dwkrz_1", "lamsoni_w")
        val units = mutableListOf("sec", "rpm", "%", "mbar", "mbar", "gear", "deg", "deg", "lambda")
        if (includeAtmosphere) {
            cols += listOf("pus_w", "tumg_w")
            units += listOf("mbar", "C")
        }
        if (includeVss) {
            cols += "vfil_w"
            units += "km/h"
        }

        val sb = StringBuilder()
        sb.appendLine(cols.joinToString(","))
        sb.appendLine(units.joinToString(","))
        for (step in 0 until 240) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 7000.0) break
            val vals = mutableListOf(
                String.format(Locale.ROOT, "%.3f", t),
                String.format(Locale.ROOT, "%.1f", rpm),
                "99.6", "2450.0", "2450.0", "3", "14.0", "0.0", "0.82",
            )
            if (includeAtmosphere) {
                vals += String.format(Locale.ROOT, "%.1f", baroMbar)
                vals += String.format(Locale.ROOT, "%.1f", ambientC)
            }
            if (includeVss) {
                vals += String.format(Locale.ROOT, "%.2f", v * 3.6)
            }
            sb.appendLine(vals.joinToString(","))
            fun accel(vel: Double): Double = (targetWatts / vel.coerceAtLeast(1.0) - aeroK * vel * vel - rollF) / effMass
            val k1 = accel(v)
            val k2 = accel(v + 0.5 * dt * k1)
            val k3 = accel(v + 0.5 * dt * k2)
            val k4 = accel(v + dt * k3)
            v += (dt / 6.0) * (k1 + 2.0 * k2 + 2.0 * k3 + k4)
            t += dt
        }
        return File(dir, name).apply { writeText(sb.toString()) }
    }

    private fun writeMultiGearShiftCsv(dir: File, name: String): File {
        val profile = VehicleDynoProfile.B5_S4
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val r3 = profile.totalRatioForGear(3)!!
        val r4 = profile.totalRatioForGear(4)!!
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,gangi,vfil_w,zwout,dwkrz_1")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,gear,km/h,deg,deg")
        var t = 0.0
        var vKmh = 72.0
        while (vKmh <= 162.0) {
            val rpm = ((vKmh / 3.6) / circM) * 60.0 * r3
            sb.appendLine(String.format(Locale.ROOT, "%.3f,%.1f,99.5,2450.0,2450.0,1000.0,3,%.2f,14.0,0.0", t, rpm, vKmh))
            vKmh += 18.0 * 0.05
            t += 0.05
        }
        repeat(5) {
            val rpm = ((vKmh / 3.6) / circM) * 60.0 * r4
            sb.appendLine(String.format(Locale.ROOT, "%.3f,%.1f,12.0,900.0,900.0,1000.0,4,%.2f,22.0,0.0", t, rpm, vKmh))
            t += 0.05
        }
        while (vKmh <= 225.0) {
            val rpm = ((vKmh / 3.6) / circM) * 60.0 * r4
            sb.appendLine(String.format(Locale.ROOT, "%.3f,%.1f,99.5,2450.0,2450.0,1000.0,4,%.2f,14.0,0.0", t, rpm, vKmh))
            vKmh += 12.0 * 0.05
            t += 0.05
        }
        return File(dir, name).apply { writeText(sb.toString()) }
    }

    private fun writeSyntheticPull(dir: File, name: String, targetWhp: Double, baroMbar: Double, ambientC: Double) {
        val profile = VehicleDynoProfile.B5_S4
        val ratio = profile.totalRatioForGear(3)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val effMass = profile.totalMassKg * profile.rotatingInertiaFactor
        val airDensity = (baroMbar * 100.0) / (287.058 * (ambientC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * profile.totalMassKg * 9.80665
        var v = (2500.0 / (60.0 * ratio)) * circM
        var t = 0.0
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,tumg_w,gangi,vfil_w,zwout,dwkrz_1,lamsoni_w")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,C,gear,km/h,deg,deg,lambda")
        for (step in 0 until 260) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 7000.0) break
            // Realistic twin-turbo V6 power shape: spools smoothly 2500->4000, peaks near 6200 RPM at targetWhp
            val spool = ((rpm - 2100.0) / 1800.0).coerceIn(0.35, 1.0)
            val norm = (rpm - 6200.0) / 2600.0
            val whpAtRpm = targetWhp * spool * (1.0 - 0.14 * norm * norm).coerceAtLeast(0.45)
            val watts = whpAtRpm * 745.699872
            sb.appendLine(
                String.format(
                    Locale.ROOT,
                    "%.3f,%.1f,99.6,2450.0,2450.0,%.1f,%.1f,3,%.2f,14.0,0.0,0.82",
                    t, rpm, baroMbar, ambientC, v * 3.6
                )
            )
            val a = (watts / v.coerceAtLeast(1.0) - aeroK * v * v - rollF) / effMass
            v += a * 0.05
            t += 0.05
        }
        File(dir, name).writeText(sb.toString())
    }
}
