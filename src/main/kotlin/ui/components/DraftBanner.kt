package ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ecu.registry.EcuModules
import data.project.Car
import data.project.DefinitionEntry
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftState
import data.project.revLabel
import di.rememberAppProjectRepository
import di.rememberBinWriteGateway
import di.rememberDraftRepository
import di.rememberProjectWorkspace
import domain.port.BinWriteGateway
import domain.port.DraftRepository
import ui.screens.draft.FinishDraftDialog
import ui.screens.projects.PickDefinitionDialog
import ui.screens.projects.definitionsFromFile
import ui.screens.projects.rememberRevisionExport
import ui.theme.TqTheme
import java.io.File

/**
 * The compact single-row bar at the top of Calibration, Optimizer and Revisions.
 *
 * Always shows which binary/revision and definition file are active, so the tuner never has to guess
 * what they are viewing or editing.
 *
 * - draft open: `Rev. <n> DRAFT · From Rev. <p>` (+ parent log count when available), the active definition
 *   (clickable to switch from the car's definition library), `View Rev. <p>`, and `Finish Rev. <n>`;
 * - otherwise a slim bar showing the active binary + definition, `Continue Rev. <n>` or `Create draft from
 *   Rev. <active>`, plus `Mark Rev. <latest> flashed`, and why nothing can be written unless the create button says it.
 *
 * Nothing shows while no car is open.
 */
@Composable
fun DraftBanner(onViewRevision: ((Int) -> Unit)? = null, modifier: Modifier = Modifier) {
    val draftRepo = rememberDraftRepository()
    val projectRepo = rememberAppProjectRepository()
    val workspaceRepo = rememberProjectWorkspace()
    val binWriter = rememberBinWriteGateway()

    val car by draftRepo.car.collectAsState()
    val version by draftRepo.version.collectAsState()
    val wsState by workspaceRepo.state.collectAsState()
    val bin = wsState.binFile
    val xdf = wsState.xdfFile
    val kp = wsState.kpFile
    val a2l = wsState.a2lFile
    val openCar by projectRepo.openCar.collectAsState()
    val chooser = LocalFileChooser.current
    val currentCar = car ?: return
    val projectCar = openCar?.takeIf { it.id == currentCar.id }

    var showDefPicker by remember { mutableStateOf(false) }

    // Recomputed when the folder, the car's revisions or the open BIN change.
    val state = remember(currentCar, version, bin) { draftRepo.stateOf(currentCar) }
    val open = (state as? DraftState.Open)?.draft
    val isOpenFile = open != null && sameBin(bin, open)

    val activeDefName = remember(projectCar, xdf, kp, a2l) {
        activeDefinitionLabel(projectCar, xdf, kp, a2l)
    }
    val viewedRevNumber = remember(projectCar, bin, version) {
        if (projectCar == null) null
        else projectCar.revisions.firstOrNull { r ->
            bin.path.isNotEmpty() && runCatching {
                bin.canonicalFile == projectRepo.revisionBin(projectCar.id, r.number).canonicalFile
            }.getOrDefault(false)
        }?.number
    }
    val activeBinLabel = remember(projectCar, viewedRevNumber, bin) {
        val rev = viewedRevNumber?.let { n -> projectCar?.revisions?.firstOrNull { it.number == n } }
        when {
            rev != null -> "${revLabel(rev.number)} · ${rev.name}"
            bin.path.isNotEmpty() -> bin.name
            else -> null
        }
    }

    val onPickDef: (() -> Unit)? = if (projectCar != null) ({ showDefPicker = true }) else null

    if (open != null && isOpenFile) {
        val isMe7 = projectCar?.family?.let { EcuModules.forPlatform(it).physics.supportsNativeChecksums }
            ?: (open.binFile.isFile && open.binFile.length().let { it == 524_288L || it == 1_048_576L })
        OpenDraftBar(
            car = currentCar,
            draft = open,
            draftRepo = draftRepo,
            binWriter = binWriter,
            isMe7 = isMe7,
            definitionLabel = activeDefName,
            onPickDefinition = onPickDef,
            onViewRevision = onViewRevision,
            modifier = modifier,
        )
    } else {
        val target = draftRepo.resolveWriteTarget()
        NoDraftBar(
            car = currentCar,
            draftRepo = draftRepo,
            state = state,
            reason = (target as? data.project.draft.WriteTarget.Refused)?.reason,
            binaryLabel = activeBinLabel,
            definitionLabel = activeDefName,
            onPickDefinition = onPickDef,
            modifier = modifier,
            version = version,
        )
    }

    if (showDefPicker && projectCar != null) {
        val library = projectCar.effectiveLibrary()
        val activeNorm = projectCar.definitions.normalized()
        val selectedId = library.firstOrNull { it.definitions.normalized() == activeNorm }?.id
        PickDefinitionDialog(
            title = if (open != null && isOpenFile) "Definition for draft ${revLabel(open.number)}"
                else viewedRevNumber?.let { "Definition for ${revLabel(it)}" } ?: "Active definition",
            library = library,
            selectedId = selectedId,
            onAddDefinition = {
                val picked = chooser.open(
                    "Add definition file",
                    { n -> n.endsWith(".xdf", true) || n.endsWith(".kp", true) || n.endsWith(".a2l", true) }
                ) ?: return@PickDefinitionDialog null
                runCatching { projectRepo.addDefinition(projectCar.id, definitionsFromFile(picked)) }.getOrNull()
            },
            onSelect = { entry: DefinitionEntry ->
                if (open != null && isOpenFile) {
                    projectRepo.selectActiveDefinition(entry.id)
                } else if (viewedRevNumber != null) {
                    projectRepo.selectRevisionDefinition(viewedRevNumber, entry.id)
                } else {
                    projectRepo.selectActiveDefinition(entry.id)
                }
                showDefPicker = false
            },
            onDismiss = { showDefPicker = false },
        )
    }
}

private fun activeDefinitionLabel(car: Car?, xdf: File, kp: File, a2l: File): String? {
    val live = listOf(xdf, kp, a2l).firstOrNull { it.path.isNotEmpty() }?.name
    if (live != null) return live
    return car?.definitions?.primaryFileName
}

private fun sameBin(a: File, draft: Draft): Boolean =
    runCatching { a.canonicalFile == draft.binFile.canonicalFile }.getOrDefault(false)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OpenDraftBar(
    car: DraftCar,
    draft: Draft,
    draftRepo: DraftRepository,
    binWriter: BinWriteGateway,
    isMe7: Boolean,
    definitionLabel: String?,
    onPickDefinition: (() -> Unit)?,
    onViewRevision: ((Int) -> Unit)?,
    modifier: Modifier,
) {
    var showFinish by remember { mutableStateOf(false) }
    var checksumTick by remember { mutableIntStateOf(0) }
    val export = rememberRevisionExport()
    val projectRepo = rememberAppProjectRepository()
    val commitCount by binWriter.commitCount.collectAsState()
    val checksumReport = remember(draft.binFile, isMe7, commitCount, checksumTick) {
        if (!isMe7 || !draft.binFile.isFile) null
        else draftRepo.verifyMe7Checksum(draft.binFile)
    }
    val untouched = remember(draft.binFile, draft.parent, commitCount, checksumTick) {
        runCatching {
            java.nio.file.Files.mismatch(draft.binFile.toPath(), projectRepo.revisionBin(car.id, draft.parent).toPath()) == -1L
        }.getOrDefault(false)
    }
    val parentLogs = remember(car, draft.parent) { draftRepo.parentLogsOf(car, draft.parent) }
    val summary = buildString {
        append("${revLabel(draft.number)} DRAFT · From ${revLabel(draft.parent)}")
        if (parentLogs != null) {
            append(" · ${revLabel(draft.parent)}'s ${parentLogs.size} ${if (parentLogs.size == 1) "log" else "logs"} loaded")
        }
    }
    DraftBannerPlate(modifier = modifier.testTag("draft-banner")) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    summary,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("draft-banner-summary")
                )
                if (definitionLabel != null) {
                    Text("·", style = MaterialTheme.typography.labelSmall, color = TqTheme.colors.text3)
                    Text(
                        text = definitionLabel,
                        style = TqTheme.typography.monoNumbers,
                        color = when {
                            onPickDefinition == null -> TqTheme.colors.text2
                            TqTheme.colors.isDark -> TqTheme.colors.amber
                            else -> MaterialTheme.colorScheme.onTertiaryContainer
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .then(if (onPickDefinition != null) Modifier.clickable(onClick = onPickDefinition) else Modifier)
                            .testTag("draft-context-def"),
                    )
                }
            }
            if (checksumReport != null) {
                val csLabel = when {
                    checksumReport.allValid -> "CS ${checksumReport.totalBlocks}/${checksumReport.totalBlocks} OK"
                    checksumReport.supported -> "CS ${checksumReport.invalidBlocks} bad"
                    else -> "CS manual"
                }
                val csColor = when {
                    checksumReport.allValid -> TqTheme.colors.ok
                    checksumReport.supported -> TqTheme.colors.amber
                    else -> TqTheme.colors.bad
                }
                val csTooltip = when {
                    checksumReport.allValid ->
                        "ME7 checksums valid (${checksumReport.crcBlocks.size} CRC32, Main ROM, ${checksumReport.multipointBlocks.size} Multipoint)."
                    checksumReport.supported ->
                        "ME7 checksums need update (${checksumReport.invalidBlocks}/${checksumReport.totalBlocks} blocks invalid). Click Fix CS or write a map to recalculate."
                    else ->
                        "ME7 checksums NOT auto-updated: ${checksumReport.unsupportedReason ?: "unsupported ROM layout"}. Run ME7Sum before flashing."
                }
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
                    tooltip = { PlainTooltip { Text(csTooltip) } },
                    state = rememberTooltipState(),
                    modifier = Modifier.testTag("draft-checksum-status"),
                ) {
                    Text(
                        text = csLabel,
                        style = TqTheme.typography.monoNumbers,
                        color = csColor,
                        maxLines = 1,
                    )
                }
                if (checksumReport.supported && !checksumReport.allValid) {
                    TextButton(
                        onClick = {
                            runCatching { draftRepo.fixMe7Checksum(draft.binFile) }
                            checksumTick++
                        },
                        modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag("draft-checksum-fix"),
                        contentPadding = BAR_ACTION_PADDING
                    ) {
                        Text("Fix CS")
                    }
                }
            }
            if (onViewRevision != null) {
                TextButton(
                    onClick = { onViewRevision(draft.parent) },
                    modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag("draft-view-parent"),
                    contentPadding = BAR_ACTION_PADDING
                ) {
                    Text("View ${revLabel(draft.parent)}")
                }
            }
            export.message?.let {
                Text(
                    it, style = MaterialTheme.typography.labelSmall,
                    color = if (export.failed) TqTheme.colors.bad else TqTheme.colors.text2,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 260.dp).testTag("export-status"),
                )
            }
            TextButton(
                onClick = { export.export(car.id, projectRepo.cars.value.firstOrNull { it.id == car.id }?.name ?: "car", draft.number) },
                modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag("draft-export"),
                contentPadding = BAR_ACTION_PADDING
            ) {
                Text("Export ${revLabel(draft.number)}…")
            }
            // Nothing written yet: there is nothing to finish, so the bar does not ask for it first.
            if (untouched) DraftSecondaryAction("Finish ${revLabel(draft.number)}", "draft-finish") { showFinish = true }
            else DraftPrimaryAction("Finish ${revLabel(draft.number)}", "draft-finish") { showFinish = true }
        }
    }
    if (showFinish) FinishDraftDialog(
        car = car,
        onFinished = { showFinish = false },
        onDismiss = { showFinish = false },
        onChecksumFixed = { checksumTick++ },
    )
}

@Composable
private fun NoDraftBar(
    car: DraftCar,
    draftRepo: DraftRepository,
    state: DraftState,
    reason: String?,
    binaryLabel: String?,
    definitionLabel: String?,
    onPickDefinition: (() -> Unit)?,
    modifier: Modifier,
    version: Long,
) {
    var failure by remember { mutableStateOf<String?>(null) }
    val base = remember(car, version) { draftRepo.baseRevision(car) }
    val markable = remember(car, version) { draftRepo.markableRevision(car) }
    DraftBarPlate(modifier = modifier.testTag("draft-bar")) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (binaryLabel != null) {
                    Text(
                        text = binaryLabel,
                        style = TqTheme.typography.monoNumbers.copy(fontWeight = FontWeight.SemiBold),
                        color = TqTheme.colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 240.dp).testTag("draft-context-bin"),
                    )
                }
                if (definitionLabel != null) {
                    if (binaryLabel != null) {
                        Text("·", style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.text3)
                    }
                    Text(
                        text = definitionLabel,
                        style = TqTheme.typography.monoNumbers,
                        color = when {
                            onPickDefinition == null -> TqTheme.colors.text2
                            TqTheme.colors.isDark -> TqTheme.colors.amber
                            else -> MaterialTheme.colorScheme.primary
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 220.dp)
                            .then(if (onPickDefinition != null) Modifier.clickable(onClick = onPickDefinition) else Modifier)
                            .testTag("draft-context-def"),
                    )
                }
                // With no draft yet the reason only repeats the button beside it: "Create draft from Rev. 1".
                val hint = failure ?: reason?.takeUnless { state == DraftState.None && base != null }
                if (hint != null) {
                    if (binaryLabel != null || definitionLabel != null) {
                        Text("·", style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.text3)
                    }
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).testTag("draft-bar-reason")
                    )
                }
            }
            if (markable != null) {
                DraftSecondaryAction("Mark ${revLabel(markable.number)} flashed", "draft-mark-flashed") {
                    failure = try { draftRepo.markFlashed(car, markable.number); null } catch (e: DraftRefused) { e.reason }
                }
            }
            when (state) {
                is DraftState.Open ->
                    DraftPrimaryAction("Continue ${revLabel(state.draft.number)}", "draft-continue") { failure = null; draftRepo.open(car) }
                DraftState.None, is DraftState.Lost -> if (base != null) {
                    DraftPrimaryAction("Create draft from ${revLabel(base.number)}", "draft-create") {
                        failure = try { draftRepo.create(car, base.number); null } catch (e: DraftRefused) { e.reason }
                    }
                }
                is DraftState.Unreadable -> Unit
            }
        }
    }
}
