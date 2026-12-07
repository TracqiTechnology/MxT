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
import data.logs.ImportResult
import data.logs.ProjectAccess
import data.logs.summary
import data.project.Car
import ui.components.LocalFileChooser
import ui.components.tq.Plate
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqTableRowDivider
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.screens.projects.LinkText
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors

/** Car · Revisions · R<n>'s logs: the list, and "Import logs into R<n>…" for logs that come from elsewhere. */
@Composable
fun RevisionLogsScreen(car: Car, revision: Int, nav: NavigationState) {
    val c = projectColors()
    val chooser = LocalFileChooser.current
    val store = ProjectAccess.logs()
    val changes by store.changes.collectAsState()
    var messages by remember { mutableStateOf<List<String>>(emptyList()) }
    val logs = remember(car, revision, changes) { store.list(car.id, revision) }
    val rev = car.revisions.firstOrNull { it.number == revision }

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            LinkText("← Revisions", { nav.openCarSection(CarSection.Revisions) }, Modifier.testTag("revision-logs-back"))
            Column {
                Text("R$revision logs", style = ProjectType.h1(), color = c.text, modifier = Modifier.testTag("revision-logs-title"))
                Text(
                    listOfNotNull(car.name, rev?.name, "${logs.size} ${if (logs.size == 1) "log" else "logs"}").joinToString(" · "),
                    style = ProjectType.mono(), color = c.text2, modifier = Modifier.testTag("revision-logs-sub"),
                )
            }
            Plate(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Logs on R$revision", style = ProjectType.title(), color = c.text,
                            modifier = Modifier.weight(1f),
                        )
                        TqOutlineButton("Import logs into R$revision…", onClick = {
                            val files = chooser.openMultiple("Import logs into R$revision")
                            if (files.isNotEmpty()) {
                                messages = store.import(car, revision, files).map { it.summary(revision) }
                            }
                        }, modifier = Modifier.testTag("revision-logs-import"))
                    }
                    messages.forEach {
                        Text(it, style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("revision-logs-result"))
                    }
                    if (logs.isEmpty()) {
                        Text(
                            "No logs in R$revision yet. Record one in the Logger or import logs from elsewhere.",
                            style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("revision-logs-empty"),
                        )
                    }
                    logs.forEach { log ->
                        TqTableRowDivider()
                        Row(
                            Modifier.fillMaxWidth().testTag("revision-log-row-${log.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(log.name, style = ProjectType.mono(), color = c.text)
                                Text(logLine(log), style = ProjectType.small(), color = c.text2)
                            }
                            LinkText("Details", { nav.openCarSection(CarSection.LogDetail(log.id)) }, Modifier.testTag("revision-log-detail-${log.id}"))
                        }
                    }
                }
            }
        }
    }
}
