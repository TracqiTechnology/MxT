package ecu.api

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.lambdatarget.LambdaTargetResolver
import domain.model.pidgains.OscillationSpec
import domain.model.range.RangeSpec

/**
 * UI-framework-agnostic description of an ECU family's calibration workflow, tools,
 * nomenclature, capabilities, and guidance copy.
 *
 * Eliminates scattered `if (platform == EcuPlatform.MED17)` switches across navigation,
 * Configuration, Fueling, KRKTE, KFMIOP, KFMIRL, KFZW, PLSOL, and DraftBanner.
 */
interface EcuWorkflowDescriptor {

    /** Platform-agnostic identifiers for Calibration groups in the rail. */
    enum class CalibrationGroupId {
        FUELING,
        AIR_MODEL,
        TORQUE_TIMING,
        BOOST,
        ENGINE_SPEED,
        DRIVETRAIN
    }

    /** Platform-agnostic identifiers for Calibration steps inside a group. */
    enum class CalibrationStepId {
        INJECTORS,
        PFI_SHARE,
        FUEL_TRIM,
        MAF,
        MAP_SENSOR,
        PRESSURE_SENSORS,
        VE_MODEL,
        ALPHA_N,
        DISPLACEMENT,
        TORQUE_TIMING,
        BOOST_REQUEST,
        THROTTLE_HANDOFF,
        BOOST_CONTROL,
        INTAKE_TEMP,
        REV_LIMIT,
        IDLE,
        SPEED_LIMIT,
        WHEELS_GEARS,
        TRACTION,
        LAMBDA_TARGET
    }

    /** One calibration group in the rail and the ordered steps it shows. */
    data class CalibrationGroup(
        val id: CalibrationGroupId,
        val steps: List<CalibrationStepId>
    )

    /**
     * A page of settings a tuner flips rather than calibrates. [title] names its one draft entry and [names] are the
     * constants and curves it owns, in the order the band and the draft name them. A [quiet] page never asks to be
     * done: no amber, no "Next", green once written.
     */
    data class SettingsPage(
        val step: CalibrationStepId,
        val title: String,
        val names: List<String>,
        val quiet: Boolean = true,
    )

    /** Platform-agnostic identifiers for Tools tabs. */
    enum class ToolsWorkflowId {
        XDF_GENERATOR,
        AXIS_RESCALER,
        LIMIT_MAPS
    }

    /** A way to make an `.ecu` file for the Logger. */
    enum class EcuFileSource {
        /** Read the variables and their addresses from an A2L. */
        A2L,

        /** Find the addresses of a reference BIN's variables in another BIN. */
        BIN_SNIFFER
    }

    /** Platform-specific map and parameter nomenclature. */
    data class Nomenclature(
        val krkteLabel: String,
        val fuelingPrimaryTabLabel: String = krkteLabel,
        val kfmiopLabel: String,
        val kfmirlLabel: String,
        val kfzwopLabel: String,
        val kfvpdksdLabel: String,
        val wdkugdnLabel: String,
        val fuelingTooltip: String,
        val kfzwLoadAxisLabel: String,
        val plsolSubtitle: String
    )

    /** Platform-specific fueling screen tooltips. */
    data class FuelingCopy(
        val ratedPressureTooltip: String,
        val deadTimeTooltip: String
    )

    /** Platform-specific PLSOL screen tooltips and parameter labels. */
    data class PlsolCopy(
        val iatTooltip: String,
        val kfurlLabel: String,
        val kfurlTooltip: String
    )

    /** Capability flags that gate optional workflow widgets without switching on [EcuPlatform]. */
    data class Capabilities(
        val hasDualInjection: Boolean = false,
        val hasFuelTrimRkw: Boolean = false,
        val hasMafScaling: Boolean = false,
        val hasMlhfmTable: Boolean = false,
        val hasAlphaN: Boolean = false,
        val has5120Hack: Boolean = false,
        val hasKfpbrkVeModel: Boolean = false,
        val hasWidebandWotClosedLoop: Boolean = false,
        val hasDs1FlexMapSwitch: Boolean = false,
        val hasMultiSwitchKfzw: Boolean = false,
        val defaultForceMultiSwitchKfzw: Boolean = false,
        val hasTeminCard: Boolean = true,
        val hasFkkvsTab: Boolean = false,
        val hasTorqueMonitor: Boolean = false,
        /** Torque & Timing has a Pedal tab where the definition holds a driver pedal map. */
        val hasPedalMaps: Boolean = false,
        /** The torque request goes to load through KFMIRL, the inverse of KFMIOP. */
        val hasKfmirl: Boolean = true,
        /** MDNORM and KFMDS are written along with a KFMIOP that goes onto another torque scale. */
        val scalesTorqueReference: Boolean = false,
        /** The intake cam switches between two timing maps: KFZW and KFZW2, KFZWOP and KFZWOP2. */
        val hasCamSwitchedTiming: Boolean = false,
        /** Intake Temp writes KFZWWLNM, so Knock can leave it the knock that rises with intake temperature. */
        val intakeTempWritesKfzwwlnm: Boolean = false,
        val usesFgat0InsteadOfKrkte: Boolean = false,
        val supportsPressureBasedKfmiop: Boolean = true,
        val supportsPressureBasedLdrpid: Boolean = true,
        val supportsOptimizer: Boolean = true,
        val supportsSimulator: Boolean = false,
        val supportsNativeChecksums: Boolean = false,
        /** Boost is shown as the absolute pressure the car logs, in mbar; else in psi over ambient. */
        val displaysAbsoluteBoostMbar: Boolean = false
    )

    /** A MAF housing by the diameter of its bore, which is what airflow scales with. */
    data class MafHousing(val label: String, val diameterMm: Double)

    /** The housings Setup and the MLHFM pages offer, the stock one first. A diameter needs a source beside it. */
    val mafHousings: List<MafHousing> get() = emptyList()

    val platform: EcuPlatform
    val nomenclature: Nomenclature
    val capabilities: Capabilities
    val fuelingCopy: FuelingCopy
    val plsolCopy: PlsolCopy

    /** Ordered list of Calibration groups visible in the rail for this ECU family. */
    val calibrationGroups: List<CalibrationGroup>

    /** Steps named in Setup as unavailable in this family. */
    val notOnFamilyYet: List<CalibrationStepId> get() = emptyList()

    /** Steps or individual views that show completed writes, but never request one. Empty views means the whole step. */
    val quietStops: Map<CalibrationStepId, Set<String>> get() = emptyMap()

    /** The settings pages of this family, in rail order. One list drives each page, Setup's rows and the draft entry. */
    val settingsPages: List<SettingsPage> get() = emptyList()

    /** Ordered list of Tools workflows visible for this ECU family. */
    val toolsWorkflows: List<ToolsWorkflowId>

    /** The ways this family's `.ecu` can be made from the Logger's Variables, in menu order. */
    val ecuFileSources: List<EcuFileSource>

    /** Shared calibration axes, or null for a family without it. */
    val range: RangeSpec? get() = null

    /**
     * The listed maps that software may keep two copies of which no definition lists, straight after the map
     * (`domain.model.sharedaxis.AxisFamilies` finds them by their bytes). Null where no platform rule says so.
     */
    val unlistedCopiesOf: ((TableDefinition) -> Boolean)? get() = null

    /** Steady-state oscillation run symbols and sample time, or null when not grounded for this family. */
    val oscillationRun: OscillationSpec? get() = null

    /** Full-load lambda target resolver for this ECU family, or null when the family has no Lambda Target step. */
    val lambdaTarget: LambdaTargetResolver? get() = null

    /** False hides a listed step for this file (e.g., PFI Share without port injection). Default true. */
    fun offersStep(step: CalibrationStepId, tables: List<Pair<TableDefinition, Map3d>>): Boolean = true

    /**
     * Where "How to use" leads for a calibration step: this family's guide in the repository, at the step's section.
     * [view] picks between today's two pages where a step still shows two behind pills.
     */
    fun stepGuide(step: CalibrationStepId, view: String? = null): String

    /**
     * Non-null refusal message when mbar pressure-to-load KFMIOP rescaling must not write to
     * [tableDefinition] on this ECU family (e.g., Motronic ms/rev load without a MAP sensor).
     */
    fun kfmiopWriteBlockedReason(tableDefinition: TableDefinition? = null): String? {
        if (!capabilities.supportsPressureBasedKfmiop) {
            return "${platform.name} uses ms/rev load without a MAP sensor. MxT's mbar pressure-to-load " +
                "rescaler is not valid for ${nomenclature.kfmiopLabel}; writing is blocked to protect your BIN."
        }
        if (tableDefinition != null &&
            (isMsPerRevUnit(tableDefinition.xAxis?.unit) || isMsPerRevUnit(tableDefinition.yAxis?.unit))
        ) {
            return "${tableDefinition.tableName} uses ms/rev load units, not % relative charge. " +
                "Writing mbar-rescaled values is blocked to protect your BIN."
        }
        return null
    }

    /**
     * Non-null refusal message when mbar-based LDRPID boost-control linearization must not write
     * to [kfldrlDef] / [kfldimxDef] on this ECU family (e.g., Motronic ms/rev KFLDS/LDSMXN).
     */
    fun ldrpidWriteBlockedReason(
        kfldrlDef: TableDefinition? = null,
        kfldimxDef: TableDefinition? = null
    ): String? {
        if (!capabilities.supportsPressureBasedLdrpid) {
            return "${platform.name} boost tables (KFLDS / LDSMXN) use ms/rev load targets without a MAP sensor. " +
                "MxT's mbar LDRPID calculator is not valid for ${platform.name}; writing is blocked to protect your BIN."
        }
        val badTable = listOfNotNull(kfldrlDef, kfldimxDef).firstOrNull { def ->
            isMsPerRevUnit(def.zAxis.unit) || isMsPerRevUnit(def.xAxis?.unit) || isMsPerRevUnit(def.yAxis?.unit)
        }
        if (badTable != null) {
            return "${badTable.tableName} uses ms/rev units instead of % / mbar. " +
                "Writing mbar-derived LDRPID values is blocked to protect your BIN."
        }
        return null
    }
}

private val MS_PER_REV_UNIT = Regex("""ms\s*/\s*rev|ms/u""", RegexOption.IGNORE_CASE)

private fun isMsPerRevUnit(unit: String?): Boolean =
    unit != null && MS_PER_REV_UNIT.containsMatchIn(unit)
