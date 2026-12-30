package ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.project.CarContext
import di.ProvideCarScope
import di.LocalMxTKoin
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberProjectWorkspace
import domain.port.isSetUp
import domain.session.CarCheckState
import domain.session.CarFlow
import domain.session.CarFlowHistory
import domain.session.currentFlow
import ui.components.tq.ScreenGround
import ui.theme.TqTheme
import ui.screens.projects.ChooseCustomerScreen
import ui.screens.projects.CustomerHomeScreen
import ui.screens.projects.LocalQuickStart
import ui.screens.projects.NewCarScreen
import ui.screens.projects.QuickStart
import ui.screens.projects.QuickStartHost
import ui.screens.projects.quickStartDropTarget
import ui.screens.projects.rememberQuickStart

@Composable
fun MxTApp(
    navState: NavigationState = remember { NavigationState() },
    /** Starts a car from a BIN or a log (the picker's rows and a file dropped on the window); a test may bring its own. */
    quickStart: QuickStart = rememberQuickStart(navState),
) {
    val projectRepo = rememberAppProjectRepository()
    val workspaceRepo = rememberProjectWorkspace()
    val calibrationRepo = rememberCalibrationRepository()

    val wsState by workspaceRepo.state.collectAsState()
    val calState by calibrationRepo.state.collectAsState()

    val customer by projectRepo.openCustomer.collectAsState()
    val car by projectRepo.openCar.collectAsState()
    val family by projectRepo.openEcuFamily.collectAsState()
    val koin = LocalMxTKoin.current
    val flowHistory = remember(koin) { koin.getOrNull<CarFlowHistory>() }
    val scans = flowHistory?.scans?.collectAsState()?.value.orEmpty()
    val checkService = flowHistory?.activeCheck?.collectAsState()?.value
    val carCheck = key(checkService) {
        checkService?.let { it.visibleState(car, calState, it.state.collectAsState().value) }
    } ?: CarCheckState()

    // The open car carries the ECU family; Calibration, Tools, Simulate and Logger follow it.
    remember(family) { navState.syncEcuFamily(family) }
    remember(car?.id) { navState.syncCar(car?.id) }

    // Calibration requires a BIN + at least one definition source (XDF, A2L, WinOLS KP or WinOLS CSV)
    val isConfigured = wsState.isSetUp(calState)

    navState.syncOpen(hasCustomer = customer != null, hasCar = car != null)
    val screen = navState.screen
    val openedCar = car
    val platform = calState.platformAnswer?.takeIf { it.carId == openedCar?.id }?.platform
    val appCarContext = remember(openedCar, platform) {
        if (openedCar != null && platform != null) CarContext.forCar(openedCar, platform) else null
    }
    val availableSteps = remember(appCarContext?.module, calState.tables, carCheck.missingSteps, carCheck.failedSteps) {
        appCarContext?.module?.workflow?.let { workflow ->
            val hidden = carCheck.missingSteps + carCheck.failedSteps
            workflow.calibrationGroups.flatMap { workflow.offeredSteps(it.id, calState.tables, hidden) }.toSet()
        }.orEmpty()
    }
    SideEffect { navState.syncStepAvailability(openedCar?.id?.takeIf { appCarContext != null }, availableSteps) }
    val carFlow = appCarContext?.let { scans.currentFlow(openedCar, it) } ?: CarFlow()
    val visibleFlow = if (calState.isReading || calState.isRereadPending) carFlow.copy(closing = null) else carFlow

    CompositionLocalProvider(
        LocalNavigationState provides navState,
        LocalCarContext provides appCarContext,
        LocalQuickStart provides quickStart,
        LocalCarFlow provides visibleFlow,
        LocalCarCheck provides carCheck,
    ) {
        ui.screens.logger.RecordingGuardDialog()
        ScreenGround(modifier = Modifier.fillMaxSize().quickStartDropTarget(quickStart)) {
            Row(modifier = Modifier.fillMaxSize()) {
                if (screen.hasRail) {
                    ProjectRail(navState = navState, screen = screen, isConfigured = isConfigured)
                    VerticalDivider(color = TqTheme.colors.line)
                }

                Box(modifier = Modifier.fillMaxSize().weight(1f)) {
                    when (screen) {
                        AppScreen.ChooseCustomer -> ChooseCustomerScreen(navState)
                        AppScreen.CustomerHome -> CustomerHomeScreen(navState, scans)
                        AppScreen.NewCar -> NewCarScreen(navState)
                        is AppScreen.Car -> car?.let { activeCar ->
                            if (appCarContext == null) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(Modifier.testTag("car-platform-loading"))
                                }
                            } else key(activeCar.id, appCarContext.module) {
                                ProvideCarScope(
                                    carContext = appCarContext,
                                    scopeKey = "car-${activeCar.id}-${appCarContext.hack5120}-${appCarContext.module.javaClass.name}"
                                ) {
                                    CarSectionContent(screen.section, activeCar, navState)
                                }
                            }
                        }
                    }
                }
            }
        }
        // Over the screens: the drag prompt, the questions and the refusals are not hidden by them.
        QuickStartHost(quickStart)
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
                text = "Load a BIN file and a definition file (XDF, WinOLS KP, WinOLS CSV or A2L) in Setup to get started.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
