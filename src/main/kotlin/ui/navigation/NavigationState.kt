package ui.navigation

import domain.model.logplotter.PlotterRun
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules

/**
 * The rail's items for an open car, in rail order. A [CarSection] says which one it highlights, so a
 * section that is not one of the top-level items (a log's detail, say) still lights its parent.
 */
enum class CarRailItem(
    val label: String,
    val calibrationGroup: CalibrationGroupId? = null,
) {
    REVISIONS("Revisions"),
    LOGGER("Logger"),
    PLOTTER("Plotter"),
    FUELING(CalibrationGroupId.FUELING.label, calibrationGroup = CalibrationGroupId.FUELING),
    AIR_MODEL(CalibrationGroupId.AIR_MODEL.label, calibrationGroup = CalibrationGroupId.AIR_MODEL),
    TORQUE_TIMING(CalibrationGroupId.TORQUE_TIMING.label, calibrationGroup = CalibrationGroupId.TORQUE_TIMING),
    BOOST(CalibrationGroupId.BOOST.label, calibrationGroup = CalibrationGroupId.BOOST),
    ENGINE_SPEED(CalibrationGroupId.ENGINE_SPEED.label, calibrationGroup = CalibrationGroupId.ENGINE_SPEED),
    DRIVETRAIN(CalibrationGroupId.DRIVETRAIN.label, calibrationGroup = CalibrationGroupId.DRIVETRAIN),
    SIMULATE("Simulate"),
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
    data class Plotter(val initialLogId: String? = null, val run: PlotterRun? = null) : CarSection { override val railItem = CarRailItem.PLOTTER }
    data class Calibration(val group: CalibrationGroupId) : CarSection { override val railItem = group.railItem }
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
    private var openCarId by mutableStateOf<String?>(null)
    private var carSynced = false

    /** Last opened step per (car id, calibration group), held for the session. */
    private val rememberedSteps = mutableStateMapOf<Pair<String?, CalibrationGroupId>, CalibrationStepId>()

    /** Selected pill/view per (car id, step), held for the session. */
    private val rememberedViews = mutableStateMapOf<Pair<String?, CalibrationStepId>, String>()

    /** Kept in step with what the app project repository has open by the app shell. */
    fun syncOpen(hasCustomer: Boolean, hasCar: Boolean) {
        customerOpen = hasCustomer
        carOpen = hasCar
    }

    /** Kept in step with the open car's id by the app shell so step memory is per car. */
    fun syncCar(carId: String?) {
        if (carId != null && !carSynced) {
            carSynced = true
            rememberedSteps.keys.filter { it.first == null }.toList().forEach { key ->
                val value = rememberedSteps.remove(key) ?: return@forEach
                rememberedSteps.putIfAbsent(carId to key.second, value)
            }
            rememberedViews.keys.filter { it.first == null }.toList().forEach { key ->
                val value = rememberedViews.remove(key) ?: return@forEach
                rememberedViews.putIfAbsent(carId to key.second, value)
            }
        } else if (carId != null) {
            carSynced = true
        }
        openCarId = carId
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

    var toolsTab by mutableStateOf(ToolsTab.AXIS_RESCALER)
        private set

    // Sub-tab state (used by screenshot harness; screens read for initial values)
    var mafTab by mutableStateOf(0)
    var mafCorrectionSubTab by mutableStateOf(0)
    var mafLogSubTab by mutableStateOf(0)
    var autoFitDegree: Int? by mutableStateOf(null)
    var plsolTab by mutableStateOf(0)
    var dualInjectionTab by mutableStateOf(0)
    var dualInjectionKrktePfi: String? = null
    var dualInjectionKrkteGdi: String? = null

    private fun currentWorkflow(): EcuWorkflowDescriptor =
        EcuModules.forPlatform(ecuPlatform).workflow

    /** The active step for [group] on the open car, or the group's first step when none is remembered. */
    fun stepOf(group: CalibrationGroupId): CalibrationStepId {
        val steps = currentWorkflow().calibrationGroups.firstOrNull { it.id == group }?.steps.orEmpty()
        val remembered = rememberedSteps[openCarId to group]
        return if (remembered != null && remembered in steps) remembered
        else steps.firstOrNull() ?: CalibrationStepId.INJECTORS
    }

    /**
     * The active step for [group] filtered to what the open file offers; a remembered step no longer
     * offered for this file (e.g., PFI Share without port injection) falls back to the first offered step.
     */
    fun stepOf(group: CalibrationGroupId, tables: List<Pair<TableDefinition, Map3d>>): CalibrationStepId =
        stepOfOffered(group, currentWorkflow().offeredSteps(group, tables))

    internal fun stepOfOffered(group: CalibrationGroupId, offered: List<CalibrationStepId>): CalibrationStepId {
        val remembered = rememberedSteps[openCarId to group]
        return if (remembered != null && remembered in offered) remembered
        else offered.firstOrNull() ?: stepOf(group)
    }

    private var displayedStep by mutableStateOf<Pair<CalibrationGroupId, CalibrationStepId>?>(null)
    private var stepAvailability by mutableStateOf<Pair<String, Set<CalibrationStepId>>?>(null)

    internal fun syncStepAvailability(carId: String?, offered: Set<CalibrationStepId>) {
        stepAvailability = carId?.let { it to offered }
    }

    fun isStepOffered(step: CalibrationStepId): Boolean =
        currentWorkflow().groupOf(step) != null &&
            stepAvailability?.takeIf { it.first == openCarId }?.let { step in it.second } != false

    internal fun recordDisplayedStep(group: CalibrationGroupId, step: CalibrationStepId) {
        displayedStep = group to step
    }

    internal fun clearDisplayedStep(group: CalibrationGroupId) {
        if (displayedStep?.first == group) displayedStep = null
    }

    internal fun displayedStepOf(group: CalibrationGroupId, offered: List<CalibrationStepId>): CalibrationStepId =
        displayedStep?.takeIf { it.first == group }?.second ?: stepOfOffered(group, offered)

    /** The remembered view (pill) for [step] on the open car, or null when the default applies. */
    fun viewOf(step: CalibrationStepId): String? = rememberedViews[openCarId to step]

    /**
     * The pill showing on [step] for the open car: the last one picked, else the one the step opens on. Null for a
     * step with a single page.
     */
    fun shownView(step: CalibrationStepId): String? = viewOf(step) ?: when (step) {
        CalibrationStepId.TORQUE_TIMING -> currentWorkflow().nomenclature.kfmiopLabel
        CalibrationStepId.INJECTORS -> FUELING_VIEW.takeIf { currentWorkflow().capabilities.hasDualInjection }
        else -> null
    }

    /** Selects [step] within [group] for the open car. */
    fun selectStep(group: CalibrationGroupId, step: CalibrationStepId) {
        rememberedSteps[openCarId to group] = step
    }

    /** Selects [view] inside [step] for the open car. */
    fun selectStepView(step: CalibrationStepId, view: String?) {
        if (view == null) {
            rememberedViews.remove(openCarId to step)
        } else {
            applyStepView(currentWorkflow(), step, view)
        }
    }

    fun navigateToChooseCustomer() = open(AppScreen.ChooseCustomer)

    fun navigateToCustomerHome() = open(AppScreen.CustomerHome)

    fun navigateToNewCar() = open(AppScreen.NewCar)

    fun navigateToCar(section: CarSection = CarSection.Revisions) = openCarSection(section)

    /**
     * Opens [step]'s calibration group on [step], remembering it for the open car, and optionally
     * selecting [view] inside the step. Returns false when the open car cannot offer [step].
     */
    fun openStep(step: CalibrationStepId, view: String? = null): Boolean {
        if (!isStepOffered(step)) return false
        val workflow = currentWorkflow()
        val group = workflow.groupOf(step) ?: return false
        rememberedSteps[openCarId to group] = step
        if (view != null) {
            applyStepView(workflow, step, view)
        }
        openCarSection(CarSection.Calibration(group))
        return true
    }

    /** Opens [group] on its remembered step for the open car (or its first step when none). */
    fun openGroup(group: CalibrationGroupId) {
        openCarSection(CarSection.Calibration(group))
    }

    fun navigateToSimulate() = openCarSection(CarSection.Simulate)

    fun navigateToPlotter(initialLogId: String? = null, run: PlotterRun? = null) =
        openCarSection(CarSection.Plotter(initialLogId, run))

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
        val workflow = EcuModules.forPlatform(family).workflow
        val currentSection = (requested as? AppScreen.Car)?.section
        val unsupportedGroup = currentSection is CarSection.Calibration &&
            workflow.calibrationGroups.none { it.id == currentSection.group }
        val unsupportedSimulate = currentSection == CarSection.Simulate &&
            !workflow.capabilities.supportsSimulator
        if (unsupportedGroup || unsupportedSimulate) {
            requested = AppScreen.Car(CarSection.Revisions)
        }
        if (family == ecuPlatform) return
        ecuPlatform = family
    }

    private fun applyStepView(workflow: EcuWorkflowDescriptor, step: CalibrationStepId, view: String) {
        when (step) {
            CalibrationStepId.INJECTORS -> if (workflow.capabilities.hasDualInjection) {
                when {
                    matchesPillLabel(FUELING_VIEW, view) -> rememberedViews[openCarId to step] = FUELING_VIEW
                    matchesPillLabel(DUAL_INJECTION_VIEW, view) -> rememberedViews[openCarId to step] = DUAL_INJECTION_VIEW
                }
            }
            CalibrationStepId.TORQUE_TIMING -> {
                val allowed = buildList {
                    add(workflow.nomenclature.kfmiopLabel)
                    if (workflow.capabilities.hasKfmirl) add(workflow.nomenclature.kfmirlLabel)
                    if (workflow.platform != EcuPlatform.MED17) add(workflow.nomenclature.kfzwopLabel)
                    if (workflow.capabilities.hasCamSwitchedTiming) add("KFZWOP2")
                    add("KFZW")
                    if (workflow.capabilities.hasCamSwitchedTiming) add("KFZW2")
                    if (workflow.capabilities.hasPedalMaps) add("Pedal")
                    add("Knock")
                    if (workflow.capabilities.hasTorqueMonitor) add("Torque Monitor")
                }
                val match = allowed.firstOrNull { it.equals(view.trim(), ignoreCase = true) }
                if (match != null) {
                    rememberedViews[openCarId to step] = match
                }
            }
            else -> Unit
        }
    }
}
