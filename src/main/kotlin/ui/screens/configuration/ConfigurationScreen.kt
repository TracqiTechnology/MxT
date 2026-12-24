package ui.screens.configuration

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.project.Car
import di.rememberAppProjectRepository
import di.rememberCalibrationRepository
import di.rememberConfigurationViewModel
import di.rememberProjectWorkspace
import ecu.api.CalibrationStrategy
import ecu.registry.EcuModules
import ui.components.CalibrationStrategyPicker
import ui.components.InfoTooltip
import ui.components.LocalFileChooser
import ui.components.MapPickerDialog
import ui.navigation.NavigationState
import java.awt.KeyboardFocusManager
import java.io.File
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

/** How many map slots Setup offers for [family]. */
internal fun mapSlotsForFamily(family: EcuPlatform): Int =
    EcuModules.forPlatform(family).mapCatalog.setupSlots.size

/** How many of [car]'s family's map slots its record assigns. */
internal fun assignedMapSlots(car: Car): Int =
    EcuModules.forPlatform(car.family).mapCatalog.setupSlots.count {
        car.setup.maps[it.slot.storageKey]?.assigned == true
    }

@Composable
fun ConfigurationScreen(
    navState: NavigationState
) {
    val vm = rememberConfigurationViewModel()
    val context = ui.navigation.currentCarContext()
    val activeFamily = context.family
    val activeStrategy = context.car?.setup?.calibrationStrategy
    remember(activeFamily) { navState.syncEcuFamily(activeFamily) }
    val platform = navState.ecuPlatform
    if (vm.uiState.value.platform != platform) {
        vm.setPlatform(platform)
    }
    val state by vm.uiState.collectAsState()
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(scrollState)
    ) {
        if (state.hasOpenCar) {
            OutlinedTextField(
                value = state.vinText,
                onValueChange = vm::onVinChanged,
                label = { Text("VIN") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("setup-vin")
            )
        }

        val strategies = context.module.calibrationStrategies
        val carId = context.carId
        if (strategies != null && carId != null) {
            val projects = rememberAppProjectRepository()
            val cal by rememberCalibrationRepository().state.collectAsState()
            val recommendation = remember(cal.tableDefinitions, cal.excludedDefinitions, strategies) {
                strategies.recommend(cal.allTableDefinitions)
            }
            var selection by remember(carId, activeStrategy, context.car?.definitions) { mutableStateOf(activeStrategy) }
            var strategyError by remember(carId, activeStrategy) { mutableStateOf<String?>(null) }
            CalibrationStrategyPicker(
                selection, recommendation, onSelect = { selection = it }, active = activeStrategy,
                onApply = { strategy ->
                    try {
                        projects.setCalibrationStrategy(carId, strategy)
                    } catch (e: Exception) {
                        strategyError = "Could not save calibration strategy. " + (e.message ?: e.javaClass.simpleName)
                    }
                },
            )
            strategyError?.let { ParseErrorBanner(it) }
            Spacer(modifier = Modifier.height(16.dp))
        }

        if (state.showHack5120Card) {
            Hack5120Card(
                enabled = state.hack5120Enabled,
                binLabel = state.hack5120Bin,
                detectedHint = state.hack5120Hint,
                onToggle = vm::onHack5120Changed
            )
        }

        FileLoadSection(state = state, vm = vm)

        state.xdfParseError?.let { error ->
            Spacer(modifier = Modifier.height(8.dp))
            ParseErrorBanner("⚠ XDF parse error: $error")
        }

        state.a2lParseError?.let { error ->
            Spacer(modifier = Modifier.height(8.dp))
            ParseErrorBanner("⚠ A2L parse error: $error")
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (!state.filesLoaded) {
            FilesNotLoadedPlaceholder()
        } else {
            AutoApplyProfile(navState = navState)

            if (activeStrategy != CalibrationStrategy.OEM) {
                QuickSetupSection(state = state, vm = vm)
                Spacer(modifier = Modifier.height(16.dp))
                ManualConfigDivider()
                Spacer(modifier = Modifier.height(16.dp))
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                MapDefinitionsSection(
                    state = state,
                    vm = vm,
                    modifier = Modifier.weight(1f)
                )
                LogHeadersSection(
                    state = state,
                    vm = vm,
                    modifier = Modifier.weight(1f)
                )
            }

        }
    }
}

@Composable
private fun ParseErrorBanner(message: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            message,
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onErrorContainer
        )
    }
}

@Composable
private fun FileLoadSection(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel
) {
    val fileChooser = LocalFileChooser.current

    fun pick(title: String, extension: String, lastDirectory: String): File? = fileChooser.open(
        title,
        { name -> name.endsWith(extension, ignoreCase = true) },
        lastDirectory.takeIf { it.isNotEmpty() }?.let(::File)
    )

    Text(
        text = "Load Files",
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(bottom = 12.dp)
    )

    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            FileCard(
                kind = "xdf",
                label = "XDF Definition File",
                fileName = if (state.xdfLoaded) state.xdfFile.name else "Not loaded",
                isLoaded = state.xdfLoaded,
                onOpen = {
                    pick("Select XDF File", ".xdf", vm.lastXdfDirectory())?.let(vm::onXdfSelected)
                },
                modifier = Modifier.weight(1f)
            )

            FileCard(
                kind = "bin",
                label = "BIN ECU File",
                fileName = if (state.binLoaded) state.binFile.name else "Not loaded",
                isLoaded = state.binLoaded,
                onOpen = {
                    pick("Open Bin File", ".bin", vm.lastBinDirectory())?.let(vm::onBinSelected)
                },
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            FileCard(
                kind = "a2l",
                label = "A2L Calibration File (MED9)",
                fileName = when {
                    state.a2lLoaded && state.a2lCharCount > 0 -> "${state.a2lFile.name}  (${state.a2lCharCount} maps)"
                    state.a2lLoaded -> state.a2lFile.name
                    else -> "Optional \u2014 use without XDF"
                },
                isLoaded = state.a2lLoaded,
                onOpen = {
                    pick("Select A2L File", ".a2l", vm.lastXdfDirectory())?.let(vm::onA2lSelected)
                },
                modifier = Modifier.weight(1f)
            )

            FileCard(
                kind = "kp",
                label = "WinOLS KP File",
                fileName = if (state.kpLoaded) state.kpFile.name else "Optional \u2014 use without XDF",
                isLoaded = state.kpLoaded,
                onOpen = {
                    pick("Open WinOLS KP File", ".kp", vm.lastKpDirectory())?.let(vm::onKpSelected)
                },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun FileCard(
    kind: String,
    label: String,
    fileName: String,
    isLoaded: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = modifier.testTag("config-file-card-$kind")
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (isLoaded) Icons.Default.Check else Icons.Default.Warning,
                contentDescription = if (isLoaded) "Loaded" else "Not loaded",
                tint = if (isLoaded) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("config-file-name-$kind")
                )
            }

            OutlinedButton(onClick = onOpen, modifier = Modifier.testTag("config-file-open-$kind")) {
                Text(if (isLoaded) "Change\u2026" else "Open\u2026")
            }
        }
    }
}

@Composable
private fun FilesNotLoadedPlaceholder() {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(32.dp).fillMaxWidth()
        ) {
            Text(
                text = "Load a BIN file and a definition file (XDF, WinOLS KP or A2L) above to begin configuration.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Automatically applies the matching default profile when both definition and BIN files
 * are loaded (tables non-empty) and no map definitions are configured yet.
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
    if (ui.navigation.currentCarContext().car?.setup?.calibrationStrategy == CalibrationStrategy.OEM) return
    val profileName = wsState.openCarProfileName

    val profileToApply = remember(wsState.defaultProfiles, wsState.userProfiles, platform, profileName, onlyWhenRecorded) {
        when (profileName) {
            null -> if (onlyWhenRecorded) null else wsState.defaultProfiles.firstOrNull { it.ecuPlatform == platform.name }
            Car.NO_PROFILE -> null
            else -> (wsState.defaultProfiles + wsState.userProfiles)
                .firstOrNull { it.name == profileName && it.ecuPlatform == platform.name }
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
private fun QuickSetupSection(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel
) {
    val fileChooser = LocalFileChooser.current

    Column {
        Text(
            text = "Quick Setup",
            style = MaterialTheme.typography.titleMedium
        )

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                for (profile in state.defaultsForPlatform) {
                    ProfileRow(profile = profile, onApply = { vm.onApplyProfile(profile) })
                }
                for (profile in state.usersForPlatform) {
                    ProfileRow(profile = profile, onApply = { vm.onApplyProfile(profile) })
                }

                if (state.defaultsForPlatform.isEmpty() && state.usersForPlatform.isEmpty()) {
                    Text(
                        text = "No bundled profiles for ${state.platform.name}. Load a custom profile below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val picked = fileChooser.open("Load Profile") { name ->
                            name.endsWith(".mxtprofile.json", ignoreCase = true)
                        }
                        if (picked != null) {
                            vm.onLoadProfileFile(picked)
                        }
                    }) {
                        Text("Load Profile\u2026")
                    }

                    OutlinedButton(onClick = {
                        SwingUtilities.invokeLater {
                            val activeWindow = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
                            val name = JOptionPane.showInputDialog(
                                activeWindow,
                                "Profile name:",
                                "Save Profile",
                                JOptionPane.PLAIN_MESSAGE
                            )
                            if (name != null && name.isNotBlank()) {
                                val safeName = name.replace(Regex("[^a-zA-Z0-9_ -]"), "").trim().trimEnd('.').ifBlank { "profile" }
                                val targetFile = fileChooser.save("Save Profile", "$safeName.mxtprofile.json")
                                if (targetFile != null) {
                                    vm.onSaveCurrentProfile(name, targetFile)
                                }
                            }
                        }
                    }) {
                        Text("Save Current as Profile\u2026")
                    }
                }

                state.profileStatusMessage?.let { statusMessage ->
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualConfigDivider() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f))
        Text(
            text = "or configure manually",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        HorizontalDivider(modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ProfileRow(profile: ConfigurationProfile, onApply: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = profile.name.ifEmpty { "Unnamed Profile" },
                style = MaterialTheme.typography.bodyMedium
            )
            if (profile.description.isNotBlank()) {
                Text(
                    text = profile.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (profile.ecuPartNumbers.isNotEmpty()) {
                Text(
                    text = profile.ecuPartNumbers.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Button(
            onClick = onApply,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text("Apply")
        }
    }
}

@Composable
private fun MapDefinitionsSection(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = "Map Definitions (${state.configuredMapCount} of ${state.mapRows.size} configured)",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 12.dp).testTag("config-map-count")
        )

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                for (row in state.mapRows) {
                    MapDefinitionRow(
                        title = row.title,
                        isConfigured = row.isConfigured,
                        selectedName = row.selectedName,
                        selectedUnit = row.selectedUnit,
                        reason = row.missingReason,
                        onSelect = { vm.openMapPicker(row.slotId) }
                    )
                    if (row.isKfzwPrimary && state.missingKfzwSwitchReason != null) {
                        ReasonText(
                            text = state.missingKfzwSwitchReason,
                            modifier = Modifier.testTag("config-map-switch-reason")
                        )
                    }
                }

                if (state.kfurlTables.size > 1) {
                    MapDefinitionRow(
                        title = "KFURL",
                        isConfigured = state.kfurlSelectedDefinition != null,
                        selectedName = state.kfurlSelectedDefinition?.tableName ?: "Undefined",
                        selectedUnit = state.kfurlSelectedDefinition?.zAxis?.unit ?: "-",
                        reason = state.kfurlMissingReason,
                        onSelect = vm::openKfurlPicker
                    )
                }
            }
        }
    }

    if (state.kfurlPickerOpen) {
        MapPickerDialog(
            title = "Select KFURL",
            tableDefinitions = state.kfurlTables,
            initialValue = state.kfurlSelectedDefinition,
            onSelected = vm::selectKfurlMap,
            onDismiss = vm::dismissKfurlPicker,
            subtitleProvider = { "@ 0x${it.zAxis.address.toString(16).uppercase()} \u00B7 ${it.zAxis.equation}" }
        )
    }

    state.activePickerRow?.let { row ->
        MapPickerDialog(
            title = "Select ${row.title}",
            tableDefinitions = state.tableDefinitions,
            initialValue = row.selectedDefinition,
            onSelected = vm::selectMapForActivePicker,
            onDismiss = vm::dismissMapPicker,
            recommendedPredicate = row.recommendedPredicate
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
    onSelect: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .testTag("config-map-row-$title"),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (isConfigured) Icons.Default.Check else Icons.Default.Close,
            contentDescription = if (isConfigured) "Configured" else "Not configured",
            tint = if (isConfigured) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$title:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(92.dp)
        )
        Text(
            text = selectedName,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).testTag("config-map-row-name-$title")
        )
        Text(
            text = selectedUnit,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(60.dp).testTag("config-map-row-unit-$title")
        )
        Button(
            onClick = onSelect,
            modifier = Modifier.padding(start = 8.dp).testTag("config-map-select-$title"),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text("Select Definition")
        }
    }
    if (reason != null) {
        ReasonText(reason, Modifier.testTag("config-map-row-reason-$title"))
    }
}

@Composable
private fun ReasonText(text: String, modifier: Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        modifier = modifier.fillMaxWidth().padding(start = 24.dp, bottom = 4.dp)
    )
}

@Composable
private fun LogHeadersSection(
    state: ConfigurationUiState,
    vm: ConfigurationViewModel,
    modifier: Modifier = Modifier
) {
    val subtitle = if (state.customizedHeaderCount == 0) "(using defaults)"
    else "(${state.customizedHeaderCount} customized)"

    Column(modifier = modifier) {
        Text(
            text = "Log Headers",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        if (state.usesAutoDetectedLogs) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Read from the DS1 log's own headers.",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        } else {
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = vm::toggleLogHeadersExpanded)
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (state.logHeadersExpanded) Icons.Default.KeyboardArrowUp
                            else Icons.Default.KeyboardArrowDown,
                            contentDescription = if (state.logHeadersExpanded) "Collapse" else "Expand",
                            modifier = Modifier.size(20.dp)
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AnimatedVisibility(visible = state.logHeadersExpanded) {
                        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                            for (header in Me7LogFileContract.Header.entries) {
                                LogHeaderRow(
                                    header = header,
                                    value = state.logHeaders[header] ?: header.defaultHeader,
                                    onValueChange = { vm.onLogHeaderChanged(header, it) }
                                )
                            }
                        }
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
    onValueChange: (String) -> Unit
) {
    val headerTooltip = when (header) {
        Me7LogFileContract.Header.START_TIME_HEADER -> "The CSV column header for the log start timestamp. Must match the exact string in your ME7Logger CSV file."
        Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER -> "The CSV column header for the per-row timestamp (elapsed time). Used to compute derivatives and filter transients."
        Me7LogFileContract.Header.RPM_COLUMN_HEADER -> "The CSV column header for engine RPM (nmot_w or similar). Required for all RPM-binned calculations."
        Me7LogFileContract.Header.STFT_COLUMN_HEADER -> "Short-Term Fuel Trim column header. Logged as fr_w in ME7Logger. Used in closed-loop MLHFM correction."
        Me7LogFileContract.Header.LTFT_COLUMN_HEADER -> "Long-Term Fuel Trim column header (frgob_w). Represents the learned O2 adaptation. Used in closed-loop correction."
        Me7LogFileContract.Header.MAF_VOLTAGE_HEADER -> "MAF sensor voltage column header (uhfm_w). Used for MLHFM open/closed-loop correction binning."
        Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER -> "MAF mass airflow in g/s (mshfm_w). Used in alpha-n diagnostics to compare against speed-density estimate."
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER -> "Throttle position / pedal angle column header (wdkba or similar). Used to filter WOT vs part-throttle samples."
        Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER -> "Lambda (O2) control active flag column header (b_lr). When 0 the ECU is in open-loop; when 1 it is in closed-loop fuel control."
        Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER -> "Requested lambda target column header (rl_w or lamsbg_w). Used to identify open-loop enrichment conditions."
        Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER -> "Injector pulse width column header (ti_b1). Used in injector duty-cycle calculations."
        Me7LogFileContract.Header.ENGINE_LOAD_HEADER -> "Engine load column header (rl_w). The primary load signal — compared against LDRXN target in the Optimizer."
        Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER -> "Wastegate duty cycle column header (ldtvm or pvdks_w). Used to detect turbo limits and boost control diagnostics."
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER -> "Barometric (ambient) pressure column header (pus_w). Used as the atmospheric reference in boost and VE calculations."
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER -> "Actual absolute manifold pressure column header (pvdks_w). The measured boost used in KFURL/KFPBRK diagnostics."
        Me7LogFileContract.Header.SELECTED_GEAR_HEADER -> "Selected gear column header. Used to filter log samples to specific gears for more consistent pull analysis."
        Me7LogFileContract.Header.WIDE_BAND_O2_HEADER -> "Wideband O2 / AFR sensor column header. The actual measured air-fuel ratio — required for open-loop MLHFM correction."
        Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER -> "Requested boost pressure column header (pssol_w). The ECU's boost target — compared against actual pressure in the Optimizer."
        Me7LogFileContract.Header.REQUESTED_LOAD_HEADER -> "Requested engine load column header (ldrxn_w). The ECU's load target — the primary setpoint for the Optimizer calibration loop."
        Me7LogFileContract.Header.ACTUAL_LOAD_HEADER -> "Actual measured engine load column header (rl_w). Compared against LDRXN target to assess calibration accuracy."
        Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER -> "Throttle model (alpha-n / speed-density) estimated airflow column header (msdk_w). Compared against mshfm_w to assess alpha-n calibration accuracy."
        Me7LogFileContract.Header.INTAKE_TEMPERATURE_HEADER -> "Intake air temperature column header (tans). Used for IAT-aware boost simulation and KFTARX limit detection."
        Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER -> "Max allowed boost pressure column header (pvdxs_w). Represents the KFLDHBN/BGRLMXS ceiling. Used to differentiate torque vs pressure limiting."
        Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER -> "Relative boost setpoint column header (plsolr_w). Optional — the Optimizer bins KFLDIMX by it; without it, by pssol_w minus pus_w."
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
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.width(180.dp)
        ) {
            Text(
                text = "${header.title}:",
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.width(4.dp))
            InfoTooltip(title = header.title, text = headerTooltip)
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun Hack5120Card(
    enabled: Boolean,
    binLabel: String?,
    detectedHint: String?,
    onToggle: (Boolean) -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("ME7 5120-Hack Mode", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "For 3–5 bar MAP sensors: the file stores half the pressure.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (binLabel != null) {
                        Text(
                            "This setting is for $binLabel. Each revision has its own.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("setup-5120-bin")
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    modifier = Modifier.testTag("setup-5120-toggle")
                )
            }
            if (detectedHint != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = detectedHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f).testTag("setup-5120-hint")
                    )
                    if (!enabled) {
                        TextButton(
                            onClick = { onToggle(true) },
                            modifier = Modifier.testTag("setup-5120-enable-hint")
                        ) {
                            Text("Enable 5120 Mode")
                        }
                    }
                }
            }
        }
    }
}
