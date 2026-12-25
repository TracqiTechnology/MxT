package ui.navigation

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.registry.EcuModules

enum class ToolsTab(
    val label: String,
    val workflowId: ToolsWorkflowId,
    /** Where "How to use" leads: the tool's section in this repository's README. */
    val guide: String,
    val stability: StabilityLevel = StabilityLevel.ALPHA
) {
    AXIS_RESCALER("Axis Rescaler", ToolsWorkflowId.AXIS_RESCALER, "README.md#axis-rescaler", stability = StabilityLevel.STABLE),
    LIMIT_MAPS("Limit Maps", ToolsWorkflowId.LIMIT_MAPS, "documentation/me7-calibration-guide.md#limit-maps", stability = StabilityLevel.BETA),
    A2L_GENERATOR("A2L \u2192 ECU Generator", ToolsWorkflowId.A2L_GENERATOR, "README.md#a2l--ecu-generator"),
    XDF_GENERATOR("A2L \u2192 XDF Generator", ToolsWorkflowId.XDF_GENERATOR, "README.md#a2l--xdf-generator"),
    RAM_SNIFFER("RAM Sniffer", ToolsWorkflowId.RAM_SNIFFER, "README.md#ram-sniffer");

    /** Platforms that expose this tool tab, derived from registered [ecu.api.EcuModule] workflows. */
    val platforms: Set<EcuPlatform>
        get() = EcuModules.all
            .filter { workflowId in it.workflow.toolsWorkflows }
            .map { it.platform }
            .toSet()
}
