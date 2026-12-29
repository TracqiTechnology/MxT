package ecu.me7

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.lambdatarget.LambdaTargetResolver
import domain.model.pidgains.OscillationSpec
import domain.port.CalibrationState
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroup
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.EcuFileSource
import ecu.api.EcuWorkflowDescriptor.SettingsPage
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch ME7.x (e.g., 2.7T S4/RS4, 1.8T, VR6).
 */
object Me7WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.ME7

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

    override val mafHousings = listOf(
        // Bore of the tube each sensor is sold in (https://www.ms4x.net/index.php?title=Aftermarket_Upgrade_Sensor_Data).
        // S4, Bosch 0280218038: "comes premounted in a 73mm inner diameter tube".
        EcuWorkflowDescriptor.MafHousing("Stock 73 mm", 73.0),
        // RS4, Bosch 0280218067: "comes premounted in a 82mm inner diameter tube" (often sold as "83 mm").
        EcuWorkflowDescriptor.MafHousing("82 mm RS4", 82.0),
        // "constant 85mm inside diameter": https://www.034motorsport.com/maf-housing-2-7t-hitachi-85mm-id.html
        EcuWorkflowDescriptor.MafHousing("85 mm Hitachi", 85.0),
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
        hasTorqueMonitor = true,
        scalesTorqueReference = true,
        hasCamSwitchedTiming = true,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = true
    )

    override val fuelingCopy = StandardWorkflowCopy.ME7_STYLE_FUELING_COPY

    override val plsolCopy = StandardWorkflowCopy.STATIC_VE_PLSOL_COPY

    override val calibrationGroups: List<CalibrationGroup> = listOf(
        CalibrationGroup(
            CalibrationGroupId.FUELING,
            listOf(
                CalibrationStepId.INJECTORS,
                CalibrationStepId.CLOSED_LOOP,
                CalibrationStepId.OPEN_LOOP,
                CalibrationStepId.LAMBDA_TARGET,
            )
        ),
        CalibrationGroup(
            CalibrationGroupId.AIR_MODEL,
            listOf(CalibrationStepId.MAP_SENSOR, CalibrationStepId.VE_MODEL, CalibrationStepId.ALPHA_N, CalibrationStepId.DISPLACEMENT)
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
                CalibrationStepId.BOOST_CONTROL,
                CalibrationStepId.INTAKE_TEMP
            )
        ),
        CalibrationGroup(
            CalibrationGroupId.ENGINE_SPEED,
            listOf(CalibrationStepId.REV_LIMIT, CalibrationStepId.IDLE)
        ),
        CalibrationGroup(
            CalibrationGroupId.DRIVETRAIN,
            listOf(
                CalibrationStepId.SPEED_LIMIT,
                CalibrationStepId.WHEELS_GEARS,
                CalibrationStepId.TRACTION,
            )
        )
    )

    override val quietStops: Map<CalibrationStepId, Set<String>> = mapOf(
        CalibrationStepId.INJECTORS to setOf("FKKVS"),
        CalibrationStepId.LAMBDA_TARGET to emptySet(),
        CalibrationStepId.ALPHA_N to emptySet(),
        CalibrationStepId.DISPLACEMENT to emptySet(),
        CalibrationStepId.TORQUE_TIMING to setOf("Pedal"),
        CalibrationStepId.BOOST_CONTROL to setOf("Faults"),
        CalibrationStepId.INTAKE_TEMP to emptySet(),
    )

    override val settingsPages: List<SettingsPage> = listOf(
        SettingsPage(
            CalibrationStepId.REV_LIMIT, "Rev limit",
            listOf(
                "NMAX", "NMAXOG", "DNMAXH", "NMAXF", "VNMX", "ITNMXH", "TNMXH", "TMOTNMX", "CWNMAXMD",
                "KFTSRL", "FTOMN",
            )
        ),
        SettingsPage(CalibrationStepId.IDLE, "Idle speed", listOf("NLLM", "NFSM")),
        SettingsPage(CalibrationStepId.SPEED_LIMIT, "Speed limit", listOf("VMAXNB")),
        SettingsPage(
            CalibrationStepId.WHEELS_GEARS, "Wheels & gears",
            listOf("AIMVM", "CWGGVFZG") + (1..6).flatMap { listOf("NVQUOT${it}O", "NVQUOT${it}U") }
        ),
        SettingsPage(
            CalibrationStepId.TRACTION, "Traction",
            listOf("CWMSRCAN", "KLDMASRL", "NASNOTKL", "NWPMBBR", "VWPMBBR")
        ),
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.LIMIT_MAPS
    )

    override val ecuFileSources: List<EcuFileSource> = listOf(EcuFileSource.A2L, EcuFileSource.BIN_SNIFFER)

    // ME7 Funktionsrahmen me7-raw.txt line 144467 (T0 = 0.05 s)
    override val oscillationRun = OscillationSpec(
        steadyP = "LDRQ0S",
        steadyI = "LDRQ1ST",
        limiters = listOf("UMDYLDR"),
        sampleTimeSec = 0.05
    )

    override val lambdaTarget: LambdaTargetResolver = Me7LambdaTargetResolver

    override fun offersStep(step: CalibrationStepId, tables: List<Pair<TableDefinition, Map3d>>): Boolean {
        if (step != CalibrationStepId.LAMBDA_TARGET) return true
        return lambdaTarget.resolve(CalibrationState(tables = tables), false).hasAnyWritable
    }

    override fun stepGuide(step: CalibrationStepId, view: String?): String = "documentation/me7-calibration-guide.md" + when (step) {
        CalibrationStepId.INJECTORS -> "#fueling-krkte--injector-scaling"
        CalibrationStepId.CLOSED_LOOP -> "#closed-loop-mlhfm"
        CalibrationStepId.OPEN_LOOP -> "#open-loop-mlhfm"
        CalibrationStepId.LAMBDA_TARGET -> "#lambda-target"
        CalibrationStepId.MAP_SENSOR -> "#limits--map"
        CalibrationStepId.VE_MODEL -> "#ve-model"
        CalibrationStepId.SIGNAL_CHAIN -> "#optimizer"
        CalibrationStepId.ALPHA_N -> "#wdkugdn-throttle-body-choke-point"
        CalibrationStepId.DISPLACEMENT -> "#displacement"
        CalibrationStepId.TORQUE_TIMING ->
            if (isTimingView(view)) "#kfzwop-optimal-ignition-timing" else "#kfmiop-loadfill-to-torque"
        CalibrationStepId.BOOST_REQUEST -> "#plsol---pressure-to-load-conversion"
        CalibrationStepId.THROTTLE_HANDOFF -> "#kfvpdksd-throttle-transition"
        CalibrationStepId.BOOST_CONTROL -> "#ldrpid-feed-forward-pid"
        CalibrationStepId.INTAKE_TEMP -> "#intake-temp"
        CalibrationStepId.REV_LIMIT -> "#rev-limit"
        CalibrationStepId.IDLE -> "#idle"
        CalibrationStepId.SPEED_LIMIT -> "#speed-limit"
        CalibrationStepId.WHEELS_GEARS -> "#wheels--gears"
        CalibrationStepId.TRACTION -> "#traction"
        else -> ""
    }

    private fun isTimingView(view: String?): Boolean =
        view != null && view.split(" / ").any {
            val t = it.trim()
            t.equals(nomenclature.kfzwopLabel, ignoreCase = true) || t.equals("KFZW", ignoreCase = true)
        }
}
