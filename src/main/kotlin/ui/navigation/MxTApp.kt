package ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import data.parser.a2l.A2lCalibrationParser
import data.parser.kp.KpHintParser
import data.preferences.bin.BinFilePreferences
import data.preferences.xdf.XdfFilePreferences
import data.project.CurrentProject
import ui.components.tq.ScreenGround
import ui.theme.TqTheme
import ui.screens.projects.ChooseCustomerScreen
import ui.screens.projects.CustomerHomeScreen
import ui.screens.projects.NewCarScreen

@Composable
fun MxTApp(navState: NavigationState = remember { NavigationState() }) {

    val xdfFile    by XdfFilePreferences.file.collectAsState()
    val binFile    by BinFilePreferences.file.collectAsState()
    val a2lDefs    by A2lCalibrationParser.tableDefinitions.collectAsState()
    val kpDefs     by KpHintParser.definitions.collectAsState()

    val customer   by CurrentProject.customer.collectAsState()
    val car        by CurrentProject.car.collectAsState()
    val family     by CurrentProject.ecuFamily.collectAsState()

    // The open car carries the ECU family; Calibration, Tools, Optimizer and Logger follow it.
    remember(family) { navState.syncEcuFamily(family) }

    val binLoaded  = binFile.exists() && binFile.isFile
    val xdfLoaded  = xdfFile.exists() && xdfFile.isFile
    val a2lLoaded  = a2lDefs.isNotEmpty()
    val kpLoaded   = kpDefs.isNotEmpty()

    // Calibration requires a BIN + at least one definition source (XDF, A2L or WinOLS KP)
    val isConfigured = binLoaded && (xdfLoaded || a2lLoaded || kpLoaded)

    navState.syncOpen(hasCustomer = customer != null, hasCar = car != null)
    val screen = navState.screen

    CompositionLocalProvider(LocalNavigationState provides navState) {
    ui.screens.logger.RecordingGuardDialog()
    ScreenGround(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxSize()) {
            if (screen.hasRail) {
                ProjectRail(navState = navState, screen = screen, isConfigured = isConfigured)
                VerticalDivider(color = TqTheme.colors.line)
            }

            Box(modifier = Modifier.fillMaxSize().weight(1f)) {
                when (screen) {
                    AppScreen.ChooseCustomer -> ChooseCustomerScreen(navState)
                    AppScreen.CustomerHome -> CustomerHomeScreen(navState)
                    AppScreen.NewCar -> NewCarScreen(navState)
                    is AppScreen.Car -> car?.let { CarSectionContent(screen.section, it, navState) }
                }
            }
        }
    }
    }
}

@Composable
internal fun ConfigurationRequiredPlaceholder() {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "Setup Required",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Load a BIN file and a definition file (XDF, WinOLS KP or A2L) in Setup to get started.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
