package ui.screens.configuration

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import domain.model.carcheck.CarCheckResult
import domain.model.carcheck.MapWriteBack
import domain.port.CalibrationMapSlot
import domain.session.CarCheckState
import domain.session.StepMapName
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.navigation.LocalCarCheck
import ui.navigation.label
import ui.theme.MxtDimens
import data.preferences.PickerIds
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.Customer
import data.project.DefinitionEntry
import data.project.ProjectStore
import data.project.isUnfiled
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberConfigurationViewModel
import di.rememberProjectWorkspace
import di.rememberUiPreferences
import ecu.registry.EcuModules
import ui.components.InfoTooltip
import ui.components.LocalFileChooser
import ui.components.MapPickerDialog
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqLink
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPicker
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqQuietLink
import ui.components.tq.TqShapes
import ui.components.tq.TqTableRowDivider
import ui.navigation.NavigationState
import ui.screens.projects.AddCustomerDialog
import ui.screens.projects.ImportBinDialog
import ui.screens.projects.definitionsFromFile
import ui.theme.TqTheme
import java.awt.KeyboardFocusManager
import java.io.File
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/** Below this, times the text size, the Car and On the car plates stack. */
private val SIDE_BY_SIDE_MIN_WIDTH = 760.dp

/** How many map slots Setup offers for [family]. */
internal fun mapSlotsForFamily(family: EcuPlatform): Int =
    EcuModules.forPlatform(family).mapCatalog.setupSlots.size

/** How many of [car]'s family's map slots its record assigns. */
internal fun assignedMapSlots(car: Car): Int =
    EcuModules.forPlatform(car.family).mapCatalog.setupSlots.count {
        car.setup.maps[it.slot.storageKey]?.assigned == true
    }

private fun isDefinitionFileName(name: String): Boolean =
    name.endsWith(".xdf", ignoreCase = true) ||
        name.endsWith(".kp", ignoreCase = true) ||
        name.endsWith(".a2l", ignoreCase = true)

private fun isOverlayFileName(name: String): Boolean =
    name.endsWith(".kp", ignoreCase = true) ||
        name.endsWith(".a2l", ignoreCase = true) ||
        name.endsWith(".csv", ignoreCase = true)

@Composable
fun ConfigurationScreen(
    navState: NavigationState,
) {
    val vm = rememberConfigurationViewModel()
    val projects = rememberAppProjectRepository()
    val context = ui.navigation.currentCarContext()
    val openCar by projects.openCar.collectAsState()
    val customers by projects.customers.collectAsState()
    val activeFamily = context.family
    remember(activeFamily) { navState.syncEcuFamily(activeFamily) }
    val platform = navState.ecuPlatform
    if (vm.uiState.value.platform != platform) {
        vm.setPlatform(platform)
    }
    val state by vm.uiState.collectAsState()
    val check = LocalCarCheck.current
    val unavailableCheck = check.result as? CarCheckResult.Unavailable
    val scrollState = rememberScrollState()
    val fileChooser = LocalFileChooser.current
    val uiPrefs = rememberUiPreferences()

    var importingBin by remember { mutableStateOf<File?>(null) }
    var addingCustomer by remember { mutableStateOf(false) }
    var setupError by remember { mutableStateOf<String?>(null) }

    // A choice that the car or its draft could not keep is reported here, and the definition in use stays.
    fun choose(what: String, change: () -> Unit) {
        setupError = null
        runCatching(change).onFailure { setupError = "Could not $what: ${it.message}" }
    }

    // The picked file becomes a definition of its own; only "Attach KP / A2L / CSV" merges it with the one in use.
    fun openDefinitionFile() {
        val car = openCar ?: return
        val lastDir = vm.lastXdfDirectory().takeIf { it.isNotEmpty() }?.let(::File)
        val picked = fileChooser.open("Add definition file", ::isDefinitionFileName, lastDir) ?: return
        choose("add ${picked.name}") {
            projects.useDefinition(projects.addDefinition(car.id, definitionsFromFile(picked)).id)
            val pickerId = if (picked.name.endsWith(".kp", ignoreCase = true)) PickerIds.KP else PickerIds.XDF
            picked.parent?.let { uiPrefs.setLastDirectory(pickerId, it) }
        }
    }

    fun attachOverlayFile() {
        val lastDir = (vm.lastKpDirectory().ifEmpty { vm.lastCsvDirectory() }).takeIf { it.isNotEmpty() }?.let(::File)
        val picked = fileChooser.open("Attach KP / A2L / CSV overlay", ::isOverlayFileName, lastDir) ?: return
        choose("attach ${picked.name}") {
            when {
                picked.name.endsWith(".kp", ignoreCase = true) -> vm.onKpSelected(picked)
                picked.name.endsWith(".a2l", ignoreCase = true) -> vm.onA2lSelected(picked)
                picked.name.endsWith(".csv", ignoreCase = true) -> vm.onCsvSelected(picked)
            }
        }
    }

    fun chooseWorkingBin() {
        val lastDir = vm.lastBinDirectory().takeIf { it.isNotEmpty() }?.let(::File)
        fileChooser.open("Open BIN file", { it.endsWith(".bin", ignoreCase = true) }, lastDir)?.let(vm::onBinSelected)
    }

    fun addLibraryDefinitionForImport(): DefinitionEntry? {
        val car = openCar ?: return null
        val lastDir = vm.lastXdfDirectory().takeIf { it.isNotEmpty() }?.let(::File)
        val picked = fileChooser.open("Add definition file", ::isDefinitionFileName, lastDir) ?: return null
        return runCatching {
            projects.addDefinition(car.id, definitionsFromFile(picked))
        }.onFailure {
            setupError = "Could not add ${picked.name}: ${it.message}"
        }.getOrNull()
    }

    Box(
        modifier = Modifier.fillMaxSize().verticalScroll(scrollState),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 1040.dp)
                .fillMaxWidth()
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Empty-BIN banner (only when the open car has no revisions yet)
            val car = openCar
            if (car != null && car.revisions.isEmpty()) {
                NoBinSetupBanner(
                    onImport = {
                        fileChooser.open("Import BIN", { it.endsWith(".bin", ignoreCase = true) })?.let {
                            importingBin = it
                        }
                    },
                )
            }

            // 2. Car plate (Name, Customer, Workflow, VIN, Working BIN), and beside it what is bolted to the car
            val carPlate: @Composable (Modifier) -> Unit = { plateModifier ->
                CarSetupPlate(
                    modifier = plateModifier,
                    car = car,
                    platform = platform,
                    customers = customers,
                    state = state,
                    onRenameCar = { name ->
                        if (name.isNotBlank()) projects.setCarName(name)
                    },
                    onSelectCustomer = { customer ->
                        if (car != null && car.customerId != customer.id) {
                            projects.fileCarUnderCustomer(car.id, customer.id)
                            projects.openCustomer(customer.id)
                        }
                    },
                    onAddCustomer = { addingCustomer = true },
                    onVinChanged = vm::onVinChanged,
                    onChooseBin = ::chooseWorkingBin,
                )
            }
            if (car != null && car.id == state.openCarId) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth >= SIDE_BY_SIDE_MIN_WIDTH * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            carPlate(Modifier.weight(1f))
                            OnTheCarPlate(
                                car, state, vm::onHardwareChanged, Modifier.weight(1f),
                                onClearPortInjector = { vm.onClearDualInjector(port = true) },
                                onClearDirectInjector = { vm.onClearDualInjector(direct = true) },
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            carPlate(Modifier.fillMaxWidth())
                            OnTheCarPlate(
                                car, state, vm::onHardwareChanged, Modifier.fillMaxWidth(),
                                onClearPortInjector = { vm.onClearDualInjector(port = true) },
                                onClearDirectInjector = { vm.onClearDualInjector(direct = true) },
                            )
                        }
                    }
                }
                state.hardwareError?.let { SetupErrorBanner(it) }
            } else {
                carPlate(Modifier.fillMaxWidth())
            }

            val definitionsPlate: @Composable (Modifier) -> Unit = { plateModifier ->
                DefinitionsPlate(
                    car = car,
                    state = state,
                    onAddDefinition = ::openDefinitionFile,
                    onUseDefinition = { entry -> choose("use ${entry.displayName}") { projects.useDefinition(entry.id) } },
                    onAttachOverlay = ::attachOverlayFile,
                    onClearKp = { choose("clear the KP", vm::onClearKp) },
                    onClearCsv = { choose("clear the CSV", vm::onClearCsv) },
                    modifier = plateModifier,
                )
            }
            val unavailable = context.module.workflow.notOnFamilyYet
            if (car != null && unavailable.isNotEmpty()) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth >= SIDE_BY_SIDE_MIN_WIDTH * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                            definitionsPlate(Modifier.weight(1f))
                            NotOnFamilyPlate(platform, unavailable, Modifier.weight(1f))
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(MxtDimens.space4)) {
                            definitionsPlate(Modifier.fillMaxWidth())
                            NotOnFamilyPlate(platform, unavailable, Modifier.fillMaxWidth())
                        }
                    }
                }
            } else {
                definitionsPlate(Modifier.fillMaxWidth())
            }

            setupError?.let { SetupErrorBanner(it) }
            state.xdfParseError?.let { SetupErrorBanner("XDF parse error: $it") }
            state.a2lParseError?.let { SetupErrorBanner("A2L parse error: $it") }

            if (state.filesLoaded) {
                AutoApplyProfile(navState = navState)

                MapsInDefinitionPlate(state = state, vm = vm, check = check)

                ProfilesPlate(state = state, vm = vm)
            } else if (unavailableCheck != null) {
                ReasonText(unavailableCheck.reason, Modifier.testTag("config-map-check-unavailable"))
            }

            // Also for a WinOLS export alone, which the plates above do not count as loaded.
            if (state.settingsNotFound.isNotEmpty()) SettingsNotFoundPlate(state.settingsNotFound)

            // 6. Boost Control Parameters plate (Boost Control reads these as they change)
            if (EcuModules.forPlatform(state.platform).optimizer.supported) {
                OptimizerParametersPlate(state = state, vm = vm)
            }

            // 7. Log Headers plate
            if (state.filesLoaded || state.hasOpenCar) {
                LogHeadersPlate(state = state, vm = vm)
            }
        }
    }

    val activeCar = openCar
    importingBin?.let { file ->
        if (activeCar != null) {
            val library = remember(activeCar) { activeCar.effectiveLibrary() }
            ImportBinDialog(
                file = file,
                library = library,
                definitionPlatforms = state.definitionPlatforms,
                initialDefinitionId = library.firstOrNull {
                    it.definitions.normalized() == activeCar.definitions.normalized()
                }?.id,
                onAddDefinition = ::addLibraryDefinitionForImport,
                onDismiss = { importingBin = null },
                onImport = { name, flashed, onTheCar, defId ->
                    runCatching {
                        projects.importRevision(activeCar.id, file, name, flashed, onTheCar, definitionId = defId)
                    }.onFailure {
                        setupError = "Could not import ${file.name}: ${it.message}"
                    }
                    importingBin = null
                },
            )
        }
    }

    if (addingCustomer) {
        AddCustomerDialog(onDismiss = { addingCustomer = false }) { name, email ->
            val created = projects.addCustomer(name, email)
            activeCar?.let { car ->
                projects.fileCarUnderCustomer(car.id, created.id)
                projects.openCustomer(created.id)
            }
            addingCustomer = false
        }
    }
}

@Composable
private fun NoBinSetupBanner(onImport: () -> Unit) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Plate(
        modifier = Modifier.fillMaxWidth().testTag("setup-no-bin-notice"),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "This car has no BIN yet. Import a BIN to calibrate.",
                style = type.bodyMedium,
                color = colors.text,
                modifier = Modifier.weight(1f),
            )
            TqPrimaryButton(
                text = "Import BIN",
                onClick = onImport,
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("setup-import-bin"),
            )
        }
    }
}

@Composable
private fun CarSetupPlate(
    modifier: Modifier,
    car: Car?,
    platform: EcuPlatform,
    customers: List<Customer>,
    state: ConfigurationUiState,
    onRenameCar: (String) -> Unit,
    onSelectCustomer: (Customer) -> Unit,
    onAddCustomer: () -> Unit,
    onVinChanged: (String) -> Unit,
    onChooseBin: () -> Unit,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography

    var nameDraft by remember(car?.id) { mutableStateOf(car?.name.orEmpty()) }
    // Erasing the field saves every shorter name on the way; an empty one puts this back.
    val nameBeforeEdit = remember(car?.id) { car?.name.orEmpty() }
    LaunchedEffect(car?.id, car?.name) {
        val current = car?.name.orEmpty()
        if (current != nameDraft && current.isNotEmpty() && nameDraft.isNotBlank() && nameDraft.trim() != current) {
            nameDraft = current
        }
    }

    Plate(modifier = modifier) {
        Text(
            text = "Car",
            style = type.titleMedium,
            color = colors.text,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        if (car != null) {
            SetupKeyValueRow(label = "Name") {
                TqPillField(
                    value = nameDraft,
                    onValueChange = {
                        nameDraft = it
                        onRenameCar(it.ifBlank { nameBeforeEdit })
                    },
                    placeholder = "Car name",
                    modifier = Modifier.fillMaxWidth().testTag("setup-car-name"),
                )
            }

            TqTableRowDivider()

            val nonUnfiled = remember(customers) { customers.filterNot { it.isUnfiled } }
            val currentCustomerName = remember(car.customerId, customers) {
                if (car.isUnfiled) ProjectStore.UNFILED_CUSTOMER_NAME
                else customers.firstOrNull { it.id == car.customerId }?.name ?: ProjectStore.UNFILED_CUSTOMER_NAME
            }
            var customerMenuOpen by remember { mutableStateOf(false) }

            SetupKeyValueRow(label = "Customer") {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    TqPicker(
                        value = currentCustomerName,
                        expanded = customerMenuOpen,
                        onExpandedChange = { customerMenuOpen = it },
                        modifier = Modifier.testTag("setup-customer-picker"),
                    ) {
                        nonUnfiled.forEach { customer ->
                            CustomerMenuOption(
                                text = customer.name,
                                selected = customer.id == car.customerId,
                                onClick = {
                                    customerMenuOpen = false
                                    onSelectCustomer(customer)
                                },
                                modifier = Modifier.testTag("setup-customer-option-${customer.id}"),
                            )
                        }
                        if (nonUnfiled.isNotEmpty()) {
                            TqTableRowDivider()
                        }
                        CustomerMenuOption(
                            text = "+ Add customer\u2026",
                            selected = false,
                            onClick = {
                                customerMenuOpen = false
                                onAddCustomer()
                            },
                            modifier = Modifier.testTag("setup-customer-add"),
                        )
                    }
                }
            }

            TqTableRowDivider()
        }

        SetupKeyValueRow(label = "Workflow") {
            Text(
                text = platform.displayName,
                modifier = Modifier.align(Alignment.CenterEnd),
                style = type.monoNumbers,
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (state.hasOpenCar) {
            TqTableRowDivider()
            SetupKeyValueRow(label = "VIN") {
                TqPillField(
                    value = state.vinText,
                    onValueChange = onVinChanged,
                    placeholder = "Optional",
                    modifier = Modifier.fillMaxWidth().testTag("setup-vin"),
                )
            }
        }

        TqTableRowDivider()

        SetupKeyValueRow(label = "BIN") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (state.binLoaded) state.binFile.name else "Not loaded",
                    style = type.monoNumbers,
                    color = if (state.binLoaded) colors.text else colors.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("setup-active-bin-name"),
                )
                if (state.binLoaded) {
                    TqQuietLink(
                        text = "Change",
                        onClick = onChooseBin,
                        modifier = Modifier.testTag("setup-choose-bin"),
                    )
                } else {
                    TqLink(
                        text = "Choose",
                        onClick = onChooseBin,
                        modifier = Modifier.testTag("setup-choose-bin"),
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomerMenuOption(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TqTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(shape)
            .background(if (selected) colors.violetFill else androidx.compose.ui.graphics.Color.Transparent)
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = TqTheme.typography.bodyMedium,
            color = if (selected) colors.text else colors.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** [labelWidth] null: the label takes what the control leaves. */
@Composable
internal fun SetupKeyValueRow(
    label: String,
    labelWidth: Dp? = 120.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = label,
            style = type.bodyMedium,
            color = colors.text2,
            modifier = if (labelWidth == null) Modifier.weight(1f) else Modifier.width(labelWidth),
        )
        Box(modifier = if (labelWidth == null) Modifier else Modifier.weight(1f), content = content)
    }
}

@Composable
private fun DefinitionsPlate(
    car: Car?,
    state: ConfigurationUiState,
    onAddDefinition: () -> Unit,
    onUseDefinition: (DefinitionEntry) -> Unit,
    onAttachOverlay: () -> Unit,
    onClearKp: () -> Unit,
    onClearCsv: () -> Unit,
    modifier: Modifier,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val library = remember(car) { car?.effectiveLibrary().orEmpty() }
    val activeNorm = remember(car) { car?.definitions?.normalized() }

    Plate(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Definitions",
                style = type.titleMedium,
                color = colors.text,
            )
            TqOutlineButton(
                text = "Add definition",
                onClick = onAddDefinition,
                size = TqButtonSize.MEDIUM,
                modifier = Modifier.testTag("setup-add-definition"),
            )
        }

        if (library.isNotEmpty()) {
            library.forEachIndexed { idx, entry ->
                if (idx > 0) TqTableRowDivider()
                val isActive = entry.definitions.normalized() == activeNorm
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp)
                        .testTag("setup-definition-row-$idx"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = entry.displayName,
                            style = type.monoNumbers.copy(
                                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (isActive) colors.text else colors.text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (isActive) Modifier.testTag("setup-active-definition-name") else Modifier,
                        )
                        // Entries sharing a primary file differ only by what is attached to it.
                        val attached = with(entry.definitions) { listOfNotNull(xdf, kp, a2l, winOlsCsv) }.drop(1)
                        if (attached.isNotEmpty()) {
                            Text(
                                text = "+ " + attached.joinToString(", ") { File(it).name },
                                style = type.bodySmall,
                                color = colors.text3,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        if (isActive && state.a2lLoaded && state.a2lCharCount > 0) {
                            Text(
                                text = "${state.a2lCharCount} maps",
                                style = type.bodySmall,
                                color = colors.text3,
                                maxLines = 1,
                            )
                        }
                    }
                    state.definitionPlatforms[entry.id]?.badgeLabel?.let { label ->
                        Text(label, style = type.bodySmall, color = colors.text2)
                    }
                    if (isActive) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.testTag("setup-definition-in-use-${entry.id}"),
                        ) {
                            StatusDot(StatusKind.Ok, size = 7.dp)
                            Text("In use", style = type.monoNumbers, color = colors.text2)
                        }
                    } else {
                        TqLink(
                            text = "Use",
                            onClick = { onUseDefinition(entry) },
                            modifier = Modifier.testTag("setup-definition-use-${entry.id}"),
                        )
                    }
                }
            }
        } else {
            val fallbackName = when {
                state.xdfLoaded -> state.xdfFile.name
                state.kpLoaded -> state.kpFile.name
                state.a2lLoaded -> state.a2lFile.name
                else -> "Not loaded"
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = fallbackName,
                    style = type.monoNumbers,
                    color = if (fallbackName == "Not loaded") colors.text3 else colors.text,
                    modifier = Modifier.weight(1f).testTag("setup-active-definition-name"),
                )
                if (state.a2lLoaded && state.a2lCharCount > 0) {
                    Text(
                        text = "${state.a2lCharCount} maps",
                        style = type.bodySmall,
                        color = colors.text3,
                    )
                }
            }
        }

        // ADR-0003: WinOLS KP / A2L / CSV overlay attachment and clear controls
        TqTableRowDivider()
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TqQuietLink(
                text = "Attach KP / A2L / CSV\u2026",
                onClick = onAttachOverlay,
                modifier = Modifier.testTag("setup-attach-overlay"),
            )
            if (state.kpLoaded && state.xdfLoaded) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "KP: ${state.kpFile.name}",
                        style = type.monoNumbers,
                        color = colors.text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TqQuietLink(
                        text = "Clear",
                        onClick = onClearKp,
                        modifier = Modifier.testTag("setup-clear-kp"),
                    )
                }
            }
            if (state.csvLoaded && car?.definitions?.copy(winOlsCsv = null)?.normalized()?.hasDefinitionSource == true) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "CSV: ${state.csvFile.name}",
                        style = type.monoNumbers,
                        color = colors.text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TqQuietLink(
                        text = "Clear",
                        onClick = onClearCsv,
                        modifier = Modifier.testTag("setup-clear-csv"),
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupErrorBanner(message: String) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.badFill, TqShapes.Plate)
            .border(1.dp, colors.bad.copy(alpha = 0.45f), TqShapes.Plate)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StatusDot(StatusKind.Bad, size = 8.dp)
        Text(
            text = message,
            style = type.bodySmall,
            color = colors.bad,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Automatically applies the car's profile when both definition and BIN files are loaded
 * (tables non-empty) and no map definitions are configured yet: assigns resolved maps, and
 * brings the profile's settings only while the car has none.
 */
@Composable
internal fun AutoApplyProfile(navState: NavigationState, onlyWhenRecorded: Boolean = false) {
    val calibration = rememberCalibrationRepository()
    val workspace = rememberProjectWorkspace()
    val calState by calibration.state.collectAsState()
    val wsState by workspace.state.collectAsState()
    val activeFamily = ui.navigation.currentCarContext().family
    remember(activeFamily) { navState.syncEcuFamily(activeFamily) }
    val platform = navState.ecuPlatform
    val profileName = wsState.openCarProfileName

    val car = ui.navigation.currentCarContext().car
    val profileToApply = remember(wsState.defaultProfiles, wsState.userProfiles, platform, profileName, car, onlyWhenRecorded) {
        when (profileName) {
            null -> if (onlyWhenRecorded) null else wsState.defaultProfiles.firstOrNull { it.ecuPlatform == platform.name }
            Car.NO_PROFILE -> null
            // The car says which of two profiles of one name it was given (#331).
            else -> car?.profileFrom(wsState.defaultProfiles, wsState.userProfiles)?.takeIf { it.ecuPlatform == platform.name }
        }
    }
    LaunchedEffect(calState.tables, profileToApply) {
        if (calState.tables.isEmpty()) return@LaunchedEffect
        val profile = profileToApply ?: return@LaunchedEffect
        if (workspace.configuredMapCount(calState.tables) > 0) return@LaunchedEffect
        workspace.autoApplyProfile(profile)
    }
}

@Composable
private fun ProfilesPlate(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val fileChooser = LocalFileChooser.current
    val allProfiles = state.defaultsForPlatform + state.usersForPlatform

    Plate(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Profiles",
            style = type.titleMedium,
            color = colors.text,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        if (allProfiles.isEmpty()) {
            Text(
                text = "No bundled profiles for ${state.platform.name}.",
                style = type.bodySmall,
                color = colors.text3,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            allProfiles.forEachIndexed { idx, profile ->
                if (idx > 0) TqTableRowDivider()
                ProfileRow(profile = profile, onApply = { vm.onApplyProfile(profile) })
            }
        }

        TqTableRowDivider()

        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TqOutlineButton(
                text = "Load Profile\u2026",
                size = TqButtonSize.MEDIUM,
                onClick = {
                    val picked = fileChooser.open("Load Profile") { name ->
                        name.endsWith(".mxtprofile.json", ignoreCase = true)
                    }
                    if (picked != null) vm.onLoadProfileFile(picked)
                },
            )
            TqOutlineButton(
                text = "Save Current as Profile\u2026",
                size = TqButtonSize.MEDIUM,
                onClick = {
                    SwingUtilities.invokeLater {
                        val activeWindow = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                        val name = JOptionPane.showInputDialog(
                            activeWindow,
                            "Profile name:",
                            "Save Profile",
                            JOptionPane.PLAIN_MESSAGE,
                        )
                        if (name != null && name.isNotBlank()) {
                            val safeName = name.replace(Regex("[^a-zA-Z0-9_ -]"), "").trim().trimEnd('.').ifBlank { "profile" }
                            val targetFile = fileChooser.save("Save Profile", "$safeName.mxtprofile.json")
                            if (targetFile != null) {
                                vm.onSaveCurrentProfile(name, targetFile)
                            }
                        }
                    }
                },
            )
        }

        state.profileStatusMessage?.let { statusMessage ->
            Text(
                text = statusMessage,
                style = type.bodySmall,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

@Composable
private fun ProfileRow(profile: ConfigurationProfile, onApply: () -> Unit) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = profile.name.ifEmpty { "Unnamed Profile" },
                style = type.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.text,
            )
            if (profile.description.isNotBlank()) {
                Text(
                    text = profile.description,
                    style = type.bodySmall,
                    color = colors.text2,
                )
            }
            if (profile.ecuPartNumbers.isNotEmpty()) {
                Text(
                    text = profile.ecuPartNumbers.joinToString(" · "),
                    style = type.monoNumbers,
                    color = colors.text3,
                )
            }
        }
        TqOutlineButton(
            text = "Apply",
            onClick = onApply,
            size = TqButtonSize.MEDIUM,
        )
    }
}

@Composable
private fun SettingsNotFoundPlate(constants: List<Pair<String, String>>) {
    val colors = TqTheme.colors
    val type = TqTheme.typography

    Plate(modifier = Modifier.fillMaxWidth().testTag("config-settings-not-found")) {
        Text("Not found", style = type.titleMedium, color = colors.text, modifier = Modifier.padding(bottom = 8.dp))
        constants.forEach { (name, detail) ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp).testTag("config-not-found-row-$name"),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(name, style = type.monoNumbers, color = colors.text2)
                Text(detail, style = type.monoNumbers, color = colors.text3)
            }
        }
    }
}

@Composable
private fun NotOnFamilyPlate(family: EcuPlatform, steps: List<CalibrationStepId>, modifier: Modifier) {
    Plate(modifier = modifier.testTag("setup-not-on-family")) {
        Text(
            "Not on ${family.displayName.substringBefore(' ')} yet",
            style = TqTheme.typography.titleMedium,
            color = TqTheme.colors.text,
            modifier = Modifier.padding(bottom = MxtDimens.space3),
        )
        steps.forEachIndexed { index, step ->
            if (index > 0) TqTableRowDivider()
            Text(
                step.label,
                style = TqTheme.typography.bodyMedium,
                color = TqTheme.colors.text,
                modifier = Modifier.padding(vertical = MxtDimens.space2),
            )
        }
    }
}

@Composable
private fun MapsInDefinitionPlate(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel,
    check: CarCheckState,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val checked = check.result as? CarCheckResult.Checked
    val showKfurl = state.kfurlTables.size > 1
    val existingSlots = state.mapRows.mapNotNull { CalibrationMapSlot.fromStorageKey(it.slotId) }.toSet() +
        listOfNotNull(CalibrationMapSlot.KFURL.takeIf { showKfurl })
    val existingNames = state.mapRows.flatMap { row ->
        listOf(row.title) + CalibrationMapSlot.fromStorageKey(row.slotId)?.profileKeys.orEmpty()
    } + checked?.maps.orEmpty().keys.map { it.tableName } + state.settingsNotFound.map { it.first }
    val missingNames = if (checked == null) emptyList() else check.missingMapsByStep.flatMap { (step, names) ->
        names.ifEmpty { listOf(StepMapName(step.label)) }
    }.filterNot { name -> name.slot in existingSlots || existingNames.any { it.equals(name.label, ignoreCase = true) } }
        .map { it.label }.distinct()
    val missingCount = state.mapRows.count { !it.isConfigured } +
        (if (showKfurl && state.kfurlSelectedDefinition == null) 1 else 0) + missingNames.size

    Plate(modifier = Modifier.fillMaxWidth().testTag("config-maps-in-definition")) {
        val remainingFailures = checked?.maps.orEmpty().mapNotNull { (definition, result) ->
            (result as? MapWriteBack.Failed)?.let { definition to it.reason }
        }.toMap().toMutableMap()
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "Maps in the definition",
                style = type.titleMedium,
                color = colors.text,
            )
            Text(
                text = checked?.let { "${it.writtenBack} of ${it.maps.size + missingCount} read and written back" }.orEmpty(),
                style = type.monoNumbers,
                color = colors.text3,
                modifier = Modifier.testTag("config-map-count"),
            )
        }

        state.mapRows.forEachIndexed { idx, row ->
            if (idx > 0) TqTableRowDivider()
            val failure = row.selectedDefinition?.let(remainingFailures::remove)
            MapDefinitionRow(
                title = row.title,
                isConfigured = row.isConfigured,
                selectedName = row.selectedName,
                selectedUnit = row.selectedUnit,
                reason = failure ?: row.missingReason,
                writeBackFailed = failure != null,
                onSelect = { vm.openMapPicker(row.slotId) },
            )
            if (row.isKfzwPrimary && state.missingKfzwSwitchReason != null) {
                ReasonText(
                    text = state.missingKfzwSwitchReason,
                    modifier = Modifier.testTag("config-map-switch-reason"),
                )
            }
        }

        if (showKfurl) {
            if (state.mapRows.isNotEmpty()) TqTableRowDivider()
            val failure = state.kfurlSelectedDefinition?.let(remainingFailures::remove)
            MapDefinitionRow(
                title = "KFURL",
                isConfigured = state.kfurlSelectedDefinition != null,
                selectedName = state.kfurlSelectedDefinition?.tableName ?: "Not found",
                selectedUnit = state.kfurlSelectedDefinition?.zAxis?.unit ?: "-",
                reason = failure ?: state.kfurlMissingReason,
                writeBackFailed = failure != null,
                onSelect = vm::openKfurlPicker,
            )
        }
        var hasRows = state.mapRows.isNotEmpty() || showKfurl
        missingNames.forEach { name ->
            if (hasRows) TqTableRowDivider()
            MapDefinitionRow(name, isConfigured = false, selectedName = "Not found", selectedUnit = "", reason = null)
            hasRows = true
        }
        remainingFailures.forEach { (definition, reason) ->
            if (hasRows) TqTableRowDivider()
            Column(Modifier.fillMaxWidth().testTag("config-map-check-failed")) {
                Text(
                    definition.tableName,
                    style = type.labelMedium,
                    color = colors.text,
                    modifier = Modifier.padding(vertical = MxtDimens.space2),
                )
                ReasonText(reason, Modifier.testTag("config-map-check-reason"))
            }
            hasRows = true
        }
        val unavailable = check.result as? CarCheckResult.Unavailable
        if (unavailable != null) {
            ReasonText(unavailable.reason, Modifier.testTag("config-map-check-unavailable"))
        }
    }

    if (state.kfurlPickerOpen) {
        MapPickerDialog(
            title = "Select KFURL",
            tableDefinitions = state.kfurlTables,
            initialValue = state.kfurlSelectedDefinition,
            onSelected = vm::selectKfurlMap,
            onDismiss = vm::dismissKfurlPicker,
            subtitleProvider = { "@ 0x${it.zAxis.address.toString(16).uppercase()} \u00B7 ${it.zAxis.equation}" },
        )
    }

    state.activePickerRow?.let { row ->
        MapPickerDialog(
            title = "Select ${row.title}",
            tableDefinitions = state.tableDefinitions,
            initialValue = row.selectedDefinition,
            onSelected = vm::selectMapForActivePicker,
            onDismiss = vm::dismissMapPicker,
            recommendedPredicate = row.recommendedPredicate,
        )
    }
}

@Composable
private fun MapDefinitionRow(
    title: String,
    isConfigured: Boolean,
    selectedName: String,
    selectedUnit: String,
    reason: String?,
    writeBackFailed: Boolean = false,
    onSelect: (() -> Unit)? = null,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    Column(modifier = Modifier.fillMaxWidth().then(
        if (writeBackFailed) Modifier.testTag("config-map-check-failed") else Modifier,
    )) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .testTag("config-map-row-$title"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = type.labelMedium,
                color = colors.text,
                maxLines = if (onSelect == null) Int.MAX_VALUE else 1,
                overflow = if (onSelect == null) TextOverflow.Clip else TextOverflow.Ellipsis,
                modifier = Modifier.width(136.dp),
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!isConfigured) {
                    StatusDot(StatusKind.Warn, size = 7.dp)
                }
                Text(
                    text = selectedName,
                    style = type.monoNumbers,
                    color = if (isConfigured) colors.text2 else colors.warn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("config-map-row-name-$title"),
                )
            }
            if (onSelect != null) Text(
                text = selectedUnit,
                style = type.monoNumbers,
                color = colors.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(68.dp).testTag("config-map-row-unit-$title"),
            )
            if (onSelect != null && isConfigured) {
                TqQuietLink(
                    text = "Change",
                    onClick = onSelect,
                    modifier = Modifier.testTag("config-map-select-$title"),
                )
            } else if (onSelect != null) {
                TqLink(
                    text = "Choose",
                    onClick = onSelect,
                    modifier = Modifier.testTag("config-map-select-$title"),
                )
            }
        }
        if (reason != null) {
            ReasonText(reason, Modifier.testTag("config-map-row-reason-$title"))
        }
    }
}

@Composable
private fun ReasonText(text: String, modifier: Modifier) {
    Text(
        text = text,
        style = TqTheme.typography.bodySmall,
        color = TqTheme.colors.bad,
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp),
    )
}

@Composable
private fun OptimizerParametersPlate(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography

    Plate(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Boost Control Parameters",
            style = type.titleMedium,
            color = colors.text,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SetupParameterField(
                label = "MAP Tolerance (mbar)",
                tooltip = "Maximum allowed deviation between requested boost pressure (pssol) and actual boost pressure (pvdks_w). " +
                    "Log entries within this tolerance are considered \"on-target\" and used for boost control and KFPBRK suggestions. " +
                    "Typical values: 20\u201350 mbar. Lower = stricter matching, fewer data points.",
                value = state.mapToleranceText,
                onValueChange = vm::onMapToleranceChanged,
                fieldTag = "setup-map-tolerance",
                modifier = Modifier.weight(1f),
            )
            SetupParameterField(
                label = "KFLDIMX Overhead (%)",
                tooltip = "Percentage headroom added on top of the logged steady-state duty to derive KFLDIMX (the PID I-regulator limit). " +
                    "This gives the PID controller room to make corrections without winding up. " +
                    "Typical values: 5\u201310%. Higher = more PID authority, but risk of overshoot.",
                value = state.kfldimxOverheadText,
                onValueChange = vm::onKfldimxOverheadChanged,
                fieldTag = "setup-kfldimx-overhead",
                modifier = Modifier.weight(1f),
            )
            SetupParameterField(
                label = "Min Throttle Angle",
                tooltip = "Minimum throttle plate angle (wdkba) to qualify a log entry as Wide-Open Throttle (WOT). " +
                    "Only log rows above this threshold are used for analysis. " +
                    "Typical value: 80\u00B0. Lower values include partial-throttle data which may skew results.",
                value = state.minThrottleText,
                onValueChange = vm::onMinThrottleChanged,
                fieldTag = "setup-min-throttle",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SetupParameterField(
    label: String,
    tooltip: String,
    value: String,
    onValueChange: (String) -> Unit,
    fieldTag: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Kicker(label)
            InfoTooltip(title = label, text = tooltip, iconSize = 14.dp)
        }
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().testTag(fieldTag),
        )
    }
}

@Composable
private fun LogHeadersPlate(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val subtitle = if (state.customizedHeaderCount == 0) "(using defaults)"
    else "(${state.customizedHeaderCount} customized)"

    Plate(modifier = Modifier.fillMaxWidth()) {
        if (state.usesAutoDetectedLogs) {
            Text(
                text = "Log Headers",
                style = type.titleMedium,
                color = colors.text,
                modifier = Modifier.padding(bottom = 8.dp),
            )
            Text(
                text = "Read from the DS1 log's own headers.",
                style = type.bodySmall,
                color = colors.text2,
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerHoverIcon(PointerIcon.Hand)
                    .clickable(role = Role.Button, onClick = vm::toggleLogHeadersExpanded)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Log Headers",
                    style = type.titleMedium,
                    color = colors.text,
                )
                Text(
                    text = subtitle,
                    style = type.monoNumbers,
                    color = colors.text3,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = if (state.logHeadersExpanded) Icons.Default.KeyboardArrowUp
                    else Icons.Default.KeyboardArrowDown,
                    contentDescription = if (state.logHeadersExpanded) "Collapse" else "Expand",
                    tint = colors.text3,
                    modifier = Modifier.size(20.dp),
                )
            }

            AnimatedVisibility(visible = state.logHeadersExpanded) {
                Column(modifier = Modifier.padding(top = 12.dp)) {
                    Me7LogFileContract.Header.entries.forEachIndexed { idx, header ->
                        if (idx > 0) TqTableRowDivider()
                        LogHeaderRow(
                            header = header,
                            value = state.logHeaders[header] ?: header.defaultHeader,
                            onValueChange = { vm.onLogHeaderChanged(header, it) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LogHeaderRow(
    header: Me7LogFileContract.Header,
    value: String,
    onValueChange: (String) -> Unit,
) {
    val colors = TqTheme.colors
    val type = TqTheme.typography
    val headerTooltip = when (header) {
        Me7LogFileContract.Header.START_TIME_HEADER -> "The CSV column header for the log start timestamp. Must match the exact string in your ME7Logger CSV file."
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER -> "The CSV column header for the per-row timestamp (elapsed time). Used to compute derivatives and filter transients."
        Me7LogFileContract.Header.RPM_COLUMN_HEADER -> "The CSV column header for engine RPM (nmot or similar). Required for all RPM-binned calculations."
        Me7LogFileContract.Header.STFT_COLUMN_HEADER -> "Short-Term Fuel Trim column header. Logged as fr_w in ME7Logger. Used in closed-loop MLHFM correction."
        Me7LogFileContract.Header.LTFT_COLUMN_HEADER -> "Long-Term Fuel Trim column header (fra_w). Represents the learned O2 adaptation. Used in closed-loop correction."
        Me7LogFileContract.Header.MAF_VOLTAGE_HEADER -> "MAF sensor voltage column header (uhfm_w). Used for MLHFM open/closed-loop correction binning."
        Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER -> "MAF mass airflow in g/s (mshfm_w). Used in alpha-n diagnostics to compare against speed-density estimate."
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER -> "Throttle position / pedal angle column header (wdkba or similar). Used to filter WOT vs part-throttle samples."
        Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER -> "Lambda (O2) control active flag column header (B_lr). When 0 the ECU is in open-loop; when 1 it is in closed-loop fuel control."
        Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER -> "Requested lambda target column header (lamsbg_w). Used to identify open-loop enrichment conditions."
        Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER -> "Injector pulse width column header (ti_b1). Used in injector duty-cycle calculations."
        Me7LogFileContract.Header.ENGINE_LOAD_HEADER -> "Engine load column header (rl_w). The primary load signal — compared against LDRXN."
        Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER -> "Wastegate duty cycle column header (ldtvm). Used to detect turbo limits and boost control diagnostics."
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER -> "Barometric (ambient) pressure column header (pus_w). Used as the atmospheric reference in boost and VE calculations."
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER -> "Actual absolute manifold pressure column header (pvdks_w). The measured boost used in KFURL/KFPBRK diagnostics."
        Me7LogFileContract.Header.SELECTED_GEAR_HEADER -> "Selected gear column header. Used to filter log samples to specific gears for more consistent pull analysis."
        Me7LogFileContract.Header.WIDE_BAND_O2_HEADER -> "Wideband O2 / AFR sensor column header. The actual measured air-fuel ratio — required for open-loop MLHFM correction."
        Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER -> "Requested boost pressure column header (pssol_w). The ECU's boost target — compared against actual pressure."
        Me7LogFileContract.Header.REQUESTED_LOAD_HEADER -> "Requested engine load column header (rlsol_w). The ECU's load target — the primary setpoint."
        Me7LogFileContract.Header.ACTUAL_LOAD_HEADER -> "Actual measured engine load column header (rl). Compared against LDRXN target to assess calibration accuracy."
        Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER -> "Throttle model (alpha-n / speed-density) estimated airflow column header (msdk_w). Compared against mshfm_w to assess alpha-n calibration accuracy."
        Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER -> "Intake air temperature column header (tans). Used for IAT-aware boost simulation and KFTARX limit detection."
        Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER -> "Max allowed boost pressure column header (pvdxs_w). Represents the KFLDHBN/BGRLMXS ceiling. Used to differentiate torque vs pressure limiting."
        Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER -> "Relative boost setpoint column header (plsolr_w). Optional — Boost Control bins KFLDIMX by it; without it, by pssol_w minus pus_w."
        Me7LogFileContract.Header.RELATIVE_FUEL_MASS_HEADER -> "Relative fuel mass column header (rk_w). Optional — with rka_w it lets the fuel-trim corrections include the additive idle adaptation."
        Me7LogFileContract.Header.ADDITIVE_ADAPTATION_HEADER -> "Additive mixture adaptation column header (rka_w). Optional — the ECU adds it to the pilot fuel mass before the trims; with rk_w (and lamsbg_w) the corrections separate it from the logged rk_w."
        Me7LogFileContract.Header.CANISTER_PURGE_ACTIVE_HEADER -> "Canister purge active flag column header (B_te). Optional — when logged, closed-loop correction samples taken with purge open are excluded."
        Me7LogFileContract.Header.FULL_LOAD_ENRICHMENT_HEADER -> "Full-load enrichment flag column header (B_vl). Optional — when logged, closed-loop correction samples under full-load enrichment are excluded."
        Me7LogFileContract.Header.CATALYST_HEATING_HEADER -> "Catalyst heating flag column header (B_kh). Optional — when logged, closed-loop correction samples during cat heating are excluded."
        Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER -> "Transient fuelling compensation column header (rkukg_w). Optional — when logged, samples with non-zero transient compensation are excluded."
        Me7LogFileContract.Header.FUEL_CUT_ACTIVE_HEADER -> "Fuel cut (overrun) flag column header (B_sa). Optional — when logged, samples during a fuel cut and the settle time after it are excluded."
        Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER -> "Intake cam angle column header (wnwsrm_w, in °KW): the variable the ECU addresses KFURL and KFPRG by. Read by the WDKUGDN tool from its logs; name wnwi_w here if that is the one you log."
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.width(210.dp),
        ) {
            Text(
                text = header.title,
                style = type.bodyMedium,
                color = colors.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            InfoTooltip(title = header.title, text = headerTooltip, iconSize = 14.dp)
        }
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f).testTag("setup-log-header-${header.name}"),
        )
    }
}
