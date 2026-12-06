package ui.navigation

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
import ui.screens.projects.Kicker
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
        modifier = modifier.fillMaxHeight().width(248.dp).background(c.page)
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

        RailItem("All cars", selected = screen == AppScreen.CustomerHome, tag = "rail-all-cars") {
            navState.navigateToCustomerHome()
        }

        for (family in familyOrder.filter { f -> cars.any { it.family == f } }) {
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 10.dp).testTag("rail-family-${family.name}"),
            ) {
                Kicker(family.shortName)
                TierChip(family)
            }
            for (car in cars.filter { it.family == family }) {
                RailCar(car, open = openCar?.id == car.id) {
                    CurrentProject.openCar(car.id)
                    navState.navigateToCar(CarSection.Revisions)
                }
                if (openCar?.id == car.id) {
                    for (item in CarRailItem.entries) {
                        val enabled = when (item) {
                            CarRailItem.CALIBRATION, CarRailItem.OPTIMIZER -> isConfigured
                            else -> true
                        }
                        RailItem(
                            item.label,
                            selected = (screen as? AppScreen.Car)?.section?.railItem == item,
                            tag = "rail-sub-${item.label}",
                            enabled = enabled,
                            indent = 22,
                        ) { navState.openCarSection(item.section()) }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        RailItem("+ New car", selected = screen == AppScreen.NewCar, tag = "rail-new-car") {
            navState.navigateToNewCar()
        }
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

@Composable
private fun RailItem(
    label: String,
    selected: Boolean,
    tag: String,
    enabled: Boolean = true,
    indent: Int = 0,
    onClick: () -> Unit,
) {
    val c = projectColors()
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .background(if (selected) c.selected else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = (10 + indent).dp, end = 10.dp, top = 7.dp, bottom = 7.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label, style = ProjectType.body(), color = if (enabled) c.text else c.text3,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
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
