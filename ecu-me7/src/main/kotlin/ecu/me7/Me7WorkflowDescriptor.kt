package ecu.me7

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch ME7.x (e.g., 2.7T S4/RS4, 1.8T, VR6).
 */
object Me7WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.ME7
    override val stability: StabilityLevel = StabilityLevel.STABLE

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKTE",
        kfmiopLabel = "KFMIOP",
        kfmirlLabel = "KFMIRL",
        kfzwopLabel = "KFZWOP",
        kfvpdksdLabel = "KFVPDKSD/E",
        wdkugdnLabel = "WDKUGDN",
        fuelingTooltip = "KRKTE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (%)",
        plsolSubtitle = "Requested Boost"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = false,
        hasFuelTrimRkw = false,
        hasMafScaling = true,
        hasMlhfmTable = true,
        hasAlphaN = true,
        has5120Hack = true,
        hasKfpbrkVeModel = true,
        hasWidebandWotClosedLoop = false,
        hasDs1FlexMapSwitch = false,
        hasMultiSwitchKfzw = false,
        defaultForceMultiSwitchKfzw = false,
        hasTeminCard = true,
        hasFkkvsTab = true,
        hasKfmizufilAudit = true,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = true
    )

    override val fuelingCopy = StandardWorkflowCopy.ME7_STYLE_FUELING_COPY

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
        CalibrationWorkflowId.LDRPID,
        CalibrationWorkflowId.INTAKE_TEMP,
        CalibrationWorkflowId.ME7_MAPS
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.A2L_GENERATOR,
        ToolsWorkflowId.RAM_SNIFFER
    )
}
