package data.project

import data.logs.LogDateRange
import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.profile.ProfileCatalog
import domain.model.presets.EnginePresets
import domain.model.CalibrationDefaults
import domain.model.logplotter.VehicleDynoProfile
import domain.model.med17.switches.Med17FuelSwitchSelection
import domain.model.med17.switches.Med17FuelTrimFactors
import domain.model.presets.InjectorPresets
import ecu.api.CalibrationStrategy
import kotlinx.serialization.Serializable
import java.io.File

/** A person whose cars the user works on ("You" is one). */
@Serializable
data class Customer(
    /** UUID; never derived from the name. */
    val id: String,
    val name: String,
    /** Only when the user entered one. */
    val email: String? = null,
    /** ISO-8601 instant. */
    val createdAt: String,
)

/** The definition files a car was set up with: absolute paths, in place (not copied). */
@Serializable
data class CarDefinitions(
    val xdf: String? = null,
    val kp: String? = null,
    val a2l: String? = null,
    val winOlsCsv: String? = null,
) {
    /** True when any map-definition source (XDF, KP, A2L or WinOLS CSV) is recorded. */
    val hasDefinitionSource: Boolean get() = xdf != null || kp != null || a2l != null || winOlsCsv != null

    /** Display name of the primary definition file (XDF, else KP, A2L, or WinOLS CSV). */
    val primaryFileName: String?
        get() = (xdf ?: kp ?: a2l ?: winOlsCsv)?.let { java.io.File(it).name }

    /** Normalized copy for deduplication across revisions (blank paths cleared, paths normalized). */
    fun normalized(): CarDefinitions {
        fun norm(p: String?): String? = p?.trim()?.takeIf { it.isNotEmpty() }?.let { java.io.File(it).absolutePath }
        return CarDefinitions(xdf = norm(xdf), kp = norm(kp), a2l = norm(a2l), winOlsCsv = norm(winOlsCsv))
    }
}

/**
 * One registered definition set on a car: stored by reference once (never duplicated per revision)
 * and selected by revisions via [id]. Carries its own map-slot assignments so each definition file
 * (e.g. 8-bit KFZW vs 16-bit KFZW) is configured once.
 */
@Serializable
data class DefinitionEntry(
    val id: String,
    val name: String,
    val definitions: CarDefinitions = CarDefinitions(),
    val maps: Map<String, MapAssignment> = emptyMap(),
    val kfzwSwitchMaps: List<MapDefinitionRef> = emptyList(),
) {
    val displayName: String get() = name.trim().ifEmpty { definitions.primaryFileName ?: "No definition" }
}

/** One map slot's assignment: the (title, description, unit) triple a [data.preferences.MapPreference] stores. */
@Serializable
data class MapAssignment(val title: String?, val description: String?, val unit: String?) {
    /** True when the slot names a table (the same test MapPreference applies when it resolves a slot). */
    val assigned: Boolean get() = !title.isNullOrEmpty() || !description.isNullOrEmpty()
}

/** A MAP sensor by its two datasheet points: volts and absolute hPa. */
@Serializable
data class MapSensorPoints(val v1: Double, val p1Hpa: Double, val v2: Double, val p2Hpa: Double)

/**
 * ME7 `DSLGRAD` and `DSLOFS` typed over what the points give, each null while nothing is typed over it. They are the
 * sensor's own hPa/V and hPa, as a stock BIN keeps them; a 5120 BIN holds half.
 */
@Serializable
data class MapSensorConstants(val dslgradHpaPerV: Double? = null, val dslofsHpa: Double? = null)

/** Two different injector sizes a car from before [CarHardware] held: the tuner says which one is fitted. */
@Serializable
data class LegacyInjectorConflict(val primaryCcMin: Double, val openLoopCcMin: Double)

/**
 * What is bolted to the car. Every value is null until someone says what is fitted: a default the app
 * calculates with is never recorded here. Calculator pages and Setup edit these same values.
 */
@Serializable
data class CarHardware(
    val injectorCcMin: Double? = null,
    /** MED17 port injectors, at 3 bar. */
    val portCcMinAt3Bar: Double? = null,
    /** MED17 direct injectors, at the 100 bar KRKATE_GDI is calibrated at. */
    val directCcMinAt100Bar: Double? = null,
    val mafHousingMm: Double? = null,
    /** MED17 pressure sensors' range in bar absolute, both sensors. */
    val pressureSensorsBar: Int? = null,
    val mapSensor: MapSensorPoints? = null,
    /** Only while unresolved; [injectorCcMin] is null then. */
    val legacyInjectorConflict: LegacyInjectorConflict? = null,
    /** Physical ME7 MAP sensor range in mbar absolute. */
    val mapSensorRangeMbar: Double? = null,
    /** Validated tyre size text the file is set for, keyed by stored AIMVM pulses/m (`Double.toString()`). */
    val fileTyreByAimvm: Map<String, String> = emptyMap(),
    /** Shared MED17 map-switch selection for PFI Share and Fuel Trim. */
    val fuelSwitchSelection: Med17FuelSwitchSelection = Med17FuelSwitchSelection(),
    /** Multiplicative DNWA Fuel Trim factors active on E0 / E100 injector constants. */
    val dnwaFuelTrimFactors: Med17FuelTrimFactors = Med17FuelTrimFactors(),
    /** True on a newly created unprofiled non-EA855 MED17 car until engine displacement is typed. */
    val displacementUnset: Boolean = false,
    /** True on a newly created unprofiled non-EA855 MED17 car until cylinder count is typed. */
    val cylindersUnset: Boolean = false,
    val mapSensorConstants: MapSensorConstants? = null,
    /** Displacement in litres keyed by the file's stored KUMSRL and, when defined, KISRM. */
    val fileDisplacementByIntakeConstants: Map<String, Double> = emptyMap(),
    /** Physical MAP sensor range applied to each stored KFMIOP grid. */
    val fileMapSensorRangeByKfmiop: Map<String, Double> = emptyMap(),
) {
    /** This hardware with a conflict settled by a chosen size; throws on a value that no part can have. */
    fun validated(): CarHardware {
        listOf(injectorCcMin, portCcMinAt3Bar, directCcMinAt100Bar, mafHousingMm, mapSensorRangeMbar).forEach {
            require(it == null || (it.isFinite() && it > 0.0)) { "A hardware size must be a number above 0, not $it" }
        }
        listOf(dnwaFuelTrimFactors.e0.factor, dnwaFuelTrimFactors.e100.factor).forEach {
            require(it.isFinite() && it > 0.0) { "A fuel trim factor must be a number above 0, not $it" }
        }
        require(pressureSensorsBar == null || pressureSensorsBar in PRESSURE_SENSOR_RANGES_BAR) {
            "Pressure sensors are 3, 4 or 5 bar, not $pressureSensorsBar"
        }
        mapSensor?.let {
            require(listOf(it.v1, it.p1Hpa, it.v2, it.p2Hpa).all(Double::isFinite) && it.v2 > it.v1 && it.p1Hpa >= 0.0 && it.p2Hpa > it.p1Hpa) {
                "A MAP sensor needs V2 above V1 and P2 above P1"
            }
        }
        mapSensorConstants?.let {
            require(it.dslgradHpaPerV.let { slope -> slope == null || (slope.isFinite() && slope > 0.0) }) {
                "DSLGRAD must be above 0"
            }
            require(it.dslofsHpa?.isFinite() != false) { "DSLOFS must be a number" }
        }
        fileTyreByAimvm.forEach { (key, tyre) ->
            val pulses = key.toDoubleOrNull()
            require(pulses != null && pulses.isFinite() && pulses > 0.0) {
                "An AIMVM key must be a positive finite number, not '$key'"
            }
            require(VehicleDynoProfile.parseTireDiameterMm(tyre) != null) {
                "Invalid tyre size '$tyre'"
            }
        }
        fileDisplacementByIntakeConstants.forEach { (key, displacement) ->
            val constants = key.split('|').map { it.toDoubleOrNull() }
            require(constants.size in 1..2 && constants.all { it != null && it.isFinite() } &&
                (constants.firstOrNull() ?: 0.0) > 0.0
            ) {
                "Invalid intake constant key '$key'"
            }
            require(displacement.isFinite() && displacement > 0.0) { "Invalid file displacement '$displacement'" }
        }
        require(fileMapSensorRangeByKfmiop.values.all { it.isFinite() && it > 0.0 }) {
            "A stored KFMIOP sensor range must be a positive finite number"
        }
        return if (injectorCcMin != null) copy(legacyInjectorConflict = null) else this
    }

    companion object {
        val PRESSURE_SENSOR_RANGES_BAR = listOf(3, 4, 5)
    }
}

/**
 * These settings with the car's hardware over the numbers the calculators keep, so that a profile or a save of
 * other fields cannot put a different size back.
 */
fun ConfigurationProfile.withHardware(hardware: CarHardware): ConfigurationProfile {
    val conflict = hardware.legacyInjectorConflict
    val primary = hardware.injectorCcMin ?: conflict?.primaryCcMin
    val openLoop = hardware.injectorCcMin ?: conflict?.openLoopCcMin
    return copy(
        primaryFueling = primary?.let { primaryFueling.copy(fuelInjectorSize = it) } ?: primaryFueling,
        openLoopFueling = openLoop?.let { openLoopFueling.copy(fuelInjectorSize = it) } ?: openLoopFueling,
        dualInjection = dualInjection.copy(
            portInjectorFlowRateCcMin = hardware.portCcMinAt3Bar ?: dualInjection.portInjectorFlowRateCcMin,
            directInjectorFlowRateCcMin = hardware.directCcMinAt100Bar ?: dualInjection.directInjectorFlowRateCcMin,
        ),
    )
}

/** These settings without the numbers [before] put there that [after] no longer holds. */
fun ConfigurationProfile.withoutCleared(before: CarHardware, after: CarHardware): ConfigurationProfile {
    val defaults = ConfigurationProfile()
    fun CarHardware.singleSize() = injectorCcMin != null || legacyInjectorConflict != null
    var result = this
    if (before.singleSize() && !after.singleSize()) {
        result = result.copy(
            primaryFueling = result.primaryFueling.copy(fuelInjectorSize = defaults.primaryFueling.fuelInjectorSize),
            openLoopFueling = result.openLoopFueling.copy(fuelInjectorSize = defaults.openLoopFueling.fuelInjectorSize),
        )
    }
    if (before.portCcMinAt3Bar != null && after.portCcMinAt3Bar == null) {
        result = result.copy(dualInjection = result.dualInjection.copy(portInjectorFlowRateCcMin = defaults.dualInjection.portInjectorFlowRateCcMin))
    }
    if (before.directCcMinAt100Bar != null && after.directCcMinAt100Bar == null) {
        result = result.copy(dualInjection = result.dualInjection.copy(directInjectorFlowRateCcMin = defaults.dualInjection.directInjectorFlowRateCcMin))
    }
    return result
}

/** What a car owns besides its files: map assignments, the KFZW switch maps, numeric settings and log headers. */
@Serializable
data class CarSetup(
    /** Key = the MapPreference's stable id (its title-pref key). */
    val maps: Map<String, MapAssignment> = emptyMap(),
    val kfzwSwitchMaps: List<MapDefinitionRef> = emptyList(),
    /** Numeric settings + log headers (the profile's map definitions are ignored on apply). */
    val settings: ConfigurationProfile? = null,
    /** Older cars and logger-only setups retain the family default until explicitly confirmed. */
    val calibrationStrategy: CalibrationStrategy? = null,
    /** The tuner's choice of boost control for this car: Bosch PID until they pick Feed-forward. */
    val feedForward: Boolean? = null,
    val hardware: CarHardware = CarHardware(),
    /** The MAF housing diameter (mm) each MLHFM curve of this car was made for, by the curve's fingerprint. */
    val mlhfmHousingByCurve: Map<String, Double> = emptyMap(),
    /** The Virtual Dyno settings somebody changed for this car; null while the preset applies. Read [usableDynoProfile]. */
    @Serializable(with = SavedDynoProfileSerializer::class)
    val dynoProfile: VehicleDynoProfile? = null,
)

/** The saved dyno profile, or null when there is none that can be used. */
val CarSetup.usableDynoProfile: VehicleDynoProfile? get() = dynoProfile?.takeIf { it.usable }

/** The dyno profile in force for the car: the saved one, else the preset its family and name pick. */
val Car.dynoProfileInForce: VehicleDynoProfile
    get() = setup.usableDynoProfile ?: VehicleDynoProfile.defaultFor(family, name)

/** Keep [existing]'s three gasoline densities when applying a profile that must not overwrite them. */
internal fun ConfigurationProfile.withGasolineDensitiesFrom(existing: ConfigurationProfile): ConfigurationProfile = copy(
    primaryFueling = primaryFueling.copy(
        e0Density = existing.primaryFueling.e0Density,
        gasolineGramsPerCcm = existing.primaryFueling.gasolineGramsPerCcm,
    ),
    openLoopFueling = openLoopFueling.copy(
        gasolineGramsPerCcm = existing.openLoopFueling.gasolineGramsPerCcm,
    ),
)

/** Seed calculator defaults only when creating a new unconfigured MED17 car; [own] is the tuner's profile it is made with. */
internal fun CarSetup.forNewCar(
    family: EcuPlatform,
    profileName: String?,
    stockBin: File? = null,
    profileSource: String? = null,
    own: ConfigurationProfile? = null,
): CarSetup {
    if (family != EcuPlatform.MED17 || settings != null) return this
    if (own != null) {
        // From the start, so that nothing saved before the maps load puts a default in place of its density.
        return copy(
            settings = ProfileCatalog.normalizeSettingsFromProfile(own),
            hardware = hardware.copy(displacementUnset = !own.bringsDisplacement, cylindersUnset = !own.bringsCylinders),
        )
    }
    if (!profileName.isNullOrBlank() && profileName != Car.NO_PROFILE) {
        if (profileSource == Car.USER_PROFILE) return this
        val bundled = ProfileCatalog.loadBundledProfiles()
            .firstOrNull { it.name == profileName && it.ecuPlatform == family.name }
            ?: return this
        val normalized = ProfileCatalog.normalizeSettingsFromProfile(bundled)
        val density = CalibrationDefaults.MED17_UNPROFILED_GASOLINE_DENSITY_G_PER_CC
        return copy(
            settings = normalized.copy(
                primaryFueling = normalized.primaryFueling.copy(
                    gasolineGramsPerCcm = density,
                    e0Density = density,
                ),
                openLoopFueling = normalized.openLoopFueling.copy(
                    gasolineGramsPerCcm = density,
                ),
            ),
        )
    }
    val engine = EnginePresets.EA855_EVO_2_5T.takeIf { stockBin != null && EcuDetector.hasMed17Ea855PartNumber(stockBin) }
    val displacement = engine?.displacementCc?.div(1000.0)
    val injector = engine?.let { InjectorPresets.DAZA_PFI.flowRateCcPerMin }
    val density = CalibrationDefaults.MED17_UNPROFILED_GASOLINE_DENSITY_G_PER_CC
    val afr = CalibrationDefaults.MED17_UNPROFILED_GASOLINE_STOICH_AFR
    val base = ConfigurationProfile(ecuPlatform = family.name)
    val unconfiguredNonEa855 = (profileName == null || profileName == Car.NO_PROFILE) && engine == null
    return copy(
        settings = base.copy(
            primaryFueling = base.primaryFueling.copy(
                displacement = displacement ?: base.primaryFueling.displacement,
                numCylinders = engine?.cylinderCount ?: base.primaryFueling.numCylinders,
                stoichiometricAfr = afr,
                gasolineGramsPerCcm = density,
                e0Density = density,
                fuelInjectorSize = injector ?: base.primaryFueling.fuelInjectorSize,
            ),
            plsol = base.plsol.copy(displacement = displacement ?: base.plsol.displacement),
            wdkugdn = base.wdkugdn.copy(displacement = displacement ?: base.wdkugdn.displacement),
            openLoopFueling = base.openLoopFueling.copy(
                fuelInjectorSize = injector ?: base.openLoopFueling.fuelInjectorSize,
                gasolineGramsPerCcm = density,
                numFuelInjectors = engine?.cylinderCount?.toDouble() ?: base.openLoopFueling.numFuelInjectors,
                stoichAfr = afr,
            ),
        ),
        hardware = if (unconfiguredNonEa855) {
            hardware.copy(displacementUnset = true, cylindersUnset = true)
        } else {
            hardware
        },
    )
}

/** How MxT names revision [number] to the user. Its files stay `R<number>.bin`; on screen "R8" would read as the Audi. */
fun revLabel(number: Int): String = "Rev. $number"

@Serializable
data class Revision(
    /** 0..n; R0 = the stock/imported BIN, locked. */
    val number: Int,
    val name: String,
    /** R0: null; an import: the latest revision at import time. */
    val parent: Int? = null,
    /** File inside `revisions/`, e.g. "R0.bin". */
    val binFileName: String,
    /** The user's original file name (display only). */
    val sourceFileName: String,
    /** ISO date, user-entered only. */
    val flashedOn: String? = null,
    /** At most one per car (the store enforces it). */
    val onTheCar: Boolean = false,
    val createdAt: String,
    /** ID of the [DefinitionEntry] in [Car.definitionLibrary] used by this binary; null = car default. */
    val definitionId: String? = null,
    /**
     * Where the user's file was when it came in (absolute). Only used to refuse an export onto it: the user's
     * own BIN is never overwritten. null for revisions made before this was recorded.
     */
    val sourcePath: String? = null,
    /**
     * ME7 5120-hack mode of this BIN: it stores half the pressure (1 ECU hPa = 2 physical hPa). The patch is in the
     * BIN, so each revision has its own. null only in a `car.json` from before that; [ProjectStore] fills it in on load.
     */
    val hack5120: Boolean? = null,
    /**
     * Throttle Handoff's window in seconds: how long after the request the dynamic map counted the boost that is
     * there. Kept with the file once written; null reads as the opening value.
     */
    val handoffWindowSeconds: Double? = null,
) {
    val locked: Boolean get() = number == 0
}

@Serializable
data class Car(
    val id: String,
    val customerId: String,
    val name: String,
    val family: EcuPlatform,
    /** The BIN Calibration writes to (today's BinFilePreferences path). R0 is never the write target. */
    val workingBin: String? = null,
    val definitions: CarDefinitions = CarDefinitions(),
    /**
     * The profile chosen for this car. null = none recorded (a migrated or adopted car keeps
     * today's auto-apply of the family's first bundled profile); [NO_PROFILE] = the user chose
     * "No profile" explicitly, so nothing is auto-applied.
     */
    val profileName: String? = null,
    /**
     * Which of two profiles of one name [profileName] means: [BUNDLED_PROFILE] or [USER_PROFILE] (#331). null =
     * not recorded (no profile, or a car saved before this was kept), and the bundled one of the name is taken.
     */
    val profileSource: String? = null,
    /** Only when detected from the BIN. */
    val partNumber: String? = null,
    /** Typed in the car's Setup; trimmed and upper-cased, never validated. null = none entered. */
    val vin: String? = null,
    val setup: CarSetup = CarSetup(),
    val revisions: List<Revision> = emptyList(),
    val createdAt: String,
    /** The set of definition files registered on this car (stored once; revisions pick by [DefinitionEntry.id]). */
    val definitionLibrary: List<DefinitionEntry> = emptyList(),
    /** Revision currently active for viewing/analyzing/drafting; null falls back to onTheCar / latest. */
    val activeRevision: Int? = null,
    /**
     * 5120-hack mode of the open BIN ([workingBin]): the open revision's or draft's own value, which [ProjectStore]
     * copies here whenever another BIN is opened. Ask [hack5120For] about any other revision.
     */
    val hack5120: Boolean = false,
    /** 5120-hack mode of the open draft, which the revision takes when the draft is finished. */
    val draftHack5120: Boolean? = null,
    /** Throttle Handoff's window of the open draft, which the revision takes when the draft is finished. */
    val draftHandoffWindowSeconds: Double? = null,
    /**
     * True on a car started from a user's BIN or log until the user dismisses the "MxT copied <file> into this
     * car as Rev. 0" notice. Per-car state, so it lives here (D6) and survives a restart.
     */
    val copyNoticePending: Boolean = false,
    val logRange: LogDateRange? = null,
    /**
     * The newest finished revision there was when the tuner last marked one on the car by hand. New logs stay with
     * the marked one until a newer revision is finished. null when no mark was made by hand.
     */
    val manualMarkThroughRevision: Int? = null,
) {
    /** The profile recorded on this car among [bundled] and [users]; the family's first bundled one when none is. */
    fun profileFrom(
        bundled: List<data.profile.ConfigurationProfile>,
        users: List<data.profile.ConfigurationProfile>,
    ): data.profile.ConfigurationProfile? = when (profileName) {
        null -> bundled.firstOrNull { it.ecuPlatform == family.name }
        NO_PROFILE -> null
        else -> when (profileSource) {
            BUNDLED_PROFILE -> bundled
            USER_PROFILE -> users
            else -> bundled + users
        }.firstOrNull { it.name == profileName && it.ecuPlatform == family.name }
    }

    companion object {
        /** [profileName] of a car whose user chose "No profile". */
        const val NO_PROFILE = ""

        const val BUNDLED_PROFILE = "bundled"
        const val USER_PROFILE = "user"

        /** The [profileSource] to record for [profile], given the [bundled] ones. */
        fun sourceOf(profile: data.profile.ConfigurationProfile, bundled: List<data.profile.ConfigurationProfile>): String =
            if (profile in bundled) BUNDLED_PROFILE else USER_PROFILE

        /** Synthetic ID used when projecting legacy cars whose [definitionLibrary] is empty. */
        const val LEGACY_DEFINITION_ID = "default"

        /** The only normalisation a VIN gets: trim and upper-case; blank means none. */
        fun normalizeVin(raw: String?): String? = raw?.trim()?.uppercase()?.ifEmpty { null }
    }

    /** The newest revision (highest number), or null before R0 exists. */
    val latestRevision: Revision? get() = revisions.maxByOrNull { it.number }

    /** 5120-hack mode of revision [number]; the open BIN's when this car has no such revision (logs without one). */
    fun hack5120For(number: Int?): Boolean = revisions.firstOrNull { it.number == number }?.hack5120 ?: hack5120

    /** The car's definition library, synthesizing one entry from [definitions] for legacy car records. */
    fun effectiveLibrary(): List<DefinitionEntry> = when {
        definitionLibrary.isNotEmpty() -> definitionLibrary
        definitions.hasDefinitionSource -> listOf(
            DefinitionEntry(
                id = LEGACY_DEFINITION_ID,
                name = definitions.primaryFileName ?: "Default",
                definitions = definitions,
                maps = setup.maps,
                kfzwSwitchMaps = setup.kfzwSwitchMaps,
            )
        )
        else -> emptyList()
    }

    /** The [DefinitionEntry] paired with revision [revisionNumber], falling back to the car's active definition. */
    fun definitionFor(revisionNumber: Int?): DefinitionEntry? {
        val lib = effectiveLibrary()
        if (lib.isEmpty()) return null
        val rev = revisionNumber?.let { n -> revisions.firstOrNull { it.number == n } }
        rev?.definitionId?.let { id -> lib.firstOrNull { it.id == id } }?.let { return it }
        val activeNorm = definitions.normalized()
        return lib.firstOrNull { it.definitions.normalized() == activeNorm } ?: lib.firstOrNull()
    }

    /** The revision currently open for viewing/analysis (explicit active, else on-the-car, else latest). */
    fun resolvedActiveRevision(): Revision? =
        activeRevision?.let { n -> revisions.firstOrNull { it.number == n } }
            ?: revisions.firstOrNull { it.onTheCar }
            ?: latestRevision
}

/** A car folder whose `car.json` could not be read; listed, never silently dropped. */
data class UnreadableCar(val directoryName: String, val reason: String)

/** True for the reserved Unfiled customer, which holds the cars started without one. */
val Customer.isUnfiled: Boolean get() = id == ProjectStore.UNFILED_CUSTOMER_ID

/** True when the car has not been filed under a customer yet. */
val Car.isUnfiled: Boolean get() = customerId == ProjectStore.UNFILED_CUSTOMER_ID
