package ui.screens.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logs.RevisionLogStore
import data.logs.summary
import data.project.Car
import di.rememberCarLogLibrary
import ui.components.LocalFileChooser
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqTableRowDivider
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.theme.TqTheme

/** Car · Revisions · Rev. n's logs: the list, and "Import logs into Rev. n…" for logs that come from elsewhere. */
@Composable
fun RevisionLogsScreen(car: Car, revision: Int, nav: NavigationState) {
    val colors = TqTheme.colors
    val typo = TqTheme.typography
    val chooser = LocalFileChooser.current
    val logLibrary = rememberCarLogLibrary()
    val changes by logLibrary.changes.collectAsState()
    var messages by remember { mutableStateOf<List<String>>(emptyList()) }
    val listing = remember(car, revision, changes) { logLibrary.listCarCached(car) }
    val logs = listing.byRevision[revision].orEmpty()
    val reading = listing.unread.isNotEmpty()
    val rev = car.revisions.firstOrNull { it.number == revision }
    val isUnassigned = revision == RevisionLogStore.UNASSIGNED_REVISION
    val revLabel = RevisionLogStore.revisionLabel(revision)

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            TqQuietLink("← Revisions", { nav.openCarSection(CarSection.Revisions) }, Modifier.testTag("revision-logs-back"))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (isUnassigned) "Car logs" else "$revLabel logs",
                    style = typo.headlineLarge, color = colors.text, modifier = Modifier.testTag("revision-logs-title"),
                )
                Text(
                    listOfNotNull(car.name, rev?.name, "${logs.size} ${if (logs.size == 1) "log" else "logs"}").joinToString(" · "),
                    style = typo.monoNumbers, color = colors.text2, modifier = Modifier.testTag("revision-logs-sub"),
                )
            }
            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            if (isUnassigned) "Logs (no BIN revision)" else "Logs on $revLabel",
                            style = typo.titleMedium, color = colors.text,
                            modifier = Modifier.weight(1f),
                        )
                        TqOutlineButton(
                            text = "Import logs into $revLabel…",
                            onClick = {
                                val files = chooser.openMultiple("Import logs into $revLabel")
                                if (files.isNotEmpty()) {
                                    messages = logLibrary.import(car, revision, files).map { it.summary(revision) }
                                }
                            },
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("revision-logs-import"),
                        )
                    }
                    messages.forEach {
                        Text(it, style = typo.bodySmall, color = colors.text2, modifier = Modifier.testTag("revision-logs-result"))
                    }
                    if (reading) {
                        Text("Reading logs…", style = typo.bodyMedium, color = colors.text2, modifier = Modifier.testTag("revision-logs-reading"))
                    }
                    if (logs.isEmpty() && !reading) {
                        Text(
                            "No logs in $revLabel yet. Record one in the Logger or import logs from elsewhere.",
                            style = typo.bodyMedium, color = colors.text2, modifier = Modifier.testTag("revision-logs-empty"),
                        )
                    }
                    logs.forEach { log ->
                        TqTableRowDivider()
                        Row(
                            Modifier.fillMaxWidth().testTag("revision-log-row-${log.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(log.name, style = typo.labelMedium, color = colors.text)
                                Text(logLine(log), style = typo.bodySmall, color = colors.text2)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                TqLink("Plot", { nav.navigateToPlotter(log.id) }, Modifier.testTag("revision-log-plot-${log.id}"))
                                TqQuietLink("Details", { nav.openCarSection(CarSection.LogDetail(log.id)) }, Modifier.testTag("revision-log-detail-${log.id}"), underline = true)
                            }
                        }
                    }
                }
            }
        }
    }
}
