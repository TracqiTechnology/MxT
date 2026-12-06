package ui.navigation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import data.project.CurrentProject

/** What a car's sub-items of the rail open. */
enum class CarSection(val label: String) {
    REVISIONS("Revisions"),
    LOGGER("Logger"),
    CALIBRATION("Calibration"),
    OPTIMIZER("Optimizer"),
    TOOLS("Tools"),
    SETUP("Setup"),
}

/** The screens of the app: pick a customer, a customer's cars, a new car, and the open car's sections. */
sealed interface AppScreen {
    data object ChooseCustomer : AppScreen
    data object CustomerHome : AppScreen
    data object NewCar : AppScreen
    data class Car(val section: CarSection) : AppScreen

    /** Choose customer and New car are full-width screens without the rail. */
    val hasRail: Boolean get() = this is CustomerHome || this is Car
}

class NavigationState {
    /** The screen the user navigated to; null follows the open customer / car. */
    private var requested by mutableStateOf<AppScreen?>(null)

    /**
     * The screen to show: [requested] when what it needs is open (a car section needs the open car,
     * customer home and New car need an open customer), otherwise the deepest screen that is.
     */
    fun screenFor(hasCustomer: Boolean, hasCar: Boolean): AppScreen {
        val fallback = when {
            hasCar -> AppScreen.Car(CarSection.REVISIONS)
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

    /** The open car's section, or null when another screen is showing. */
    val carSection: CarSection? get() = (requested as? AppScreen.Car)?.section

    /**
     * The open car's ECU family (ME7 only as the fallback where a screen needs a value and no car
     * is open). Kept in step with [CurrentProject.ecuFamily] by the app shell.
     */
    var ecuPlatform by mutableStateOf(CurrentProject.ecuFamily.value ?: EcuPlatformPreference.platform)
        private set

    var calibrationTab by mutableStateOf(CalibrationTab.FUELING)
        private set

    var toolsTab by mutableStateOf(ToolsTab.LOGGER)
        private set

    // Sub-tab state (used by screenshot harness; screens read for initial values)
    var closedLoopTab by mutableStateOf(0)
    var closedLoopCorrectionSubTab by mutableStateOf(0)
    var autoFitDegree: Int? by mutableStateOf(null)
    var openLoopTab by mutableStateOf(0)
    var openLoopLogSubTab by mutableStateOf(0)
    var openLoopCorrectionSubTab by mutableStateOf(0)
    var plsolTab by mutableStateOf(0)
    var dualInjectionTab by mutableStateOf(0)
    var dualInjectionKrktePfi: String? = null
    var dualInjectionKrkteGdi: String? = null

    // Pre-loaded log data for screenshot harness (screens auto-load when non-null)
    var ldrpidLogDir: java.io.File? = null
    var fuelTrimLogFiles: List<java.io.File>? = null
    var optimizerLogDir: java.io.File? = null
    var axisRescalerPreloadMap: domain.math.map.Map3d? = null

    fun navigateToChooseCustomer() { requested = AppScreen.ChooseCustomer }

    fun navigateToCustomerHome() { requested = AppScreen.CustomerHome }

    fun navigateToNewCar() { requested = AppScreen.NewCar }

    fun navigateToCar(section: CarSection = CarSection.REVISIONS) { requested = AppScreen.Car(section) }

    fun navigateToCalibration(tab: CalibrationTab = calibrationTab) {
        calibrationTab = tab
        requested = AppScreen.Car(CarSection.CALIBRATION)
    }

    fun navigateToOptimizer() { requested = AppScreen.Car(CarSection.OPTIMIZER) }

    fun selectCalibrationTab(tab: CalibrationTab) {
        calibrationTab = tab
    }

    fun navigateToTools(tab: ToolsTab = toolsTab) {
        toolsTab = tab
        requested = AppScreen.Car(CarSection.TOOLS)
    }

    fun selectToolsTab(tab: ToolsTab) {
        toolsTab = tab
    }

    /** Follows the open car's family; null (no car open) leaves the last value. */
    fun syncEcuFamily(family: EcuPlatform?) {
        if (family == null || family == ecuPlatform) return
        ecuPlatform = family
        // A tab that exists on every platform
        calibrationTab = CalibrationTab.FUELING
    }
}
