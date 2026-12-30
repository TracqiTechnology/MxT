package ui.navigation

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarDefinitions
import domain.math.map.Map3d
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.runComposeUiTest
import ui.screens.logs.LogTool
import ui.screens.logs.openTool
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The navigation contract other screens build on: history, groups and steps, rail order, reachability, and LogTool mapping. */
@OptIn(ExperimentalTestApi::class)
class NavigationContractTest {

    private fun open(family: EcuPlatform = EcuPlatform.ME7, carId: String? = "car-1"): NavigationState =
        NavigationState(initialEcuPlatform = family).also {
            it.syncOpen(hasCustomer = true, hasCar = true)
            it.syncCar(carId)
        }

    @Test
    fun noFamilyOffersASignalChainStepAndBoostOpensOnBoostRequest() {
        for (module in EcuModules.all) {
            val labels = module.workflow.calibrationGroups.flatMap { it.steps }.map { it.label }
            assertFalse("Signal Chain" in labels, "${module.platform}: $labels")
        }
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED9, EcuPlatform.MED17)) {
            assertEquals("Boost Request", open(family).stepOf(CalibrationGroupId.BOOST).label, "$family")
        }
    }

    @Test
    fun openShowsTheScreenAndBackReturnsToTheOneBefore() {
        val nav = open()
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen, "an open car opens on its Revisions")
        nav.open(AppScreen.CustomerHome)
        nav.openCarSection(CarSection.Setup)
        assertEquals(AppScreen.Car(CarSection.Setup), nav.screen)

        assertTrue(nav.back())
        assertEquals(AppScreen.CustomerHome, nav.screen)
        assertTrue(nav.back())
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen, "back past the first open returns to where the app began")
        assertFalse(nav.back(), "nothing left to go back to")
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen)
    }

    @Test
    fun openingTheScreenAlreadyShownAddsNoHistory() {
        val nav = open()
        nav.openCarSection(CarSection.Tools)
        nav.openCarSection(CarSection.Tools)
        assertTrue(nav.back())
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen)
        assertFalse(nav.back())
    }

    @Test
    fun openStepRemembersPerGroupAndPerCarRefusesUnknownStepAndSupportsBack() {
        val nav = open(EcuPlatform.ME7, carId = "car-a")
        assertTrue(nav.openStep(CalibrationStepId.THROTTLE_HANDOFF))
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.BOOST)), nav.screen)
        assertEquals(CalibrationStepId.THROTTLE_HANDOFF, nav.stepOf(CalibrationGroupId.BOOST))

        nav.openGroup(CalibrationGroupId.FUELING)
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.FUELING)), nav.screen)
        assertEquals(CalibrationStepId.INJECTORS, nav.stepOf(CalibrationGroupId.FUELING))

        nav.openGroup(CalibrationGroupId.BOOST)
        assertEquals(CalibrationStepId.THROTTLE_HANDOFF, nav.stepOf(CalibrationGroupId.BOOST))

        // Another car has its own memory.
        nav.syncCar("car-b")
        assertEquals(CalibrationStepId.BOOST_REQUEST, nav.stepOf(CalibrationGroupId.BOOST))
        nav.syncCar("car-a")
        assertEquals(CalibrationStepId.THROTTLE_HANDOFF, nav.stepOf(CalibrationGroupId.BOOST))

        // Unknown step for the open family changes nothing and returns false.
        val screenBefore = nav.screen
        assertFalse(nav.openStep(CalibrationStepId.FUEL_TRIM))
        assertEquals(screenBefore, nav.screen)
        assertEquals(CalibrationStepId.THROTTLE_HANDOFF, nav.stepOf(CalibrationGroupId.BOOST))

        // back() returns across openStep and openGroup.
        assertTrue(nav.back())
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.FUELING)), nav.screen)
        assertTrue(nav.back())
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.BOOST)), nav.screen)
        assertTrue(nav.back())
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen)
    }

    @Test
    fun openStepViewHandlesTimingPillsAndIgnoresUnknownViews() {
        val nav = open(EcuPlatform.ME7)
        assertTrue(nav.openStep(CalibrationStepId.TORQUE_TIMING, "KFZW"))
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.TORQUE_TIMING)), nav.screen)
        assertEquals("KFZW", nav.viewOf(CalibrationStepId.TORQUE_TIMING))

        assertTrue(nav.openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP"))
        assertEquals("KFZWOP", nav.viewOf(CalibrationStepId.TORQUE_TIMING))

        assertTrue(nav.openStep(CalibrationStepId.TORQUE_TIMING, "NonexistentView"))
        assertEquals("KFZWOP", nav.viewOf(CalibrationStepId.TORQUE_TIMING), "unknown view must be ignored")
    }

    @Test
    fun syncEcuFamilyDropsUnsupportedGroupAndSimulate() {
        val nav = open(EcuPlatform.ME7)
        assertTrue(nav.openStep(CalibrationStepId.VE_MODEL))
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.AIR_MODEL)), nav.screen)

        nav.syncEcuFamily(EcuPlatform.MED17)
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.AIR_MODEL)), nav.screen)
        assertEquals(CalibrationStepId.PRESSURE_SENSORS, nav.stepOf(CalibrationGroupId.AIR_MODEL))

        nav.syncEcuFamily(EcuPlatform.ME7)
        nav.openGroup(CalibrationGroupId.ENGINE_SPEED)
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.ENGINE_SPEED)), nav.screen)
        nav.syncEcuFamily(EcuPlatform.MOTRONIC)
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen)

        // Simulate on ME7 -> Motronic lacks Simulate -> falls back to Revisions.
        nav.syncEcuFamily(EcuPlatform.ME7)
        nav.navigateToSimulate()
        assertEquals(AppScreen.Car(CarSection.Simulate), nav.screen)
        nav.syncEcuFamily(EcuPlatform.MOTRONIC)
        assertEquals(AppScreen.Car(CarSection.Revisions), nav.screen)
    }

    @Test
    fun rememberedStepNotOfferedForFileFallsBackToFirstOfferedStep() {
        val nav = open(EcuPlatform.MED17)
        assertTrue(nav.openStep(CalibrationStepId.PFI_SHARE))
        assertEquals(CalibrationStepId.PFI_SHARE, nav.stepOf(CalibrationGroupId.FUELING))
        assertEquals(
            CalibrationStepId.INJECTORS,
            nav.stepOf(CalibrationGroupId.FUELING, emptyList()),
            "PFI_SHARE without port-injection tables must fall back to the group's first offered step"
        )
    }

    /** "Used by Dual injection" on a log: PFI Share where the file has port injection, else the Dual Injection page under Injectors. */
    @Test
    fun aLogsDualInjectionLinkOpensDualInjectionWhetherOrNotTheFileOffersPfiShare() {
        val scalar = AxisDefinition(
            id = "z", type = 0, address = 0x1000, indexCount = 1, sizeBits = 16, rowCount = 1, columnCount = 1,
            unit = "", equation = "X", varId = "", axisValues = emptyList(),
        )
        val portInjection = listOf(
            TableDefinition("Port injector constant", "KRKATEPFI", null, null, scalar) to
                Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.02))),
        )

        assertEquals("Injectors", LogTool.DUAL_INJECTION.labelFor(EcuPlatform.MED17, emptyList()))
        assertEquals("PFI Share", LogTool.DUAL_INJECTION.labelFor(EcuPlatform.MED17, portInjection))

        val without = open(EcuPlatform.MED17)
        assertTrue(without.openStep(CalibrationStepId.INJECTORS, "Fueling"))
        without.openTool(LogTool.DUAL_INJECTION, emptyList())
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.FUELING)), without.screen)
        assertEquals(CalibrationStepId.INJECTORS, without.stepOf(CalibrationGroupId.FUELING, emptyList()))
        assertEquals("Dual Injection", without.viewOf(CalibrationStepId.INJECTORS), "the page the link names, not Fueling")

        val with = open(EcuPlatform.MED17)
        with.openTool(LogTool.DUAL_INJECTION, portInjection)
        assertEquals(CalibrationStepId.PFI_SHARE, with.stepOf(CalibrationGroupId.FUELING, portInjection))
        assertNull(with.viewOf(CalibrationStepId.INJECTORS), "Injectors keeps its own page")

        with.openTool(LogTool.SIMULATOR, portInjection)
        assertEquals(AppScreen.Car(CarSection.Simulate), with.screen)
        with.openTool(LogTool.KFZW, portInjection)
        assertEquals(AppScreen.Car(CarSection.Calibration(CalibrationGroupId.TORQUE_TIMING)), with.screen)
        assertEquals("Knock", with.viewOf(CalibrationStepId.TORQUE_TIMING), "a knock overlay link shows the knock retard")
    }

    @Test
    fun aScreenThatNeedsAnOpenCarOrCustomerFallsBackToTheDeepestOneThatIsOpen() {
        val nav = NavigationState()
        nav.syncOpen(hasCustomer = false, hasCar = false)
        nav.openCarSection(CarSection.Setup)
        assertEquals(AppScreen.ChooseCustomer, nav.screen, "no car: Setup cannot show")
        nav.syncOpen(hasCustomer = true, hasCar = false)
        assertEquals(AppScreen.CustomerHome, nav.screen)
        nav.syncOpen(hasCustomer = true, hasCar = true)
        assertEquals(AppScreen.Car(CarSection.Setup), nav.screen, "the request stands once the car is open")
    }

    @Test
    fun everySectionHighlightsItsRailItemAndTheRailOrderIsFixed() {
        assertEquals(
            listOf(
                "Revisions",
                "Logger",
                "Plotter",
                "Fueling",
                "Air Model",
                "Torque & Timing",
                "Boost",
                "Engine Speed",
                "Drivetrain",
                "Simulate",
                "Tools",
                "Setup",
            ),
            CarRailItem.entries.map { it.label },
        )
        assertEquals(CarRailItem.REVISIONS, CarSection.Revisions.railItem)
        assertEquals(CarRailItem.LOGGER, CarSection.Logger.railItem)
        assertEquals(CarRailItem.PLOTTER, CarSection.Plotter().railItem)
        for (group in CalibrationGroupId.entries) {
            assertEquals(group.railItem, CarSection.Calibration(group).railItem)
        }
        assertEquals(CarRailItem.SIMULATE, CarSection.Simulate.railItem)
        assertEquals(CarRailItem.TOOLS, CarSection.Tools.railItem)
        assertEquals(CarRailItem.SETUP, CarSection.Setup.railItem)
    }

    @Test
    fun nothingReachableAtBaselineIsUnreachableNow() {
        // Baseline per-family old tabs, mapped via section 3.5.
        val tabToStep = mapOf(
            "FUELING" to CalibrationStepId.INJECTORS,
            "DUAL_INJECTION" to CalibrationStepId.INJECTORS,
            "FUEL_TRIM" to CalibrationStepId.FUEL_TRIM,
            "CLOSED_LOOP" to CalibrationStepId.MAF,
            "OPEN_LOOP" to CalibrationStepId.MAF,
            "PLSOL" to CalibrationStepId.BOOST_REQUEST,
            "TORQUE" to CalibrationStepId.TORQUE_TIMING,
            "TIMING" to CalibrationStepId.TORQUE_TIMING,
            "KFVPDKSD" to CalibrationStepId.THROTTLE_HANDOFF,
            "WDKUGDN" to CalibrationStepId.ALPHA_N,
            "LDRPID" to CalibrationStepId.BOOST_CONTROL,
            "INTAKE_TEMP" to CalibrationStepId.INTAKE_TEMP,
            "ME7_MAPS" to CalibrationStepId.MAP_SENSOR,
        )
        val baselineByFamily = mapOf(
            EcuPlatform.ME7 to listOf(
                "FUELING", "CLOSED_LOOP", "OPEN_LOOP", "PLSOL", "TORQUE", "TIMING",
                "KFVPDKSD", "WDKUGDN", "LDRPID", "INTAKE_TEMP", "ME7_MAPS",
            ),
            EcuPlatform.MED17 to listOf(
                "FUELING", "DUAL_INJECTION", "FUEL_TRIM", "PLSOL", "TORQUE", "TIMING", "LDRPID",
            ),
            // MED9's two MAF loop pages were removed: it has no MLHFM to correct.
            EcuPlatform.MED9 to listOf(
                "FUELING", "PLSOL", "TORQUE", "TIMING",
                "KFVPDKSD", "WDKUGDN", "LDRPID",
            ),
            EcuPlatform.MOTRONIC to listOf(
                "FUELING", "CLOSED_LOOP", "OPEN_LOOP", "TORQUE", "TIMING", "WDKUGDN", "LDRPID",
            ),
        )
        for ((family, oldTabs) in baselineByFamily) {
            val listedSteps = EcuModules.forPlatform(family).workflow.calibrationGroups.flatMap { it.steps }.toSet()
            for (oldTab in oldTabs) {
                val mapped = tabToStep.getValue(oldTab)
                assertTrue(
                    mapped in listedSteps,
                    "$family baseline item $oldTab maps to $mapped, which is missing from $family's groups"
                )
            }
        }
    }

    @Test
    fun logToolStepMappingCoversEveryToolAndGroupsRelatedReaders() {
        val expected = mapOf(
            LogTool.LDRPID to CalibrationStepId.BOOST_CONTROL,
            LogTool.VE_MODEL to CalibrationStepId.VE_MODEL,
            LogTool.FUEL_TRIM to CalibrationStepId.FUEL_TRIM,
            LogTool.PLSOL to CalibrationStepId.BOOST_REQUEST,
            LogTool.MAF to CalibrationStepId.MAF,
            LogTool.OPEN_LOOP_AFR to CalibrationStepId.MAF,
            LogTool.LAMBDA_TARGET to CalibrationStepId.LAMBDA_TARGET,
            LogTool.KFVPDKSD to CalibrationStepId.THROTTLE_HANDOFF,
            LogTool.WDKUGDN to CalibrationStepId.ALPHA_N,
            LogTool.DUAL_INJECTION to CalibrationStepId.PFI_SHARE,
            LogTool.FKKVS to CalibrationStepId.INJECTORS,
            LogTool.KFZW to CalibrationStepId.TORQUE_TIMING,
            LogTool.INTAKE_TEMP to CalibrationStepId.INTAKE_TEMP,
            LogTool.GEARS to CalibrationStepId.WHEELS_GEARS,
            LogTool.SIMULATOR to null,
            LogTool.PID_GAINS to CalibrationStepId.BOOST_CONTROL,
        )
        assertEquals(
            listOf("ldrpid", "ve-model", "fuel-trim", "plsol", "closed-loop",
                "open-loop-afr", "lambda-target", "kfvpdksd", "wdkugdn", "dual-injection", "fkkvs", "kfzw", "intake-temp", "gears", "simulator", "pid-gains"),
            LogTool.entries.map { it.key },
        )
        assertEquals(16, LogTool.entries.size)
        // The ticks stored under Open Loop's name are read and written with the MAF page's own.
        assertEquals(listOf("open-loop"), LogTool.MAF.mirrorKeys)
        for (tool in LogTool.entries) {
            assertEquals(expected[tool], tool.step(), "LogTool.${tool.name}.step()")
            val label = when (tool) {
                LogTool.OPEN_LOOP_AFR -> "MAF (Zeitronix)"
                LogTool.SIMULATOR -> "Simulate"
                LogTool.PID_GAINS -> "PID gains"
                else -> expected.getValue(tool)!!.label
            }
            assertEquals(label, tool.label, tool.key)
        }
        assertEquals("Knock", LogTool.KFZW.stepView())
        assertEquals("PID gains", LogTool.PID_GAINS.stepView())
        for (tool in LogTool.entries.filter { it !in setOf(LogTool.KFZW, LogTool.PID_GAINS) }) {
            assertNull(tool.stepView(), "LogTool.${tool.name}.stepView() must be null")
        }

        val sharedSteps: Map<CalibrationStepId?, List<LogTool>> = LogTool.entries
            .filter { it.step() != null }
            .groupBy { it.step() }
            .filterValues { it.size > 1 }
        assertEquals(
            mapOf<CalibrationStepId?, List<LogTool>>(
                CalibrationStepId.MAF to listOf(LogTool.MAF, LogTool.OPEN_LOOP_AFR),
                CalibrationStepId.BOOST_CONTROL to listOf(LogTool.LDRPID, LogTool.PID_GAINS),
            ),
            sharedSteps,
        )
    }

    @Test
    fun projectRailListsVisibleSubItemsInExactOrderForMe7AndMotronic(@TempDir dir: File) {
        fun railSubTags(family: EcuPlatform): List<String> {
            val fixture = TestCarFixture(File(dir, family.name.lowercase()))
            return try {
                val customer = fixture.ensureCustomer("Owner")
                fixture.controller.openCustomer(customer.id)
                val bin = File(dir, "${family.name.lowercase()}.bin").apply { writeBytes(ByteArray(16)) }
                val xdf = File(dir, "${family.name.lowercase()}.xdf").apply { writeText("<XDFFORMAT/>") }
                val car = fixture.store.createCar(
                    customerId = customer.id,
                    name = "${family.name} Car",
                    family = family,
                    stockBin = bin,
                    definitions = CarDefinitions(xdf = xdf.absolutePath),
                    profileName = null,
                    partNumber = null,
                )
                fixture.controller.openCar(car.id)
                val nav = open(family, car.id)
                var tags: List<String> = emptyList()
                runComposeUiTest {
                    setContent {
                        fixture.ProvideKoin {
                            MxTTheme(darkTheme = true) {
                                ProjectRail(
                                    navState = nav,
                                    screen = AppScreen.Car(CarSection.Revisions),
                                    isConfigured = true,
                                )
                            }
                        }
                    }
                    waitForIdle()
                    tags = onAllNodes(
                        SemanticsMatcher("rail-sub-*") { node ->
                            node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("rail-sub-") == true
                        }
                    ).fetchSemanticsNodes()
                        .sortedBy { it.boundsInRoot.top }
                        .map { it.config[SemanticsProperties.TestTag] }
                }
                tags
            } finally {
                fixture.close()
            }
        }

        assertEquals(
            listOf(
                "rail-sub-Revisions",
                "rail-sub-Logger",
                "rail-sub-Plotter",
                "rail-sub-Fueling",
                "rail-sub-Air Model",
                "rail-sub-Torque & Timing",
                "rail-sub-Boost",
                "rail-sub-Engine Speed",
                "rail-sub-Drivetrain",
                "rail-sub-Simulate",
                "rail-sub-Tools",
                "rail-sub-Setup",
            ),
            railSubTags(EcuPlatform.ME7),
        )
        assertEquals(
            listOf(
                "rail-sub-Revisions",
                "rail-sub-Logger",
                "rail-sub-Plotter",
                "rail-sub-Fueling",
                "rail-sub-Air Model",
                "rail-sub-Torque & Timing",
                "rail-sub-Boost",
                "rail-sub-Tools",
                "rail-sub-Setup",
            ),
            railSubTags(EcuPlatform.MOTRONIC),
        )
    }

    @Test
    fun toolsDoesNotDuplicateLoggerAndDefaultsToAxisRescaler() {
        assertFalse(
            ToolsTab.entries.any { it.label.contains("Logger", ignoreCase = true) },
            "Data Logger lives on its own top-level Logger rail item and must not be duplicated in Tools"
        )
        assertEquals(ToolsTab.AXIS_RESCALER, NavigationState().toolsTab)
        for (platform in EcuPlatform.entries) {
            assertTrue(
                platform in ToolsTab.AXIS_RESCALER.platforms,
                "Default ToolsTab.AXIS_RESCALER must be available for $platform"
            )
        }
    }
}
