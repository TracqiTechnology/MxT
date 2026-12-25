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
    // Calibration groups and Simulate need a BIN and at least one definition source (XDF, A2L or WinOLS KP)
    val isConfigured = wsState.binFile.isFile &&
        (wsState.xdfFile.isFile || calState.a2lDefinitions.isNotEmpty() || calState.kpDefinitions.isNotEmpty())

    when (section) {
        // RevisionsScreen renders its own DraftBanner; wrapping it here would duplicate the banner.
        CarSection.Revisions -> RevisionsScreen(nav)
        CarSection.Logger -> WithDraftBanner(nav) {
            LoggerScreen(
                ecuPlatform = car.family,
                onOpenPlotter = { logId -> nav.openCarSection(CarSection.Plotter(logId)) },
            )
        }
        is CarSection.Plotter -> WithDraftBanner(nav) { LogPlotterScreen(car, section.initialLogId) }
        is CarSection.Calibration -> Column(modifier = Modifier.fillMaxSize()) {
            CopyNotice(car)
            WithDraftBanner(nav, modifier = Modifier.weight(1f)) {
                if (isConfigured) {
                    AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                    CalibrationContent(navState = nav, group = section.group)
                } else ConfigurationRequiredPlaceholder()
            }
        }
        CarSection.Simulate -> WithDraftBanner(nav) {
            if (isConfigured) {
                AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                SimulatorScreen()
            } else ConfigurationRequiredPlaceholder()
        }
        CarSection.Tools -> WithDraftBanner(nav) { ToolsContent(navState = nav) }
        is CarSection.RevisionLogs -> WithDraftBanner(nav) { RevisionLogsScreen(car, section.revision, nav) }
        is CarSection.LogDetail -> WithDraftBanner(nav) { LogDetailScreen(car, section.logId, nav) }
        CarSection.Setup -> WithDraftBanner(nav) { ConfigurationScreen(navState = nav) }
    }
}

/** The draft bar above every section of an open car; `View Rev. <n>` opens the car's Revisions. */
@Composable
private fun WithDraftBanner(
    nav: NavigationState,
    modifier: Modifier = Modifier.fillMaxSize(),
    content: @Composable () -> Unit,
) {
    Column(modifier = modifier) {
        DraftBanner(onViewRevision = { nav.openCarSection(CarSection.Revisions) })
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}
