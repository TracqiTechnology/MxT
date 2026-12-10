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
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.MapPreference
import data.preferences.MapPreferenceManager
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.filechooser.BinFileChooserPreferences
import data.preferences.filechooser.XdfFileChooserPreferences
import data.preferences.xdf.XdfFilePreferences
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldiopu.KfldioPuPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kffwtbr.KffwtbrPreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.preferences.kfpbrknw.KfpbrknwPreferences
import data.preferences.kfprg.KfprgPreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.preferences.kfwdkmsn.KfwdkmsnPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfurl.KfurlPreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import domain.model.optimizer.KfurlSolver
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.kp.KpFileChooserPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.rkw.RkwPreferences
import data.preferences.tvub.TvubPfiPreferences
import data.preferences.wdkugdn.WdkugdnPreferences
import data.profile.MapDefinitionRef
import data.profile.ProfileManager
import data.project.Car
import data.project.CurrentProject
import domain.model.fueltrim.FuelTrimAnalyzer
import kotlinx.coroutines.flow.onSubscription
import ui.components.rememberTableDefinitions
import ui.components.LocalFileChooser
import ui.components.MapPickerDialog
import ui.components.InfoTooltip
import ui.navigation.NavigationState
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

private data class MapDefinitionEntry(
    val title: String,
    val preference: MapPreference,
    val platforms: Set<EcuPlatform> = EcuPlatform.entries.toSet(),
    val recommendedPredicate: ((TableDefinition) -> Boolean)? = null
)

private val allMapDefinitions = listOf(
    // ME7 + MED9 — single injector constant (MED9 uses KRKATE, resolved via profile)
    MapDefinitionEntry("KRKTE", KrktePreferences, platforms = setOf(EcuPlatform.ME7, EcuPlatform.MED9)),
    MapDefinitionEntry("MLHFM", MlhfmPreferences, platforms = setOf(EcuPlatform.ME7)),
    // MED17-only (dual injection)
    MapDefinitionEntry("KRKTE (Port)", KrktePfiPreferences, platforms = setOf(EcuPlatform.MED17)),
    MapDefinitionEntry("KRKTE (Direct)", KrkteGdiPreferences, platforms = setOf(EcuPlatform.MED17)),
    MapDefinitionEntry("TVUB (Port)", TvubPfiPreferences, platforms = setOf(EcuPlatform.MED17)),
    // Shared — torque/load/ignition/boost
    MapDefinitionEntry("KFMIOP", KfmiopPreferences),
    MapDefinitionEntry("KFMIRL", KfmirlPreferences),
    MapDefinitionEntry("KFZWOP", KfzwopPreferences),
    MapDefinitionEntry("KFZW", KfzwPreferences),
    // ME7 + MED9 — boost transition & throttle body (not in MED17 Funktionsrahmen)
    MapDefinitionEntry("KFVPDKSD", KfvpdksdPreferences, platforms = setOf(EcuPlatform.ME7, EcuPlatform.MED9)),
    MapDefinitionEntry("WDKUGDN", WdkugdnPreferences, platforms = setOf(EcuPlatform.ME7, EcuPlatform.MED9)),
    MapDefinitionEntry("KFWDKMSN", KfwdkmsnPreferences, platforms = setOf(EcuPlatform.ME7, EcuPlatform.MED9)),
    // Shared — boost PID linearization
    MapDefinitionEntry("KFLDRL", KfldrlPreferences),
    MapDefinitionEntry("KFLDIMX", KfldimxPreferences),
    // ME7-only — VE model maps (residual gas / combustion pressure correction).
    // These maps do not exist in MED9.1; MED9.1 firmware uses a different VE model.
    MapDefinitionEntry("KFPBRK", KfpbrkPreferences, platforms = setOf(EcuPlatform.ME7)),
    MapDefinitionEntry("KFPBRKNW", KfpbrknwPreferences, platforms = setOf(EcuPlatform.ME7)),
    MapDefinitionEntry("KFPRG", KfprgPreferences, platforms = setOf(EcuPlatform.ME7)),
    // v4: Environmental correction maps
    MapDefinitionEntry("KFLDIOPU", KfldioPuPreferences),
    // Charge temperature blending factor — different map name in ME7 vs MED9.1.
    MapDefinitionEntry("KFFWTBR", KffwtbrPreferences, platforms = setOf(EcuPlatform.ME7)),
    MapDefinitionEntry("KFWTBR", KffwtbrPreferences, platforms = setOf(EcuPlatform.MED9)),
    // v4: PID gain maps
    MapDefinitionEntry("KFLDRQ0", Kfldrq0Preferences),
    MapDefinitionEntry("KFLDRQ1", Kfldrq1Preferences),
    MapDefinitionEntry("KFLDRQ2", Kfldrq2Preferences),
    // MED17-only — fuel trim correction map (prefer map-switch variants on DS1 tunes)
    MapDefinitionEntry(
        title = "rk_w (Fuel Trim)",
        preference = RkwPreferences,
        platforms = setOf(EcuPlatform.MED17),
        recommendedPredicate = { def ->
            FuelTrimAnalyzer.isRkwTable(def.tableDescription) &&
                FuelTrimAnalyzer.isMapSwitchTable(def.tableDescription)
        }
    ),
)

/** Returns map definitions filtered for the active platform. */
private fun mapDefinitionsForPlatform(platform: EcuPlatform): List<MapDefinitionEntry> =
    allMapDefinitions.filter { platform in it.platforms }

/** How many map slots Setup offers for [family]. */
internal fun mapSlotsForFamily(family: EcuPlatform): Int = mapDefinitionsForPlatform(family).size

/** How many of [car]'s family's map slots its record assigns. */
internal fun assignedMapSlots(car: data.project.Car): Int =
    mapDefinitionsForPlatform(car.family).count { car.setup.maps[it.preference.id]?.assigned == true }

private val defaultHeaderValues = mapOf(
    Me7LogFileContract.Header.START_TIME_HEADER to Me7LogFileContract.START_TIME_LABEL,
    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to Me7LogFileContract.TIME_COLUMN_LABEL,
    Me7LogFileContract.Header.RPM_COLUMN_HEADER to Me7LogFileContract.RPM_COLUMN_LABEL,
    Me7LogFileContract.Header.STFT_COLUMN_HEADER to Me7LogFileContract.STFT_COLUMN_LABEL,
    Me7LogFileContract.Header.LTFT_COLUMN_HEADER to Me7LogFileContract.LTFT_COLUMN_LABEL,
    Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to Me7LogFileContract.MAF_VOLTAGE_LABEL,
    Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to Me7LogFileContract.MAF_GRAMS_PER_SECOND_LABEL,
    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to Me7LogFileContract.THROTTLE_PLATE_ANGLE_LABEL,
    Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to Me7LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL,
    Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to Me7LogFileContract.REQUESTED_LAMBDA_LABEL,
    Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to Me7LogFileContract.FUEL_INJECTOR_ON_TIME_LABEL,
    Me7LogFileContract.Header.ENGINE_LOAD_HEADER to Me7LogFileContract.ENGINE_LOAD_LABEL,
    Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to Me7LogFileContract.WASTEGATE_DUTY_CYCLE_LABEL,
    Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to Me7LogFileContract.BAROMETRIC_PRESSURE_LABEL,
    Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to Me7LogFileContract.ABSOLUTE_BOOST_PRESSURE_ACTUAL_LABEL,
    Me7LogFileContract.Header.SELECTED_GEAR_HEADER to Me7LogFileContract.SELECTED_GEAR_LABEL,
    Me7LogFileContract.Header.WIDE_BAND_O2_HEADER to Me7LogFileContract.WIDE_BAND_O2_LABEL,
    Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to Me7LogFileContract.REQUESTED_PRESSURE_LABEL,
    Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to Me7LogFileContract.REQUESTED_LOAD_LABEL,
    Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to Me7LogFileContract.ACTUAL_LOAD_LABEL,
    Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER to Me7LogFileContract.INTAKE_CAM_ANGLE_LABEL,
)

@Composable
fun ConfigurationScreen(
    navState: NavigationState,
    trailingContent: (@Composable ColumnScope.() -> Unit)? = null
) {
    val scrollState = rememberScrollState()

    val xdfFile by XdfFilePreferences.file.collectAsState()
    val binFile by BinFilePreferences.file.collectAsState()
    val a2lFile by A2lFilePreferences.file.collectAsState()
    val kpFile by KpFilePreferences.file.collectAsState()

    val xdfLoaded = xdfFile.exists() && xdfFile.isFile
    val binLoaded = binFile.exists() && binFile.isFile
    val a2lLoaded = a2lFile.exists() && a2lFile.isFile
    val kpLoaded = kpFile.exists() && kpFile.isFile
    val filesLoaded = binLoaded && (xdfLoaded || a2lLoaded || kpLoaded)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(scrollState)
    ) {
        VinField()
        FileLoadSection(xdfFile, xdfLoaded, binFile, binLoaded, a2lFile, a2lLoaded, kpFile, kpLoaded)

        // Show XDF parse error if present
        val xdfParseError by XdfParser.parseError.collectAsState()
        xdfParseError?.let { error ->
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "⚠ XDF parse error: $error",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        // Show A2L parse error if present
        val a2lParseError by A2lCalibrationParser.parseError.collectAsState()
        a2lParseError?.let { error ->
            Spacer(modifier = Modifier.height(8.dp))
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "⚠ A2L parse error: $error",
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (!filesLoaded) {
            FilesNotLoadedPlaceholder()
        } else {
            // Auto-apply the matching default profile when both files are loaded
            // and no map definitions have been configured yet.
            AutoApplyProfile(navState = navState)

            QuickSetupSection(navState = navState)

            Spacer(modifier = Modifier.height(16.dp))

            ManualConfigDivider()

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                MapDefinitionsSection(navState = navState, modifier = Modifier.weight(1f))
                LogHeadersSection(navState = navState, modifier = Modifier.weight(1f))
            }

            if (trailingContent != null) {
                Spacer(modifier = Modifier.height(24.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(16.dp))
                trailingContent()
            }
        }
    }
}

@Composable
private fun FileLoadSection(
    xdfFile: File, xdfLoaded: Boolean,
    binFile: File, binLoaded: Boolean,
    a2lFile: File, a2lLoaded: Boolean,
    kpFile: File, kpLoaded: Boolean
) {
    val a2lCharCount by A2lCalibrationParser.characteristicCount.collectAsState()
    val fileChooser = LocalFileChooser.current

    /** Asks for a file ending in [extension], starting in [lastDirectory]; null when the user cancels. */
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

    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        FileCard(
            kind = "xdf",
            label = "XDF Definition File",
            fileName = if (xdfLoaded) xdfFile.name else "Not loaded",
            isLoaded = xdfLoaded,
            onOpen = {
                pick("Select XDF File", ".xdf", XdfFileChooserPreferences.lastDirectory)?.let { selected ->
                    MapPreferenceManager.clear()
                    XdfFilePreferences.setFile(selected)
                    XdfFileChooserPreferences.lastDirectory = selected.parent
                }
            },
            modifier = Modifier.weight(1f)
        )

        FileCard(
            kind = "bin",
            label = "BIN ECU File",
            fileName = if (binLoaded) binFile.name else "Not loaded",
            isLoaded = binLoaded,
            onOpen = {
                pick("Open Bin File", ".bin", BinFileChooserPreferences.lastDirectory)?.let { selected ->
                    BinFilePreferences.setFile(selected)
                    BinFileChooserPreferences.lastDirectory = selected.parent
                }
            },
            modifier = Modifier.weight(1f)
        )

        // A2L as an alternative map definition source (MED9: use instead of or alongside XDF)
        FileCard(
            kind = "a2l",
            label = "A2L Calibration File (MED9)",
            fileName = when {
                a2lLoaded && a2lCharCount > 0 -> "${a2lFile.name}  ($a2lCharCount maps)"
                a2lLoaded -> a2lFile.name
                else -> "Optional \u2014 use without XDF"
            },
            isLoaded = a2lLoaded,
            onOpen = {
                pick("Select A2L File", ".a2l", XdfFileChooserPreferences.lastDirectory)?.let { selected ->
                    A2lFilePreferences.setFile(selected)
                    XdfFileChooserPreferences.lastDirectory = selected.parent
                }
            },
            modifier = Modifier.weight(1f)
        )

        // A WinOLS KP: definitions on its own, or filling the gaps of an XDF.
        FileCard(
            kind = "kp",
            label = "WinOLS KP File",
            fileName = if (kpLoaded) kpFile.name else "Optional \u2014 use without XDF",
            isLoaded = kpLoaded,
            onOpen = {
                pick("Open WinOLS KP File", ".kp", KpFileChooserPreferences.lastDirectory)?.let { selected ->
                    MapPreferenceManager.clear()
                    KpFilePreferences.setFile(selected)
                    KpFileChooserPreferences.lastDirectory = selected.parent
                }
            },
            modifier = Modifier.weight(1f)
        )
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
 * Automatically applies the matching default profile when both XDF and BIN
 * are loaded (mapList is non-empty) and no map definitions are configured yet.
 * Fires at most once per composition lifecycle — switching files or platform
 * resets the guard via the key parameters.
 */
@Composable
private fun AutoApplyProfile(navState: NavigationState) {
    val mapList by BinParser.mapList.collectAsState()
    val allDefaultProfiles by ProfileManager.defaultProfiles.collectAsState()
    val platform = navState.ecuPlatform

    val allUserProfiles by ProfileManager.userProfiles.collectAsState()
    val car by CurrentProject.car.collectAsState()
    val profileName = car?.profileName

    // The profile the car recorded; a car with none recorded (migrated or adopted) keeps today's
    // behaviour: the first bundled profile of its platform. "No profile" applies nothing.
    val profileToApply = remember(allDefaultProfiles, allUserProfiles, platform, profileName) {
        when (profileName) {
            null -> allDefaultProfiles.firstOrNull { it.ecuPlatform == platform.name }
            Car.NO_PROFILE -> null
            else -> (allDefaultProfiles + allUserProfiles)
                .firstOrNull { it.name == profileName && it.ecuPlatform == platform.name }
        }
    }
    val mapDefinitions = remember(platform) { mapDefinitionsForPlatform(platform) }

    LaunchedEffect(mapList, profileToApply) {
        if (mapList.isEmpty()) return@LaunchedEffect
        val profile = profileToApply ?: return@LaunchedEffect

        // Only auto-apply when no maps are currently configured
        val configuredCount = mapDefinitions.count { it.preference.getSelectedMap() != null }
        if (configuredCount > 0) return@LaunchedEffect

        ProfileManager.applyProfile(profile)
        CurrentProject.captureNow()
    }
}

@Composable
private fun QuickSetupSection(navState: NavigationState) {
    val allDefaultProfiles by ProfileManager.defaultProfiles.collectAsState()
    val allUserProfiles by ProfileManager.userProfiles.collectAsState()
    var statusMessage by remember { mutableStateOf<String?>(null) }

    // Filter profiles to current platform only
    val currentPlatform = navState.ecuPlatform.name
    val defaultsForPlatform = remember(allDefaultProfiles, currentPlatform) {
        allDefaultProfiles.filter { it.ecuPlatform == currentPlatform }
    }
    val usersForPlatform = remember(allUserProfiles, currentPlatform) {
        allUserProfiles.filter { it.ecuPlatform == currentPlatform }
    }

    /**
     * Applies a profile to the car. A profile of another ECU family is refused with the reason: the
     * car carries its ECU, so a profile can no longer switch the platform. Returns the reason, or null.
     */
    fun applyToCar(profile: data.profile.ConfigurationProfile): String? = CurrentProject.applyProfile(profile)

    Column {
        Text(
            text = "Quick Setup",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = "Apply a preset profile to configure all map definitions and log headers at once.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                for (profile in defaultsForPlatform) {
                    ProfileRow(profile = profile, onApply = {
                        statusMessage = applyToCar(profile) ?: "Applied profile: ${profile.name}"
                    })
                }
                for (profile in usersForPlatform) {
                    ProfileRow(profile = profile, onApply = {
                        statusMessage = applyToCar(profile) ?: "Applied profile: ${profile.name}"
                    })
                }

                if (defaultsForPlatform.isEmpty() && usersForPlatform.isEmpty()) {
                    Text(
                        text = "No bundled profiles for ${currentPlatform}. Load a custom profile below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = {
                        val dialog = FileDialog(null as Frame?, "Load Profile", FileDialog.LOAD)
                        dialog.setFilenameFilter { _, name -> name.endsWith(".mxtprofile.json", ignoreCase = true) }
                        dialog.isVisible = true
                        val dir = dialog.directory
                        val file = dialog.file
                        if (dir != null && file != null) {
                            runCatching {
                                val profile = ProfileManager.loadFromFile(File(dir, file))
                                val refusal = applyToCar(profile)
                                if (refusal == null) ProfileManager.addUserProfile(profile)
                                statusMessage = refusal ?: "Loaded and applied profile: ${profile.name}"
                            }.onFailure {
                                statusMessage = "Failed to load profile: ${it.message}"
                            }
                        }
                    }) {
                        Text("Load Profile\u2026")
                    }

                    OutlinedButton(onClick = {
                        SwingUtilities.invokeLater {
                            val name = JOptionPane.showInputDialog(
                                null,
                                "Profile name:",
                                "Save Profile",
                                JOptionPane.PLAIN_MESSAGE
                            )
                            if (name != null && name.isNotBlank()) {
                                val dialog = FileDialog(null as Frame?, "Save Profile", FileDialog.SAVE)
                                dialog.file = "${name.replace(Regex("[^a-zA-Z0-9_ -]"), "")}.mxtprofile.json"
                                dialog.isVisible = true
                                val dir = dialog.directory
                                val fileName = dialog.file
                                if (dir != null && fileName != null) {
                                    runCatching {
                                        val profile = ProfileManager.exportCurrentProfile(name)
                                        val targetFile = File(dir, fileName)
                                        ProfileManager.saveToFile(profile, targetFile)
                                        statusMessage = "Saved profile: $name"
                                    }.onFailure {
                                        statusMessage = "Failed to save profile: ${it.message}"
                                    }
                                }
                            }
                        }
                    }) {
                        Text("Save Current as Profile\u2026")
                    }
                }

                if (statusMessage != null) {
                    Text(
                        text = statusMessage!!,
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
private fun ProfileRow(profile: data.profile.ConfigurationProfile, onApply: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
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
private fun MapDefinitionsSection(navState: NavigationState, modifier: Modifier = Modifier) {
    val tableDefinitions = rememberTableDefinitions()
    val mapList by BinParser.mapList.collectAsState()
    val platform = navState.ecuPlatform
    val mapDefinitions = remember(platform) { mapDefinitionsForPlatform(platform) }

    // What the last applied profile named and the loaded definitions do not have. A reference
    // is only reported while that is still so for the definitions loaded now.
    val unresolved by ProfileManager.unresolvedRefs.collectAsState()
    fun isMissing(ref: MapDefinitionRef) =
        tableDefinitions.isNotEmpty() && ProfileManager.resolveMapRef(ref, tableDefinitions) == null
    val missingMaps = remember(unresolved, tableDefinitions) { unresolved.maps.filterValues(::isMissing) }
    val missingSwitchMaps = remember(unresolved, tableDefinitions) {
        unresolved.kfzwSwitch.filter(::isMissing).map { it.tableName }
    }

    var pickerDialogEntry by remember { mutableStateOf<MapDefinitionEntry?>(null) }
    var kfurlPickerOpen by remember { mutableStateOf(false) }

    // Force recomposition when maps change by collecting mapChanged for each preference
    var version by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        KfzwSwitchMapPreferences.switchMapsChanged.onSubscription { version++ }.collect { version++ }
    }
    LaunchedEffect(Unit) {
        KfurlPreferences.mapChanged.onSubscription { version++ }.collect { version++ }
    }

    // KFURL has no row of its own: the Optimizer reads the one table a definition file holds. A file with two
    // (the 551M XDF's, at one address) needs the car's setup to name one, so Setup offers the choice then.
    val kfurlTables = remember(mapList, platform) {
        if (platform == EcuPlatform.MED17) emptyList() else KfurlSolver.kfurlCandidates(mapList).map { it.first }
    }

    for (entry in mapDefinitions) {
        LaunchedEffect(entry.preference) {
            // mapChanged does not replay, and AutoApplyProfile above can apply a profile before
            // this subscribes (the BIN list is still the one from before the files were
            // reopened), so read the selection once more on subscribing.
            entry.preference.mapChanged.onSubscription { version++ }.collect {
                version++
            }
        }
    }

    val configuredCount = remember(version, tableDefinitions, mapList) {
        mapDefinitions.count { it.preference.getSelectedMap() != null }
    }

    Column(modifier = modifier) {
        Text(
            text = "Map Definitions ($configuredCount of ${mapDefinitions.size} configured)",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 12.dp).testTag("config-map-count")
        )

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                // Read version to trigger recomposition
                @Suppress("UNUSED_EXPRESSION")
                version

                for (entry in mapDefinitions) {
                    val selectedMap = remember(version, tableDefinitions, mapList) {
                        entry.preference.getSelectedMap()
                    }
                    val isConfigured = selectedMap != null
                    val selectedName = selectedMap?.first?.tableName ?: "Undefined"
                    val selectedUnit = selectedMap?.first?.zAxis?.unit ?: "-"

                    MapDefinitionRow(
                        title = entry.title,
                        isConfigured = isConfigured,
                        selectedName = selectedName,
                        selectedUnit = selectedUnit,
                        reason = missingMaps[entry.preference]?.takeUnless { isConfigured }?.let { ref ->
                            "The profile names \"${ref.tableName}\". This definition file has no such table: " +
                                "select the ${entry.title} map yourself."
                        },
                        onSelect = { pickerDialogEntry = entry }
                    )
                    // The switch maps have no row of their own: they are reported under KFZW's.
                    if (entry.preference == KfzwPreferences && missingSwitchMaps.isNotEmpty()) {
                        val heldSwitchMaps = remember(version, tableDefinitions, mapList) {
                            KfzwSwitchMapPreferences.getAllSelectedMaps().mapNotNull { it.second?.first?.tableName }
                        }
                        if (missingSwitchMaps.none { it in heldSwitchMaps }) {
                            ReasonText(
                                text = "This definition file has no table for these KFZW switch maps the profile names: " +
                                    missingSwitchMaps.joinToString { "\"$it\"" } + ". They are not set.",
                                modifier = Modifier.testTag("config-map-switch-reason")
                            )
                        }
                    }
                }

                if (kfurlTables.size > 1) {
                    val selectedKfurl = remember(version, tableDefinitions, mapList) { KfurlPreferences.getSelectedMap() }
                    MapDefinitionRow(
                        title = "KFURL",
                        isConfigured = selectedKfurl != null,
                        selectedName = selectedKfurl?.first?.tableName ?: "Undefined",
                        selectedUnit = selectedKfurl?.first?.zAxis?.unit ?: "-",
                        reason = if (selectedKfurl == null) {
                            "This definition file holds KFURL ${kfurlTables.size} times: select the table this BIN uses. " +
                                "Until then the Optimizer does not suggest KFPBRK."
                        } else null,
                        onSelect = { kfurlPickerOpen = true }
                    )
                }
            }
        }
    }

    if (kfurlPickerOpen) {
        val current = remember { KfurlPreferences.getSelectedMap()?.first }
        MapPickerDialog(
            title = "Select KFURL",
            tableDefinitions = kfurlTables,
            initialValue = current,
            onSelected = { KfurlPreferences.setSelectedMap(it) },
            onDismiss = { kfurlPickerOpen = false },
            // The tables of one file can share a title and an address: the scale tells them apart.
            subtitleProvider = { "@ 0x${it.zAxis.address.toString(16).uppercase()} \u00B7 ${it.zAxis.equation}" }
        )
    }

    if (pickerDialogEntry != null) {
        val entry = pickerDialogEntry!!
        val currentSelection = remember { entry.preference.getSelectedMap()?.first }

        MapPickerDialog(
            title = "Select ${entry.title}",
            tableDefinitions = tableDefinitions,
            initialValue = currentSelection,
            onSelected = { tableDefinition ->
                entry.preference.setSelectedMap(tableDefinition)
            },
            onDismiss = { pickerDialogEntry = null },
            recommendedPredicate = entry.recommendedPredicate
        )
    }
}

@Composable
private fun MapDefinitionRow(
    title: String,
    isConfigured: Boolean,
    selectedName: String,
    selectedUnit: String,
    /** Why the applied profile left this slot empty, if it did. */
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
private fun LogHeadersSection(navState: NavigationState, modifier: Modifier = Modifier) {
    val isMed17 = navState.ecuPlatform == EcuPlatform.MED17
    var expanded by remember { mutableStateOf(false) }
    var headerVersion by remember { mutableStateOf(0) }

    val customizedCount = remember(headerVersion) {
        Me7LogFileContract.Header.entries.count { header ->
            LogHeaderPreference.getHeader(header) != defaultHeaderValues[header]
        }
    }

    val subtitle = if (customizedCount == 0) "(using defaults)" else "($customizedCount customized)"

    Column(modifier = modifier) {
        Text(
            text = "Log Headers",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        if (isMed17) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Dyno Spectrum (DS1) logs are auto-detected — signal names are matched " +
                        "automatically from CSV headers. No manual log header configuration is needed.",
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
                            .clickable { expanded = !expanded }
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (expanded) Icons.Default.KeyboardArrowUp
                                         else Icons.Default.KeyboardArrowDown,
                            contentDescription = if (expanded) "Collapse" else "Expand",
                            modifier = Modifier.size(20.dp)
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    AnimatedVisibility(visible = expanded) {
                        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                            for (header in Me7LogFileContract.Header.entries) {
                                LogHeaderRow(header) { headerVersion++ }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogHeaderRow(header: Me7LogFileContract.Header, onChanged: () -> Unit) {
    var headerValue by remember {
        mutableStateOf(LogHeaderPreference.getHeader(header))
    }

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
            value = headerValue,
            onValueChange = { newValue ->
                headerValue = newValue
                LogHeaderPreference.setHeader(header, newValue)
                onChanged()
            },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).height(48.dp)
        )
    }
}

/** The open car's VIN: what is typed is kept as it is typed, the record keeps it trimmed and upper-case. */
@Composable
private fun VinField() {
    val car by CurrentProject.car.collectAsState()
    val open = car ?: return
    var text by remember(open.id) { mutableStateOf(open.vin.orEmpty()) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; CurrentProject.setVin(it) },
        label = { Text("VIN") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("setup-vin"),
    )
}
