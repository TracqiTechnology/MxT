package ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import data.project.Car
import data.project.draft.DraftCar
import di.LocalCarScope
import di.LocalMxTKoin
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberProjectWorkspace
import domain.port.isSetUp
import domain.session.CarFlowHistory
import domain.session.CarFlowService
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
import java.io.File

/**
 * What [section] of [car] shows. One branch per [CarSection], with no `else`: adding a section is adding
 * its subtype and its branch here.
 */
@Composable
fun CarSectionContent(section: CarSection, car: Car, nav: NavigationState) {
    val scope = LocalCarScope.current
    val koin = LocalMxTKoin.current
    val history = remember(koin) { koin.getOrNull<CarFlowHistory>() }
    LaunchedEffect(scope, history, car.id) {
        if (scope == null || history == null) return@LaunchedEffect
        withFrameNanos { }
        val service = scope.getOrNull<CarFlowService>() ?: return@LaunchedEffect
        service.start()
        service.state.collect { history.record(car.id, it) }
    }

    val wsState by rememberProjectWorkspace().state.collectAsState()
    val calState by rememberCalibrationRepository().state.collectAsState()
    val projects = rememberAppProjectRepository()
    // Finishing a draft points the car at the revision's BIN and then removes the draft's. A redraw in between still has
    // the draft's path in [wsState], so for a draft's BIN that is gone the file the car points at now decides.
    val hasBin = wsState.binFile.isFile ||
        DraftCar(car.id, projects.carDir(car.id)).isDraftBin(wsState.binFile) &&
        projects.cars.value.firstOrNull { it.id == car.id }?.workingBin?.let(::File)?.isFile == true
    // Calibration groups and Simulate need a BIN and at least one definition source (XDF, A2L, WinOLS KP or WinOLS CSV)
    val isConfigured = wsState.isSetUp(calState, hasBin)

    when (section) {
        CarSection.Revisions -> WithDraftBanner(nav) { RevisionsScreen(nav) }
        CarSection.Logger -> WithDraftBanner(nav) {
            LoggerScreen(
                ecuPlatform = car.family,
                onOpenPlotter = { logId -> nav.openCarSection(CarSection.Plotter(logId)) },
            )
        }
        is CarSection.Plotter -> WithDraftBanner(nav) { LogPlotterScreen(car, section.initialLogId, section.run) }
        is CarSection.Calibration -> WithDraftBanner(nav) {
            Column(modifier = Modifier.fillMaxSize()) {
                CopyNotice(car)
                Box(modifier = Modifier.weight(1f)) {
                    if (isConfigured) {
                        AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                        CalibrationContent(navState = nav, group = section.group)
                    } else ConfigurationRequiredPlaceholder()
                }
            }
        }
        CarSection.Simulate -> WithDraftBanner(nav) {
            if (isConfigured) {
                AutoApplyProfile(navState = nav, onlyWhenRecorded = true)
                SimulatorScreen(onOpenPlotter = { run -> nav.navigateToPlotter(run = run) })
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
