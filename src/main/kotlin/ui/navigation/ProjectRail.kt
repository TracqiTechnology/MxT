package ui.navigation

import ui.components.tq.*
import ui.theme.TqTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.project.Car
import data.project.isUnfiled
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import ecu.registry.EcuModules
import ui.components.HowToUseFooter
import ui.components.LocalFileChooser
import ui.screens.projects.Avatar
import ui.screens.projects.FileUnderCustomerDialog
import ui.screens.projects.LinkText
import ui.screens.projects.LocalQuickStart
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors

/** The ECU families in the order the screens list them. */
val familyOrder: List<EcuPlatform> = EcuModules.all.map { it.platform }

private const val SIMULATE_GUIDE = "README.md#6-preview-the-draft-in-the-simulator"

/**
 * The rail inside a customer: the customer switcher, "All cars", the customer's cars grouped by ECU
 * family (the open car expanded into its sections), "+ New car", and the pinned "How to use" footer.
 */
@Composable
fun ProjectRail(
    navState: NavigationState,
    screen: AppScreen,
    isConfigured: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = projectColors()
    val projectRepo = rememberAppProjectRepository()
    val calRepo = rememberCalibrationRepository()
    val recordingCoordinator = rememberRecordingCoordinator()
    val customer by projectRepo.openCustomer.collectAsState()
    val openCar by projectRepo.openCar.collectAsState()
    val allCars by projectRepo.cars.collectAsState()
    val calState by calRepo.state.collectAsState()
    val cars = allCars.filter { it.customerId == customer?.id }
    val unfiled = customer?.isUnfiled == true
    val quickStart = LocalQuickStart.current
    val chooser = LocalFileChooser.current
    var filing by remember { mutableStateOf<Car?>(null) }

    val footerTarget: Pair<String, String>? = when (val sec = (screen as? AppScreen.Car)?.section) {
        is CarSection.Calibration -> if (isConfigured) {
            val workflow = EcuModules.forPlatform(openCar?.family ?: navState.ecuPlatform).workflow
            val step = navState.stepOf(sec.group, calState.tables)
            val guide = workflow.stepGuide(step, navState.shownView(step))
            if (guide.isNotEmpty()) step.label to guide else null
        } else null
        CarSection.Simulate -> if (isConfigured) "Simulate" to SIMULATE_GUIDE else null
        CarSection.Tools -> navState.toolsTab.label to navState.toolsTab.guide
        CarSection.Logger -> "Logger" to "README.md#data-logger"
        else -> null
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .width(TqNavDefaults.Width)
            .background(TqTheme.colors.nav.copy(alpha = 0.92f))
            .testTag("project-rail"),
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // Customer switcher
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.plate)
                    .clickable { navState.navigateToChooseCustomer() }.padding(10.dp).testTag("rail-customer"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Avatar(customer?.name.orEmpty(), size = 32)
                Column(Modifier.weight(1f)) {
                    Kicker("Customer")
                    Text(
                        customer?.name.orEmpty(), style = ProjectType.body().copy(fontWeight = FontWeight.SemiBold),
                        color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("rail-customer-name"),
                    )
                }
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Choose customer", tint = c.text2)
            }
            Spacer(Modifier.height(8.dp))

            NavRailItem(
                "All cars", selected = screen == AppScreen.CustomerHome, onClick = { navState.navigateToCustomerHome() },
                modifier = Modifier.testTag("rail-all-cars"),
            )

            for (family in familyOrder.filter { f -> cars.any { it.family == f } }) {
                Spacer(Modifier.height(8.dp))
                Kicker(
                    family.shortName, Modifier.padding(horizontal = 10.dp).testTag("rail-family-${family.name}"),
                )
                for (car in cars.filter { it.family == family }) {
                    RailCar(car, open = openCar?.id == car.id) {
                        val open = {
                            projectRepo.openCar(car.id)
                            navState.navigateToCar(CarSection.Revisions)
                        }
                        if (openCar?.id == car.id) open() else recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH, open)
                    }
                    if (openCar?.id == car.id) {
                        if (car.isUnfiled) {
                            LinkText(
                                "File under a customer…", onClick = { filing = car }, maxLines = 1,
                                modifier = Modifier.padding(horizontal = 18.dp).testTag("rail-file-under"),
                            )
                        }
                        val workflow = EcuModules.forPlatform(car.family).workflow
                        val writtenQuietSteps = rememberWrittenQuietSteps(
                            workflow = workflow,
                            definitions = calState.allTableDefinitions,
                            readCommit = calState.readCommit,
                        )
                        val visibleItems = CarRailItem.entries.filter { item ->
                            when {
                                item.calibrationGroup != null -> workflow.offersGroup(item.calibrationGroup, calState.tables)
                                item == CarRailItem.SIMULATE -> workflow.capabilities.supportsSimulator
                                else -> true
                            }
                        }
                        for (item in visibleItems) {
                            val enabled = when {
                                item.calibrationGroup != null || item == CarRailItem.SIMULATE -> isConfigured
                                else -> true
                            }
                            val writtenQuietGroup = item.calibrationGroup?.let { grp ->
                                val groupSteps = workflow.calibrationGroups.firstOrNull { it.id == grp }?.steps.orEmpty()
                                groupSteps.isNotEmpty() &&
                                    groupSteps.all { step -> workflow.settingsPages.any { it.step == step && it.quiet } } &&
                                    groupSteps.any { it in writtenQuietSteps }
                            } == true
                            NavRailSubItem(
                                item.label,
                                selected = (screen as? AppScreen.Car)?.section?.railItem == item,
                                onClick = {
                                    val group = item.calibrationGroup
                                    if (group != null) navState.openGroup(group)
                                    else navState.openCarSection(item.section())
                                },
                                modifier = Modifier.testTag("rail-sub-${item.label}"),
                                enabled = enabled,
                                trailing = if (writtenQuietGroup) {
                                    { StatusDot(StatusKind.Ok, size = 6.dp, modifier = Modifier.testTag("rail-dot-${item.label}")) }
                                } else null,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            if (unfiled) {
                NavRailItem(
                    "+ Open a BIN", selected = false, onClick = { quickStart?.pickBin(chooser) },
                    modifier = Modifier.testTag("rail-open-bin"),
                )
            } else {
                NavRailItem(
                    "+ New car", selected = screen == AppScreen.NewCar, onClick = { navState.navigateToNewCar() },
                    modifier = Modifier.testTag("rail-new-car"),
                )
            }
        }

        footerTarget?.let { (pageLabel, guide) ->
            HowToUseFooter(pageLabel = pageLabel, guide = guide)
        }
    }

    // The open car stays open: filing moves it, and the rail follows it to its new customer.
    filing?.let { car -> FileUnderCustomerDialog(car, onDismiss = { filing = null }) }
}

@Composable
private fun RailCar(car: Car, open: Boolean, onClick: () -> Unit) {
    val c = projectColors()
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(if (open) c.plate else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 8.dp).testTag("rail-car-${car.id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            car.name, style = ProjectType.body().copy(fontWeight = if (open) FontWeight.Bold else FontWeight.Normal),
            color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The section a non-group rail item opens. */
private fun CarRailItem.section(): CarSection = when (this) {
    CarRailItem.REVISIONS -> CarSection.Revisions
    CarRailItem.LOGGER -> CarSection.Logger
    CarRailItem.PLOTTER -> CarSection.Plotter()
    CarRailItem.RANGE,
    CarRailItem.FUELING,
    CarRailItem.AIR_MODEL,
    CarRailItem.TORQUE_TIMING,
    CarRailItem.BOOST,
    CarRailItem.ENGINE_SPEED,
    CarRailItem.DRIVETRAIN -> CarSection.Calibration(requireNotNull(calibrationGroup))
    CarRailItem.SIMULATE -> CarSection.Simulate
    CarRailItem.TOOLS -> CarSection.Tools
    CarRailItem.SETUP -> CarSection.Setup
}
