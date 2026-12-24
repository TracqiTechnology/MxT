package ecu.api

import data.model.EcuPlatform
import data.model.StabilityLevel
import data.parser.xdf.TableDefinition

/**
 * UI-framework-agnostic description of an ECU family's calibration workflow, tools,
 * nomenclature, capabilities, and guidance copy.
 *
 * Eliminates scattered `if (platform == EcuPlatform.MED17)` switches across navigation,
 * Configuration, Fueling, KRKTE, KFMIOP, KFMIRL, KFZW, PLSOL, and DraftBanner.
 */
interface EcuWorkflowDescriptor {

    /** Platform-agnostic identifiers for Calibration workflow tabs. */
    enum class CalibrationWorkflowId {
        FUELING,
        CLOSED_LOOP,
        OPEN_LOOP,
        DUAL_INJECTION,
        FUEL_TRIM,
        PLSOL,
        /** KFMIOP and its inverse, KFMIRL. */
        TORQUE,
        /** KFZWOP, the timing the torque model takes as best, and KFZW, the timing the engine runs. */
        TIMING,
        KFVPDKSD,
        WDKUGDN,
        LDRPID,
        INTAKE_TEMP,
        ME7_MAPS
    }

    /** Platform-agnostic identifiers for Tools tabs. */
    enum class ToolsWorkflowId {
        A2L_GENERATOR,
        XDF_GENERATOR,
        RAM_SNIFFER,
        AXIS_RESCALER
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
        /** The torque request goes to load through KFMIRL, the inverse of KFMIOP. */
        val hasKfmirl: Boolean = true,
        /** MDNORM and KFMDS are written along with a KFMIOP that goes onto another torque scale. */
        val scalesTorqueReference: Boolean = false,
        /** The intake cam switches between two timing maps: KFZW and KFZW2, KFZWOP and KFZWOP2. */
        val hasCamSwitchedTiming: Boolean = false,
        val usesFgat0InsteadOfKrkte: Boolean = false,
        val supportsPressureBasedKfmiop: Boolean = true,
        val supportsPressureBasedLdrpid: Boolean = true,
        val supportsOptimizer: Boolean = true,
        val supportsSimulator: Boolean = false,
        val supportsNativeChecksums: Boolean = false
    )

    val platform: EcuPlatform
    val stability: StabilityLevel
    val nomenclature: Nomenclature
    val capabilities: Capabilities
    val fuelingCopy: FuelingCopy
    val plsolCopy: PlsolCopy

    /** Ordered list of Calibration workflows visible for this ECU family. */
    val calibrationWorkflows: List<CalibrationWorkflowId>

    /** Ordered list of Tools workflows visible for this ECU family. */
    val toolsWorkflows: List<ToolsWorkflowId>

    /** Label override for a calibration workflow, or null to use its default label. */
    fun calibrationLabel(id: CalibrationWorkflowId): String? = when (id) {
        CalibrationWorkflowId.TORQUE -> listOfNotNull(nomenclature.kfmiopLabel, nomenclature.kfmirlLabel.takeIf { capabilities.hasKfmirl }).joinToString(" / ")
        CalibrationWorkflowId.TIMING -> "${nomenclature.kfzwopLabel} / KFZW"
        CalibrationWorkflowId.KFVPDKSD -> nomenclature.kfvpdksdLabel
        CalibrationWorkflowId.WDKUGDN -> nomenclature.wdkugdnLabel
        else -> null
    }

    /** Tooltip override for a calibration workflow, or null to use its default tooltip. */
    fun calibrationTooltip(id: CalibrationWorkflowId): String? = when (id) {
        CalibrationWorkflowId.FUELING -> nomenclature.fuelingTooltip
        else -> null
    }

    /**
     * Where "How to use" leads for a calibration tab: this family's guide in the repository, at the tab's section.
     * The screens carry no instructions of their own.
     */
    fun calibrationGuide(id: CalibrationWorkflowId): String

    /** Where "How to use" leads for the Optimizer, or null when this family has none. */
    val optimizerGuide: String?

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
