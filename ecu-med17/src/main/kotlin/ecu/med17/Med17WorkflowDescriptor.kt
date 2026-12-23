package ecu.med17

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId

/**
 * Workflow descriptor for Bosch MED17.x (e.g., 2.5 TFSI DAZA/DNWA RS3/TTRS, DS1 dual-injection).
 */
object Med17WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MED17
    override val stability: StabilityLevel = StabilityLevel.BETA

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKATE",
        kfmiopLabel = "KFLMIOP",
        kfmirlLabel = "KFLMIRL",
        kfzwopLabel = "KFZWOP",
        kfvpdksdLabel = "KFVPDKSD/E",
        wdkugdnLabel = "WDKUGDN",
        fuelingTooltip = "KRKATE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (%)",
        plsolSubtitle = "Requested Boost (psrs_w)"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = true,
        hasFuelTrimRkw = true,
        hasMafScaling = false,
        hasMlhfmTable = false,
        hasAlphaN = false,
        has5120Hack = false,
        hasKfpbrkVeModel = false,
        hasWidebandWotClosedLoop = true,
        hasDs1FlexMapSwitch = true,
        hasMultiSwitchKfzw = true,
        defaultForceMultiSwitchKfzw = false,
        hasTeminCard = false,
        hasKfmizufilAudit = false,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = EcuWorkflowDescriptor.FuelingCopy(
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated. MED17 port injectors are typically rated at 3.0 bar gauge.",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). MED17 compensates for this via the TVUB map. Stock port injectors are typically 0.7–1.0 ms."
    )

    override val plsolCopy = EcuWorkflowDescriptor.PlsolCopy(
        iatTooltip = "Logged charge air temperature (°C) for reference. On MED17, fupsrls_w already incorporates intake air temperature; the psrs_w curve uses fupsrls_w and pbrints_w directly.",
        kfurlLabel = "fupsrls_w (≈KFURL)",
        kfurlTooltip = "MED17 pressure→load conversion slope fupsrls_w (%/hPa, temperature-compensated). Computed and adapted at runtime; auto-filled from WOT log mean."
    )

    override val calibrationWorkflows: List<CalibrationWorkflowId> = listOf(
        CalibrationWorkflowId.FUELING,
        CalibrationWorkflowId.DUAL_INJECTION,
        CalibrationWorkflowId.FUEL_TRIM,
        CalibrationWorkflowId.PLSOL,
        CalibrationWorkflowId.KFMIOP,
        CalibrationWorkflowId.KFMIRL,
        CalibrationWorkflowId.KFZWOP,
        CalibrationWorkflowId.KFZW,
        CalibrationWorkflowId.LDRPID
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.A2L_GENERATOR
    )

    override fun calibrationGuide(id: CalibrationWorkflowId): String = "documentation/med17-calibration-guide.md" + when (id) {
        CalibrationWorkflowId.FUELING -> "#fueling-krkate--injector-scaling"
        CalibrationWorkflowId.DUAL_INJECTION -> "#dual-injection-krkate_pfi--krkate_gdi"
        CalibrationWorkflowId.FUEL_TRIM -> "#fuel-trim-rk_w-correction"
        CalibrationWorkflowId.PLSOL -> "#plsol-pressure-to-load-conversion"
        CalibrationWorkflowId.KFMIOP -> "#kflmiop-loadfill-to-torque"
        CalibrationWorkflowId.KFMIRL -> "#kflmirl-torque-to-loadfill"
        CalibrationWorkflowId.KFZWOP -> "#kfzwop-optimal-ignition-timing"
        CalibrationWorkflowId.KFZW -> "#kfzw2-ignition-timing"
        CalibrationWorkflowId.LDRPID -> "#ldrpid-feed-forward-pid"
        else -> ""
    }

    override val optimizerGuide: String? = "documentation/med17-calibration-guide.md#optimizer-med17"
}
