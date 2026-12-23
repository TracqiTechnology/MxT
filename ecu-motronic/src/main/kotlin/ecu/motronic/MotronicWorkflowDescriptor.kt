package ecu.motronic

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch Motronic 3.8x–5.9x (e.g., 1.8T AGU).
 */
object MotronicWorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MOTRONIC
    override val stability: StabilityLevel = StabilityLevel.ALPHA

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKTE",
        fuelingPrimaryTabLabel = "FGAT0",
        kfmiopLabel = "KFMDOPT",
        kfmirlLabel = "KFMIRL",
        kfzwopLabel = "KFZWOPT",
        kfvpdksdLabel = "KFVPDKSD/E",
        wdkugdnLabel = "KFTLWS",
        fuelingTooltip = "KRKTE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (ms)",
        plsolSubtitle = "Requested Boost"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = false,
        hasFuelTrimRkw = false,
        hasMafScaling = true,
        hasMlhfmTable = true,
        hasAlphaN = false,
        has5120Hack = false,
        hasKfpbrkVeModel = false,
        hasWidebandWotClosedLoop = false,
        hasDs1FlexMapSwitch = false,
        hasMultiSwitchKfzw = false,
        defaultForceMultiSwitchKfzw = false,
        hasTeminCard = true,
        hasFkkvsTab = false,
        hasKfmizufilAudit = false,
        usesFgat0InsteadOfKrkte = true,
        supportsPressureBasedKfmiop = false,
        supportsPressureBasedLdrpid = false,
        supportsOptimizer = false,
        supportsSimulator = false,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = StandardWorkflowCopy.ME7_STYLE_FUELING_COPY
    override val plsolCopy = StandardWorkflowCopy.STATIC_VE_PLSOL_COPY

    override val calibrationWorkflows: List<CalibrationWorkflowId> = listOf(
        CalibrationWorkflowId.FUELING,
        CalibrationWorkflowId.CLOSED_LOOP,
        CalibrationWorkflowId.OPEN_LOOP,
        CalibrationWorkflowId.KFMIOP,
        CalibrationWorkflowId.KFZWOP,
        CalibrationWorkflowId.KFZW,
        CalibrationWorkflowId.WDKUGDN,
        CalibrationWorkflowId.LDRPID
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.RAM_SNIFFER
    )

    override fun calibrationGuide(id: CalibrationWorkflowId): String = "technical/motronic/motronic-tuning-workflow.md" + when (id) {
        CalibrationWorkflowId.FUELING -> "#fueling"
        CalibrationWorkflowId.CLOSED_LOOP -> "#closed-loop-and-open-loop-mlhfm-correction"
        CalibrationWorkflowId.OPEN_LOOP -> "#closed-loop-and-open-loop-mlhfm-correction"
        CalibrationWorkflowId.KFMIOP -> "#kfmdopt-kfmiop"
        CalibrationWorkflowId.KFZWOP -> "#kfzwopt-and-kfzw-ignition"
        CalibrationWorkflowId.KFZW -> "#kfzwopt-and-kfzw-ignition"
        CalibrationWorkflowId.WDKUGDN -> "#kftlws-wdkugdn"
        CalibrationWorkflowId.LDRPID -> "#ldrpid"
        else -> ""
    }

    override val optimizerGuide: String? = null
}
