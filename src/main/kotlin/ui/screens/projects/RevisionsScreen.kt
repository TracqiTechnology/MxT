package ui.screens.projects

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import ui.components.tq.*
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.logs.RevisionLogStore
import data.project.Car
import data.project.CarDefinitions
import data.project.DefinitionEntry
import data.project.Revision
import di.rememberAppProjectRepository
import di.rememberCarLogLibrary
import di.rememberProjectWorkspace
import ui.components.LocalFileChooser
import ui.navigation.CarSection
import ui.navigation.NavigationState
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** "R<parent>" (+ " · flashed <date>"), or for R0 "<source file> · locked". */
internal fun revisionDetail(revision: Revision): String = when {
    revision.number == 0 -> "${revision.sourceFileName} · locked"
    else -> buildString {
        append(revision.parent?.let { "From R$it" } ?: revision.sourceFileName)
        revision.flashedOn?.let { append(" · flashed $it") }
    }
}

/** Parses yyyy-mm-dd strictly; null for an invalid date. */
internal fun parseFlashedDate(text: String): LocalDate? =
    try { LocalDate.parse(text.trim()) } catch (_: DateTimeParseException) { null }

/** Builds a [CarDefinitions] holding a single definition file picked by extension. */
internal fun definitionsFromFile(file: File): CarDefinitions = when {
    file.name.endsWith(".xdf", ignoreCase = true) -> CarDefinitions(xdf = file.absolutePath)
    file.name.endsWith(".kp", ignoreCase = true) -> CarDefinitions(kp = file.absolutePath)
    file.name.endsWith(".a2l", ignoreCase = true) -> CarDefinitions(a2l = file.absolutePath)
    else -> CarDefinitions(xdf = file.absolutePath)
}

private fun isDefinitionFileName(name: String): Boolean =
    name.endsWith(".xdf", ignoreCase = true) ||
        name.endsWith(".kp", ignoreCase = true) ||
        name.endsWith(".a2l", ignoreCase = true)

private val COL_NUMBER = 56.dp
private val COL_DEFINITION = 230.dp
private val COL_LOGS = 64.dp
private val COL_OPEN = 48.dp
private val COL_EXPORT = 104.dp
private val COL_CAR_ACTION = 188.dp

/** Car · Revisions: the car's definition library, the table of R0..Rn (newest first) and Import BIN. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RevisionsScreen(navState: NavigationState) {
    val c = projectColors()
    val chooser = LocalFileChooser.current
    val projectRepo = rememberAppProjectRepository()
    val workspaceRepo = rememberProjectWorkspace()
    val logLibrary = rememberCarLogLibrary()
    val customer by projectRepo.openCustomer.collectAsState()
    val openCar by projectRepo.openCar.collectAsState()
    val car = openCar ?: return
    val wsState by workspaceRepo.state.collectAsState()
    val openBin = wsState.binFile
    var importing by remember { mutableStateOf<File?>(null) }
    var pickingDefForRev by remember { mutableStateOf<Revision?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val export = rememberRevisionExport()

    val logChanges by logLibrary.changes.collectAsState()
    val logCounts = remember(car, logChanges) { car.revisions.associate { it.number to logLibrary.count(car.id, it.number) } }
    val unassignedLogCount = remember(car, logChanges) { logLibrary.count(car.id, RevisionLogStore.UNASSIGNED_REVISION) }

    val library = remember(car) { car.effectiveLibrary() }
    val activeRevNumber = remember(car, openBin) {
        car.activeRevision ?: car.revisions.firstOrNull { rev ->
            val revBin = projectRepo.revisionBin(car.id, rev.number)
            openBin.path.isNotEmpty() && runCatching { openBin.canonicalFile == revBin.canonicalFile }.getOrDefault(false)
        }?.number
    }

    val defSummary = when {
        library.size > 1 -> "${library.size} definitions"
        library.size == 1 -> library.single().displayName
        else -> (car.definitions.xdf ?: car.definitions.kp ?: car.definitions.a2l)?.let { File(it).name } ?: "No definitions"
    }

    fun addDefinitionFromChooser(): DefinitionEntry? {
        val picked = chooser.open("Add definition file", ::isDefinitionFileName) ?: return null
        return runCatching {
            projectRepo.addDefinition(car.id, definitionsFromFile(picked))
        }.onFailure {
            error = "Could not add ${picked.name}: ${it.message}"
        }.getOrNull()
    }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 1040.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column {
                Text(
                    car.name, style = ProjectType.h1(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("revisions-title"),
                )
                Text(
                    listOfNotNull(customer?.name, car.family.displayName, defSummary).joinToString(" · "),
                    style = ProjectType.mono(), color = c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("revisions-sub"),
                )
            }

            // The car's draft: Continue / Create draft from the active revision, Mark flashed, Finish.
            ui.components.DraftBanner()

            // Shared definition set on this car (stored once; each revision picks from it).
            Plate(Modifier.fillMaxWidth().testTag("revisions-definitions"), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Definitions", style = ProjectType.title(), color = c.text)
                            Text(
                                "Registered once for this car; each revision picks which definition it uses.",
                                style = ProjectType.small(), color = c.text2,
                            )
                        }
                        TqOutlineButton("Add definition", onClick = {
                            if (addDefinitionFromChooser() != null) error = null
                        }, modifier = Modifier.testTag("revisions-add-definition"))
                    }
                    if (library.isEmpty()) {
                        Text(
                            "No definition files registered yet. Add an XDF, KP, or A2L file.",
                            style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("revisions-definitions-empty"),
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            library.forEachIndexed { idx, entry ->
                                val usedCount = car.revisions.count { rev -> car.definitionFor(rev.number)?.id == entry.id }
                                val label = "${entry.displayName} ($usedCount)"
                                Box(Modifier.testTag("definition-entry-$idx")) {
                                    TqChip(label, ChipKind.Neutral, small = true)
                                }
                            }
                        }
                    }
                }
            }

            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Revisions", style = ProjectType.title(), color = c.text, modifier = Modifier.weight(1f))
                        TqOutlineButton("Import BIN", onClick = {
                            chooser.open("Import BIN", { it.endsWith(".bin", ignoreCase = true) })?.let { importing = it }
                        }, modifier = Modifier.testTag("revisions-import"))
                    }
                    error?.let { Text(it, style = ProjectType.small(), color = c.bad, modifier = Modifier.testTag("revisions-error")) }
                    export.message?.let {
                        Text(
                            it, style = ProjectType.small(), color = if (export.failed) c.bad else c.text2,
                            modifier = Modifier.testTag("export-status"),
                        )
                    }

                    if (car.revisions.isEmpty()) {
                        Text(
                            "No revisions yet: this car has no BIN copy. Pick the stock BIN in Setup.",
                            style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("revisions-empty"),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            TqPrimaryButton("Open Logger", onClick = { navState.openCarSection(CarSection.Logger) }, modifier = Modifier.testTag("revisions-open-logger"))
                            if (unassignedLogCount > 0) {
                                TqOutlineButton(
                                    "$unassignedLogCount car ${if (unassignedLogCount == 1) "log" else "logs"}",
                                    onClick = { navState.openCarSection(CarSection.RevisionLogs(RevisionLogStore.UNASSIGNED_REVISION)) },
                                    modifier = Modifier.testTag("revisions-unassigned-logs"),
                                )
                            }
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TqTableHeaderCell("#", Modifier.width(COL_NUMBER))
                            TqTableHeaderCell("Binary", Modifier.weight(1f))
                            TqTableHeaderCell("Definition", Modifier.width(COL_DEFINITION))
                            Box(Modifier.width(COL_LOGS), contentAlignment = Alignment.CenterEnd) {
                                TqTableHeaderCell("Logs")
                            }
                            Box(Modifier.width(COL_OPEN))
                            Box(Modifier.width(COL_EXPORT))
                            Box(Modifier.width(COL_CAR_ACTION))
                        }
                        car.revisions.sortedByDescending { it.number }.forEach { revision ->
                            TqTableRowDivider()
                            val pairedDef = car.definitionFor(revision.number)
                            val isActive = activeRevNumber == revision.number
                            RevisionRow(
                                revision = revision,
                                definitionName = pairedDef?.displayName ?: "None",
                                isActive = isActive,
                                logCount = logCounts[revision.number] ?: 0,
                                onPickDefinition = { pickingDefForRev = revision },
                                onLogs = { navState.openCarSection(CarSection.RevisionLogs(revision.number)) },
                                onExport = { export.export(car.id, car.name, revision.number) },
                                onOpen = {
                                    runCatching { projectRepo.openRevision(revision.number) }
                                        .onFailure { error = "Could not open R${revision.number}: ${it.message}" }
                                        .onSuccess { error = null }
                                },
                                onMark = {
                                    runCatching { projectRepo.markRevisionOnTheCar(revision.number) }
                                        .onFailure { error = "Could not mark R${revision.number}: ${it.message}" }
                                        .onSuccess { error = null }
                                },
                            )
                        }
                        if (unassignedLogCount > 0) {
                            TqTableRowDivider()
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 4.dp).testTag("revisions-unassigned-row"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("Car logs (recorded before BIN)", style = ProjectType.body(), color = c.text2, modifier = Modifier.weight(1f))
                                LinkText(
                                    "$unassignedLogCount ${if (unassignedLogCount == 1) "log" else "logs"}",
                                    onClick = { navState.openCarSection(CarSection.RevisionLogs(RevisionLogStore.UNASSIGNED_REVISION)) },
                                    modifier = Modifier.testTag("revisions-unassigned-logs"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    importing?.let { file ->
        val defaultDefId = car.definitionFor(activeRevNumber ?: car.latestRevision?.number)?.id
        ImportBinDialog(
            file = file,
            library = library,
            initialDefinitionId = defaultDefId,
            onAddDefinition = ::addDefinitionFromChooser,
            onDismiss = { importing = null },
        ) { name, flashed, onTheCar, defId ->
            try {
                val created = projectRepo.importRevision(
                    carId = car.id, bin = file, name = name, flashedOn = flashed, onTheCar = onTheCar,
                    definitionId = defId,
                )
                if (onTheCar) {
                    projectRepo.markRevisionOnTheCar(created.number)
                }
                error = null
                importing = null
            } catch (e: Exception) {
                error = "Could not import ${file.name}: ${e.message}"
                importing = null
            }
        }
    }

    pickingDefForRev?.let { rev ->
        PickDefinitionDialog(
            title = "Definition for R${rev.number} · ${rev.name}",
            library = car.effectiveLibrary(),
            selectedId = car.definitionFor(rev.number)?.id,
            onAddDefinition = ::addDefinitionFromChooser,
            onSelect = { entry ->
                runCatching { projectRepo.selectRevisionDefinition(rev.number, entry.id) }
                    .onFailure { error = "Could not set definition for R${rev.number}: ${it.message}" }
                    .onSuccess { error = null }
                pickingDefForRev = null
            },
            onDismiss = { pickingDefForRev = null },
        )
    }
}

@Composable
private fun RevisionRow(
    revision: Revision,
    definitionName: String,
    isActive: Boolean,
    logCount: Int,
    onPickDefinition: () -> Unit,
    onLogs: () -> Unit,
    onExport: () -> Unit,
    onOpen: () -> Unit,
    onMark: () -> Unit,
) {
    val c = projectColors()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp).testTag("revision-row-${revision.number}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "R${revision.number}",
            style = ProjectType.title(),
            color = when {
                revision.onTheCar -> c.onTheCar
                isActive -> c.primary
                else -> c.text2
            },
            modifier = Modifier.width(COL_NUMBER).testTag("revision-number-${revision.number}")
                .semantics { stateDescription = if (revision.onTheCar) "On the car" else "" },
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    revision.name, style = ProjectType.body().copy(fontWeight = FontWeight.SemiBold), color = c.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).testTag("revision-name-${revision.number}"),
                )
                if (isActive) {
                    Box(Modifier.testTag("revision-active-${revision.number}")) {
                        TqChip("Active", ChipKind.Info, small = true)
                    }
                }
            }
            Text(
                revisionDetail(revision), style = ProjectType.small(), color = c.text2,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("revision-detail-${revision.number}"),
            )
        }
        Box(Modifier.width(COL_DEFINITION), contentAlignment = Alignment.CenterStart) {
            LinkText(
                text = definitionName,
                onClick = onPickDefinition,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("revision-def-${revision.number}"),
            )
        }
        Box(Modifier.width(COL_LOGS), contentAlignment = Alignment.CenterEnd) {
            LinkText(
                text = "$logCount ${if (logCount == 1) "log" else "logs"}",
                onClick = onLogs,
                maxLines = 1,
                modifier = Modifier.testTag("revision-logs-${revision.number}"),
            )
        }
        Box(Modifier.width(COL_OPEN), contentAlignment = Alignment.Center) {
            if (!isActive) {
                LinkText(
                    text = "Open",
                    onClick = onOpen,
                    maxLines = 1,
                    modifier = Modifier.testTag("revision-open-${revision.number}"),
                )
            }
        }
        Box(Modifier.width(COL_EXPORT), contentAlignment = Alignment.Center) {
            LinkText(
                text = "Export R${revision.number}…",
                onClick = onExport,
                maxLines = 1,
                modifier = Modifier.testTag("revision-export-${revision.number}"),
            )
        }
        Box(Modifier.width(COL_CAR_ACTION), contentAlignment = Alignment.Center) {
            if (revision.onTheCar) {
                Text("On the car", style = ProjectType.small(), color = c.onTheCar, modifier = Modifier.testTag("revision-on-car-${revision.number}"))
            } else {
                TqOutlineButton("Mark on the car", onClick = onMark, modifier = Modifier.testTag("revision-mark-${revision.number}"))
            }
        }
    }
}

@Composable
private fun ImportBinDialog(
    file: File,
    library: List<DefinitionEntry>,
    initialDefinitionId: String?,
    onAddDefinition: () -> DefinitionEntry?,
    onDismiss: () -> Unit,
    onImport: (name: String, flashed: LocalDate?, onTheCar: Boolean, definitionId: String?) -> Unit,
) {
    var name by remember { mutableStateOf(file.nameWithoutExtension) }
    var flashed by remember { mutableStateOf("") }
    var onTheCar by remember { mutableStateOf(false) }
    var defs by remember(library) { mutableStateOf(library) }
    var selectedDefId by remember(initialDefinitionId) { mutableStateOf(initialDefinitionId ?: library.firstOrNull()?.id) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import BIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(file.name, style = ProjectType.mono(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                TqPillField(name, { name = it }, Modifier.fillMaxWidth().testTag("import-name"), placeholder = "Name")
                TqPillField(
                    flashed, { flashed = it; error = null }, Modifier.fillMaxWidth().testTag("import-flashed"),
                    placeholder = "Flashed on (yyyy-mm-dd, optional)",
                )
                Kicker("Definition")
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    defs.forEachIndexed { i, entry ->
                        ChoiceRow(
                            selected = selectedDefId == entry.id,
                            label = entry.displayName,
                            onClick = { selectedDefId = entry.id },
                            modifier = Modifier.testTag("import-def-option-$i"),
                        )
                    }
                    LinkText(
                        "+ Add definition…",
                        onClick = {
                            onAddDefinition()?.let { added ->
                                if (defs.none { it.id == added.id }) defs = defs + added
                                selectedDefId = added.id
                            }
                        },
                        modifier = Modifier.padding(top = 4.dp).testTag("import-def-add"),
                    )
                }
                error?.let { Text(it, style = ProjectType.small(), color = projectColors().bad, modifier = Modifier.testTag("import-error")) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(onTheCar, { onTheCar = it }, modifier = Modifier.testTag("import-on-the-car"))
                    Text("On the car")
                }
            }
        },
        confirmButton = {
            TqPrimaryButton(
                "Import",
                modifier = Modifier.testTag("import-confirm"),
                onClick = {
                    val date = if (flashed.isBlank()) null else parseFlashedDate(flashed)
                    if (flashed.isNotBlank() && date == null) {
                        error = "“${flashed.trim()}” is not a date. Use yyyy-mm-dd."
                    } else onImport(name, date, onTheCar, selectedDefId)
                },
            )
        },
        dismissButton = { TqOutlineButton("Cancel", onClick = onDismiss, modifier = Modifier.testTag("import-cancel")) },
    )
}

@Composable
internal fun PickDefinitionDialog(
    title: String,
    library: List<DefinitionEntry>,
    selectedId: String?,
    onAddDefinition: () -> DefinitionEntry?,
    onSelect: (DefinitionEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    var defs by remember(library) { mutableStateOf(library) }
    var chosen by remember(selectedId) { mutableStateOf(selectedId) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (defs.isEmpty()) {
                    Text("No definition files registered for this car yet.", style = ProjectType.body(), color = projectColors().text2)
                } else {
                    defs.forEachIndexed { i, entry ->
                        ChoiceRow(
                            selected = chosen == entry.id,
                            label = entry.displayName,
                            onClick = { chosen = entry.id },
                            modifier = Modifier.testTag("pick-def-option-$i"),
                        )
                    }
                }
                LinkText(
                    "+ Add definition…",
                    onClick = {
                        onAddDefinition()?.let { added ->
                            if (defs.none { it.id == added.id }) defs = defs + added
                            chosen = added.id
                        }
                    },
                    modifier = Modifier.padding(top = 4.dp).testTag("pick-def-add"),
                )
            }
        },
        confirmButton = {
            val selectedEntry = defs.firstOrNull { it.id == chosen }
            TqPrimaryButton(
                "Use definition",
                enabled = selectedEntry != null,
                modifier = Modifier.testTag("pick-def-confirm"),
                onClick = { selectedEntry?.let(onSelect) },
            )
        },
        dismissButton = { TqOutlineButton("Cancel", onClick = onDismiss, modifier = Modifier.testTag("pick-def-cancel")) },
    )
}
