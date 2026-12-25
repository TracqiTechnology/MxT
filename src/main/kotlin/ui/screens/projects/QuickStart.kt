package ui.screens.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.project.Car
import data.project.CarSetup
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberRecordingCoordinator
import domain.port.AppProjectRepository
import domain.port.CalibrationRepository
import domain.port.QuickStartRefused
import domain.port.RecordingCoordinator
import ecu.api.CalibrationStrategy
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.CalibrationStrategyPicker
import ui.components.FileChooser
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.navigation.NavigationState
import ui.theme.TqTheme
import java.awt.datatransfer.DataFlavor
import java.io.File

/** What the quick start asks, or tells, the user in a dialog. */
sealed interface QuickDialog {
    /** "Which ECU is this?": [families] are all the app's families for a BIN, only the plausible ones for a log. */
    data class Family(val fileName: String, val families: List<EcuPlatform>) : QuickDialog

    /** The calibration strategy of [family], asked only when the definitions recommend none. */
    data class Strategy(val fileName: String, val family: EcuPlatform) : QuickDialog

    /** A file that cannot start a car, with the reason as the screen shows it. */
    data class Failure(val fileName: String, val reason: String) : QuickDialog
}

/**
 * Starts a car without a customer, from a BIN or from a log. One flow serves the picker's rows, the File menu
 * path and a file dropped on the window.
 *
 * Nothing is written before the last question is answered: a cancel at the family dialog leaves no car and no
 * Unfiled record. Only one start runs at a time; a second open or drop while one is reading a file or waiting
 * for an answer is ignored. The car itself is made by [AppProjectRepository] (whole or not at all).
 */
class QuickStart(
    private val projectRepo: AppProjectRepository,
    private val recordingCoordinator: RecordingCoordinator,
    private val navState: NavigationState,
    private val calibration: CalibrationRepository,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val cpu: CoroutineDispatcher = Dispatchers.Default,
) {
    /** The question or refusal showing, if any. */
    var dialog by mutableStateOf<QuickDialog?>(null)
        private set

    /** The name of the file being read or turned into a car, while that runs. */
    var busyWith by mutableStateOf<String?>(null)
        private set

    /** True while a file is dragged over the window. */
    var dragging by mutableStateOf(false)

    private var onFamilyChosen: ((EcuPlatform) -> Unit)? = null
    private var onStrategyChosen: ((CalibrationStrategy) -> Unit)? = null

    private val idle: Boolean get() = busyWith == null && dialog == null

    /** "Open a BIN": asks for the file, then starts the car. */
    fun pickBin(chooser: FileChooser) {
        if (!idle) return
        chooser.open("Open a BIN", { it.endsWith(".bin", ignoreCase = true) })?.let { openFile(it) }
    }

    /** "Open a log": asks for the file, then starts the car. */
    fun pickLog(chooser: FileChooser) {
        if (!idle) return
        chooser.open("Open a log", null)?.let { openFile(it) }
    }

    /** Files dropped on the window: exactly one is a start; anything else is refused with the reason. */
    fun onFilesDropped(files: List<File>) {
        dragging = false
        if (!idle || files.isEmpty()) return
        if (files.size > 1) {
            dialog = QuickDialog.Failure("${files.size} files", "Drop one BIN or one log at a time.")
            return
        }
        openFile(files.single())
    }

    /** A `.bin` starts a car from a BIN; anything else is read as a log. */
    fun openFile(file: File) {
        if (!idle) return
        busyWith = file.name
        scope.launch {
            try {
                refusalFor(file)?.let { fail(file, it); return@launch }
                if (file.name.endsWith(".bin", ignoreCase = true)) startFromBin(file) else startFromLog(file)
            } catch (e: QuickStartRefused) {
                fail(file, e.reason)
            } catch (e: Exception) {
                fail(file, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun chooseFamily(family: EcuPlatform) {
        val next = onFamilyChosen ?: return
        onFamilyChosen = null
        dialog = null
        next(family)
    }

    /** Create at the strategy dialog, with the strategy the user chose. */
    fun chooseStrategy(strategy: CalibrationStrategy) {
        val next = onStrategyChosen ?: return
        onStrategyChosen = null
        dialog = null
        next(strategy)
    }

    /** Cancel or OK at a dialog: nothing was written, so there is nothing to undo. */
    fun dismiss() {
        onFamilyChosen = null
        onStrategyChosen = null
        dialog = null
        busyWith = null
    }

    private fun fail(file: File, reason: String) {
        busyWith = null
        dialog = QuickDialog.Failure(file.name, reason)
    }

    private fun refusalFor(file: File): String? = when {
        !file.exists() -> "${file.name} doesn't exist."
        file.isDirectory -> "${file.name} is a folder. Open a BIN or a log file."
        !file.canRead() -> "${file.name} can't be read."
        file.length() == 0L -> "${file.name} is empty."
        else -> null
    }

    private suspend fun startFromBin(file: File) {
        val detection = withContext(cpu) { projectRepo.detectEcuForBin(file) }
        val detected = detection.family
        if (detected != null) {
            makeBinCar(file, detection, detected)
        } else {
            askFamily(file, EcuModules.all.map { it.platform }) { family -> scope.launch { makeBinCar(file, detection, family) } }
        }
    }

    private suspend fun makeBinCar(file: File, detection: data.project.Detection, family: EcuPlatform) {
        busyWith = file.name
        try {
            val definitions = detection.definitions.picked
            if (!calibration.supportsCalibrationStrategies(family)) {
                buildBinCar(file, detection, family, null)
                return
            }
            // The question belongs here, before anything is written. The definitions' recommendation is taken as
            // the New car screen takes it on Create; only when there is none is the user asked.
            val recommended = withContext(cpu) { calibration.recommendStrategy(family, definitions) }
            if (recommended != null) {
                buildBinCar(file, detection, family, recommended)
            } else {
                busyWith = null
                onStrategyChosen = { strategy -> scope.launch { buildBinCar(file, detection, family, strategy) } }
                dialog = QuickDialog.Strategy(file.name, family)
            }
        } catch (e: QuickStartRefused) {
            fail(file, e.reason)
        } catch (e: Exception) {
            fail(file, e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun buildBinCar(
        file: File, detection: data.project.Detection, family: EcuPlatform, strategy: CalibrationStrategy?,
    ) {
        busyWith = file.name
        try {
            // OEM Bosch uses manual map assignments, so no DS1 profile is attached (as on the New car screen).
            val detected = detection.preselectedProfile
                ?.takeIf { strategy != CalibrationStrategy.OEM && it.ecuPlatform == family.name }
            val profile = if (strategy == CalibrationStrategy.OEM) Car.NO_PROFILE else detected?.name
            val profileSource = detected?.let { Car.sourceOf(it, projectRepo.defaultProfiles.value) }
            landing(file, { car: Car -> calibrationLanding(family, car) }) {
                projectRepo.startCarFromBin(
                    bin = file, name = carName(file), family = family,
                    definitions = detection.definitions.picked, profileName = profile,
                    partNumber = detection.matchedPartNumber?.takeIf { family in detection.families },
                    setup = CarSetup(calibrationStrategy = strategy), profileSource = profileSource,
                )
            }
        } catch (e: QuickStartRefused) {
            fail(file, e.reason)
        } catch (e: Exception) {
            fail(file, e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun startFromLog(file: File) {
        val guess = withContext(io) { projectRepo.inspectLog(file) }
        data.logs.LogPolicy.unusableText(file.name, guess.facts)?.let {
            fail(file, it)
            return
        }
        when (guess.candidates.size) {
            0 -> fail(file, "${file.name} is a ${guess.facts.kind.label} log, but no ECU family MxT supports reads it.")
            1 -> makeLogCar(file, guess.candidates.single())
            else -> askFamily(file, guess.candidates) { family -> scope.launch { makeLogCar(file, family) } }
        }
    }

    private fun makeLogCar(file: File, family: EcuPlatform) {
        landing(file, { made -> navState.navigateToPlotter(made.logId) }, carOf = { it.car }) {
            projectRepo.startCarFromLog(file, carName(file), family)
        }
    }

    private fun askFamily(file: File, families: List<EcuPlatform>, then: (EcuPlatform) -> Unit) {
        busyWith = null
        onFamilyChosen = then
        dialog = QuickDialog.Family(file.name, families)
    }

    /**
     * Makes the car with [create], opens it and shows [destination], once the switch is accepted: when a
     * recording runs, nothing is made until the user stops and saves it, and "Keep recording" (or closing
     * the dialog) leaves nothing behind. While the guard asks, the start is not in progress, so another file
     * can be picked; its request replaces the one waiting.
     */
    private fun <T> landing(file: File, destination: (T) -> Unit, carOf: (T) -> Car = { it as Car }, create: () -> T) {
        busyWith = null
        recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH) {
            if (!idle) return@request   // another start took over while the guard was open
            busyWith = file.name
            scope.launch {
                try {
                    val made = withContext(io) { create() }
                    val car = carOf(made)
                    projectRepo.openCar(car.id)
                    // The car's family is followed here, not on the next composition: that would reset the
                    // landing tab when the family differs from the car left.
                    navState.syncEcuFamily(car.family)
                    navState.syncCar(car.id)
                    destination(made)
                    busyWith = null
                } catch (e: QuickStartRefused) {
                    fail(file, e.reason)
                } catch (e: Exception) {
                    fail(file, e.message ?: e.javaClass.simpleName)
                }
            }
        }
    }

    private fun calibrationLanding(family: EcuPlatform, @Suppress("UNUSED_PARAMETER") car: Car) {
        // Closed Loop is where the log bar and the first correction live; a family without it opens on its first step.
        if (!navState.openStep(CalibrationStepId.CLOSED_LOOP)) {
            val first = EcuModules.forPlatform(family).workflow.calibrationGroups
                .firstOrNull()?.steps?.firstOrNull()
            if (first != null) navState.openStep(first)
        }
    }

    companion object {
        /** The car's name: the file's name without its extension; the whole name when nothing is left. */
        fun carName(file: File): String = file.nameWithoutExtension.trim().ifBlank { file.name }
    }
}

@Composable
fun rememberQuickStart(navState: NavigationState): QuickStart {
    val projectRepo = rememberAppProjectRepository()
    val recordingCoordinator = rememberRecordingCoordinator()
    val calibration = rememberCalibrationRepository()
    val scope = rememberCoroutineScope()
    return remember(projectRepo, recordingCoordinator, calibration, navState) {
        QuickStart(projectRepo, recordingCoordinator, navState, calibration, scope)
    }
}

/** The quick start of the window the screens are in (null where no app shell provides one). */
val LocalQuickStart = androidx.compose.runtime.staticCompositionLocalOf<QuickStart?> { null }

/** Makes the window a drop target for one BIN or log. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun Modifier.quickStartDropTarget(quickStart: QuickStart): Modifier {
    val target = remember(quickStart) {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { quickStart.dragging = true }
            override fun onExited(event: DragAndDropEvent) { quickStart.dragging = false }
            override fun onEnded(event: DragAndDropEvent) { quickStart.dragging = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val files = droppedFiles(event)
                quickStart.onFilesDropped(files)
                return files.isNotEmpty()
            }
        }
    }
    return dragAndDropTarget(
        shouldStartDragAndDrop = { event -> event.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) },
        target = target,
    )
}

@OptIn(ExperimentalComposeUiApi::class)
private fun droppedFiles(event: DragAndDropEvent): List<File> = runCatching {
    @Suppress("UNCHECKED_CAST")
    (event.awtTransferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>)
}.getOrDefault(emptyList())

/** The dialogs, the "reading" line and the drag overlay of [quickStart]; one per window. */
@Composable
fun QuickStartHost(quickStart: QuickStart) {
    val c = projectColors()
    quickStart.busyWith?.let { name ->
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.BottomCenter) {
            Text("Starting a car from $name…", style = ProjectType.small(), color = c.text2, modifier = Modifier.testTag("quick-busy"))
        }
    }
    when (val d = quickStart.dialog) {
        is QuickDialog.Family -> FamilyDialog(d, onChoose = quickStart::chooseFamily, onCancel = quickStart::dismiss)
        is QuickDialog.Failure -> AlertDialog(
            onDismissRequest = quickStart::dismiss,
            title = { Text("Can't start a car from ${d.fileName}", modifier = Modifier.testTag("quick-error-title")) },
            text = { Text(d.reason, modifier = Modifier.testTag("quick-error-reason")) },
            confirmButton = { TqPrimaryButton("OK", onClick = quickStart::dismiss, modifier = Modifier.testTag("quick-error-ok")) },
            modifier = Modifier.testTag("quick-error-dialog"),
        )
        is QuickDialog.Strategy -> StrategyDialog(d, onCreate = quickStart::chooseStrategy, onCancel = quickStart::dismiss)
        null -> Unit
    }
    if (quickStart.dragging) {
        Box(
            Modifier.fillMaxSize().background(TqTheme.colors.bg.copy(alpha = 0.88f)).testTag("quick-drop-overlay"),
            contentAlignment = Alignment.Center,
        ) {
            Text("Drop a BIN or a log to start a car", style = ProjectType.h1(), color = c.text, modifier = Modifier.testTag("quick-drop-text"))
        }
    }
}

@Composable
private fun FamilyDialog(d: QuickDialog.Family, onChoose: (EcuPlatform) -> Unit, onCancel: () -> Unit) {
    var selected by remember(d) { mutableStateOf<EcuPlatform?>(null) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Which ECU is this?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "MxT can't tell from ${d.fileName}. Pick the family; a car is made once you do.",
                    style = ProjectType.small(), color = projectColors().text2,
                )
                d.families.forEach { family ->
                    ChoiceRow(selected == family, family.displayName, { selected = family }, Modifier.testTag("quick-family-${family.name}"))
                }
            }
        },
        confirmButton = {
            TqPrimaryButton(
                "Create", onClick = { selected?.let(onChoose) }, enabled = selected != null,
                modifier = Modifier.testTag("quick-family-create"),
            )
        },
        dismissButton = { TqOutlineButton("Cancel", onClick = onCancel, modifier = Modifier.testTag("quick-family-cancel")) },
        modifier = Modifier.testTag("quick-family-dialog"),
    )
}

@Composable
private fun StrategyDialog(d: QuickDialog.Strategy, onCreate: (CalibrationStrategy) -> Unit, onCancel: () -> Unit) {
    var selection by remember(d) { mutableStateOf<CalibrationStrategy?>(null) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Calibration strategy for ${d.family.shortName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "The definitions next to ${d.fileName} don't say which one this car uses. A car is made once you choose.",
                    style = ProjectType.small(), color = projectColors().text2,
                )
                CalibrationStrategyPicker(selection = selection, recommendation = null, onSelect = { selection = it })
            }
        },
        confirmButton = {
            // As on the New car screen: with nothing recommended, Create waits for a concrete choice.
            TqPrimaryButton(
                "Create", onClick = { selection?.let(onCreate) }, enabled = selection != null,
                modifier = Modifier.testTag("quick-strategy-create"),
            )
        },
        dismissButton = { TqOutlineButton("Cancel", onClick = onCancel, modifier = Modifier.testTag("quick-strategy-cancel")) },
        modifier = Modifier.testTag("quick-strategy-dialog"),
    )
}
