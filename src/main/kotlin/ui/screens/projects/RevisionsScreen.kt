package ui.screens.projects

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
import data.logs.ProjectAccess
import data.project.Car
import data.project.CurrentProject
import data.project.Revision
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

/** Car · Revisions: the table of R0..Rn (newest first) and Import BIN. */
@Composable
fun RevisionsScreen(navState: NavigationState) {
    val c = projectColors()
    val chooser = LocalFileChooser.current
    val store by CurrentProject.store.collectAsState()
    val customer by CurrentProject.customer.collectAsState()
    val openCar by CurrentProject.car.collectAsState()
    val car = openCar ?: return
    var importing by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    val logStore = ProjectAccess.logs()
    val logChanges by logStore.changes.collectAsState()
    val logCounts = remember(car, logChanges) { car.revisions.associate { it.number to logStore.count(car.id, it.number) } }

    val definition = (car.definitions.xdf ?: car.definitions.kp ?: car.definitions.a2l)?.let { File(it).name }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Column {
                Text(
                    car.name, style = ProjectType.h1(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("revisions-title"),
                )
                Text(
                    listOfNotNull(customer?.name, car.family.displayName, definition ?: "No definitions").joinToString(" · "),
                    style = ProjectType.mono(), color = c.text2, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("revisions-sub"),
                )
            }

            // The car's draft: Continue / Create draft from the latest revision, Mark flashed, Finish.
            ui.components.DraftBanner()

            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Revisions", style = ProjectType.title(), color = c.text, modifier = Modifier.weight(1f))
                        TqOutlineButton("Import BIN", onClick = {
                            chooser.open("Import BIN", { it.endsWith(".bin", ignoreCase = true) })?.let { importing = it }
                        }, modifier = Modifier.testTag("revisions-import"))
                    }
                    error?.let { Text(it, style = ProjectType.small(), color = c.bad, modifier = Modifier.testTag("revisions-error")) }

                    if (car.revisions.isEmpty()) {
                        Text(
                            "No revisions yet: this car has no BIN copy. Pick the stock BIN in Setup.",
                            style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("revisions-empty"),
                        )
                    } else {
                        Row(Modifier.padding(horizontal = 4.dp)) {
                            TqTableHeaderCell("#", Modifier.width(56.dp))
                            TqTableHeaderCell("Binary", Modifier.weight(1f))
                        }
                        car.revisions.sortedByDescending { it.number }.forEach { revision ->
                            TqTableRowDivider()
                            RevisionRow(
                                revision,
                                logCount = logCounts[revision.number] ?: 0,
                                onLogs = { navState.openCarSection(CarSection.RevisionLogs(revision.number)) },
                            ) {
                                runCatching { store.setOnTheCar(car.id, revision.number) }
                                    .onFailure { error = "Could not mark R${revision.number}: ${it.message}" }
                            }
                        }
                    }
                }
            }
        }
    }

    importing?.let { file ->
        ImportBinDialog(file, onDismiss = { importing = null }) { name, flashed, onTheCar ->
            try {
                store.importRevision(car.id, file, name, flashed, onTheCar)
                error = null
                importing = null
            } catch (e: Exception) {
                error = "Could not import ${file.name}: ${e.message}"
                importing = null
            }
        }
    }
}

@Composable
private fun RevisionRow(revision: Revision, logCount: Int, onLogs: () -> Unit, onMark: () -> Unit) {
    val c = projectColors()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp).testTag("revision-row-${revision.number}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "R${revision.number}", style = ProjectType.title(), color = if (revision.onTheCar) c.onTheCar else c.text2,
            modifier = Modifier.width(56.dp).testTag("revision-number-${revision.number}")
                .semantics { stateDescription = if (revision.onTheCar) "On the car" else "" },
        )
        Column(Modifier.weight(1f)) {
            Text(
                revision.name, style = ProjectType.body().copy(fontWeight = FontWeight.SemiBold), color = c.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("revision-name-${revision.number}"),
            )
            Text(
                revisionDetail(revision), style = ProjectType.small(), color = c.text2,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("revision-detail-${revision.number}"),
            )
        }
        LinkText(
            "$logCount ${if (logCount == 1) "log" else "logs"}", onLogs,
            Modifier.padding(end = 12.dp).testTag("revision-logs-${revision.number}"),
        )
        if (revision.onTheCar) {
            Text("On the car", style = ProjectType.small(), color = c.onTheCar, modifier = Modifier.testTag("revision-on-car-${revision.number}"))
        } else {
            TqOutlineButton("Mark on the car", onClick = onMark, modifier = Modifier.testTag("revision-mark-${revision.number}"))
        }
    }
}

@Composable
private fun ImportBinDialog(file: File, onDismiss: () -> Unit, onImport: (name: String, flashed: LocalDate?, onTheCar: Boolean) -> Unit) {
    var name by remember { mutableStateOf(file.nameWithoutExtension) }
    var flashed by remember { mutableStateOf("") }
    var onTheCar by remember { mutableStateOf(false) }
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
                    } else onImport(name, date, onTheCar)
                },
            )
        },
        dismissButton = { TqOutlineButton("Cancel", onClick = onDismiss, modifier = Modifier.testTag("import-cancel")) },
    )
}
