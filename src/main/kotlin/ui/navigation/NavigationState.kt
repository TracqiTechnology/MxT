package ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import data.model.EcuPlatform
import data.model.StabilityLevel

/**
 * The rail's items for an open car, in rail order. A [CarSection] says which one it highlights, so a
 * section that is not one of the six (a log's detail, say) still lights its parent.
 */
enum class CarRailItem(
    val label: String,
    val stability: StabilityLevel = StabilityLevel.STABLE,
) {
    REVISIONS("Revisions"),
    LOGGER("Logger"),
    PLOTTER("Plotter"),
    CALIBRATION("Calibration"),
    OPTIMIZER("Optimizer"),
    SIMULATE("Simulate", StabilityLevel.BETA),
    TOOLS("Tools"),
    SETUP("Setup"),
}

/**
 * What a car's part of the app shows: one subtype per screen. The car is always [data.project.CurrentProject.car]
 * (a route carries no car id, so there is one source of truth); to go to another car call
 * `CurrentProject.openCar(id)` and then [NavigationState.openCarSection].
 *
 * To add a section: add a subtype here and its branch in [CarSectionContent] (an exhaustive `when`); nothing
 * else is registered. [RevisionLogs] (one revision's logs) and [LogDetail] (one log) belong to the logs work;
 * both light the Revisions item of the rail.
 */
sealed interface CarSection {
    /** The rail item this section highlights. */
    val railItem: CarRailItem

    data object Revisions : CarSection { override val railItem = CarRailItem.REVISIONS }
    data object Logger : CarSection { override val railItem = CarRailItem.LOGGER }
    data class Plotter(val initialLogId: String? = null) : CarSection { override val railItem = CarRailItem.PLOTTER }
    data object Calibration : CarSection { override val railItem = CarRailItem.CALIBRATION }
    data object Optimizer : CarSection { override val railItem = CarRailItem.OPTIMIZER }
    data object Simulate : CarSection { override val railItem = CarRailItem.SIMULATE }
    data object Tools : CarSection { override val railItem = CarRailItem.TOOLS }
    data object Setup : CarSection { override val railItem = CarRailItem.SETUP }

    /** The logs stored in R[revision]. */
    data class RevisionLogs(val revision: Int) : CarSection { override val railItem = CarRailItem.REVISIONS }

    /** One log of the open car: [logId] is `StoredLog.id` (`R<revision>/<file name>`). */
    data class LogDetail(val logId: String) : CarSection { override val railItem = CarRailItem.REVISIONS }
}

/** The app's navigation, for composables deep in a screen that link to another (null outside the app shell). */
val LocalNavigationState = androidx.compose.runtime.staticCompositionLocalOf<NavigationState?> { null }

/**
 * The screens of the app: pick a customer, a customer's cars, a new car, and the open car's sections.
 * Navigate with [NavigationState.open] (which keeps a history for [NavigationState.back]) or, for a
 * section of the open car, [NavigationState.openCarSection].
 */
sealed interface AppScreen {
    data object ChooseCustomer : AppScreen
    data object CustomerHome : AppScreen
    data object NewCar : AppScreen
    data class Car(val section: CarSection) : AppScreen

    /** Choose customer and New car are full-width screens without the rail. */
    val hasRail: Boolean get() = this is CustomerHome || this is Car
}

class NavigationState(
    initialEcuPlatform: EcuPlatform? = null,
    initialCustomerOpen: Boolean = false,
    initialCarOpen: Boolean = false,
) {
    /** The screen the user navigated to; null follows the open customer / car. */
    private var requested by mutableStateOf<AppScreen?>(null)
    private val history = ArrayDeque<AppScreen?>()

    private var customerOpen by mutableStateOf(initialCustomerOpen)
    private var carOpen by mutableStateOf(initialCarOpen)
    private var familySynced = initialEcuPlatform != null

    /** Kept in step with what the app project repository has open by the app shell. */
    fun syncOpen(hasCustomer: Boolean, hasCar: Boolean) {
        customerOpen = hasCustomer
        carOpen = hasCar
    }

    /**
     * The screen to show (Compose state): the one navigated to when what it needs is open (a car
     * section needs the open car, customer home and New car need an open customer), otherwise the
     * deepest screen that is.
     */
    val screen: AppScreen get() = screenFor(customerOpen, carOpen)

    internal fun screenFor(hasCustomer: Boolean, hasCar: Boolean): AppScreen {
        val fallback = when {
            hasCar -> AppScreen.Car(CarSection.Revisions)
            hasCustomer -> AppScreen.CustomerHome
            else -> AppScreen.ChooseCustomer
        }
        return when (val r = requested) {
            null -> fallback
            AppScreen.ChooseCustomer -> r
            AppScreen.CustomerHome, AppScreen.NewCar -> if (hasCustomer) r else fallback
            is AppScreen.Car -> if (hasCar) r else fallback
        }
    }

    /** Shows [screen]; the one shown now is kept for [back]. */
    fun open(screen: AppScreen) {
        if (requested == screen) return
        history.addLast(requested)
        requested = screen
    }

    /** Shows [section] of the open car. */
    fun openCarSection(section: CarSection) = open(AppScreen.Car(section))

    /** Shows the screen before the current one; false (nothing changes) when there is none. */
    fun back(): Boolean {
        if (history.isEmpty()) return false
        requested = history.removeLast()
        return true
    }

    /** The open car's section, or null when another screen is showing. */
    val carSection: CarSection? get() = (screen as? AppScreen.Car)?.section

    /**
     * The open car's ECU family (ME7 only as the fallback where a screen needs a value and no car
     * is open). Kept in step with the open car's family by the app shell.
     */
    var ecuPlatform by mutableStateOf(initialEcuPlatform ?: EcuPlatform.ME7)
        private set

    var calibrationTab by mutableStateOf(CalibrationTab.FUELING)
        private set

    var toolsTab by mutableStateOf(ToolsTab.AXIS_RESCALER)
        private set

    // Sub-tab state (used by screenshot harness; screens read for initial values)
    var closedLoopTab by mutableStateOf(0)
    var closedLoopCorrectionSubTab by mutableStateOf(0)
    var autoFitDegree: Int? by mutableStateOf(null)
    var openLoopTab by mutableStateOf(0)
    var openLoopLogSubTab by mutableStateOf(0)
    var openLoopCorrectionSubTab by mutableStateOf(0)
    var plsolTab by mutableStateOf(0)

    /** The timing page shows KFZWOP, not KFZW. */
    var optimalTimingShown by mutableStateOf(true)
    var dualInjectionTab by mutableStateOf(0)
    var dualInjectionKrktePfi: String? = null
    var dualInjectionKrkteGdi: String? = null

    var axisRescalerPreloadMap: domain.math.map.Map3d? = null

    fun navigateToChooseCustomer() = open(AppScreen.ChooseCustomer)

    fun navigateToCustomerHome() = open(AppScreen.CustomerHome)

    fun navigateToNewCar() = open(AppScreen.NewCar)

    fun navigateToCar(section: CarSection = CarSection.Revisions) = openCarSection(section)

    fun navigateToCalibration(tab: CalibrationTab = calibrationTab) {
        calibrationTab = tab
        openCarSection(CarSection.Calibration)
    }

    fun navigateToSimulate() = openCarSection(CarSection.Simulate)

    fun navigateToPlotter(initialLogId: String? = null) = openCarSection(CarSection.Plotter(initialLogId))

    fun navigateToOptimizer() = openCarSection(CarSection.Optimizer)

    fun selectCalibrationTab(tab: CalibrationTab) {
        calibrationTab = tab
    }

    fun navigateToTools(tab: ToolsTab = toolsTab) {
        toolsTab = tab
        openCarSection(CarSection.Tools)
    }

    fun selectToolsTab(tab: ToolsTab) {
        toolsTab = tab
    }

    /** Follows the open car's family; null (no car open) leaves the last value. */
    fun syncEcuFamily(family: EcuPlatform?) {
        if (family == null) return
        val wasSynced = familySynced
        familySynced = true
        val capabilities = ecu.registry.EcuModules.forPlatform(family).workflow.capabilities
        val currentSection = (requested as? AppScreen.Car)?.section
        if (
            (currentSection == CarSection.Optimizer && !capabilities.supportsOptimizer) ||
            (currentSection == CarSection.Simulate && !capabilities.supportsSimulator)
        ) {
            requested = AppScreen.Car(CarSection.Revisions)
        }
        if (family == ecuPlatform) return
        ecuPlatform = family
        // A tab that exists on every platform (reset only when switching between cars of different families)
        if (wasSynced) {
            calibrationTab = CalibrationTab.FUELING
        }
    }
}
