package ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ui.components.DraftBanner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import data.parser.a2l.A2lCalibrationParser
import data.parser.kp.KpHintParser
import data.preferences.bin.BinFilePreferences
import data.preferences.xdf.XdfFilePreferences
import data.project.Car
import ui.screens.configuration.ConfigurationScreen
import ui.screens.logger.LoggerScreen
import ui.screens.logs.LogDetailScreen
import ui.screens.logs.RevisionLogsScreen
import ui.screens.optimizer.OptimizerScreen
import ui.screens.projects.RevisionsScreen

/**
 * What [section] of [car] shows. One branch per [CarSection], with no `else`: adding a section is adding
 * its subtype and its branch here.
 */
@Composable
fun CarSectionContent(section: CarSection, car: Car, nav: NavigationState) {
    val xdfFile by XdfFilePreferences.file.collectAsState()
    val binFile by BinFilePreferences.file.collectAsState()
    val a2lDefs by A2lCalibrationParser.tableDefinitions.collectAsState()
    val kpDefs by KpHintParser.definitions.collectAsState()
    // Calibration and the Optimizer need a BIN and at least one definition source (XDF, A2L or WinOLS KP)
    val isConfigured = binFile.isFile && (xdfFile.isFile || a2lDefs.isNotEmpty() || kpDefs.isNotEmpty())

    when (section) {
        CarSection.Revisions -> RevisionsScreen(nav)
        CarSection.Logger -> LoggerScreen(ecuPlatform = car.family)
        CarSection.Calibration ->
            if (isConfigured) WithDraftBanner(nav) { CalibrationContent(navState = nav) } else ConfigurationRequiredPlaceholder()
        CarSection.Optimizer ->
            if (isConfigured) WithDraftBanner(nav) { OptimizerScreen() } else ConfigurationRequiredPlaceholder()
        CarSection.Tools -> ToolsContent(navState = nav)
        is CarSection.RevisionLogs -> RevisionLogsScreen(car, section.revision, nav)
        is CarSection.LogDetail -> LogDetailScreen(car, section.logId, nav)
        CarSection.Setup -> ConfigurationScreen(
            navState = nav,
            trailingContent = {
                WorkflowGuidanceCards(
                    onStartCalibration = { nav.navigateToCalibration() },
                    onStartOptimizer = { nav.navigateToOptimizer() }
                )
            }
        )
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
