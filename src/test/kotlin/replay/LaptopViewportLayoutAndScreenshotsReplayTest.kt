package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import kotlin.test.assertEquals
import ui.components.FileChooser
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import kotlin.time.Duration.Companion.minutes
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.RevisionLogsInteractions.importOnTool
import replay.TunerSession404e.allTexts
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue
import support.runReplayUiTest

/**
 * Round 3C: Realistic laptop viewport (`1280x800`) layout sanity & visual verification screenshots
 * across EVERY ME7 and MED17 workflow screen (populated with real BINs, XDFs, and logs).
 *
 * Catches UI issues that large-window semantics-only tests miss:
 *  - Vertically crushed / clipped text fields (like the old clipped Polynomial Degree field)
 *  - Zero-size or horizontally squished buttons
 *  - Overflowing/unreadable write-target notes
 *  - Saves PNG screenshots into `build/reports/ui-verification-screenshots/` (or `$MXT_SCREENSHOT_DIR`)
 *    for direct visual inspection prior to release.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class LaptopViewportLayoutAndScreenshotsReplayTest : ProjectReplayTest() {

    private companion object {
        val LAPTOP_WINDOW = Size(1280f, 800f)
        val DESKTOP_WINDOW = Size(1440f, 900f)
        val PROJECT_ROOT = File(System.getProperty("user.dir"))
        val SCREENSHOT_DIR: File
            get() = File(
                System.getenv("MXT_SCREENSHOT_DIR")
                    ?: File(PROJECT_ROOT, "build/reports/ui-verification-screenshots").absolutePath
            )
    }

    private fun prepareMe7CarFiles(prefix: String): File {
        val dir = tempDir(prefix)
        val bin = File(dir, "8D0907551M-0002.bin")
        val xdf = File(dir, "8D0907551M-20190711.xdf")
        File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin").copyTo(bin)
        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").copyTo(xdf)
        return bin
    }

    private fun prepareMed17CarFiles(prefix: String): File {
        val dir = tempDir(prefix)
        val bin = File(dir, "MED17_1_62_STOCK.bin")
        val xdf = File(dir, "404E_normal.xdf")
        PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(bin)
        PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(xdf)
        return bin
    }

    private fun themedApp(
        chooser: FileChooser,
        window: Size = LAPTOP_WINDOW,
        darkTheme: Boolean = true,
        test: SkikoComposeUiTest.() -> Unit
    ) {
        val active = projectFixture ?: ReplayHarness.currentFixture()
        val navState = NavigationState()
        runReplayUiTest(size = window, testTimeout = 10.minutes, paint = true) {
            setContent {
                active.ProvideKoin {
                    MxTTheme(darkTheme = darkTheme) {
                        CompositionLocalProvider(LocalFileChooser provides chooser) { MxTApp(navState) }
                    }
                }
            }
            waitForIdle()
            test()
        }
    }

    private fun SkikoComposeUiTest.assertTableUncollapsed(tableRootTag: String, screenId: String) {
        waitForTag(tableRootTag)
        val node = onNodeWithTag(tableRootTag).fetchSemanticsNode()
        assertTrue(
            node.size.height >= 180,
            "[$screenId] Table '$tableRootTag' collapsed to height=${node.size.height}px at 1280x800"
        )
    }

    private fun SkikoComposeUiTest.createDraftAndWait() {
        waitForTag("draft-create")
        click("draft-create")
        waitForTag("draft-finish")
    }

    private fun SkikoComposeUiTest.captureAndAudit(screenId: String) {
        waitForIdle()
        // 1. No NaN / Infinity / raw JVM errors visible
        val texts = allTexts()
        for (badToken in listOf("NaN", "Infinity", "empty String", "For input string")) {
            val hit = texts.firstOrNull { it.contains(badToken) }
            assertTrue(hit == null, "[$screenId] Found forbidden text '$badToken' in '$hit'")
        }

        // 2. Visible editable TextFields must not be crushed vertically or horizontally
        val textFields = onAllNodes(hasSetTextAction()).fetchSemanticsNodes()
        for (node in textFields) {
            val b = node.boundsInRoot
            if (b.width <= 0f || b.height <= 0f) continue // scrolled out of viewport
            val w = node.size.width
            val h = node.size.height
            assertTrue(
                w >= 36 && h >= 28,
                "[$screenId] Crushed TextField size=${w}x${h} at $b (tag=${node.config.getOrNull(SemanticsProperties.TestTag)}, text=${node.config.getOrNull(SemanticsProperties.Text)})"
            )
        }

        // 3. Visible Buttons must have sensible non-collapsed laid-out size
        val buttons = onAllNodes(hasClickAction()).fetchSemanticsNodes()
            .filter { it.config.getOrNull(SemanticsProperties.Role) == Role.Button }
        for (btn in buttons) {
            val b = btn.boundsInRoot
            if (b.width <= 0f || b.height <= 0f) continue
            val w = btn.size.width
            val h = btn.size.height
            assertTrue(
                w >= 20 && h >= 20,
                "[$screenId] Collapsed Button size=${w}x${h} at $b (tag=${btn.config.getOrNull(SemanticsProperties.TestTag)}, text=${btn.config.getOrNull(SemanticsProperties.Text)})"
            )
        }

        // 4. Write-target reason (when visible) must stay readable (not wrapped to 1 char/line)
        val reasons = onAllNodesWithTag("write-target-reason").fetchSemanticsNodes()
        for (note in reasons) {
            val b = note.boundsInRoot
            if (b.width <= 0f || b.height <= 0f) continue
            assertTrue(
                note.size.width >= 90 && note.size.height <= 48,
                "[$screenId] Unreadable write-target-reason size=${note.size.width}x${note.size.height} at $b"
            )
        }

        // 5. Save PNG screenshot for visual inspection
        val outDir = SCREENSHOT_DIR
        outDir.mkdirs()
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(outDir, "$screenId.png"))
    }

    @Test
    fun `ME7 workflow screens pass 1280x800 laptop layout audit and capture visual verification screenshots`() {
        val bin = prepareMe7CarFiles("mxt-r3-layout-me7-car")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200825_141742.csv")
        val olMe7Log = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20181230_101420.csv")
        val olAfrLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")
        val ldrLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        val storeRoot = tempDir("mxt-r3-layout-me7-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        themedApp(chooser, window = LAPTOP_WINDOW) {
            addCustomer("LayoutCustomer")
            createCar(chooser, bin, "2000 Audi S4 (ME7)")
            val markBtn = onNodeWithTag("revision-mark-0").fetchSemanticsNode()
            assertTrue(
                markBtn.size.width >= 165,
                "Revisions 'Mark on the car' button too narrow (${markBtn.size.width}px) and will truncate!"
            )
            captureAndAudit("me7_01_revisions_readonly")

            createDraftAndWait()
            captureAndAudit("me7_02_revisions_draft")

            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null
            }
            captureAndAudit("me7_03_setup")

            openStep(CalibrationStepId.INJECTORS)
            captureAndAudit("me7_04_fueling_krkte")
            click("fueling-tab-tvub")
            captureAndAudit("me7_04b_fueling_tvub")
            click("fueling-tab-temin")
            captureAndAudit("me7_04d_fueling_temin")
            click("fueling-tab-fkkvs")
            captureAndAudit("me7_04c_fueling_fkkvs")

            openStep(CalibrationStepId.CLOSED_LOOP)
            importOnTool(chooser, listOf(clLog), revision = 0)
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("cl-tab-1") && runCatching {
                    assertEnabled("cl-tab-1", true); true
                }.getOrDefault(false)
            }
            captureAndAudit("me7_05_closed_loop_logs")
            click("cl-tab-1")
            captureAndAudit("me7_06_closed_loop_correction")

            openStep(CalibrationStepId.OPEN_LOOP)
            importOnTool(chooser, listOf(olMe7Log), revision = 0)
            importOnTool(chooser, listOf(olAfrLog), revision = 0, prefix = "tool-logs-afr")
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("ol-tab-1") && runCatching {
                    assertEnabled("ol-tab-1", true); true
                }.getOrDefault(false)
            }
            click("ol-tab-2")
            captureAndAudit("me7_07_open_loop_logs")
            click("ol-log-tab-2")
            waitUntil(timeoutMillis = WAIT_MS) { exists("ol-align-status") }
            captureAndAudit("me7_07b_open_loop_alignment")

            openStep(CalibrationStepId.BOOST_REQUEST)
            captureAndAudit("me7_08_plsol")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            assertTableUncollapsed("kfmiop-output-root", "me7_09_kfmiop")
            captureAndAudit("me7_09_kfmiop")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
            assertTableUncollapsed("kfmirl-calculated-root", "me7_10_kfmirl")
            captureAndAudit("me7_10_kfmirl")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            assertTableUncollapsed("kfzwop-calculated-root", "me7_11_kfzwop")
            captureAndAudit("me7_11_kfzwop")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            assertTableUncollapsed("kfzw-calculated-root", "me7_12_kfzw")
            captureAndAudit("me7_12_kfzw")
            onNodeWithTag("torque-timing-pill-knock").performScrollTo()
            click("torque-timing-pill-knock")
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("kfzw-knock-summary") || exists("kfzw-knock-empty")
            }
            captureAndAudit("me7_12b_kfzw_knock_overlay")

            openStep(CalibrationStepId.THROTTLE_HANDOFF)
            waitUntil(timeoutMillis = WAIT_MS) {
                allTexts().none { it.contains("Loading logs", ignoreCase = true) }
            }
            captureAndAudit("me7_13_kfvpdksd")

            openStep(CalibrationStepId.ALPHA_N)
            captureAndAudit("me7_14_wdkugdn")

            openStep(CalibrationStepId.BOOST_CONTROL)
            importOnTool(chooser, listOf(ldrLog), revision = 0)
            waitForTag("ldrpid-nonlinear-root", timeoutMs = WAIT_MS)
            captureAndAudit("me7_15_ldrpid_boost")
            click("ldrpid-view-2")
            waitForTag("ldrpid-kfldimx-calculated-root", timeoutMs = WAIT_MS)
            onNodeWithTag("ldrpid-kfldimx-calculated-root").performScrollTo()
            assertTableUncollapsed("ldrpid-kfldimx-calculated-root", "me7_16_ldrpid_kfldimx")
            captureAndAudit("me7_16_ldrpid_kfldimx")

            openStep(CalibrationStepId.INTAKE_TEMP)
            waitForTag("iat-target-root", timeoutMs = WAIT_MS)
            onNodeWithTag("iat-target-root").performScrollTo()
            assertTableUncollapsed("iat-target-root", "me7_23_intake_temp")
            // The two tables stand side by side under their titles, and each map's write button stays on one line.
            val titles = listOf("Logged load (%)", "Load to ask for (%, editable)").map { onNode(hasText(it)).fetchSemanticsNode().boundsInRoot }
            assertEquals(titles[0].top, titles[1].top)
            assertTrue(titles[0].right <= titles[1].left, "the titles $titles overlap")
            val writeBtn = onNode(hasText("Write KFTARX to Rev. 1") and hasClickAction()).performScrollTo().fetchSemanticsNode().boundsInRoot
            assertTrue(writeBtn.width > writeBtn.height, "the KFTARX write button is squeezed to $writeBtn")
            captureAndAudit("me7_23_intake_temp")

            openStep(CalibrationStepId.MAP_SENSOR)
            waitForTag("map-wizard-result", timeoutMs = WAIT_MS)
            captureAndAudit("me7_19_me7_maps_sensor")

            openStep(CalibrationStepId.VE_MODEL)
            waitForTag("vemodel-write-band", timeoutMs = WAIT_MS)
            captureAndAudit("me7_22_ve_model")

            openLimitMaps()
            click("me7-maps-tab-protection")
            waitForTag("me7-prot-write-band", timeoutMs = WAIT_MS)
            captureAndAudit("me7_20_me7_maps_protection")
            click("me7-maps-tab-fueling")
            waitForTag("me7-fuelmap-write-band", timeoutMs = WAIT_MS)
            captureAndAudit("me7_21_me7_maps_fueling")

            openStep(CalibrationStepId.SIGNAL_CHAIN)
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFLDRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFLDIMX) != null &&
                    exists("sc-headline")
            }
            captureAndAudit("me7_17_signal_chain")

            openSection("Simulate")
            waitForTag("sim-plant-status", timeoutMs = WAIT_MS)
            captureAndAudit("me7_22_simulate")

            openSection("Tools")
            openView("Axis Rescaler")
            captureAndAudit("me7_18_tools_axis_rescaler")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 workflow screens pass 1280x800 laptop layout audit and capture visual verification screenshots`() {
        val bin = prepareMed17CarFiles("mxt-r3-layout-med17-car")
        val ftLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        val ldrLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")
        val storeRoot = tempDir("mxt-r3-layout-med17-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        themedApp(chooser, window = LAPTOP_WINDOW) {
            addCustomer("LayoutCustomer")
            createCar(chooser, bin, "Audi RS3 (MED17)", chooseProfileOption = 0)
            captureAndAudit("med17_01_revisions_readonly")

            createDraftAndWait()

            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.RKW) != null
            }
            captureAndAudit("med17_02_setup")

            openStep(CalibrationStepId.INJECTORS)
            captureAndAudit("med17_03_fueling_krkate")
            showInjectorsView("direct")
            captureAndAudit("med17_03b_injectors_direct")
            showInjectorsView("dead-time")
            captureAndAudit("med17_04_injectors_dead_time")

            openStep(CalibrationStepId.PFI_SHARE)
            onNodeWithTag("tool-logs-label").assertTextEquals("No logs yet")
            captureAndAudit("med17_05_pfi_share")

            openStep(CalibrationStepId.FUEL_TRIM)
            assertTrue(onAllNodes(hasText("No logs", substring = true)).fetchSemanticsNodes().isNotEmpty())
            captureAndAudit("med17_06_fuel_trim_empty")
            onNodeWithTag("tool-logs-import").performScrollTo()
            importOnTool(chooser, listOf(ftLog, ldrLog), revision = 0)
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("fuel-trim-status") && text("fuel-trim-status").contains("Loaded", ignoreCase = true)
            }
            captureAndAudit("med17_06_fuel_trim_loaded")

            openStep(CalibrationStepId.BOOST_REQUEST)
            captureAndAudit("med17_07_plsol")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIOP")
            captureAndAudit("med17_08_kflmiop")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFLMIRL")
            captureAndAudit("med17_09_kflmirl")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
            captureAndAudit("med17_10_kfzwop")

            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            captureAndAudit("med17_11_kfzw")
            onNodeWithTag("torque-timing-pill-knock").performScrollTo()
            click("torque-timing-pill-knock")
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("kfzw-knock-summary") || exists("kfzw-knock-empty")
            }
            captureAndAudit("med17_11b_kfzw_knock_overlay")

            openStep(CalibrationStepId.BOOST_CONTROL)
            waitForTag("ldrpid-nonlinear-root", timeoutMs = WAIT_MS)
            captureAndAudit("med17_12_ldrpid")

            openStep(CalibrationStepId.SIGNAL_CHAIN)
            waitUntil(timeoutMillis = WAIT_MS) { exists("sc-headline") }
            captureAndAudit("med17_13_signal_chain")

            openSection("Simulate")
            waitForTag("sim-plant-status", timeoutMs = WAIT_MS)
            captureAndAudit("med17_14_simulate")
        }
    }

    @Test
    @RequiresPrivateTestData
    fun `Light theme 1440x900 desktop sweep covers representative ME7 and MED17 screens`() {
        val me7Bin = prepareMe7CarFiles("mxt-r3-light-me7-car")
        val med17Bin = prepareMed17CarFiles("mxt-r3-light-med17-car")
        val clLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20200825_141742.csv")
        val ldrLog = File(PROJECT_ROOT, "example/me7/logs/me7/log_typical_20180722_131032.csv")
        val ftLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv")
        val med17LdrLog = PrivateTestData.file("example/med17/logs/2023-05-19_21.31.12_log.csv")
        val storeRoot = tempDir("mxt-r3-light-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        themedApp(chooser, window = DESKTOP_WINDOW, darkTheme = false) {
            addCustomer("LightCustomer")
            createCar(chooser, me7Bin, "2000 Audi S4 (ME7)")
            captureAndAudit("light_1440_me7_revisions")
            createDraftAndWait()

            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null
            }
            captureAndAudit("light_1440_me7_setup")

            openStep(CalibrationStepId.CLOSED_LOOP)
            importOnTool(chooser, listOf(clLog, ldrLog), revision = 0)
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("cl-tab-1") && runCatching { assertEnabled("cl-tab-1", true); true }.getOrDefault(false)
            }
            click("cl-tab-1")
            captureAndAudit("light_1440_me7_closed_loop")

            openStep(CalibrationStepId.MAP_SENSOR)
            waitForTag("map-wizard-result", timeoutMs = WAIT_MS)
            captureAndAudit("light_1440_me7_limits_map")

            openSection("Simulate")
            waitForTag("sim-plant-status", timeoutMs = WAIT_MS)
            captureAndAudit("light_1440_me7_simulate")

            // Add MED17 car in same Light 1440x900 session
            click("rail-all-cars")
            createCar(chooser, med17Bin, "Audi RS3 (MED17)", chooseProfileOption = 0)
            createDraftAndWait()
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.tables.isNotEmpty() && projectFixture!!.findMap(CalibrationMapSlot.RKW) != null
            }
            openStep(CalibrationStepId.FUEL_TRIM)
            onNodeWithTag("tool-logs-import").performScrollTo()
            importOnTool(chooser, listOf(ftLog, med17LdrLog), revision = 0)
            waitUntil(timeoutMillis = WAIT_MS) {
                exists("fuel-trim-status") && text("fuel-trim-status").contains("Loaded", ignoreCase = true)
            }
            captureAndAudit("light_1440_med17_fuel_trim")

            openStep(CalibrationStepId.SIGNAL_CHAIN)
            waitUntil(timeoutMillis = WAIT_MS) { exists("sc-headline") }
            captureAndAudit("light_1440_med17_signal_chain")
        }
    }

    @Test
    fun `ME7 Boost five step tabs scroll and rail footer stays unclipped at 1100px in light and dark themes`() {
        val me7Bin = prepareMe7CarFiles("mxt-r3-1100-rail")
        for (dark in listOf(true, false)) {
            val storeRoot = tempDir("mxt-r3-1100-store-${if (dark) "dark" else "light"}")
            firstStart(storeRoot)
            val chooser = FakeFileChooser()
            themedApp(chooser, window = Size(1100f, 800f), darkTheme = dark) {
                addCustomer("NarrowCustomer")
                createCar(chooser, me7Bin, "2000 Audi S4")
                openStep(CalibrationStepId.SIGNAL_CHAIN)
                for (step in listOf(
                    CalibrationStepId.SIGNAL_CHAIN,
                    CalibrationStepId.BOOST_REQUEST,
                    CalibrationStepId.THROTTLE_HANDOFF,
                    CalibrationStepId.BOOST_CONTROL,
                    CalibrationStepId.INTAKE_TEMP,
                )) {
                    openStep(step)
                    val tabNode = onNodeWithTag("step-${step.name}").fetchSemanticsNode()
                    assertTrue(
                        tabNode.config.getOrNull(SemanticsProperties.Selected) == true,
                        "step-${step.name} must be reachable and selected at 1100px (dark=$dark)"
                    )
                }

                // Torque & Timing: longest page label in the rail footer must not clip horizontally.
                openStep(CalibrationStepId.TORQUE_TIMING)
                val footerNode = onNodeWithTag("how-to-use").fetchSemanticsNode()
                val railNode = onNodeWithTag("project-rail").fetchSemanticsNode()
                assertTrue(footerNode.size.width > 0 && footerNode.size.height >= 44, "footer bounds invalid: ${footerNode.size}")
                assertTrue(
                    footerNode.boundsInRoot.right <= railNode.boundsInRoot.right + 1f,
                    "footer overflows rail at 1100px (dark=$dark): ${footerNode.boundsInRoot} vs ${railNode.boundsInRoot}"
                )
                assertTrue(
                    text("how-to-use").contains("Torque & Timing"),
                    "footer must show 'Torque & Timing' (dark=$dark), got '${text("how-to-use")}'"
                )
            }
        }
    }
}
