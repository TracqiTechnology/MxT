package ui.screens.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.CarHardware
import data.project.CarSetup
import data.project.Detection
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberRecordingCoordinator
import domain.port.RecordingCoordinator
import ecu.api.CalibrationStrategy
import ecu.registry.EcuModules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ui.components.CalibrationStrategyPicker
import ui.components.LocalFileChooser
import ui.components.parseDecimalOrNull
import ui.components.tq.ChamferShape
import ui.components.tq.ChipKind
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.TqButtonSize
import ui.components.tq.TqChip
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.navigation.CarSection
import ui.navigation.NavigationState
import ui.navigation.familyOrder
import ui.screens.dualinjection.DualInjectionHelpers
import ui.theme.TqTheme
import java.awt.datatransfer.DataFlavor
import java.io.File

/** "1.0 MB" / "496 KB": the size shown under the chosen BIN. */
internal fun fileSizeText(bytes: Long): String =
    if (bytes >= 1_048_576L) "%.1f MB".format(java.util.Locale.ROOT, bytes / 1_048_576.0) else "${(bytes + 1023) / 1024} KB"

/**
 * New car (`NewProject`): start from the stock BIN (via chooser or drag-and-drop) or without a BIN.
 * MxT detects the family and profile and finds definitions next to the BIN; "Change" overrides any of it.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun NewCarScreen(navState: NavigationState) {
    val c = projectColors()
    val tq = TqTheme.colors
    val chooser = LocalFileChooser.current
    val projectRepo = rememberAppProjectRepository()
    val calibration = rememberCalibrationRepository()
    val recordingCoordinator = rememberRecordingCoordinator()
    val customer by projectRepo.openCustomer.collectAsState()
    val defaults by projectRepo.defaultProfiles.collectAsState()
    val users by projectRepo.userProfiles.collectAsState()

    var bin by remember { mutableStateOf<File?>(null) }
    var draggingOver by remember { mutableStateOf(false) }
    var detection by remember(bin) { mutableStateOf<Detection?>(null) }
    var initialStrategy by remember(bin) { mutableStateOf<CalibrationStrategy?>(null) }
    var family by remember { mutableStateOf<EcuPlatform?>(null) }
    var profile by remember { mutableStateOf<ConfigurationProfile?>(null) }   // chosen profile
    var noProfile by remember { mutableStateOf(false) }             // "No profile" chosen explicitly
    var xdf by remember { mutableStateOf<File?>(null) }
    var kp by remember { mutableStateOf<File?>(null) }
    var a2l by remember { mutableStateOf<File?>(null) }
    var changing by remember { mutableStateOf(false) }
    var carName by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    // Detection reads the BIN and the XDFs next to it: off the UI thread.
    LaunchedEffect(bin) {
        val picked = bin ?: return@LaunchedEffect
        detection = null
        val result = withContext(Dispatchers.Default) { projectRepo.detectEcuForBin(picked) }
        initialStrategy = result.family?.let { calibration.recommendStrategy(it, result.definitions.picked) }
        detection = result
        family = result.family
        profile = result.preselectedProfile
        noProfile = false
        xdf = result.definitions.pickedXdf
        kp = result.definitions.pickedKp
        a2l = result.definitions.pickedA2l
        changing = result.family == null
    }

    val det = detection
    val platform = family
    val hasStrategy = platform != null && calibration.supportsCalibrationStrategies(platform)
    val definitions = CarDefinitions(xdf = xdf?.absolutePath, kp = kp?.absolutePath, a2l = a2l?.absolutePath)
    val original = det != null && platform == det.family && definitions == det.definitions.picked
    var strategy by remember(bin, platform) { mutableStateOf<CalibrationStrategy?>(null) }
    var recommendation by remember(det, platform, definitions) {
        mutableStateOf(if (original) initialStrategy else null)
    }
    var reading by remember(det, platform, definitions) {
        mutableStateOf(hasStrategy && !original && definitions.hasDefinitionSource)
    }
    LaunchedEffect(det, platform, definitions) {
        if (reading && platform != null) {
            recommendation = calibration.recommendStrategy(platform, definitions)
            reading = false
        }
    }
    val confirmed = if (hasStrategy) strategy ?: recommendation else null
    val nativeOnly = confirmed == CalibrationStrategy.OEM
    val familyProfiles: List<ConfigurationProfile> = family?.let { f -> (defaults + users).filter { it.ecuPlatform == f.name } }.orEmpty()
    // The profiles offered: those that matched the BIN when the family is the detected one, else the family's.
    val profileOptions = if (det != null && family != null && family in det.families && det.profiles.isNotEmpty())
        det.profiles.filter { it.ecuPlatform == family!!.name } else familyProfiles
    val profileChosen = nativeOnly || profile != null || noProfile

    // The one part New car asks for: the injectors the car has, if the tuner knows them.
    val module = platform?.let(EcuModules::forPlatform)
    val dualInjection = module?.workflow?.capabilities?.hasDualInjection == true
    var portInjection by remember(bin, det, platform, definitions, confirmed) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(bin, det, platform, definitions, confirmed) {
        val picked = bin
        if (platform != null && module != null && dualInjection && picked != null && det != null && definitions.hasDefinitionSource) {
            portInjection = calibration.previewPortInjection(platform, definitions, picked, confirmed) { tables ->
                DualInjectionHelpers.hasPortInjection(tables, module.writeTargetPolicy)
            }
        }
    }
    val injectorLabel = when {
        platform == null -> null
        !dualInjection -> "Injectors"
        portInjection == true -> "Port injectors at 3 bar"
        else -> null
    }
    var injectorText by remember(bin, platform, injectorLabel) { mutableStateOf("") }
    val injectorSize = injectorText.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    val injectorValid = injectorText.isBlank() || injectorSize != null
    val hardware = when {
        injectorLabel == null -> CarHardware()
        dualInjection -> CarHardware(portCcMinAt3Bar = injectorSize)
        else -> CarHardware(injectorCcMin = injectorSize)
    }

    val canCreate = injectorValid && if (bin != null) {
        det != null && family != null && carName.isNotBlank() && profileChosen && customer != null &&
            (!hasStrategy || (!reading && confirmed != null))
    } else {
        family != null && carName.isNotBlank() && customer != null
    }

    fun pickBin() {
        chooser.open("Choose stock BIN", { it.endsWith(".bin", ignoreCase = true) })?.let {
            error = null
            bin = it
        }
    }

    val dropTarget = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { draggingOver = true }
            override fun onExited(event: DragAndDropEvent) { draggingOver = false }
            override fun onEnded(event: DragAndDropEvent) { draggingOver = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                draggingOver = false
                val files = runCatching {
                    @Suppress("UNCHECKED_CAST")
                    (event.awtTransferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File>)
                }.getOrDefault(emptyList())
                val picked = files.firstOrNull { it.isFile && it.name.endsWith(".bin", ignoreCase = true) }
                return if (picked != null) {
                    error = null
                    bin = picked
                    true
                } else {
                    if (files.isNotEmpty()) error = "Drop a .bin file."
                    false
                }
            }
        }
    }

    val dropZoneShape = remember { ChamferShape(12.dp) }
    val dropStrokeColor = if (draggingOver) tq.violet else tq.violet.copy(alpha = 0.45f)
    val dropFillColor = if (draggingOver) tq.violet.copy(alpha = 0.12f) else tq.violet.copy(alpha = 0.05f)

    Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(vertical = 48.dp, horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TqQuietLink(
                text = "← ${customer?.name.orEmpty()}",
                onClick = { navState.navigateToCustomerHome() },
                modifier = Modifier.testTag("new-car-back"),
            )
            Text("New car", style = ProjectType.h1(), color = c.text)

            // Dashed violet chamfered drop zone (`NewProject`)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(dropZoneShape)
                    .background(dropFillColor, dropZoneShape)
                    .drawBehind {
                        val strokeWidth = 1.5.dp.toPx()
                        val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()), 0f)
                        val outline = dropZoneShape.createOutline(size, layoutDirection, this)
                        val path = when (outline) {
                            is Outline.Generic -> outline.path
                            is Outline.Rectangle -> Path().apply { addRect(outline.rect) }
                            is Outline.Rounded -> Path().apply { addRoundRect(outline.roundRect) }
                        }
                        drawPath(path, color = dropStrokeColor, style = Stroke(width = strokeWidth, pathEffect = dash))
                    }
                    .dragAndDropTarget(
                        shouldStartDragAndDrop = { event ->
                            event.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                        },
                        target = dropTarget,
                    )
                    .testTag("new-car-dropzone"),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val picked = bin
                        if (picked == null) {
                            Text("Drop stock BIN here", style = ProjectType.body(), color = c.text)
                            Text(".bin file", style = ProjectType.small(), color = c.text3)
                        } else {
                            Text(
                                picked.name, style = ProjectType.mono(), color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("new-car-file-name"),
                            )
                            Text(
                                fileSizeText(picked.length()), style = ProjectType.small(), color = c.text2,
                                modifier = Modifier.testTag("new-car-file-size"),
                            )
                        }
                    }
                    if (bin == null) {
                        TqPrimaryButton(
                            "Choose BIN…",
                            onClick = ::pickBin,
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("new-car-choose-bin"),
                        )
                    } else {
                        TqOutlineButton(
                            "Replace",
                            onClick = ::pickBin,
                            size = TqButtonSize.MEDIUM,
                            modifier = Modifier.testTag("new-car-replace-bin"),
                        )
                    }
                }
            }

            if (bin == null) {
                Plate(Modifier.fillMaxWidth().testTag("new-car-without-bin"), contentPadding = PaddingValues(0.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Kicker("Or start without a BIN")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (f in familyOrder) {
                                ChoiceRow(
                                    selected = family == f, label = f.displayName,
                                    onClick = { family = f },
                                    modifier = Modifier.testTag("new-car-family-${f.name}"),
                                )
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("Car")
                    TqPillField(
                        value = carName, onValueChange = { carName = it }, placeholder = "e.g. 2016 Audi S6",
                        modifier = Modifier.fillMaxWidth().testTag("new-car-name"),
                    )
                }
                injectorLabel?.let { InjectorSizeField(it, injectorText, injectorValid) { text -> injectorText = text } }
            }

            if (bin != null && det == null) {
                Text("Detecting…", style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("new-car-detecting"))
            }

            if (det != null) {
                Plate(Modifier.fillMaxWidth().testTag("new-car-detection"), contentPadding = PaddingValues(0.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val f = family
                            if (f != null) {
                                Box(Modifier.testTag("new-car-family-chip")) { TqChip(f.shortName, ChipKind.Neutral) }
                                TierChip(f, Modifier.testTag("new-car-tier-chip"))
                            } else {
                                Text("ECU family not detected", style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("new-car-no-family"))
                            }
                            Box(Modifier.weight(1f))
                            TqLink(if (changing) "Done" else "Change", onClick = { changing = !changing }, modifier = Modifier.testTag("new-car-change"))
                        }

                        val selected = profile?.takeUnless { nativeOnly }?.takeIf { it.ecuPlatform == family?.name }
                        val xdfName = xdf?.name
                        val defsLine = when {
                            det.definitions.none -> "No definitions found next to the BIN"
                            xdfName != null -> "$xdfName found next to the BIN"
                            det.definitions.xdf.size > 1 -> "${det.definitions.xdf.size} XDFs next to the BIN: pick one under Change"
                            else -> "No XDF picked"
                        }
                        val profileLine = when {
                            nativeOnly -> "Manual map assignments"
                            selected != null && xdfName != null -> "${selected.name} profile, with $xdfName found next to the BIN"
                            selected != null -> "${selected.name} profile"
                            noProfile -> "No profile"
                            profileOptions.size > 1 -> "${profileOptions.size} profiles match — choose one"
                            family == null -> "Choose the family under Change"
                            else -> "No profile chosen"
                        }
                        Text(profileLine, style = ProjectType.body(), color = c.text, modifier = Modifier.testTag("new-car-profile-line"))
                        if (!(selected != null && xdfName != null)) {
                            Text(defsLine, style = ProjectType.body(), color = c.text2, modifier = Modifier.testTag("new-car-definitions-line"))
                        }
                        det.reasons.forEach { Text(it, style = ProjectType.small(), color = c.text3, modifier = Modifier.testTag("new-car-reason")) }

                        // The profiles to choose from: always when several match, else under Change.
                        if (!nativeOnly && family != null && (profileOptions.size > 1 || changing)) {
                            Kicker("Profile")
                            Column {
                                profileOptions.forEachIndexed { i, p ->
                                    ChoiceRow(
                                        selected = !noProfile && profile == p, label = p.name,
                                        onClick = { profile = p; noProfile = false },
                                        modifier = Modifier.testTag("new-car-profile-option-$i"),
                                    )
                                }
                                ChoiceRow(
                                    selected = noProfile, label = "No profile",
                                    onClick = { noProfile = true; profile = null },
                                    modifier = Modifier.testTag("new-car-profile-none"),
                                )
                            }
                        }

                        if (changing) {
                            Kicker("ECU family")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (f in familyOrder) {
                                    ChoiceRow(
                                        selected = family == f, label = f.displayName,
                                        onClick = {
                                            if (family != f) { family = f; profile = null; noProfile = false }
                                        },
                                        modifier = Modifier.testTag("new-car-family-${f.name}"),
                                    )
                                }
                            }
                            DefinitionPicker("XDF", "xdf", det.definitions.xdf, xdf, ".xdf", chooser) { xdf = it }
                            DefinitionPicker("KP", "kp", det.definitions.kp, kp, ".kp", chooser) { kp = it }
                            DefinitionPicker("A2L", "a2l", det.definitions.a2l, a2l, ".a2l", chooser) { a2l = it }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("Car")
                    TqPillField(
                        value = carName, onValueChange = { carName = it }, placeholder = "e.g. 2001 Audi S4",
                        modifier = Modifier.fillMaxWidth().testTag("new-car-name"),
                    )
                }
                injectorLabel?.let { InjectorSizeField(it, injectorText, injectorValid) { text -> injectorText = text } }
            }

            if (hasStrategy && (bin == null || det != null)) {
                CalibrationStrategyPicker(
                    selection = strategy, recommendation = recommendation, onSelect = { strategy = it },
                    reading = reading, loggerOnly = bin == null,
                )
            }

            error?.let { Text(it, style = ProjectType.body(), color = c.bad, modifier = Modifier.testTag("new-car-error")) }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            ) {
                TqOutlineButton(
                    "Cancel",
                    onClick = { navState.navigateToCustomerHome() },
                    size = TqButtonSize.LARGE,
                    modifier = Modifier.testTag("new-car-cancel"),
                )
                TqPrimaryButton(
                    "Create car",
                    enabled = canCreate,
                    size = TqButtonSize.LARGE,
                    modifier = Modifier.testTag("new-car-create"),
                    onClick = {
                        val chosenFamily = family ?: return@TqPrimaryButton
                        val owner = customer ?: return@TqPrimaryButton
                        val picked = bin
                        try {
                            val car = if (picked != null) {
                                projectRepo.createCar(
                                    customerId = owner.id, name = carName, family = chosenFamily, stockBin = picked,
                                    definitions = definitions,
                                    setup = CarSetup(calibrationStrategy = confirmed, hardware = hardware),
                                    profileName = if (noProfile || nativeOnly) Car.NO_PROFILE else profile?.name,
                                    profileSource = profile?.takeUnless { noProfile || nativeOnly }
                                        ?.let { Car.sourceOf(it, defaults) },
                                    partNumber = det?.matchedPartNumber?.takeIf { chosenFamily in det.families },
                                    workingBin = picked,
                                )
                            } else {
                                projectRepo.createCarWithoutBin(
                                    customerId = owner.id, name = carName, family = chosenFamily,
                                    workingBin = null,
                                    definitions = CarDefinitions(),
                                    setup = CarSetup(calibrationStrategy = confirmed, hardware = hardware),
                                    profileName = Car.NO_PROFILE,
                                    partNumber = null,
                                )
                            }
                            recordingCoordinator.request(RecordingCoordinator.Reason.SWITCH) {
                                projectRepo.openCar(car.id)
                                navState.navigateToCar(if (picked != null) CarSection.Revisions else CarSection.Logger)
                            }
                        } catch (e: Exception) {
                            error = "Could not create the car: ${e.message}"
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun InjectorSizeField(label: String, text: String, valid: Boolean, onChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Kicker(label)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TqPillField(
                value = text, onValueChange = onChange, placeholder = "Unspecified",
                modifier = Modifier.width(160.dp).testTag("new-car-injectors"),
            )
            Text("cc/min", style = ProjectType.small(), color = projectColors().text3)
        }
        if (!valid) Text("Enter a number above 0", style = ProjectType.small(), color = projectColors().bad)
    }
}

/** The definition files of one kind: the ones found next to the BIN, "None", and "Browse…". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefinitionPicker(
    label: String, tagKey: String, found: List<File>, picked: File?, extension: String,
    chooser: ui.components.FileChooser, onPick: (File?) -> Unit,
) {
    Kicker(label)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        found.forEach { f ->
            ChoiceRow(picked?.absolutePath == f.absolutePath, f.name, { onPick(f) }, Modifier.testTag("new-car-$tagKey-${f.name}"))
        }
        if (picked != null && found.none { it.absolutePath == picked.absolutePath }) {
            ChoiceRow(true, picked.name, { }, Modifier.testTag("new-car-$tagKey-${picked.name}"))
        }
        ChoiceRow(picked == null, "None", { onPick(null) }, Modifier.testTag("new-car-$tagKey-none"))
        TqLink(
            "Browse…",
            onClick = { chooser.open("Choose $label file", { it.endsWith(extension, ignoreCase = true) })?.let(onPick) },
            modifier = Modifier.testTag("new-car-$tagKey-browse"),
        )
    }
}
