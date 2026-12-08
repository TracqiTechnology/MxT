package ui.screens.projects

import androidx.compose.foundation.layout.PaddingValues
import ui.components.tq.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.project.Car
import data.project.CurrentProject
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.familyOrder
import ui.screens.configuration.assignedMapSlots
import ui.screens.configuration.mapSlotsForFamily

/**
 * The next step for [car], from its setup state only (first match wins):
 * no working BIN, no definitions, fewer than all of the family's map slots assigned, ready.
 */
internal fun nextStep(car: Car): String = when {
    car.workingBin.isNullOrEmpty() || !java.io.File(car.workingBin).isFile -> "Pick the stock BIN"
    !car.definitions.hasDefinitionSource -> "Add an XDF"
    assignedMapSlots(car) < mapSlotsForFamily(car.family) -> "Assign maps in Setup"
    else -> "Ready to calibrate"
}

/** "R<n> flashed <date>" when the newest revision has a flashed date, otherwise "R<n> · <source file>". */
internal fun metaLine(car: Car): String {
    val latest = car.latestRevision ?: return "No revisions"
    if (car.revisions.size == 1 && latest.number == 0 && latest.name == "Stock") return "Stock BIN only"
    return latest.flashedOn?.let { "R${latest.number} flashed $it" } ?: "R${latest.number} · ${latest.sourceFileName}"
}

@Composable
fun CustomerHomeScreen(navState: NavigationState) {
    val c = projectColors()
    val store by CurrentProject.store.collectAsState()
    val customer by CurrentProject.customer.collectAsState()
    val allCars by store.cars.collectAsState()
    val cars = allCars.filter { it.customerId == customer?.id }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        customer?.name.orEmpty(), style = ProjectType.h1(), color = c.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("customer-home-title"),
                    )
                    val count = if (cars.size == 1) "1 car" else "${cars.size} cars"
                    val sub = customer?.email?.let { "$count · $it" } ?: count
                    Text(sub, style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("customer-home-sub"))
                }
                TqPrimaryButton("New car", onClick = { navState.navigateToNewCar() }, modifier = Modifier.testTag("customer-home-new-car"))
            }

            if (cars.isEmpty()) {
                Text("No cars yet. Start from the stock BIN.", style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("customer-home-empty"))
            }

            for (family in familyOrder.filter { f -> cars.any { it.family == f } }) {
                Kicker(
                    family.shortName, Modifier.testTag("customer-home-family-${family.name}"),
                    trailing = { TierChip(family) },
                )
                CarGrid(cars.filter { it.family == family }) { car ->
                    val open = {
                        CurrentProject.openCar(car.id)
                        navState.navigateToCar(CarSection.Revisions)
                    }
                    if (CurrentProject.car.value?.id == car.id) open() else ui.screens.logger.RecordingGuard.request(ui.screens.logger.RecordingGuard.Reason.SWITCH, open)
                }
            }
        }
    }
}

@Composable
private fun CarGrid(cars: List<Car>, onOpen: (Car) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 12.dp
        val columns = ((maxWidth + gap) / (280.dp + gap)).toInt().coerceAtLeast(1)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            cars.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { car -> CarCard(car, Modifier.weight(1f)) { onOpen(car) } }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun CarCard(car: Car, modifier: Modifier, onClick: () -> Unit) {
    val c = projectColors()
    Plate(
        modifier = modifier.testTag("car-card-${car.id}"),
        onClick = onClick,
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                car.name, style = ProjectType.title().copy(fontWeight = FontWeight.SemiBold), color = c.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("car-card-name-${car.id}"),
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(StatusKind.Warn)
                Text(
                    nextStep(car), style = ProjectType.body(), color = c.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("car-card-next-${car.id}"),
                )
            }
            Text(
                metaLine(car), style = ProjectType.small(), color = c.text2,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("car-card-meta-${car.id}"),
            )
        }
    }
}
