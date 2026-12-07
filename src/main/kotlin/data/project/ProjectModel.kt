package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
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
)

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
    /** Only when detected from the BIN. */
    val partNumber: String? = null,
    /** Typed in the car's Setup; trimmed and upper-cased, never validated. null = none entered. */
    val vin: String? = null,
    val setup: CarSetup = CarSetup(),
    val revisions: List<Revision> = emptyList(),
    val createdAt: String,
) {
    companion object {
        /** [profileName] of a car whose user chose "No profile". */
        const val NO_PROFILE = ""

        /** The only normalisation a VIN gets: trim and upper-case; blank means none. */
        fun normalizeVin(raw: String?): String? = raw?.trim()?.uppercase()?.ifEmpty { null }
    }

    /** The newest revision (highest number), or null before R0 exists. */
    val latestRevision: Revision? get() = revisions.maxByOrNull { it.number }
}

/** A car folder whose `car.json` could not be read; listed, never silently dropped. */
data class UnreadableCar(val directoryName: String, val reason: String)
