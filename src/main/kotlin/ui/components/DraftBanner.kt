package ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.Car
import data.project.Revision
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftState
import data.project.draft.WriteTarget
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberBinWriteGateway
import di.rememberCalibrationRepository
import di.rememberDispatcherProvider
import di.rememberDraftRepository
import di.rememberProjectWorkspace
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.DispatcherProvider
import domain.port.DraftRepository
import domain.port.NativeBinChecksumStatus
import ecu.registry.EcuModules
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPicker
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqShapes
import ui.components.tq.TqQuietLink
import ui.screens.draft.FinishDraftDialog
import ui.screens.projects.definitionsFromFile
import ui.screens.projects.rememberRevisionExport
import ui.theme.TqTheme
import java.io.File
import java.nio.file.Files

/**
 * The flat neutral bar at the very top of every open-car section (`ChromeDraftBar`).
 *
 * Always shows which binary/revision and definition file are active, ME7 checksum state when
 * editing a draft, and the primary draft action (`Finish Rev. <n>`, `Continue Rev. <n>`,
 * `Create draft from Rev. <n>`, or `Discard draft…` for an unreadable draft).
 *
 * Nothing shows while no car is open.
 */
@Composable
fun DraftBanner(
    onViewRevision: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier,
    besideDefinition: (@Composable () -> Unit)? = null,
) {
    val draftRepo = rememberDraftRepository()
    val projectRepo = rememberAppProjectRepository()
    val workspaceRepo = rememberProjectWorkspace()
    val binWriter = rememberBinWriteGateway()
    val dispatchers = rememberDispatcherProvider()

    val car by draftRepo.car.collectAsState()
    val version by draftRepo.version.collectAsState()
    val wsState by workspaceRepo.state.collectAsState()
    val bin = wsState.binFile
    val xdf = wsState.xdfFile
    val kp = wsState.kpFile
    val a2l = wsState.a2lFile
    val openCar by projectRepo.openCar.collectAsState()
    val currentCar = car ?: return
    val projectCar = openCar?.takeIf { it.id == currentCar.id }

    // Recomputed when the folder, the car's revisions or the open BIN change.
    val state = remember(currentCar, version, bin) { draftRepo.stateOf(currentCar) }
    val open = (state as? DraftState.Open)?.draft
    val isOpenFile = open != null && sameBin(bin, open)

    val activeDefName = remember(projectCar, xdf, kp, a2l) {
        activeDefinitionLabel(projectCar, xdf, kp, a2l)
    }
    val viewedRevision = remember(projectCar, bin, version) {
        if (projectCar == null) null
        else projectCar.revisions.firstOrNull { r ->
            bin.path.isNotEmpty() && runCatching {
                bin.canonicalFile == projectRepo.revisionBin(projectCar.id, r.number).canonicalFile
            }.getOrDefault(false)
        }
    }

    val calibration by rememberCalibrationRepository().state.collectAsState()
    val besidePicker = besideDefinition ?: calibration.platformPair.mismatchLabel?.let { label ->
        @Composable { DraftPlatformMismatch(label) }
    }

    if (open != null && isOpenFile) {
        val platformSupportsNative = projectCar?.family?.let { EcuModules.forPlatform(it).physics.supportsNativeChecksums }
            ?: (open.binFile.length().let { it == 524_288L || it == 1_048_576L })
        OpenDraftBar(
            car = currentCar,
            projectCar = projectCar,
            draft = open,
            draftRepo = draftRepo,
            projectRepo = projectRepo,
            binWriter = binWriter,
            dispatchers = dispatchers,
            platformSupportsNative = platformSupportsNative,
            definitionLabel = activeDefName,
            besideDefinition = besidePicker,
            onViewRevision = onViewRevision,
            modifier = modifier,
        )
    } else {
        val target = draftRepo.resolveWriteTarget()
        NoDraftBar(
            car = currentCar,
            projectCar = projectCar,
            draftRepo = draftRepo,
            projectRepo = projectRepo,
            dispatchers = dispatchers,
            state = state,
            reason = (target as? WriteTarget.Refused)?.reason,
            viewedRevision = viewedRevision,
            openBin = bin,
            definitionLabel = activeDefName,
            besideDefinition = besidePicker,
            modifier = modifier,
            version = version,
        )
    }
}

private fun activeDefinitionLabel(car: Car?, xdf: File, kp: File, a2l: File): String? {
    val live = listOf(xdf, kp, a2l).firstOrNull { it.path.isNotEmpty() }?.name
    if (live != null) return live
    return car?.definitions?.primaryFileName
}

private data class ChecksumBarSnapshot(
    val supportsCs: Boolean,
    val report: NativeBinChecksumStatus?,
    val sameAsParent: Boolean,
    val changedMaps: List<String>,
)

private fun sameBin(a: File, draft: Draft): Boolean =
    runCatching { a.canonicalFile == draft.binFile.canonicalFile }.getOrDefault(false)

private val DraftDefinitionMinWidth = 120.dp
private val DraftDefinitionGap = 8.dp

private class DraftDefinitionPlacement(hasBesideContent: Boolean) {
    var separateLine by mutableStateOf(hasBesideContent)
    var besideWidthPx by mutableStateOf<Int?>(if (hasBesideContent) null else 0)
}

/** The weighted slot is measured the same way even when the picker is on its own line. */
@Composable
private fun DraftDefinitionSlot(
    modifier: Modifier,
    placement: DraftDefinitionPlacement,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val pickerWidth = DraftDefinitionMinWidth * density.fontScale
    val minWidth = placement.besideWidthPx?.let { width ->
        pickerWidth + (if (width == 0) 0.dp else with(density) { width.toDp() } + DraftDefinitionGap)
    }
    BoxWithConstraints(modifier, contentAlignment = Alignment.CenterStart) {
        val separateLine = minWidth == null || maxWidth < minWidth
        SideEffect { placement.separateLine = separateLine }
        if (!separateLine) content()
    }
}

@Composable
private fun DraftDefinitionLine(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)) { content() }
}

@Composable
private fun DraftDefinitionPicker(
    projectCar: Car?,
    definitionLabel: String?,
    projectRepo: AppProjectRepository,
    enabled: Boolean,
    onError: (String?) -> Unit,
    besidePicker: (@Composable () -> Unit)?,
    onBesideWidth: (Int) -> Unit,
) {
    if (definitionLabel == null) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(DraftDefinitionGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f, fill = false)) {
            DraftDefinitionControl(projectCar, definitionLabel, projectRepo, enabled, onError)
        }
        if (besidePicker != null) {
            Box(
                Modifier.wrapContentWidth(Alignment.Start, unbounded = true)
                    .onSizeChanged { onBesideWidth(it.width) },
            ) { besidePicker() }
        }
    }
}

@Composable
private fun DraftDefinitionControl(
    projectCar: Car?,
    definitionLabel: String,
    projectRepo: AppProjectRepository,
    enabled: Boolean,
    onError: (String?) -> Unit,
) {
    val chooser = LocalFileChooser.current
    val tq = TqTheme.colors
    val calibration by rememberCalibrationRepository().state.collectAsState()
    var expanded by remember { mutableStateOf(false) }
    val library = projectCar?.effectiveLibrary().orEmpty()
    val activeNorm = projectCar?.definitions?.normalized()
    val selectedId = remember(library, activeNorm) {
        library.firstOrNull { it.definitions.normalized() == activeNorm }?.id
    }

    TqPicker(
        value = definitionLabel,
        expanded = expanded,
        onExpandedChange = { expanded = it },
        enabled = enabled && projectCar != null,
        size = TqButtonSize.SMALL,
        modifier = Modifier.testTag("draft-context-def"),
    ) {
        library.forEachIndexed { idx, entry ->
            val selected = entry.id == selectedId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 34.dp)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) tq.violetFill else Color.Transparent)
                    .clickable(role = Role.Button) {
                        expanded = false
                        runCatching { projectRepo.useDefinition(entry.id) }
                            .onSuccess { onError(null) }
                            .onFailure { onError("Could not use ${entry.displayName}: ${it.message}") }
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("draft-def-option-$idx"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = entry.displayName,
                    style = TqTheme.typography.bodyMedium,
                    color = if (selected) tq.text else tq.text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                calibration.definitionPlatforms[entry.id]?.badgeLabel?.let { badge ->
                    Text(badge, style = TqTheme.typography.bodySmall, color = tq.text2, modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
        if (projectCar != null) {
            if (library.isNotEmpty()) {
                HorizontalDivider(color = tq.line, modifier = Modifier.padding(vertical = 4.dp))
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 34.dp)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) {
                        expanded = false
                        val picked = chooser.open(
                            "Add definition file",
                            { n -> n.endsWith(".xdf", true) || n.endsWith(".kp", true) || n.endsWith(".a2l", true) },
                        ) ?: return@clickable
                        runCatching {
                            val added = projectRepo.addDefinition(projectCar.id, definitionsFromFile(picked))
                            projectRepo.useDefinition(added.id)
                        }
                            .onSuccess { onError(null) }
                            .onFailure { onError("Could not add ${picked.name}: ${it.message}") }
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("draft-def-add"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "+ Add definition…",
                    style = TqTheme.typography.labelMedium,
                    color = tq.primaryText,
                    maxLines = 1,
                )
            }
        }
    }
}

/** A bar narrower than this holds its controls only by wrapping the checksum sentence. */
private val NARROW_BAR = 1000.dp

/** The definition and the binary are for different platforms. Shown whole: [DraftDefinitionSlot] makes the room. */
@Composable
private fun DraftPlatformMismatch(label: String) {
    Text(
        text = label,
        style = TqTheme.typography.bodySmall,
        color = TqTheme.colors.warn,
        maxLines = 1,
        modifier = Modifier.testTag("draft-platform-mismatch"),
    )
}

/**
 * A refusal or an export's outcome, on its own line under the controls: beside them it would take the room of the
 * definition and then of Export… and Finish.
 */
@Composable
private fun DraftMessage(text: String, tag: String, color: Color, failed: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
    ) {
        if (failed) StatusDot(StatusKind.Bad, size = 7.dp)
        Text(
            text = text,
            style = TqTheme.typography.labelMedium,
            color = color,
            modifier = Modifier.weight(1f, fill = false).testTag(tag),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OpenDraftBar(
    car: DraftCar,
    projectCar: Car?,
    draft: Draft,
    draftRepo: DraftRepository,
    projectRepo: AppProjectRepository,
    binWriter: BinWriteGateway,
    dispatchers: DispatcherProvider,
    platformSupportsNative: Boolean,
    definitionLabel: String?,
    besideDefinition: (@Composable () -> Unit)?,
    onViewRevision: ((Int) -> Unit)?,
    modifier: Modifier,
) {
    val tq = TqTheme.colors
    val scope = rememberCoroutineScope()
    var showFinish by remember(draft) { mutableStateOf(false) }
    var showChanges by remember(draft) { mutableStateOf(false) }
    var showDiscard by remember(draft) { mutableStateOf(false) }
    var checksumTick by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf<String?>(null) }
    val export = rememberRevisionExport()
    val commitCount by binWriter.commitCount.collectAsState()
    val calibration by rememberCalibrationRepository().state.collectAsState()
    val definitions = calibration.allTableDefinitions
    var changes by remember(draft) { mutableStateOf(emptyList<String>()) }
    var compared by remember(draft, commitCount) { mutableStateOf(false) }

    var hasNativeChecksums by remember(draft.binFile, platformSupportsNative) { mutableStateOf(platformSupportsNative) }
    var checksumReport by remember(draft.binFile, platformSupportsNative) { mutableStateOf<NativeBinChecksumStatus?>(null) }
    var untouched by remember(draft.binFile, draft.parent) { mutableStateOf(true) }

    LaunchedEffect(draft, platformSupportsNative, commitCount, checksumTick, definitions) {
        val (supportsCs, report, sameAsParent, changedMaps) = withContext(dispatchers.io) {
            val sup = draft.binFile.isFile && draftRepo.supportsNativeChecksum(draft.binFile, platformSupportsNative)
            val cs = if (!sup) null else draftRepo.verifyNativeChecksum(draft.binFile)
            val same = runCatching {
                Files.mismatch(draft.binFile.toPath(), projectRepo.revisionBin(car.id, draft.parent).toPath()) == -1L
            }.getOrDefault(false)
            ChecksumBarSnapshot(sup, cs, same, draftRepo.changedMaps(car, definitions).orEmpty())
        }
        hasNativeChecksums = supportsCs
        checksumReport = report
        untouched = sameAsParent
        changes = changedMaps
        compared = true
    }
    // Nothing was written yet, or no map of the definition in use names what was.
    val nothingToList = compared && changes.isEmpty()

    val parentLogs = remember(car, draft.parent) { draftRepo.parentLogsOf(car, draft.parent) }

    DraftTopBarSurface(modifier = modifier.testTag("draft-banner")) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Beside the rail the long checksum sentence wraps, so the definition keeps its room.
            val narrow = maxWidth < NARROW_BAR
            Column(Modifier.fillMaxWidth()) {
                val placement = remember(besideDefinition != null) { DraftDefinitionPlacement(besideDefinition != null) }
                val definition: @Composable () -> Unit = {
                    DraftDefinitionPicker(
                        projectCar = projectCar,
                        definitionLabel = definitionLabel,
                        projectRepo = projectRepo,
                        enabled = !busy,
                        onError = { actionError = it },
                        besidePicker = besideDefinition,
                        onBesideWidth = { placement.besideWidthPx = it },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Left fixed cluster: "Rev. <n> DRAFT from Rev. <parent>" + draft filename + divider
                    Row(
                        modifier = Modifier.testTag("draft-banner-summary"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = revLabel(draft.number),
                            style = TqTheme.typography.labelLarge.copy(fontSize = 12.sp),
                            color = tq.text,
                            maxLines = 1,
                        )
                        Text(
                            text = "DRAFT",
                            style = TqTheme.typography.labelLarge.copy(fontSize = 11.sp),
                            color = tq.amber,
                            maxLines = 1,
                        )
                        if (onViewRevision != null) {
                            TqQuietLink(
                                text = "from ${revLabel(draft.parent)}",
                                onClick = { onViewRevision(draft.parent) },
                                underline = true,
                                modifier = Modifier.testTag("draft-view-parent"),
                            )
                        } else {
                            Text(
                                text = "from ${revLabel(draft.parent)}",
                                style = TqTheme.typography.labelMedium,
                                color = tq.text3,
                                maxLines = 1,
                            )
                        }
                        if (parentLogs != null) {
                            Text(
                                text = "· ${revLabel(draft.parent)}'s ${parentLogs.size} ${if (parentLogs.size == 1) "log" else "logs"} loaded",
                                style = TqTheme.typography.labelMedium,
                                color = tq.text3,
                                maxLines = 1,
                            )
                        }
                    }

                    // Beside the rail Discard takes this room: "Rev. <n> DRAFT" says the same.
                    if (!(narrow && nothingToList)) {
                        Text(
                            text = draft.binFile.name,
                            style = TqTheme.typography.monoNumbers.copy(fontSize = 11.5.sp),
                            color = tq.text2,
                            maxLines = 1,
                            modifier = Modifier.testTag("draft-context-bin"),
                        )
                    }

                    if (nothingToList) {
                        TqQuietLink(
                            text = "Discard",
                            onClick = { showDiscard = true },
                            enabled = !busy,
                            modifier = Modifier.testTag("draft-discard"),
                        )
                    }

                    if (changes.isNotEmpty()) {
                        TqPicker(
                            value = if (changes.size == 1) "1 change" else "${changes.size} changes",
                            expanded = showChanges,
                            onExpandedChange = { showChanges = it },
                            enabled = !busy,
                            size = TqButtonSize.SMALL,
                            modifier = Modifier.testTag("draft-changes"),
                        ) {
                            changes.forEachIndexed { index, name ->
                                Text(
                                    name,
                                    color = tq.text,
                                    style = TqTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(DraftPickerOptionPadding).testTag("draft-change-$index"),
                                )
                            }
                            HorizontalDivider(color = tq.line)
                            TqOutlineButton(
                                text = "Discard ${revLabel(draft.number)}…",
                                onClick = {
                                    showChanges = false
                                    showDiscard = true
                                },
                                size = TqButtonSize.SMALL,
                                modifier = Modifier.padding(DraftPickerOptionPadding).testTag("draft-discard"),
                            )
                        }
                    }

                    if (definitionLabel != null) {
                        DraftHairlineDivider()
                    }

                    DraftDefinitionSlot(
                        modifier = Modifier.weight(1f),
                        placement = placement,
                        content = definition,
                    )

                    // Trailing cluster: checksum sentence, error/export feedback, Export…, Finish Rev. <n>
                    val report = checksumReport
                    if (report != null) {
                        val csKind = when {
                            report.allValid -> StatusKind.Ok
                            report.supported -> StatusKind.Warn
                            else -> StatusKind.Bad
                        }
                        val csSentence = when {
                            report.allValid -> "Checksums OK"
                            report.supported -> "${report.invalidBlocks} of ${report.totalBlocks} checksums to fix"
                            else -> report.bannerUnsupportedSentence
                        }
                        val csTooltip = when {
                            report.allValid -> report.bannerValidTooltip
                            report.supported -> report.bannerInvalidTooltip
                            else -> report.bannerUnsupportedTooltip
                        }
                        TooltipBox(
                            positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                            tooltip = { PlainTooltip { Text(csTooltip) } },
                            state = rememberTooltipState(),
                        ) {
                            Row(
                                modifier = Modifier.testTag("draft-checksum-status"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                StatusDot(csKind, size = 7.dp)
                                Text(
                                    text = csSentence,
                                    style = TqTheme.typography.labelMedium,
                                    color = tq.text2,
                                    maxLines = 2,
                                    modifier = if (narrow) Modifier.widthIn(max = 200.dp) else Modifier,
                                )
                            }
                        }
                        if (report.supported && !report.allValid) {
                            Text("·", style = TqTheme.typography.labelMedium, color = tq.text3)
                            TqLink(
                                text = "Fix",
                                enabled = !busy,
                                // On the UI thread, unlike the copies: it rewrites the draft in place under
                                // BinWriteGateway's draft write lock so a map write cannot interleave after click returns.
                                onClick = {
                                    actionError = null
                                    try {
                                        draftRepo.fixNativeChecksum(draft.binFile, car)
                                        checksumTick++
                                    } catch (e: Exception) {
                                        actionError = e.message ?: "Failed to fix ${report.familyLabel} checksums"
                                    }
                                },
                                modifier = Modifier.testTag("draft-checksum-fix"),
                            )
                        }
                    }

                    DraftSecondaryAction(
                        text = "Export…",
                        tag = "draft-export",
                        enabled = !busy && !export.busy,
                    ) {
                        val carName = projectRepo.cars.value.firstOrNull { it.id == car.id }?.name ?: "car"
                        export.export(car.id, carName, draft.number)
                    }

                    // Nothing written yet: outline button; once written, amber primary CTA.
                    if (untouched) {
                        DraftSecondaryAction("Finish ${revLabel(draft.number)}", "draft-finish", enabled = !busy) {
                            showFinish = true
                        }
                    } else {
                        DraftPrimaryAction("Finish ${revLabel(draft.number)}", "draft-finish", enabled = !busy) {
                            showFinish = true
                        }
                    }
                }
                if (placement.separateLine && definitionLabel != null) DraftDefinitionLine(definition)
                actionError?.let { DraftMessage(it, "draft-error", tq.bad, failed = true) }
                export.message?.let {
                    DraftMessage(it, "export-status", if (export.failed) tq.bad else tq.text2, failed = export.failed)
                }
            }
        }
    }

    if (showDiscard) {
        val revision = revLabel(draft.number)
        val removed = when {
            changes.size == 1 -> "1 change is removed. "
            changes.isNotEmpty() -> "${changes.size} changes are removed. "
            compared && untouched -> ""
            else -> "Its changes are removed. "
        }
        AlertDialog(
            onDismissRequest = { if (!busy) showDiscard = false },
            shape = TqShapes.Plate,
            containerColor = tq.plate1,
            title = { Text("Discard $revision?", style = TqTheme.typography.titleMedium, color = tq.text) },
            text = { Text("$removed${revLabel(draft.parent)} stays.", color = tq.text2) },
            confirmButton = {
                TqPrimaryButton(
                    text = "Discard $revision",
                    enabled = !busy,
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("draft-discard-confirm"),
                    onClick = {
                        if (busy) return@TqPrimaryButton
                        busy = true
                        actionError = null
                        scope.launch {
                            try {
                                val discarded = withContext(dispatchers.io + NonCancellable) {
                                    draftRepo.discard(car, expected = draft)
                                }
                                if (discarded == null) actionError = "The draft changed while the question was open."
                            } catch (e: Exception) {
                                actionError = e.message ?: "Could not discard $revision"
                            } finally {
                                busy = false
                                showDiscard = false
                            }
                        }
                    },
                )
            },
            dismissButton = {
                TqOutlineButton(
                    text = "Cancel",
                    enabled = !busy,
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("draft-discard-cancel"),
                    onClick = { showDiscard = false },
                )
            },
        )
    }
    if (showFinish) {
        FinishDraftDialog(
            car = car,
            onFinished = { showFinish = false },
            onDismiss = { showFinish = false },
            onChecksumFixed = { checksumTick++ },
        )
    }
}

@Composable
private fun NoDraftBar(
    car: DraftCar,
    projectCar: Car?,
    draftRepo: DraftRepository,
    projectRepo: AppProjectRepository,
    dispatchers: DispatcherProvider,
    state: DraftState,
    reason: String?,
    viewedRevision: Revision?,
    openBin: File,
    definitionLabel: String?,
    besideDefinition: (@Composable () -> Unit)?,
    modifier: Modifier,
    version: Long,
) {
    val tq = TqTheme.colors
    val scope = rememberCoroutineScope()
    var failure by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showDiscardUnreadable by remember { mutableStateOf(false) }
    val base = remember(car, version) { draftRepo.baseRevision(car) }
    val markable = remember(car, version) { draftRepo.markableRevision(car) }

    val stateLabel = when {
        viewedRevision != null && viewedRevision.onTheCar -> "ON THE CAR"
        viewedRevision != null -> "FINISHED"
        else -> "READ ONLY"
    }
    val stateColor = when {
        viewedRevision != null && viewedRevision.onTheCar -> tq.lime
        else -> tq.text3
    }
    val binaryLabel = remember(viewedRevision, openBin) {
        when {
            viewedRevision != null ->
                "${revLabel(viewedRevision.number)} · ${viewedRevision.name} · ${viewedRevision.binFileName}"
            openBin.path.isNotEmpty() -> openBin.name
            else -> null
        }
    }
    val markTarget = when {
        viewedRevision != null && !viewedRevision.onTheCar -> viewedRevision.number
        viewedRevision == null -> markable?.number
        else -> null
    }
    // With no draft yet the reason only repeats the button beside it: "Create draft from Rev. <n>".
    // A car with no BIN has no revision to draft from, and its pages already say to import one.
    val noBin = projectCar?.revisions?.isEmpty() == true
    val hint = failure ?: reason?.takeUnless { state == DraftState.None && (base != null || noBin) }
    // A draft that cannot be read is the bar's news: no definition to pick beside it.
    val unreadable = state is DraftState.Unreadable

    DraftTopBarSurface(modifier = modifier.testTag("draft-bar")) {
        Column(Modifier.fillMaxWidth()) {
            val placement = remember(besideDefinition != null) { DraftDefinitionPlacement(besideDefinition != null) }
            val visibleDefinition = definitionLabel.takeUnless { unreadable }
            val definition: @Composable () -> Unit = {
                DraftDefinitionPicker(
                    projectCar = projectCar,
                    definitionLabel = visibleDefinition,
                    projectRepo = projectRepo,
                    enabled = !busy,
                    onError = { failure = it },
                    besidePicker = besideDefinition,
                    onBesideWidth = { placement.besideWidthPx = it },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stateLabel,
                    style = TqTheme.typography.labelLarge.copy(fontSize = 11.sp),
                    color = stateColor,
                    maxLines = 1,
                    modifier = Modifier.testTag("draft-bar-state"),
                )

                if (binaryLabel != null) {
                    Text(
                        text = binaryLabel,
                        style = TqTheme.typography.monoNumbers.copy(fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
                        color = tq.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 280.dp).testTag("draft-context-bin"),
                    )
                }

                if (definitionLabel != null && !unreadable) {
                    DraftHairlineDivider()
                }

                DraftDefinitionSlot(
                    modifier = Modifier.weight(1f),
                    placement = placement,
                    content = definition,
                )

                if (markTarget != null) {
                    DraftSecondaryAction(
                        text = "Mark ${revLabel(markTarget)} flashed",
                        tag = "draft-mark-flashed",
                        enabled = !busy,
                    ) {
                        if (busy) return@DraftSecondaryAction
                        busy = true
                        scope.launch {
                            try {
                                withContext(dispatchers.io + NonCancellable) {
                                    draftRepo.markFlashed(car, markTarget)
                                }
                                failure = null
                            } catch (e: DraftRefused) {
                                failure = e.reason
                            } catch (e: Exception) {
                                failure = e.message ?: "Could not mark ${revLabel(markTarget)} flashed"
                            } finally {
                                busy = false
                            }
                        }
                    }
                }

                when (state) {
                    is DraftState.Open -> {
                        DraftPrimaryAction(
                            text = "Continue ${revLabel(state.draft.number)}",
                            tag = "draft-continue",
                            enabled = !busy,
                        ) {
                            if (busy) return@DraftPrimaryAction
                            busy = true
                            failure = null
                            scope.launch {
                                try {
                                    withContext(dispatchers.io + NonCancellable) {
                                        draftRepo.open(car)
                                    }
                                } catch (e: DraftRefused) {
                                    failure = e.reason
                                } catch (e: Exception) {
                                    failure = e.message ?: "Could not open draft"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    }
                    DraftState.None, is DraftState.Lost -> if (base != null) {
                        DraftPrimaryAction(
                            text = "Create draft from ${revLabel(base.number)}",
                            tag = "draft-create",
                            enabled = !busy,
                        ) {
                            if (busy) return@DraftPrimaryAction
                            busy = true
                            failure = null
                            scope.launch {
                                try {
                                    withContext(dispatchers.io + NonCancellable) {
                                        draftRepo.create(car, base.number)
                                    }
                                } catch (e: DraftRefused) {
                                    failure = e.reason
                                } catch (e: Exception) {
                                    failure = e.message ?: "Could not create draft"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    }
                    is DraftState.Unreadable -> {
                        DraftSecondaryAction(
                            text = "Discard draft…",
                            tag = "draft-discard-lost",
                            enabled = !busy,
                        ) {
                            showDiscardUnreadable = true
                        }
                    }
                }
            }
            if (placement.separateLine && visibleDefinition != null) DraftDefinitionLine(definition)
            if (hint != null) {
                val loud = failure != null || state is DraftState.Unreadable || state is DraftState.Lost
                DraftMessage(hint, "draft-bar-reason", if (loud) tq.bad else tq.text2, failed = true)
            }
        }
    }

    if (showDiscardUnreadable && state is DraftState.Unreadable) {
        AlertDialog(
            onDismissRequest = { if (!busy) showDiscardUnreadable = false },
            title = { Text("Discard unreadable draft?") },
            text = {
                Text(
                    "${state.reason}. Discarding removes the broken draft folder and returns to the active revision. Finished revisions are untouched.",
                )
            },
            confirmButton = {
                TqPrimaryButton(
                    text = "Discard draft",
                    enabled = !busy,
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("draft-discard-lost-confirm"),
                    onClick = {
                        if (busy) return@TqPrimaryButton
                        busy = true
                        scope.launch {
                            try {
                                val discarded = withContext(dispatchers.io + NonCancellable) {
                                    draftRepo.discardUnreadable(car.id)
                                }
                                if (discarded) {
                                    failure = null
                                    showDiscardUnreadable = false
                                } else {
                                    failure = "Could not discard the unreadable draft folder."
                                    showDiscardUnreadable = false
                                }
                            } catch (e: Exception) {
                                failure = e.message ?: "Could not discard the unreadable draft folder."
                                showDiscardUnreadable = false
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            },
            dismissButton = {
                TqOutlineButton(
                    text = "Cancel",
                    enabled = !busy,
                    size = TqButtonSize.MEDIUM,
                    modifier = Modifier.testTag("draft-discard-lost-cancel"),
                    onClick = { showDiscardUnreadable = false },
                )
            },
            modifier = Modifier.testTag("draft-discard-lost-dialog"),
        )
    }
}
