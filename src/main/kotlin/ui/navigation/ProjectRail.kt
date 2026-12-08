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
import data.project.CurrentProject
import ui.screens.projects.Avatar
import ui.screens.logger.RecordingGuard
import ui.screens.projects.ProjectType
import ui.screens.projects.TierChip
import ui.screens.projects.projectColors

/** The ECU families in the order the screens list them. */
val familyOrder = listOf(EcuPlatform.ME7, EcuPlatform.MED17, EcuPlatform.MED9, EcuPlatform.MOTRONIC)

/**
 * The rail inside a customer: the customer switcher, "All cars", the customer's cars grouped by ECU
 * family (the open car expanded into its sections), and "+ New car".
 */
@Composable
fun ProjectRail(
    navState: NavigationState,
    screen: AppScreen,
    isConfigured: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = projectColors()
    val store by CurrentProject.store.collectAsState()
    val customer by CurrentProject.customer.collectAsState()
    val openCar by CurrentProject.car.collectAsState()
    val allCars by store.cars.collectAsState()
    val cars = allCars.filter { it.customerId == customer?.id }

    Column(
        modifier = modifier.fillMaxHeight().width(TqNavDefaults.Width).background(TqTheme.colors.nav.copy(alpha = 0.92f))
            .verticalScroll(rememberScrollState()).padding(12.dp).testTag("project-rail"),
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
                trailing = { TierChip(family) },
            )
            for (car in cars.filter { it.family == family }) {
                RailCar(car, open = openCar?.id == car.id) {
                    val open = {
                        CurrentProject.openCar(car.id)
                        navState.navigateToCar(CarSection.Revisions)
                    }
                    if (openCar?.id == car.id) open() else RecordingGuard.request(RecordingGuard.Reason.SWITCH, open)
                }
                if (openCar?.id == car.id) {
                    for (item in CarRailItem.entries) {
                        val enabled = when (item) {
                            CarRailItem.CALIBRATION, CarRailItem.OPTIMIZER -> isConfigured
                            else -> true
                        }
                        NavRailSubItem(
                            item.label,
                            selected = (screen as? AppScreen.Car)?.section?.railItem == item,
                            onClick = { navState.openCarSection(item.section()) },
                            modifier = Modifier.testTag("rail-sub-${item.label}"),
                            enabled = enabled,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        NavRailItem(
            "+ New car", selected = screen == AppScreen.NewCar, onClick = { navState.navigateToNewCar() },
            modifier = Modifier.testTag("rail-new-car"),
        )
    }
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

/** The section a rail item opens. */
private fun CarRailItem.section(): CarSection = when (this) {
    CarRailItem.REVISIONS -> CarSection.Revisions
    CarRailItem.LOGGER -> CarSection.Logger
    CarRailItem.CALIBRATION -> CarSection.Calibration
    CarRailItem.OPTIMIZER -> CarSection.Optimizer
    CarRailItem.TOOLS -> CarSection.Tools
    CarRailItem.SETUP -> CarSection.Setup
}
