package ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The navigation contract other screens build on: history, the car section routes and the rail item each highlights. */
class NavigationContractTest {

    private fun open(): NavigationState = NavigationState().also { it.syncOpen(hasCustomer = true, hasCar = true) }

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
    fun theOldNavigateCallsAreWrappersOverOpen() {
        val nav = open()
        nav.navigateToCalibration(CalibrationTab.TORQUE)
        assertEquals(AppScreen.Car(CarSection.Calibration), nav.screen)
        assertEquals(CalibrationTab.TORQUE, nav.calibrationTab)
        nav.navigateToOptimizer()
        assertEquals(AppScreen.Car(CarSection.Optimizer), nav.screen)
        nav.navigateToTools(ToolsTab.AXIS_RESCALER)
        assertEquals(AppScreen.Car(CarSection.Tools), nav.screen)
        assertEquals(ToolsTab.AXIS_RESCALER, nav.toolsTab)
        assertTrue(nav.back())
        assertEquals(AppScreen.Car(CarSection.Optimizer), nav.screen)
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
            listOf("Revisions", "Logger", "Plotter", "Calibration", "Optimizer", "Simulate", "Tools", "Setup"),
            CarRailItem.entries.map { it.label },
        )
        assertEquals(CarRailItem.REVISIONS, CarSection.Revisions.railItem)
        assertEquals(CarRailItem.LOGGER, CarSection.Logger.railItem)
        assertEquals(CarRailItem.PLOTTER, CarSection.Plotter().railItem)
        assertEquals(CarRailItem.CALIBRATION, CarSection.Calibration.railItem)
        assertEquals(CarRailItem.OPTIMIZER, CarSection.Optimizer.railItem)
        assertEquals(CarRailItem.SIMULATE, CarSection.Simulate.railItem)
        assertEquals(CarRailItem.TOOLS, CarSection.Tools.railItem)
        assertEquals(CarRailItem.SETUP, CarSection.Setup.railItem)
    }

    @Test
    fun toolsDoesNotDuplicateLoggerAndDefaultsToAxisRescaler() {
        assertFalse(
            ToolsTab.entries.any { it.label.contains("Logger", ignoreCase = true) },
            "Data Logger lives on its own top-level Logger rail item and must not be duplicated in Tools"
        )
        assertEquals(ToolsTab.AXIS_RESCALER, NavigationState().toolsTab)
        for (platform in data.model.EcuPlatform.entries) {
            assertTrue(
                platform in ToolsTab.AXIS_RESCALER.platforms,
                "Default ToolsTab.AXIS_RESCALER must be available for $platform"
            )
        }
    }
}
