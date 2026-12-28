package ecu.med9

import data.model.EcuPlatform
import domain.model.pidgains.OscillationSpec
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroup
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.EcuFileSource
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch MED9.x (e.g., 2.0 TFSI EA113 Golf GTI / S3 / A3).
 */
object Med9WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MED9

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
        hasTorqueMonitor = false,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = EcuWorkflowDescriptor.FuelingCopy(
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated (e.g. 100 bar for MED9 DI).",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). MED9 compensates for this via the TVUB map. Direct injectors typically have shorter dead times."
    )

    override val plsolCopy = StandardWorkflowCopy.STATIC_VE_PLSOL_COPY

    override val calibrationGroups: List<CalibrationGroup> = listOf(
        CalibrationGroup(
            CalibrationGroupId.FUELING,
            listOf(CalibrationStepId.INJECTORS, CalibrationStepId.CLOSED_LOOP, CalibrationStepId.OPEN_LOOP)
        ),
        CalibrationGroup(
            CalibrationGroupId.AIR_MODEL,
            listOf(CalibrationStepId.VE_MODEL, CalibrationStepId.ALPHA_N)
        ),
        CalibrationGroup(
            CalibrationGroupId.TORQUE_TIMING,
            listOf(CalibrationStepId.TORQUE_TIMING)
        ),
        CalibrationGroup(
            CalibrationGroupId.BOOST,
            listOf(
                CalibrationStepId.SIGNAL_CHAIN,
                CalibrationStepId.BOOST_REQUEST,
                CalibrationStepId.THROTTLE_HANDOFF,
                CalibrationStepId.BOOST_CONTROL
            )
        )
    )

    override val quietStops: Map<CalibrationStepId, Set<String>> = mapOf(
        CalibrationStepId.INJECTORS to setOf("FKKVS"),
        CalibrationStepId.ALPHA_N to emptySet(),
        CalibrationStepId.TORQUE_TIMING to setOf("Pedal"),
        CalibrationStepId.BOOST_CONTROL to setOf("Faults"),
        CalibrationStepId.OPEN_LOOP to setOf("Lambda Target"),
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.XDF_GENERATOR
    )

    override val ecuFileSources: List<EcuFileSource> = listOf(EcuFileSource.A2L, EcuFileSource.BIN_SNIFFER)

    // Private A2L example/med9/a2l/D915A_N43J050.A2L: TLDIAN (198864) and TLDIAPN (198884)
    // use 0.05 s/step (592455); gains use %/100 hPa (591375).
    override val oscillationRun = OscillationSpec(
        steadyP = "LDRQ0S",
        steadyI = "LDRQ1ST",
        limiters = listOf("UMDYLDR"),
        sampleTimeSec = 0.05
    )

    override fun stepGuide(step: CalibrationStepId, view: String?): String = "technical/med9/med9-tuning-workflow.md" + when (step) {
        CalibrationStepId.INJECTORS -> "#fueling-krkate-and-injector-scaling"
        CalibrationStepId.CLOSED_LOOP -> "#closed-loop-and-open-loop-not-available"
        CalibrationStepId.OPEN_LOOP -> "#closed-loop-and-open-loop-not-available"
        CalibrationStepId.VE_MODEL, CalibrationStepId.SIGNAL_CHAIN -> "#optimizer"
        CalibrationStepId.ALPHA_N -> "#wdkugdn-throttle-angle-without-restriction"
        CalibrationStepId.TORQUE_TIMING ->
            if (isTimingView(view)) "#kfzwop-and-kfzw-ignition" else "#kfmiop-optimal-torque"
        CalibrationStepId.BOOST_REQUEST -> "#plsol-pressure-to-load"
        CalibrationStepId.THROTTLE_HANDOFF -> "#kfvpdkld-max-permissible-pressure-ratio"
        CalibrationStepId.BOOST_CONTROL -> "#ldrpid-boost-control-linearization"
        else -> ""
    }

    private fun isTimingView(view: String?): Boolean =
        view != null && view.split(" / ").any {
            val t = it.trim()
            t.equals(nomenclature.kfzwopLabel, ignoreCase = true) || t.equals("KFZW", ignoreCase = true)
        }
}
