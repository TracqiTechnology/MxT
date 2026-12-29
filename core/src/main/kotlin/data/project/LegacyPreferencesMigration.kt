package data.project

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.profile.ClosedLoopFuelingConfig
import data.profile.ConfigurationProfile
import data.profile.DualInjectionConfig
import data.profile.FuelTrimConfig
import data.profile.KfmiopConfig
import data.profile.KfvpdksdConfig
import data.profile.MapDefinitionRef
import data.profile.OpenLoopFuelingConfig
import data.profile.OptimizerConfig
import data.profile.PlsolConfig
import data.profile.PrimaryFuelingConfig
import data.profile.ProfileCatalog
import data.profile.WdkugdnConfig
import domain.model.fueltrim.FuelTrimSettings
import domain.port.CalibrationMapSlot
import java.io.File
import java.util.prefs.Preferences

/**
 * Self-contained, read-only v1/v2 `java.util.prefs` reader used strictly for first-start
 * [ProjectMigration] into [ProjectStore] (`car.json`).
 *
 * Imports ZERO legacy `*Preferences` singletons so those 55 singletons can be deleted cleanly
 * while preserving one-time desktop upgrades for existing users.
 */
object LegacyPreferencesMigration {

    data class LegacySnapshot(
        val workingBin: String?,
        val definitions: CarDefinitions,
        val family: EcuPlatform,
        val setup: CarSetup,
    )

    /** Default OS user preferences root passed into [readSnapshot] on desktop startup. */
    fun defaultUserRoot(): Preferences = Preferences.userRoot()

    private fun rootNodeOrNull(root: Preferences): Preferences? =
        runCatching { if (root.nodeExists("data/preferences")) root.node("data/preferences") else null }.getOrNull()

    private fun childOrNull(parent: Preferences?, name: String): Preferences? {
        if (parent == null) return null
        return runCatching { if (parent.nodeExists(name)) parent.node(name) else null }.getOrNull()
    }

    private fun nonEmptyPath(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it).absolutePath }

    private fun legacyFilePath(
        userRoot: Preferences,
        base: Preferences?,
        dottedNodeName: String,
        nestedNodeName: String,
        key: String,
    ): String? {
        val fromDotted = childOrNull(userRoot, dottedNodeName)?.get(key, "")
        val fromNested = childOrNull(base, nestedNodeName)?.get(key, "")
        return nonEmptyPath(fromDotted?.takeIf { it.isNotBlank() } ?: fromNested)
    }

    /** True when any legacy v1/v2 file path preference (BIN, XDF, KP, A2L, WinOLS CSV) is populated. */
    fun hasLegacyState(userRoot: Preferences = Preferences.userRoot()): Boolean {
        val base = rootNodeOrNull(userRoot)
        val paths = listOf(
            legacyFilePath(userRoot, base, "data.preferences.bin.BinFilePreferences", "bin", "file_path_key"),
            legacyFilePath(userRoot, base, "data.preferences.xdf.XdfFilePreferences", "xdf", "file_path_key"),
            legacyFilePath(userRoot, base, "data.preferences.kp.KpFilePreferences", "kp", "kp_file_path_key"),
            legacyFilePath(userRoot, base, "data.preferences.a2l.A2lFilePreferences", "a2l", "file_path_key"),
            legacyFilePath(userRoot, base, "data.preferences.csv.WinOlsCsvFilePreferences", "csv", "winols_csv_file_path_key"),
        )
        return paths.any { !it.isNullOrBlank() }
    }

    /**
     * Reads a complete read-only snapshot of legacy v1/v2 OS preferences, or `null` when no
     * legacy file paths exist. Never writes or modifies OS preferences.
     */
    fun readSnapshot(carName: String? = null, userRoot: Preferences = Preferences.userRoot()): LegacySnapshot? {
        if (!hasLegacyState(userRoot)) return null
        val base = rootNodeOrNull(userRoot)

        val binPath = legacyFilePath(userRoot, base, "data.preferences.bin.BinFilePreferences", "bin", "file_path_key")
        val xdfPath = legacyFilePath(userRoot, base, "data.preferences.xdf.XdfFilePreferences", "xdf", "file_path_key")
        val kpPath = legacyFilePath(userRoot, base, "data.preferences.kp.KpFilePreferences", "kp", "kp_file_path_key")
        val a2lPath = legacyFilePath(userRoot, base, "data.preferences.a2l.A2lFilePreferences", "a2l", "file_path_key")
        val csvPath = legacyFilePath(userRoot, base, "data.preferences.csv.WinOlsCsvFilePreferences", "csv", "winols_csv_file_path_key")

        val definitions = CarDefinitions(xdf = xdfPath, kp = kpPath, a2l = a2lPath, winOlsCsv = csvPath)
        val firstDef = listOfNotNull(xdfPath, kpPath, a2lPath, csvPath).firstOrNull()?.let(::File)
        val resolvedName = carName ?: (binPath?.let(::File) ?: firstDef)?.nameWithoutExtension?.ifBlank { null } ?: "My car"

        val platformName = childOrNull(base, "platform")?.get("ecu_platform", EcuPlatform.ME7.name) ?: EcuPlatform.ME7.name
        val family = EcuPlatform.entries.firstOrNull { it.name == platformName } ?: EcuPlatform.ME7

        // Read persisted map-slot assignments from data/preferences (MapPreference node)
        val maps = linkedMapOf<String, MapAssignment>()
        if (base != null) {
            for (slot in CalibrationMapSlot.entries) {
                val prefix = slot.storageKey.removeSuffix("_title_preference")
                val titleKey = slot.storageKey
                val descKey = "${prefix}_description_preference"
                val unitKey = "${prefix}_unit_preference"
                val t = base.get(titleKey, null)
                val d = base.get(descKey, null)
                val u = base.get(unitKey, null)
                if (t != null || d != null || u != null) {
                    maps[titleKey] = MapAssignment(t, d, u)
                }
            }
        }

        // Read KFZW multi-switch map assignments
        val kfzwSwitchMaps = mutableListOf<MapDefinitionRef>()
        val kfzwNode = childOrNull(base, "kfzw")
        val switchCount = kfzwNode?.getInt("kfzw_switch_count", 0) ?: 0
        if (base != null) {
            for (i in 0 until switchCount) {
                val t = base.get("kfzw_switch_${i}_title", "")
                val d = base.get("kfzw_switch_${i}_description", "")
                val u = base.get("kfzw_switch_${i}_unit", "")
                if (t.isNotEmpty() || d.isNotEmpty()) {
                    kfzwSwitchMaps += MapDefinitionRef(tableName = t, tableDescription = d, unit = u)
                }
            }
        }

        // Read numeric settings
        val pfNode = childOrNull(base, "primaryfueling")
        val pfCylinders = pfNode?.get("num_cylinders_preference", "6")?.toIntOrNull() ?: 6
        val pfRawDisplacement = pfNode?.get("displacement_preference", "2.6976")?.toDoubleOrNull() ?: 2.6976
        val primaryFueling = PrimaryFuelingConfig(
            airDensity = pfNode?.get("air_density_preference", "1.2929")?.toDoubleOrNull() ?: 1.2929,
            displacement = ProfileCatalog.totalDisplacement(pfRawDisplacement, pfCylinders),
            numCylinders = pfCylinders,
            stoichiometricAfr = pfNode?.get("stoichiometric_afr_preference", "14.7")?.toDoubleOrNull() ?: 14.7,
            gasolineGramsPerCcm = pfNode?.get("fuel_density_preference", "0.7")?.toDoubleOrNull() ?: 0.7,
            fuelInjectorSize = pfNode?.get("fuel_injector_size_preference", "349")?.toDoubleOrNull() ?: 349.0,
            e0Density = pfNode?.get("e0_density_preference", "0.755")?.toDoubleOrNull() ?: 0.755,
            e0Afr = pfNode?.get("e0_afr_preference", "14.7")?.toDoubleOrNull() ?: 14.7,
            e100Density = pfNode?.get("e100_density_preference", "0.789")?.toDoubleOrNull() ?: 0.789,
            e100Afr = pfNode?.get("e100_afr_preference", "9.0")?.toDoubleOrNull() ?: 9.0,
        )

        val plNode = childOrNull(base, "plsol")
        val plsol = PlsolConfig(
            barometricPressure = plNode?.get("barometric_pressure_preference", "1013")?.toDoubleOrNull() ?: 1013.0,
            intakeAirTemperature = plNode?.get("intake_air_temperature_preference", "20")?.toDoubleOrNull() ?: 20.0,
            kfurl = plNode?.get("kfurl_preference", "0.1037")?.toDoubleOrNull() ?: 0.1037,
            pbrints = plNode?.get("pbrints_preference", "0.0")?.toDoubleOrNull() ?: 0.0,
            displacement = plNode?.get("displacement_preference", "2.7")?.toDoubleOrNull() ?: 2.7,
            rpm = plNode?.get("rpm_preference", "6000")?.toIntOrNull() ?: 6000,
        )

        val iopNode = childOrNull(base, "kfmiop")
        val kfmiop = KfmiopConfig(
            maxMapPressure = iopNode?.get("max_map_pressure_preference", "2550")?.toDoubleOrNull() ?: 2550.0,
            maxBoostPressure = iopNode?.get("max_boost_pressure_preference", "2100")?.toDoubleOrNull() ?: 2100.0,
        )

        val vpdNode = childOrNull(base, "kfvpdksd")
        val kfvpdksd = KfvpdksdConfig(
            maxWastegateCrackingPressure = vpdNode?.get("max_wastegate_cracking_pressure_preference", "200")?.toDoubleOrNull() ?: 200.0,
        )

        val wdkNode = childOrNull(base, "wdkugdn")
        val wdkugdn = WdkugdnConfig(
            displacement = wdkNode?.get("displacement_preference", "2.7")?.toDoubleOrNull() ?: 2.7,
        )

        val clNode = childOrNull(base, "closedloopfueling")
        val closedLoop = ClosedLoopFuelingConfig(
            minThrottleAngle = clNode?.get("min_throttle_angle_preference", "0")?.toDoubleOrNull() ?: 0.0,
            minRpm = clNode?.get("min_rpm_preference", "0")?.toDoubleOrNull() ?: 0.0,
            maxDerivative = clNode?.get("max_derivative_preference", "50")?.toDoubleOrNull() ?: 50.0,
            mlofsKgH = clNode?.get("mlofs_kgh_preference", "0.0")?.toDoubleOrNull() ?: 0.0,
            useRobustEstimator = clNode?.getBoolean("use_robust_estimator_preference", false) ?: false,
        )

        val olNode = childOrNull(base, "openloopfueling")
        val openLoop = OpenLoopFuelingConfig(
            minThrottleAngle = olNode?.get("min_throttle_angle_preference", "80")?.toDoubleOrNull() ?: 80.0,
            minRpm = olNode?.get("min_rpm_preference", "2000")?.toDoubleOrNull() ?: 2000.0,
            minMe7Points = olNode?.get("min_me7_points_preference", "75")?.toIntOrNull() ?: 75,
            minAfrPoints = olNode?.get("min_afr_points_preference", "150")?.toIntOrNull() ?: 150,
            maxAfr = olNode?.get("max_afr_preference", "16")?.toDoubleOrNull() ?: 16.0,
            fuelInjectorSize = olNode?.get("open_loop_fuel_injector_size_preference", "349")?.toDoubleOrNull() ?: 349.0,
            gasolineGramsPerCcm = olNode?.get("fuel_density_open_loop_preference", "0.7")?.toDoubleOrNull() ?: 0.7,
            numFuelInjectors = olNode?.get("num_fuel_injectors_open_loop_preference", "6")?.toDoubleOrNull() ?: 6.0,
            stoichAfr = olNode?.get("open_loop_stoich_afr_preference", "14.7")?.toDoubleOrNull() ?: 14.7,
            transportLagMs = olNode?.get("open_loop_transport_lag_ms_preference", "0.0")?.toDoubleOrNull() ?: 0.0,
            mlofsKgH = olNode?.get("open_loop_mlofs_kgh_preference", "0.0")?.toDoubleOrNull() ?: 0.0,
            widebandMe75Mode = olNode?.getBoolean("open_loop_wideband_me75_preference", false) ?: false,
            cleanBinning = olNode?.getBoolean("open_loop_clean_binning_preference", false) ?: false,
            tvubDeadTimeMs = olNode?.get("open_loop_tvub_dead_time_ms_preference", "0.0")?.toDoubleOrNull() ?: 0.0,
        )

        val diNode = childOrNull(base, "dualinjection")
        val dualInjection = DualInjectionConfig(
            portInjectorFlowRateCcMin = diNode?.get("port_flow_rate", "145.0")?.toDoubleOrNull() ?: 145.0,
            portInjectorFuelPressureBar = diNode?.get("port_fuel_pressure", "4.0")?.toDoubleOrNull() ?: 4.0,
            portInjectorDeadTimeMs = diNode?.get("port_dead_time", "0.0")?.toDoubleOrNull() ?: 0.0,
            directInjectorFlowRateCcMin = diNode?.get("direct_flow_rate", "1077.0")?.toDoubleOrNull() ?: 1077.0,
            directInjectorFuelPressureBar = diNode?.get("direct_fuel_pressure", "240.0")?.toDoubleOrNull() ?: 240.0,
            directInjectorDeadTimeMs = diNode?.get("direct_dead_time", "0.0")?.toDoubleOrNull() ?: 0.0,
            portSharePercentDefault = diNode?.get("port_share_percent", "30.0")?.toDoubleOrNull() ?: 30.0,
            krkateAlreadyPressureCompensated = diNode?.getBoolean("krkate_already_pressure_compensated", false) ?: false,
            referencePortDifferentialPressureBar = diNode?.getDouble("reference_port_differential_pressure", 3.0) ?: 3.0,
            operatingManifoldPressureBarGauge = diNode?.getDouble("operating_manifold_pressure_gauge", 0.0) ?: 0.0,
            referenceDirectPressureBarAbsolute = diNode?.getDouble("reference_direct_pressure_absolute", 100.0) ?: 100.0,
            numPortInjectors = diNode?.get("num_port_injectors", "5")?.toIntOrNull() ?: 5,
            numDirectInjectors = diNode?.get("num_direct_injectors", "5")?.toIntOrNull() ?: 5,
        )

        val ftNode = childOrNull(base, "fueltrim")
        val ftDefaultLambda = FuelTrimSettings().maximumLambdaDeviation
        val ftSchema = ftNode?.getInt("schema_version", 0) ?: 0
        val rawLambdaDev = ftNode?.getDouble("maximum_lambda_deviation", ftDefaultLambda) ?: ftDefaultLambda
        val migratedLambdaDev = if (ftSchema < 1 && rawLambdaDev == 0.05) ftDefaultLambda else rawLambdaDev
        val fuelTrim = FuelTrimConfig(
            trimThresholdPercent = ftNode?.getDouble("trim_threshold_percent", 3.0) ?: 3.0,
            minimumSamples = ftNode?.getInt("minimum_samples", 3) ?: 3,
            outlierTolerancePercent = (ftNode?.getDouble("std_dev_limit_percent", 5.0) ?: 5.0)
                .takeIf { it.isFinite() && it > 0.0 } ?: 5.0,
            maximumRpmChangePerSecond = ftNode?.getDouble("maximum_rpm_change_per_second", 1000.0) ?: 1000.0,
            requireClosedLoopWhenAvailable = ftNode?.getBoolean("require_closed_loop", true) ?: true,
            maximumLambdaDeviation = migratedLambdaDev,
            includeWotWideband = ftNode?.getBoolean("include_wot_wideband", false) ?: false,
        )

        val optNode = childOrNull(base, "optimizer")
        val optimizer = OptimizerConfig(
            mapToleranceMbar = optNode?.getDouble("optimizer_map_tolerance_mbar", 30.0) ?: 30.0,
            ldrxnTarget = optNode?.getDouble("optimizer_ldrxn_target", 191.0) ?: 191.0,
            kfldimxOverheadPercent = optNode?.getDouble("optimizer_kfldimx_overhead_pct", 8.0) ?: 8.0,
            minThrottleAngle = optNode?.getDouble("optimizer_min_throttle_angle", 80.0) ?: 80.0,
            kfurl = optNode?.getDouble("optimizer_kfurl", 0.106) ?: 0.106,
        )

        // Read ME7 & MED17 log headers (handling pre-split shared node without mutating OS prefs!)
        val lhNode = childOrNull(base, "logheaderdefinition")
        val med17LhNode = lhNode?.let { childOrNull(it, "med17") }
        val splitDone = med17LhNode?.getBoolean("splitFromSharedNode", false) ?: false

        val me7Defaults = Me7LogFileContract.Header.entries.associate { it.name to it.defaultHeader }
        val med17Defaults = Med17LogFileContract.Header.entries.associate { it.name to it.defaultHeader }

        val me7LogHeaders = linkedMapOf<String, String>()
        for (h in Me7LogFileContract.Header.entries) {
            val raw = lhNode?.get(h.name, null)
            val resolved = when {
                raw == null -> h.defaultHeader
                !splitDone && med17Defaults[h.name] != null && raw == med17Defaults[h.name] && raw != h.defaultHeader ->
                    h.defaultHeader
                else -> raw
            }
            me7LogHeaders[h.name] = resolved
        }

        val med17LogHeaders = linkedMapOf<String, String>()
        for (h in Med17LogFileContract.Header.entries) {
            val fromChild = med17LhNode?.get(h.name, null)
            val resolved = when {
                fromChild != null -> fromChild
                !splitDone && lhNode != null -> {
                    val fromShared = lhNode.get(h.name, null)
                    when {
                        fromShared == null -> h.defaultHeader
                        me7Defaults[h.name] == null -> fromShared
                        fromShared == me7Defaults[h.name] && fromShared != h.defaultHeader -> h.defaultHeader
                        else -> fromShared
                    }
                }
                else -> h.defaultHeader
            }
            med17LogHeaders[h.name] = resolved
        }

        val settingsProfile = ConfigurationProfile(
            name = resolvedName,
            description = "",
            ecuPlatform = family.name,
            ecuPartNumbers = emptyList(),
            mapDefinitions = emptyMap(),
            primaryFueling = primaryFueling,
            plsol = plsol,
            kfmiop = kfmiop,
            kfvpdksd = kfvpdksd,
            wdkugdn = wdkugdn,
            closedLoopFueling = closedLoop,
            openLoopFueling = openLoop,
            dualInjection = dualInjection,
            fuelTrim = fuelTrim,
            optimizer = optimizer,
            logHeaders = me7LogHeaders,
            med17LogHeaders = med17LogHeaders,
            multiMapDefinitions = emptyMap(),
        )

        return LegacySnapshot(
            workingBin = binPath,
            definitions = definitions,
            family = family,
            setup = CarSetup(
                maps = maps,
                kfzwSwitchMaps = kfzwSwitchMaps,
                settings = settingsProfile,
            ),
        )
    }
}
