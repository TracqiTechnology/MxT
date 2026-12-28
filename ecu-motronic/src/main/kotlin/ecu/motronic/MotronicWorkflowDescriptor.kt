package ecu.motronic

import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroup
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.EcuFileSource
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch Motronic 3.8x–5.9x (e.g., 1.8T AGU).
 */
object MotronicWorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MOTRONIC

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

    override val mafHousings = listOf(
        // "Stock MAF housing ID is about 2.45" (62mm), and VR6 housing ID is about 2.75" (70mm)" (1.8T):
        // https://www.audiforums.com/forum/b5-models-69/maf-diameters-191226/
        EcuWorkflowDescriptor.MafHousing("Stock 62 mm", 62.0),
        // TT 225 / VR6, listed under "maf housing diameters(id)":
        // https://www.audiworld.com/forums/tt-mk1-discussion-9/tt-maf-housing-diameter-i-want-complete-my-chart-1880457/
        EcuWorkflowDescriptor.MafHousing("70 mm", 70.0),
        // RS4, Bosch 0280218067: "comes premounted in a 82mm inner diameter tube" (often sold as "83 mm"):
        // https://www.ms4x.net/index.php?title=Aftermarket_Upgrade_Sensor_Data
        EcuWorkflowDescriptor.MafHousing("82 mm", 82.0),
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
        hasTorqueMonitor = false,
        hasKfmirl = false,
        usesFgat0InsteadOfKrkte = true,
        supportsPressureBasedKfmiop = false,
        supportsPressureBasedLdrpid = false,
        supportsOptimizer = false,
        supportsSimulator = false,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = StandardWorkflowCopy.ME7_STYLE_FUELING_COPY
    override val plsolCopy = StandardWorkflowCopy.STATIC_VE_PLSOL_COPY

    override val calibrationGroups: List<CalibrationGroup> = listOf(
        CalibrationGroup(
            CalibrationGroupId.FUELING,
            listOf(CalibrationStepId.INJECTORS, CalibrationStepId.CLOSED_LOOP, CalibrationStepId.OPEN_LOOP)
        ),
        CalibrationGroup(
            CalibrationGroupId.AIR_MODEL,
            listOf(CalibrationStepId.ALPHA_N)
        ),
        CalibrationGroup(
            CalibrationGroupId.TORQUE_TIMING,
            listOf(CalibrationStepId.TORQUE_TIMING)
        ),
        CalibrationGroup(
            CalibrationGroupId.BOOST,
            listOf(CalibrationStepId.BOOST_CONTROL)
        )
    )

    override val quietStops: Map<CalibrationStepId, Set<String>> = mapOf(
        CalibrationStepId.ALPHA_N to emptySet(),
        CalibrationStepId.OPEN_LOOP to setOf("Lambda Target"),
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER
    )

    override val ecuFileSources: List<EcuFileSource> = listOf(EcuFileSource.BIN_SNIFFER)

    override fun stepGuide(step: CalibrationStepId, view: String?): String = "technical/motronic/motronic-tuning-workflow.md" + when (step) {
        CalibrationStepId.INJECTORS -> "#fueling"
        CalibrationStepId.CLOSED_LOOP -> "#closed-loop-and-open-loop-mlhfm-correction"
        CalibrationStepId.OPEN_LOOP -> "#closed-loop-and-open-loop-mlhfm-correction"
        CalibrationStepId.ALPHA_N -> "#kftlws-wdkugdn"
        CalibrationStepId.TORQUE_TIMING ->
            if (isTimingView(view)) "#kfzwopt-and-kfzw-ignition" else "#kfmdopt-kfmiop"
        CalibrationStepId.BOOST_CONTROL -> "#ldrpid"
        else -> ""
    }

    private fun isTimingView(view: String?): Boolean =
        view != null && view.split(" / ").any {
            val t = it.trim()
            t.equals(nomenclature.kfzwopLabel, ignoreCase = true) || t.equals("KFZW", ignoreCase = true)
        }
}
