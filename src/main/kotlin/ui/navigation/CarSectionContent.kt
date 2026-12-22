package ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import data.project.Car
import di.rememberCalibrationRepository
import di.rememberProjectWorkspace
import ui.components.DraftBanner
import ui.screens.configuration.AutoApplyProfile
import ui.screens.configuration.ConfigurationScreen
import ui.screens.logger.LoggerScreen
import ui.screens.logs.LogDetailScreen
import ui.screens.logs.RevisionLogsScreen
import ui.screens.optimizer.OptimizerScreen
import ui.screens.plotter.LogPlotterScreen
import ui.screens.projects.CopyNotice
import ui.screens.projects.RevisionsScreen
import ui.screens.simulator.SimulatorScreen

/**
 * What [section] of [car] shows. One branch per [CarSection], with no `else`: adding a section is adding
 * its subtype and its branch here.
 */
@Composable
fun CarSectionContent(section: CarSection, car: Car, nav: NavigationState) {
    val wsState by rememberProjectWorkspace().state.collectAsState()
    val calState by rememberCalibrationRepository().state.collectAsState()
    // Calibration and the Optimizer need a BIN and at least one definition source (XDF, A2L or WinOLS KP)
    val isConfigured = wsState.binFile.isFile &&
        (wsState.xdfFile.isFile || calState.a2lDefinitions.isNotEmpty() || calState.kpDefinitions.isNotEmpty())

    when (section) {
        CarSection.Revisions -> RevisionsScreen(nav)
        CarSection.Logger -> LoggerScreen(
            ecuPlatform = car.family,
            onOpenPlotter = { logId -> nav.openCarSection(CarSection.Plotter(logId)) },
        )
        is CarSection.Plotter -> LogPlotterScreen(car, section.initialLogId)
        CarSection.Calibration -> Column(modifier = Modifier.fillMaxSize()) {
            CopyNotice(car)
            Box(modifier = Modifier.weight(1f)) {
                if (isConfigured) {
                    AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                    WithDraftBanner(nav) { CalibrationContent(navState = nav) }
                } else ConfigurationRequiredPlaceholder()
            }
        }
        CarSection.Optimizer ->
            if (isConfigured) {
                AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                WithDraftBanner(nav) { OptimizerScreen() }
            } else ConfigurationRequiredPlaceholder()
        CarSection.Simulate ->
            if (isConfigured) {
                AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                WithDraftBanner(nav) { SimulatorScreen() }
            } else ConfigurationRequiredPlaceholder()
        CarSection.Tools -> ToolsContent(navState = nav)
        is CarSection.RevisionLogs -> RevisionLogsScreen(car, section.revision, nav)
        is CarSection.LogDetail -> LogDetailScreen(car, section.logId, nav)
        CarSection.Setup -> {
            val capabilities = ecu.registry.EcuModules.forPlatform(car.family).workflow.capabilities
            ConfigurationScreen(
                navState = nav,
                trailingContent = {
                    WorkflowGuidanceCards(
                        onStartCalibration = { nav.navigateToCalibration() },
                        onStartOptimizer = if (capabilities.supportsOptimizer) ({ nav.navigateToOptimizer() }) else null
                    )
                }
            )
        }
    }
}

/** The draft bar above Calibration and Optimizer; `View R<n>` opens the car's Revisions. */
@Composable
private fun WithDraftBanner(nav: NavigationState, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxSize()) {
        DraftBanner(onViewRevision = { nav.openCarSection(CarSection.Revisions) })
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}
