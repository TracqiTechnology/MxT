package ui.screens.logger

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.logger.LoggerMode
import data.logger.LoggerStatus
import data.logs.LogPlatformWarning
import data.logs.LogVerdicts
import data.logs.RevisionLogStore
import data.logs.Tone
import data.parser.ecu.EcuFile
import data.project.Car
import data.project.Revision
import data.project.revLabel
import di.rememberCarLogLibrary
import domain.port.CarLogLibraryRepository
import domain.port.RecordingSaveStatus
import ecu.registry.EcuModules
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqButtonSize
import ui.screens.logs.marked
import ui.screens.logs.statusKind
import ui.screens.logs.verdictColor
import ui.theme.TqTheme

/** Where recordings of [car] go: a revision, or the car's own log folder while it has no BIN. */
internal data class LogDestination(
    val revision: Revision?,
    val count: Int,
    val unassigned: Boolean,
    val revision5120: Boolean? = null,
) {
    fun countText(): String = "${LoggerChannels.grouped(count)} ${if (count == 1) "log" else "logs"}"
}

/**
 * A recording goes to the revision new logs went to when it started; before that, to the one they go to now
 * ([CarLogLibraryRepository.logTarget]). A car with no BIN revisions yet records directly into its car-level logs
 * folder (UNASSIGNED_REVISION).
 */
@Composable
internal fun rememberLogDestination(car: Car, recordingTarget: Int?): LogDestination {
    val logLibrary = rememberCarLogLibrary()
    val unassigned = recordingTarget == RevisionLogStore.UNASSIGNED_REVISION ||
        (recordingTarget == null && car.revisions.isEmpty())
    val changes by logLibrary.changes.collectAsState()
    val revision = remember(car, recordingTarget, unassigned, changes) {
        if (unassigned) null else {
            recordingTarget?.let { n -> car.revisions.firstOrNull { it.number == n } }
                ?: CarLogLibraryRepository.logTarget(car, logLibrary.listCarCached(car))
        }
    }
    val count = remember(car, revision, unassigned, changes) {
        when {
            unassigned -> logLibrary.count(car.id, RevisionLogStore.UNASSIGNED_REVISION)
            revision != null -> logLibrary.count(car.id, revision.number)
            else -> 0
        }
    }
    val revision5120 = remember(car, revision, unassigned, changes) {
        val number = if (unassigned) RevisionLogStore.UNASSIGNED_REVISION else revision?.number
        number?.let { logLibrary.resolvedRevisionHack5120(car)[it] }
    }
    return LogDestination(revision, count, unassigned, revision5120)
}

/**
 * The ECU the logger definition is for against the car's part number (screens.md section 10). The software version
 * is never checked; a car that only logs over UDS has an ECU id MxT cannot read yet.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EcuLine(
    car: Car,
    ecu: EcuFile?,
    modifier: Modifier = Modifier,
    revision5120: Boolean? = null,
    usingEcuFile: Boolean = true,
) {
    val udsOnly = EcuModules.forPlatform(car.family).logger.supportedModes == listOf(LoggerMode.NATIVE_UDS)
    val line: Pair<Tone, String>? = when {
        udsOnly -> Tone.WARN to "MxT can't read the ECU id over UDS yet"
        ecu == null -> null
        else -> {
            val part = ecu.partNumber?.takeIf { it.isNotBlank() }
            val onCar = car.partNumber?.takeIf { it.isNotBlank() }
            when {
                part == null -> Tone.WARN to "Not checked: the logger definition names no ECU part number"
                onCar == null -> Tone.WARN to "Not checked: this car has no part number on record"
                part.filterNot { it.isWhitespace() }.equals(onCar.filterNot { it.isWhitespace() }, ignoreCase = true) ->
                    Tone.OK to "Logger definition is for ECU $part, same as this car"
                LogVerdicts.lacksIndexLetters(onCar, part) -> Tone.WARN to LogVerdicts.noIndexLetters(onCar)
                else -> Tone.BAD to "Logger definition is for ECU $part, not this car's ($onCar)"
            }
        }
    }
    line ?: return
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusDot(line.first.statusKind(), Modifier.testTag("logger-ecu-line-dot").marked(line.first))
            Text(line.second, style = TqTheme.typography.bodySmall, color = verdictColor(line.first), modifier = Modifier.testTag("logger-ecu-line").marked(line.first))
        }
        if (!udsOnly) {
            Text("software version: not checked", style = TqTheme.typography.bodySmall, color = TqTheme.colors.text3, modifier = Modifier.testTag("logger-ecu-sw"))
        }
        val warning = LogPlatformWarning.forEcu(revision5120, LogPlatformWarning.ecuPlatform(car.family, ecu))
        if (warning != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(StatusKind.Warn)
                Text(warning.label, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn,
                    modifier = Modifier.testTag("logger-ecu-platform"))
            }
        }
        if (usingEcuFile && ecu?.hasUnmaskedFlags == true) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusDot(StatusKind.Warn)
                Text(
                    "Flags are logged as whole bytes: make this file again with A2L to ECU",
                    style = TqTheme.typography.bodySmall,
                    color = TqTheme.colors.warn,
                    modifier = Modifier.testTag("logger-ecu-flags").marked(Tone.WARN),
                )
            }
        }
    }
}

/** What the logger is doing, or what happened to the last recording. */
@Composable
internal fun RecordingState(status: LoggerStatus, save: RecordingSaveStatus, onRetry: () -> Unit) {
    val colors = TqTheme.colors
    val (kind, text) = when {
        status == LoggerStatus.LOGGING -> StatusKind.Recording to "Recording"
        save is RecordingSaveStatus.Failed -> StatusKind.Bad to (
            save.revision?.takeIf { it != RevisionLogStore.UNASSIGNED_REVISION }
                ?.let {
                    // The reason is a file system's, paths and all: it would push Retry off the row.
                    if (save.savedAs != null) "Saved to ${revLabel(it)}, not marked on the car"
                    else "Couldn't save to ${revLabel(it)}: ${save.reason}"
                }
                ?: "Couldn't save the recording: ${save.reason}"
            )
        save is RecordingSaveStatus.Saved -> StatusKind.Ok to
            if (save.revision == RevisionLogStore.UNASSIGNED_REVISION) "Saved as ${save.fileName}"
            else "Saved to ${revLabel(save.revision)}"
        status == LoggerStatus.CONNECTED -> StatusKind.Ok to "Connected"
        status == LoggerStatus.ERROR -> StatusKind.Bad to "Error"
        status == LoggerStatus.CONNECTING -> StatusKind.Warn to "Connecting"
        else -> StatusKind.Warn to "Not connected"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusDot(kind)
        Text(text, style = TqTheme.typography.titleMedium, color = colors.text, modifier = Modifier.testTag("logger-state"))
        if (status != LoggerStatus.LOGGING && save is RecordingSaveStatus.Saved &&
            save.revision != RevisionLogStore.UNASSIGNED_REVISION
        ) {
            Text(save.fileName, style = TqTheme.typography.monoNumbers, color = colors.text2, modifier = Modifier.testTag("logger-saved-file"))
        }
        if (save is RecordingSaveStatus.Failed && status != LoggerStatus.LOGGING) {
            TqOutlineButton("Retry", onRetry, modifier = Modifier.testTag("logger-retry-save"), size = TqButtonSize.SMALL)
        }
    }
}
