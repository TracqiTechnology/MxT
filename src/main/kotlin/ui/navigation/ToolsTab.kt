package ui.navigation

import data.model.EcuPlatform
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.registry.EcuModules

enum class ToolsTab(
    val label: String,
    val workflowId: ToolsWorkflowId,
    /** Where "How to use" leads: the tool's section in this repository's README. */
    val guide: String,
) {
    AXIS_RESCALER("Axis Rescaler", ToolsWorkflowId.AXIS_RESCALER, "README.md#axis-rescaler"),
    LIMIT_MAPS("Limit Maps", ToolsWorkflowId.LIMIT_MAPS, "documentation/me7-calibration-guide.md#limit-maps"),
    XDF_GENERATOR("A2L \u2192 XDF Generator", ToolsWorkflowId.XDF_GENERATOR, "README.md#a2l--xdf-generator");

    /** Platforms that expose this tool tab, derived from registered [ecu.api.EcuModule] workflows. */
    val platforms: Set<EcuPlatform>
        get() = EcuModules.all
            .filter { workflowId in it.workflow.toolsWorkflows }
            .map { it.platform }
            .toSet()
}
