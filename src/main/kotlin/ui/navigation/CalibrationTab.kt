package ui.navigation

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.registry.EcuModules

enum class CalibrationTab(
    val label: String,
    val tooltip: String,
    val workflowId: CalibrationWorkflowId,
    val stability: StabilityLevel = StabilityLevel.STABLE
) {
    FUELING("Fueling", "KRKTE Calculator & Injector Scaling", CalibrationWorkflowId.FUELING),
    CLOSED_LOOP("Closed Loop", "Closed Loop MLHFM Compensation", CalibrationWorkflowId.CLOSED_LOOP),
    OPEN_LOOP("Open Loop", "Open Loop MLHFM Compensation", CalibrationWorkflowId.OPEN_LOOP),
    DUAL_INJECTION("Dual Injection", "Port + Direct Injector Split Calculator", CalibrationWorkflowId.DUAL_INJECTION, stability = StabilityLevel.BETA),
    FUEL_TRIM("Fuel Trim", "STFT/LTFT Analysis & rk_w Corrections", CalibrationWorkflowId.FUEL_TRIM, stability = StabilityLevel.BETA),
    PLSOL("PLSOL", "Requested Boost", CalibrationWorkflowId.PLSOL),
    KFMIOP("KFMIOP", "KFMIOP Calculator", CalibrationWorkflowId.KFMIOP),
    KFMIRL("KFMIRL", "KFMIRL Calculator", CalibrationWorkflowId.KFMIRL),
    KFZWOP("KFZWOP", "KFZWOP Calculator", CalibrationWorkflowId.KFZWOP),
    KFZW("KFZW", "KFZW Calculator", CalibrationWorkflowId.KFZW),
    KFVPDKSD("KFVPDKSD/E", "KFVPDKSD/E Calculator", CalibrationWorkflowId.KFVPDKSD),
    WDKUGDN("WDKUGDN", "KFURL", CalibrationWorkflowId.WDKUGDN),
    LDRPID("LDRPID", "LDRPID", CalibrationWorkflowId.LDRPID),
    INTAKE_TEMP("Intake Temp", "Load & Boost by Intake Temperature", CalibrationWorkflowId.INTAKE_TEMP, stability = StabilityLevel.BETA),
    ME7_MAPS("Limits & MAP", "ME7 Boost Limits, Protection, WOT Fueling & MAP Sensor Wizard", CalibrationWorkflowId.ME7_MAPS, stability = StabilityLevel.BETA);

    /** Platforms that expose this calibration tab, derived from registered [ecu.api.EcuModule] workflows. */
    val platforms: Set<EcuPlatform>
        get() = EcuModules.all
            .filter { workflowId in it.workflow.calibrationWorkflows }
            .map { it.platform }
            .toSet()

    /** Returns the display label appropriate for the active platform. */
    fun labelFor(platform: EcuPlatform): String =
        EcuModules.forPlatform(platform).workflow.calibrationLabel(workflowId) ?: label

    /** Returns the tooltip appropriate for the active platform. */
    fun tooltipFor(platform: EcuPlatform): String =
        EcuModules.forPlatform(platform).workflow.calibrationTooltip(workflowId) ?: tooltip
}
