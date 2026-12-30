package replay

import ui.navigation.ToolsTab
import ui.navigation.CarRailItem
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.label

private const val STEP_WAIT_MS = 30_000L

/** The calibration group that lists [step] (invariant across all families, pinned by EcuModuleArchitectureTest). */
internal fun groupOfStep(step: CalibrationStepId): CalibrationGroupId = when (step) {
    CalibrationStepId.RANGE -> CalibrationGroupId.RANGE
    CalibrationStepId.INJECTORS,
    CalibrationStepId.PFI_SHARE,
    CalibrationStepId.FUEL_TRIM,
    CalibrationStepId.MAF,
    CalibrationStepId.CLOSED_LOOP,
    CalibrationStepId.OPEN_LOOP,
    CalibrationStepId.LAMBDA_TARGET -> CalibrationGroupId.FUELING
    CalibrationStepId.MAP_SENSOR,
    CalibrationStepId.PRESSURE_SENSORS,
    CalibrationStepId.VE_MODEL,
    CalibrationStepId.ALPHA_N,
    CalibrationStepId.DISPLACEMENT -> CalibrationGroupId.AIR_MODEL
    CalibrationStepId.TORQUE_TIMING -> CalibrationGroupId.TORQUE_TIMING
    CalibrationStepId.SIGNAL_CHAIN,
    CalibrationStepId.BOOST_REQUEST,
    CalibrationStepId.THROTTLE_HANDOFF,
    CalibrationStepId.BOOST_CONTROL,
    CalibrationStepId.INTAKE_TEMP -> CalibrationGroupId.BOOST
    CalibrationStepId.REV_LIMIT,
    CalibrationStepId.IDLE -> CalibrationGroupId.ENGINE_SPEED
    CalibrationStepId.SPEED_LIMIT,
    CalibrationStepId.WHEELS_GEARS,
    CalibrationStepId.TRACTION -> CalibrationGroupId.DRIVETRAIN
}

/**
 * Opens calibration [step] through the real rail and step tabs, and optionally selects [view] inside it.
 * Keeps the Signal Chain wait (#365) for [CalibrationStepId.SIGNAL_CHAIN],
 * and returns after the rail click when "Setup Required" is showing.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openStep(step: CalibrationStepId, view: String? = null) {
    val group = groupOfStep(step)
    val railNode = onNodeWithTag("rail-sub-${group.label}")
    runCatching { railNode.performScrollTo() }
    railNode.performClick()
    waitForIdle()

    if (onAllNodes(hasText("Setup Required")).fetchSemanticsNodes().isNotEmpty()) {
        return
    }

    val stepTag = "step-${step.name}"
    waitUntil(timeoutMillis = STEP_WAIT_MS) {
        onAllNodesWithTag(stepTag).fetchSemanticsNodes().isNotEmpty()
    }
    val tabNode = onNodeWithTag(stepTag)
    runCatching { tabNode.performScrollTo() }
    tabNode.performClick()
    waitForIdle()
    waitUntil(timeoutMillis = STEP_WAIT_MS) {
        onAllNodesWithTag(stepTag).fetchSemanticsNodes().any {
            it.config.getOrNull(SemanticsProperties.Selected) == true
        }
    }

    if (step == CalibrationStepId.SIGNAL_CHAIN) {
        waitUntil(timeoutMillis = STEP_WAIT_MS) {
            (onAllNodesWithTag("signalchain-screen").fetchSemanticsNodes().isNotEmpty() ||
                onAllNodes(hasText("Setup Required")).fetchSemanticsNodes().isNotEmpty()) &&
                onAllNodes(SemanticsMatcher("an LDRPID control") {
                    it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("ldrpid-") == true
                }, useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
        }
    }

    if (view != null) {
        openView(view)
    }
}

/** Opens Tools -> Limit Maps through the rail and the tool tabs. */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openLimitMaps() {
    val rail = onNodeWithTag("rail-sub-${CarRailItem.TOOLS.label}")
    runCatching { rail.performScrollTo() }
    rail.performClick()
    waitForIdle()
    // Not the rail: on this page its "How to use" footer carries the same name, and a click on it opens a browser.
    val tab = hasText(ToolsTab.LIMIT_MAPS.label) and hasClickAction() and !hasAnyAncestor(hasTestTag("project-rail"))
    waitUntil(timeoutMillis = STEP_WAIT_MS) { onAllNodes(tab).fetchSemanticsNodes().isNotEmpty() }
    val node = onAllNodes(tab)[0]
    runCatching { node.performScrollTo() }
    node.performClick()
    waitForIdle()
}

/**
 * Clicks an inner view/tab [label] inside the open page. Scopes to `"step-content"` when present
 * so step-tab labels (e.g. "Boost Control", "VE Model", "Fueling") do not collide with inner tabs. The rail is
 * never searched: its "How to use" footer carries the open page's name, and a click on it opens a browser.
 */
@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.openView(label: String) {
    val inStepContent = onAllNodesWithTag("step-content").fetchSemanticsNodes().isNotEmpty()
    val scope = if (inStepContent) {
        hasAnyAncestor(hasTestTag("step-content")) or hasAnyAncestor(hasTestTag("step-views"))
    } else {
        !hasAnyAncestor(hasTestTag("project-rail"))
    }
    val legacyBoostLinearization = setOf(
        "Measured", "KFLDRL", "KFLDIMX", "KFDLULS", "KFDPVDPU", "KFLDRL low lift", "Protection"
    )
    val effectiveLabel = if (label in legacyBoostLinearization &&
        onAllNodes(scope and hasText(label) and hasClickAction()).fetchSemanticsNodes().isEmpty() &&
        onAllNodes(scope and hasText("Linearization") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
    ) "Linearization" else label
    val named = scope and hasText(effectiveLabel) and hasClickAction()
    val page = scope and SemanticsMatcher("a page with $effectiveLabel on it") { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { " / " in it.text && effectiveLabel in it.text.split(" / ") }
    } and hasClickAction()
    fun count(tab: SemanticsMatcher) = onAllNodes(tab).fetchSemanticsNodes().size
    fun open(tab: SemanticsMatcher, index: Int) {
        val node = onAllNodes(tab)[index]
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }
    if (count(page) > 0) {
        open(page, 0)
        if (count(named) == 0) return
    }
    open(named, 0)
    if (count(named) > 1) open(named, 1)
}
