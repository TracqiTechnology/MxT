package ui.screens.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.project.Car
import data.project.draft.DraftCar
import data.project.draft.DraftState
import data.project.isUnfiled
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberCarLogLibrary
import di.rememberDispatcherProvider
import di.rememberDraftRepository
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import domain.session.CarCardMetadata
import domain.session.CarCardState
import domain.session.CarFlow
import domain.session.currentCard
import domain.session.currentFlow
import kotlinx.coroutines.withContext
import ui.components.LocalFileChooser
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.familyOrder
import ui.screens.configuration.assignedMapSlots
import ui.screens.configuration.mapSlotsForFamily
import ui.theme.TqTheme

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

/** "Rev. <n> flashed <date>" when the newest revision has a flashed date, otherwise "Rev. <n> · <source file>". */
internal fun metaLine(car: Car): String {
    val latest = car.latestRevision ?: return "No revisions"
    if (car.revisions.size == 1 && latest.number == 0 && latest.name == "Stock") return "Stock BIN only"
    return latest.flashedOn?.let { "${revLabel(latest.number)} flashed $it" } ?: "${revLabel(latest.number)} · ${latest.sourceFileName}"
}

@Composable
fun CustomerHomeScreen(navState: NavigationState, scans: Map<String, CarFlow> = emptyMap()) {
    val c = projectColors()
    val projectRepo = rememberAppProjectRepository()
    val recordingCoordinator = rememberRecordingCoordinator()
    val customer by projectRepo.openCustomer.collectAsState()
    val allCars by projectRepo.cars.collectAsState()
    val cars = allCars.filter { it.customerId == customer?.id }
    val openCar by projectRepo.openCar.collectAsState()
    val unfiled = customer?.isUnfiled == true
    val quickStart = LocalQuickStart.current
    val chooser = LocalFileChooser.current
    var filing by remember { mutableStateOf<Car?>(null) }
    var deleting by remember { mutableStateOf<Car?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }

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
                    val sub = when {
                        unfiled -> "$count opened without a customer"
                        else -> customer?.email?.let { "$count · $it" } ?: count
                    }
                    Text(sub, style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("customer-home-sub"))
                }
                if (unfiled) {
                    TqPrimaryButton(
                        "Open a BIN",
                        onClick = { quickStart?.pickBin(chooser) },
                        size = TqButtonSize.LARGE,
                        modifier = Modifier.testTag("customer-home-open-bin"),
                    )
                } else {
                    TqPrimaryButton(
                        "New car",
                        onClick = { navState.navigateToNewCar() },
                        size = TqButtonSize.LARGE,
                        modifier = Modifier.testTag("customer-home-new-car"),
                    )
                }
            }

            if (cars.isEmpty()) {
                Text(
                    if (unfiled) "No cars yet." else "No cars yet.",
                    style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("customer-home-empty"),
                )
            }
            failure?.let {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusDot(StatusKind.Bad, size = 7.dp)
                    Text(it, style = ProjectType.small(), color = c.bad, modifier = Modifier.testTag("customer-home-error"))
                }
            }

            for (family in familyOrder.filter { f -> cars.any { it.family == f } }) {
                Kicker(
                    family.shortName, Modifier.testTag("customer-home-family-${family.name}"),
                )
                CarGrid(
                    cars.filter { it.family == family },
                    scans = scans,
                    onFile = if (unfiled) ({ car -> filing = car }) else null,
                    onDelete = if (unfiled) ({ car -> deleting = car }) else null,
                ) { car ->
                    val open = {
                        projectRepo.openCar(car.id)
                        navState.navigateToCar(CarSection.Revisions)
                    }
                    if (projectRepo.openCar.value?.id == car.id) open() else recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH, open)
                }
            }
        }
    }

    filing?.let { car ->
        // Filing the car that is open would move the open customer with it; from here the Unfiled home stays
        // as it was, minus that car, so the car is closed first (after any recording on it is saved).
        FileUnderCustomerDialog(
            car,
            onDismiss = { filing = null },
            guard = if (openCar?.id == car.id) { proceed ->
                recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH) {
                    projectRepo.closeCar()
                    proceed()
                }
            } else null,
        )
    }

    deleting?.let { car ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${car.name}?", modifier = Modifier.testTag("delete-car-title")) },
            text = { Text("Removes the car with its revisions, draft and logs from MxT. Your own files are not touched.") },
            confirmButton = {
                TqPrimaryButton(
                    "Delete",
                    size = TqButtonSize.MEDIUM,
                    onClick = {
                        val remove = {
                            try {
                                projectRepo.deleteCar(car.id)
                                failure = null
                            } catch (e: Exception) {
                                failure = "Could not delete ${car.name}: ${e.message}"
                            }
                        }
                        deleting = null
                        if (openCar?.id == car.id) recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH, remove) else remove()
                    },
                    modifier = Modifier.testTag("delete-car-confirm"),
                )
            },
            dismissButton = {
                TqOutlineButton("Cancel", onClick = { deleting = null }, size = TqButtonSize.MEDIUM, modifier = Modifier.testTag("delete-car-cancel"))
            },
            modifier = Modifier.testTag("delete-car-dialog"),
        )
    }
}

@Composable
private fun CarGrid(
    cars: List<Car>,
    scans: Map<String, CarFlow>,
    onFile: ((Car) -> Unit)? = null,
    onDelete: ((Car) -> Unit)? = null,
    onOpen: (Car) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 12.dp
        val columns = ((maxWidth + gap) / (280.dp + gap)).toInt().coerceAtLeast(1)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            cars.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap), modifier = Modifier.fillMaxWidth()) {
                    row.forEach { car ->
                        CarCard(
                            car = car,
                            flow = scans.currentFlow(car),
                            modifier = Modifier.weight(1f),
                            onFile = onFile?.let { f -> { f(car) } },
                            onDelete = onDelete?.let { d -> { d(car) } },
                            onClick = { onOpen(car) },
                        )
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun rememberCardMetadata(car: Car): CarCardMetadata? {
    val projects = rememberAppProjectRepository()
    val drafts = rememberDraftRepository()
    val library = rememberCarLogLibrary()
    val dispatchers = rememberDispatcherProvider()
    val draftVersion by drafts.version.collectAsState()
    val logVersion by library.changes.collectAsState()
    return key(car, draftVersion, logVersion) {
        produceState<CarCardMetadata?>(null, projects, drafts, library) {
            value = withContext(dispatchers.io) {
                val draft = drafts.stateOf(DraftCar(car.id, projects.carDir(car.id)))
                CarCardMetadata.read(car, draft, library.listCarCached(car))
            }
        }.value
    }
}

internal data class CarCardSubtitle(val label: String, val dot: StatusKind)

internal fun carCardSubtitle(car: Car, state: CarCardState?, metadata: CarCardMetadata?): CarCardSubtitle {
    fun warning(label: String) = CarCardSubtitle(label, StatusKind.Warn)
    fun waiting(revision: Int) = warning("Waiting for logs · ${revLabel(revision)}")

    return when (state) {
        is CarCardState.WaitingForLogs -> waiting(state.revision)
        is CarCardState.FixedDutyRun -> warning("${revLabel(state.revision)} · ${state.percent} % run to finish")
        is CarCardState.OscillationRun -> warning("${revLabel(state.revision)} · oscillation run to finish")
        is CarCardState.ToWrite -> warning("${state.count} to write")
        is CarCardState.ChangesToFinish -> {
            val count = if (state.count == 1) "1 change" else "${state.count} changes"
            warning("${revLabel(state.revision)} · $count to finish")
        }
        CarCardState.UpToDate -> CarCardSubtitle("Up to date", StatusKind.Ok)
        null -> {
            val setup = nextStep(car)
            val draft = (metadata?.draft as? DraftState.Open)?.draft
            val waitingRevision = metadata?.waitingRevision
            when {
                setup != "Ready to calibrate" -> warning(setup)
                draft != null -> warning("${revLabel(draft.number)} to finish")
                waitingRevision != null -> waiting(waitingRevision)
                else -> CarCardSubtitle(setup, StatusKind.Ok)
            }
        }
    }
}

@Composable
private fun CarCard(car: Car, flow: CarFlow?, modifier: Modifier, onFile: (() -> Unit)?, onDelete: (() -> Unit)?, onClick: () -> Unit) {
    val c = projectColors()
    val tq = TqTheme.colors
    val metadata = rememberCardMetadata(car)
    val subtitle = carCardSubtitle(car, flow?.currentCard(metadata), metadata)
    Plate(
        modifier = modifier.testTag("car-card-${car.id}"),
        onClick = onClick,
        contentPadding = PaddingValues(0.dp),
    ) {
        Column(Modifier.padding(horizontal = 24.dp, vertical = 22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                car.name, style = ProjectType.title().copy(fontWeight = FontWeight.SemiBold), color = c.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("car-card-name-${car.id}"),
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(subtitle.dot)
                Text(
                    subtitle.label, style = ProjectType.body(), color = c.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("car-card-next-${car.id}"),
                )
            }
            Text(
                metaLine(car), style = ProjectType.small(), color = c.text2,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("car-card-meta-${car.id}"),
            )
            if (onFile != null || onDelete != null) {
                HorizontalDivider(color = tq.rowLine, thickness = 1.dp, modifier = Modifier.padding(top = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onFile != null) {
                        TqLink(
                            "File under a customer…",
                            onClick = onFile,
                            modifier = Modifier.testTag("car-card-file-${car.id}"),
                        )
                    }
                    if (onDelete != null) {
                        TqQuietLink(
                            "Delete",
                            onClick = onDelete,
                            modifier = Modifier.testTag("car-card-delete-${car.id}"),
                        )
                    }
                }
            }
        }
    }
}
