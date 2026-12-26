package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import ecu.api.CalibrationStrategy
import kotlinx.serialization.Serializable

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
    /** True when any map-definition source (XDF, KP or A2L) is recorded. */
    val hasDefinitionSource: Boolean get() = xdf != null || kp != null || a2l != null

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
    val feedForward: Boolean = false,
)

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
    /**
     * True on a car started from a user's BIN or log until the user dismisses the "MxT copied <file> into this
     * car as Rev. 0" notice. Per-car state, so it lives here (D6) and survives a restart.
     */
    val copyNoticePending: Boolean = false,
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
