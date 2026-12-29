package ecu.med17

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.lambdatarget.LambdaTargetResolver
import domain.model.pidgains.OscillationSpec
import domain.model.range.RangeSpec
import domain.port.CalibrationState
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroup
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.EcuWorkflowDescriptor.EcuFileSource
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily

/**
 * Workflow descriptor for Bosch MED17.x (e.g., 2.5 TFSI DAZA/DNWA RS3/TTRS, DS1 dual-injection).
 */
object Med17WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MED17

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
        hasTorqueMonitor = false,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = false,
        displaysAbsoluteBoostMbar = true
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

    override val calibrationGroups: List<CalibrationGroup> = listOf(
        CalibrationGroup(
            CalibrationGroupId.RANGE,
            listOf(CalibrationStepId.RANGE)
        ),
        CalibrationGroup(
            CalibrationGroupId.FUELING,
            listOf(
                CalibrationStepId.INJECTORS,
                CalibrationStepId.PFI_SHARE,
                CalibrationStepId.FUEL_TRIM,
                CalibrationStepId.LAMBDA_TARGET,
            )
        ),
        CalibrationGroup(
            CalibrationGroupId.AIR_MODEL,
            listOf(CalibrationStepId.PRESSURE_SENSORS)
        ),
        CalibrationGroup(
            CalibrationGroupId.TORQUE_TIMING,
            listOf(CalibrationStepId.TORQUE_TIMING)
        ),
        CalibrationGroup(
            CalibrationGroupId.BOOST,
            listOf(CalibrationStepId.SIGNAL_CHAIN, CalibrationStepId.BOOST_REQUEST, CalibrationStepId.BOOST_CONTROL)
        )
    )

    override val quietStops: Map<CalibrationStepId, Set<String>> = mapOf(
        CalibrationStepId.LAMBDA_TARGET to emptySet(),
        CalibrationStepId.TORQUE_TIMING to setOf("Pedal"),
        CalibrationStepId.BOOST_CONTROL to setOf("Faults"),
        CalibrationStepId.INTAKE_TEMP to emptySet(),
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.AXIS_RESCALER,
        ToolsWorkflowId.XDF_GENERATOR,
    )

    override val ecuFileSources: List<EcuFileSource> = listOf(EcuFileSource.A2L)

    override val lambdaTarget: LambdaTargetResolver = Med17LambdaTargetResolver(allowSwitches = true)

    override fun offersStep(step: CalibrationStepId, tables: List<Pair<TableDefinition, Map3d>>): Boolean = when (step) {
        CalibrationStepId.PFI_SHARE -> PFI_FAMILIES.any { family ->
            val catalog = Ds1MapWriteTargetPolicy.discoverTargets(family, tables)
            catalog.nativeTables.isNotEmpty() || catalog.hasSwitchSlots
        }
        CalibrationStepId.LAMBDA_TARGET -> lambdaTarget.resolve(CalibrationState(tables = tables), false).hasAnyWritable
        else -> true
    }

    override val range: RangeSpec get() = Med17Range.spec
    override val unlistedCopiesOf: (TableDefinition) -> Boolean = Med17Range::isIgnition

    // MED17 Funktionsrahmen lines 108847-108849 (gain factors), 108931 (T0 = 0.05 s), 109521-109523 (limiter), 143148 (fho = pu_w / 1013 hPa)
    override val oscillationRun = OscillationSpec(
        steadyP = "LDRQ0ST",
        steadyI = "LDRQ1ST",
        limiters = listOf("KLUMDYLDRL", "KLUMDYLDRR"),
        sampleTimeSec = 0.05,
        gainFactors = domain.model.pidgains.GainFactorSpec(
            pGear = "KLLDRQ0GANG", pAltitude = "KFLDRQ0H",
            iGear = "KLLDRQ1GANG", iAltitude = "KFLDRQ1H",
            dGear = "KLLDRQ2GANG", dAltitude = "KFLDRQ2H"
        )
    )

    override fun stepGuide(step: CalibrationStepId, view: String?): String = "documentation/med17-calibration-guide.md" + when (step) {
        CalibrationStepId.RANGE -> "#range-stretch-the-axes-the-logs-run-past"
        CalibrationStepId.INJECTORS ->
            if (view.equals("Dual Injection", ignoreCase = true)) "#dual-injection-krkate_pfi--krkate_gdi"
            else "#fueling-krkate--injector-scaling"
        CalibrationStepId.PFI_SHARE -> "#dual-injection-krkate_pfi--krkate_gdi"
        CalibrationStepId.FUEL_TRIM -> "#fuel-trim-rk_w-correction"
        CalibrationStepId.LAMBDA_TARGET -> "#lambda-target"
        CalibrationStepId.PRESSURE_SENSORS -> "#pressure-sensors"
        CalibrationStepId.TORQUE_TIMING ->
            if (isTimingView(view)) "#kfzwop-optimal-ignition-timing" else "#kflmiop-loadfill-to-torque"
        CalibrationStepId.SIGNAL_CHAIN -> "#optimizer-med17"
        CalibrationStepId.BOOST_REQUEST -> "#plsol-pressure-to-load-conversion"
        CalibrationStepId.BOOST_CONTROL -> "#ldrpid-feed-forward-pid"
        else -> ""
    }

    private val PFI_FAMILIES = listOf(
        CalibrationMapFamily.KRKATE_PFI,
        CalibrationMapFamily.PFI_SHARE_WARM,
        CalibrationMapFamily.PFI_SHARE_AVG_TEMP,
    )

    private fun isTimingView(view: String?): Boolean =
        view != null && view.split(" / ").any {
            val t = it.trim()
            t.equals(nomenclature.kfzwopLabel, ignoreCase = true) || t.equals("KFZW", ignoreCase = true)
        }
}
