package ecu.med9

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch MED9.x (e.g., 2.0 TFSI EA113 Golf GTI / S3 / A3).
 */
object Med9WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MED9
    override val stability: StabilityLevel = StabilityLevel.ALPHA

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKATE",
        kfmiopLabel = "KFMIOP",
        kfmirlLabel = "KFMIRL",
        kfzwopLabel = "KFZWOP",
        kfvpdksdLabel = "KFVPDKLD",
        wdkugdnLabel = "WDKUGDN",
        fuelingTooltip = "KRKATE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (%)",
        plsolSubtitle = "Requested Boost"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = false,
        hasFuelTrimRkw = false,
        hasMafScaling = false,
        hasMlhfmTable = false,
        hasAlphaN = true,
        has5120Hack = false,
        hasKfpbrkVeModel = true,
        hasWidebandWotClosedLoop = false,
        hasDs1FlexMapSwitch = false,
        hasMultiSwitchKfzw = true,
        defaultForceMultiSwitchKfzw = true,
        hasTeminCard = true,
        hasFkkvsTab = true,
        hasKfmizufilAudit = false,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = EcuWorkflowDescriptor.FuelingCopy(
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated (e.g. 100 bar for MED9 DI).",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). MED9 compensates for this via the TVUB map. Direct injectors typically have shorter dead times."
    )

    override val plsolCopy = StandardWorkflowCopy.STATIC_VE_PLSOL_COPY

    override val calibrationWorkflows: List<CalibrationWorkflowId> = listOf(
        CalibrationWorkflowId.FUELING,
        CalibrationWorkflowId.CLOSED_LOOP,
        CalibrationWorkflowId.OPEN_LOOP,
        CalibrationWorkflowId.PLSOL,
        CalibrationWorkflowId.KFMIOP,
        CalibrationWorkflowId.KFMIRL,
        CalibrationWorkflowId.KFZWOP,
        CalibrationWorkflowId.KFZW,
        CalibrationWorkflowId.KFVPDKSD,
        CalibrationWorkflowId.WDKUGDN,
        CalibrationWorkflowId.LDRPID
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.A2L_GENERATOR,
        ToolsWorkflowId.XDF_GENERATOR,
        ToolsWorkflowId.RAM_SNIFFER
    )

    override fun calibrationGuide(id: CalibrationWorkflowId): String = "technical/med9/med9-tuning-workflow.md" + when (id) {
        CalibrationWorkflowId.FUELING -> "#fueling-krkate-and-injector-scaling"
        CalibrationWorkflowId.CLOSED_LOOP -> "#closed-loop-and-open-loop-not-available"
        CalibrationWorkflowId.OPEN_LOOP -> "#closed-loop-and-open-loop-not-available"
        CalibrationWorkflowId.PLSOL -> "#plsol-pressure-to-load"
        CalibrationWorkflowId.KFMIOP -> "#kfmiop-optimal-torque"
        CalibrationWorkflowId.KFMIRL -> "#kfmirl-torque-to-load"
        CalibrationWorkflowId.KFZWOP -> "#kfzwop-and-kfzw-ignition"
        CalibrationWorkflowId.KFZW -> "#kfzwop-and-kfzw-ignition"
        CalibrationWorkflowId.KFVPDKSD -> "#kfvpdkld-max-permissible-pressure-ratio"
        CalibrationWorkflowId.WDKUGDN -> "#wdkugdn-throttle-angle-without-restriction"
        CalibrationWorkflowId.LDRPID -> "#ldrpid-boost-control-linearization"
        else -> ""
    }

    override val optimizerGuide: String? = "technical/med9/med9-tuning-workflow.md#optimizer"
}
