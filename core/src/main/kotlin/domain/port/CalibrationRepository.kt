package domain.port

import data.model.EcuPlatform
import data.parser.csv.WinOlsCsvMapDefinition
import data.parser.csv.WithheldCsvMap
import data.parser.kp.KpMapDefinition
import data.parser.kp.KpMapHint
import data.parser.xdf.TableDefinition
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.ResolvedProjectPlatform
import data.project.draft.FirstDraftWrite
import domain.math.map.Map3d
import domain.model.sharedaxis.AxisFamilies
import domain.model.platform.CalibrationPlatform
import domain.model.platform.PlatformPair
import ecu.api.CalibrationStrategy
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Logical calibration map slots resolved through [CalibrationRepository] rather than
 * touching global `*Preferences` singletons directly from presentation, domain, or `:ecu-*` code.
 *
 * Each enum entry carries its exact persisted [storageKey] in `Car.setup.maps` (`car.json`) so
 * existing user project records remain 100% compatible after removing legacy `MapPreference` objects.
 */
enum class CalibrationMapSlot(
    val storageKey: String,
    val profileKeys: List<String> = emptyList()
) {
    MLHFM("mlhfm_title_preference", listOf("MLHFM")),
    RKW("rkw_title_preference", listOf("RKW")),
    KFMIOP("kfmiop_title_preference", listOf("KFMIOP")),
    KFMIRL("kfmirl_title_preference", listOf("KFMIRL")),
    KFZWOP("kfzwop_title_preference", listOf("KFZWOP")),
    KFZW("kfzw_title_preference", listOf("KFZW")),
    KFVPDKSD("kfvpdksd_title_preference", listOf("KFVPDKSD")),
    KRKTE("krkte_title_preference", listOf("KRKTE", "KRKATE")),
    KRKTE_PFI("krkte_pfi_title_preference", listOf("KRKTE_PFI")),
    KRKTE_GDI("krkte_gdi_title_preference", listOf("KRKTE_GDI")),
    TVUB_PFI("tvub_pfi_title_preference", listOf("TVUB_PFI")),
    WDKUGDN("wdkugdn_title_preference", listOf("WDKUGDN")),
    KFWDKMSN("kfwdkmsn_title_preference", listOf("KFWDKMSN")),
    KFURL("kfurl_title_preference", listOf("KFURL")),
    KFPRG("kfprg_title_preference", listOf("KFPRG")),
    KFPBRK("kfpbrk_title_preference", listOf("KFPBRK")),
    KFPBRKNW("kfpbrknw_title_preference", listOf("KFPBRKNW")),
    KFLDRL("kfldrl_title_preference", listOf("KFLDRL")),
    KFLDIMX("kfldimx_title_preference", listOf("KFLDIMX")),
    KFLDHBN("kfldhbn_title_preference", listOf("KFLDHBN")),
    KFLDIOPU("kfldiopu_title_preference", listOf("KFLDIOPU")),
    KFFWTBR("kffwtbr_title_preference", listOf("KFFWTBR", "KFWTBR")),
    KFLDRQ0("kfldrq0_title_preference", listOf("KFLDRQ0")),
    KFLDRQ1("kfldrq1_title_preference", listOf("KFLDRQ1")),
    KFLDRQ2("kfldrq2_title_preference", listOf("KFLDRQ2"));

    companion object {
        private val byStorageKey: Map<String, CalibrationMapSlot> = entries.associateBy { it.storageKey }
        private val byProfileKey: Map<String, CalibrationMapSlot> = buildMap {
            for (slot in CalibrationMapSlot.entries) {
                for (pk in slot.profileKeys) put(pk, slot)
            }
        }

        fun fromStorageKey(key: String): CalibrationMapSlot? = byStorageKey[key]
        fun fromProfileKey(key: String): CalibrationMapSlot? = byProfileKey[key]
        val recognizedProfileKeys: Set<String> get() = byProfileKey.keys
    }
}

/**
 * Platform judgement for a specific car, available before its table data finishes loading.
 */
data class CalibrationPlatformAnswer(
    val carId: String,
    val platform: ResolvedProjectPlatform,
    val binFile: File? = null,
)

/**
 * Immutable snapshot of the open car's loaded calibration tables, definitions, BIN file,
 * secondary definition hints (KP / WinOLS CSV / A2L), and parse/write commit counters.
 */
data class CalibrationState(
    val tables: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val binFile: File? = null,
    val mapSource: File? = null,
    val readCommit: Long = 0L,
    val writeCommit: Long = 0L,
    val mapSelectionVersion: Int = 0,
    val switchMapsVersion: Int = 0,
    val kpHints: List<KpMapHint> = emptyList(),
    val kpDefinitions: List<KpMapDefinition> = emptyList(),
    val csvDefinitions: List<WinOlsCsvMapDefinition> = emptyList(),
    val a2lDefinitions: List<TableDefinition> = emptyList(),
    val a2lCharacteristicCount: Int = 0,
    val a2lFile: File? = null,
    val a2lDefinitionsSourceFile: File? = null,
    val a2lParseError: String? = null,
    val xdfDefinitions: List<TableDefinition> = emptyList(),
    val xdfSource: File? = null,
    val xdfParseError: String? = null,
    val binParseError: String? = null,
    /** Keep excluded definitions for strategy detection and the writer's shared-storage checks. */
    val excludedDefinitions: List<TableDefinition> = emptyList(),
    /** The first-write move recognized by this reader, until its BIN or definition changes again. */
    val firstDraftWrite: FirstDraftWrite? = null,
    /** The maps of each axis over every definition the car has for this software, from the bytes of [tables]. */
    val axisFamilies: AxisFamilies = AxisFamilies.NONE,
    val platformPair: PlatformPair = PlatformPair(CalibrationPlatform.CANNOT_TELL, CalibrationPlatform.CANNOT_TELL),
    val definitionPlatforms: Map<String, CalibrationPlatform> = emptyMap(),
    val hiddenDs1Tables: Boolean = false,
    val hasMed17Switches: Boolean = true,
    val platformAnswer: CalibrationPlatformAnswer? = null,
    val revisionHack5120: Map<Int, Boolean> = emptyMap(),
    val withheldDefinitions: List<WithheldCsvMap> = emptyList(),
) {
    val allTableDefinitions: List<TableDefinition> get() =
        if (excludedDefinitions.isEmpty()) tableDefinitions else tableDefinitions + excludedDefinitions
    /** [tableDefinitions] on the axes [tables] were read from: which maps share an axis, also where this BIN has it elsewhere. */
    val definitionsInBin: List<TableDefinition> get() = tables.map { it.first }.ifEmpty { tableDefinitions }
    val binLoaded: Boolean get() = binFile != null && binFile.exists() && binFile.isFile
    val isReading: Boolean get() = binLoaded && mapSource != binFile
    val isRereadPending: Boolean get() = readCommit < writeCommit
}

/**
 * Domain port for reading parsed calibration tables, map-slot assignments, and historical
 * revision BIN slices. Implementations live in `data/repository/` (or in-memory fakes in tests).
 */
interface CalibrationRepository {
    val state: StateFlow<CalibrationState>

    /** Preview the selected definitions without changing the open project's parsed state. */
    fun supportsCalibrationStrategies(family: EcuPlatform): Boolean
    suspend fun recommendStrategy(family: EcuPlatform, definitions: CarDefinitions): CalibrationStrategy?

    /**
     * Reads [bin] with [definitions] as a car on [strategy] would, without changing the open project,
     * and returns what [hasPortInjection] says of its tables. Null when they could not be read.
     */
    suspend fun previewPortInjection(
        family: EcuPlatform,
        definitions: CarDefinitions,
        bin: File,
        strategy: CalibrationStrategy?,
        hasPortInjection: (List<Pair<TableDefinition, Map3d>>) -> Boolean,
    ): Boolean?

    /** Resolve the currently assigned `(TableDefinition, Map3d)` for [slot], or `null` if unassigned/absent. */
    fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>?

    /** Resolve the currently assigned `(TableDefinition, Map3d)` by persisted [storageKey]. */
    fun findMapByStorageKey(
        storageKey: String,
        tables: List<Pair<TableDefinition, Map3d>> = state.value.tables,
    ): Pair<TableDefinition, Map3d>? =
        CalibrationMapSlot.fromStorageKey(storageKey)?.let { findMap(it) }

    /** Persist a new map [definition] assignment for [slot]. */
    fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition)

    /** Persist a new map [definition] assignment by persisted [storageKey]. */
    fun selectMapByStorageKey(storageKey: String, definition: TableDefinition) {
        CalibrationMapSlot.fromStorageKey(storageKey)?.let { selectMap(it, definition) }
    }

    /** Current persisted map-slot assignments keyed by [CalibrationMapSlot.storageKey]. */
    fun selectedMapAssignments(): Map<String, MapAssignment> = emptyMap()

    /** Number of configured KFZW map-switch slots (DS1 / multi-switch ECUs). */
    fun kfzwSwitchMapCount(): Int

    /** All configured KFZW switch map slots resolved against the currently loaded BIN tables. */
    fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>>

    /** Append a KFZW switch map slot. */
    fun addKfzwSwitchMap(definition: TableDefinition)

    /** Remove the KFZW switch map slot at [index] (shifting subsequent indices down by 1). */
    fun removeKfzwSwitchMap(index: Int)

    /** Replace all configured KFZW switch map slots in one atomic update. */
    fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>)

    /** Read one or more [definitions] directly from [binFile] without mutating active session state. */
    fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>>

    /** Locate the stored BIN file for [carId]'s [revisionNumber], or `null` if unavailable. */
    fun findRevisionBin(carId: String, revisionNumber: Int): File?
}
