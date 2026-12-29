package domain.port

import data.logs.LogDateRange
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Customer
import data.project.DefinitionEntry
import data.project.Detection
import data.project.Revision
import data.project.UnreadableCar
import data.logs.LogFacts
import ecu.api.CalibrationStrategy
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

/**
 * App-scoped domain port managing customers, cars, revisions, definition libraries, and the
 * currently open customer/car selection.
 *
 * Replaces all direct `CurrentProject` and `ProjectStore` UI calls with constructor/Koin DI.
 */
interface AppProjectRepository {
    val customers: StateFlow<List<Customer>>
    val cars: StateFlow<List<Car>>
    val unreadableCars: StateFlow<List<UnreadableCar>>

    val openCustomer: StateFlow<Customer?>
    val openCar: StateFlow<Car?>
    val openEcuFamily: StateFlow<EcuPlatform?>
    val migrationError: StateFlow<String?>

    val defaultProfiles: StateFlow<List<ConfigurationProfile>>
    val userProfiles: StateFlow<List<ConfigurationProfile>>

    fun addCustomer(name: String, email: String? = null): Customer
    fun openCustomer(id: String)
    fun closeCustomer()

    fun createCar(
        customerId: String,
        name: String,
        family: EcuPlatform,
        stockBin: File,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        workingBin: File = stockBin,
        r0Name: String = "Stock",
        setup: CarSetup = CarSetup(),
        profileSource: String? = null,
    ): Car

    fun createCarWithoutBin(
        customerId: String,
        name: String,
        family: EcuPlatform,
        workingBin: String?,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        setup: CarSetup = CarSetup(),
        profileSource: String? = null,
    ): Car

    fun openCar(id: String)
    fun closeCar()

    fun openRevision(revisionNumber: Int)
    fun markRevisionOnTheCar(revisionNumber: Int)

    fun importRevision(
        carId: String,
        bin: File,
        name: String,
        flashedOn: LocalDate?,
        onTheCar: Boolean,
        parent: Int? = null,
        definitionId: String? = null,
    ): Revision

    fun addDefinition(carId: String, definitions: CarDefinitions): DefinitionEntry
    fun selectRevisionDefinition(revisionNumber: Int, definitionId: String)
    fun selectActiveDefinition(definitionId: String)

    /**
     * The tuner's choice of definition: puts it in use and records it on what is open, the draft or the open
     * revision, and on nothing else. Throws, with the definition in use unchanged, when it cannot be recorded.
     */
    fun useDefinition(definitionId: String)

    fun switchDefinitionFile(
        xdf: File? = null,
        kp: File? = null,
        a2l: File? = null,
        winOlsCsv: File? = null,
        clearMapsOnNew: Boolean = true,
    )

    fun clearKpFile()
    fun clearWinOlsCsvFile()
    fun setWorkingBin(file: File)

    fun setCarName(name: String)
    fun setVin(raw: String?)
    fun setHack5120(enabled: Boolean)
    fun setProfileName(name: String?)

    /** Apply [profile] to the open car; returns a refusal message on family mismatch, else `null`. */
    fun applyProfile(profile: ConfigurationProfile, tableDefinitions: List<TableDefinition> = emptyList()): String?

    /** Save [profile] to the user list and apply it to the open car atomically; returns a refusal message on family mismatch, else `null`. */
    fun loadProfileForOpenCar(profile: ConfigurationProfile, tableDefinitions: List<TableDefinition> = emptyList()): String? {
        val refusal = applyProfile(profile, tableDefinitions)
        if (refusal == null) addUserProfile(profile)
        return refusal
    }

    fun addUserProfile(profile: ConfigurationProfile)
    fun loadProfileFromFile(file: File): Result<ConfigurationProfile>
    fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit>
    fun exportOpenCarProfile(name: String, tables: List<Pair<TableDefinition, domain.math.map.Map3d>> = emptyList()): ConfigurationProfile

    fun detectEcuForBin(bin: File): Detection
    fun setCalibrationStrategy(carId: String, strategy: CalibrationStrategy)

    // ── Start without a customer ────────────────────────────────────────────────────────────────
    // Defaults refuse, so a minimal fake of this port keeps compiling; the real controller overrides all.

    /** Opens the reserved Unfiled customer (created on first use). */
    fun openUnfiled() { throw UnsupportedOperationException("Unfiled is not available") }

    /**
     * Starts an unfiled car from the user's BIN: R0 is a verified copy, the working BIN is R1, a draft on R0.
     * The user's file is only read. Nothing remains when a step fails ([QuickStartRefused] says why). Does not
     * open the car.
     */
    fun startCarFromBin(
        bin: File,
        name: String,
        family: EcuPlatform,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        setup: CarSetup = CarSetup(),
        profileSource: String? = null,
    ): Car = throw UnsupportedOperationException("Unfiled is not available")

    /** What a log says about itself and the families it can belong to (none when it is not a log MxT reads). */
    fun inspectLog(log: File): LogGuess = throw UnsupportedOperationException("Unfiled is not available")

    /**
     * Starts an unfiled car with no BIN and imports [log] as a car log. Nothing remains when a step fails
     * ([QuickStartRefused] says why). Does not open the car.
     */
    fun startCarFromLog(log: File, name: String, family: EcuPlatform): QuickLogCar =
        throw UnsupportedOperationException("Unfiled is not available")

    /** Files [carId] under [customerId]; only the car's customer changes. */
    fun fileCarUnderCustomer(carId: String, customerId: String) {
        throw UnsupportedOperationException("Unfiled is not available")
    }

    /** Deletes [carId] with everything in its folder, its draft included; closes it first when open. */
    fun deleteCar(carId: String) { throw UnsupportedOperationException("Unfiled is not available") }

    /** Saves the date range shared by the car's pooled log readers. */
    fun setLogRange(carId: String, range: LogDateRange?)

    /** Clears the one-time "MxT copied <file> into this car as Rev. 0" notice of [carId]. */
    fun dismissCopyNotice(carId: String) { throw UnsupportedOperationException("Unfiled is not available") }

    /**
     * Copies R[revision]'s BIN of [carId] (the open draft's BIN when [revision] is the draft) to [target] with a
     * verified copy. Refuses a target inside the project store or equal to the source; on any failure no file
     * is left at [target]. Throws [QuickStartRefused] with the reason.
     */
    fun exportRevisionBin(carId: String, revision: Int, target: File): File =
        throw UnsupportedOperationException("Export is not available")

    fun revisionBin(carId: String, revisionNumber: Int): File
    fun carDir(carId: String): File

    /** Resets the open car's definition/BIN file paths and map assignments (Preferences -> Reset). */
    fun resetActiveWorkspace()

    /** Flush any pending state before process exit (no-op on synchronous store-backed controller). */
    fun flushOnExit() {}
}

/** What a log file says about itself, and the families that could own it ([candidates] empty = not a log MxT reads). */
data class LogGuess(val facts: LogFacts, val candidates: List<EcuPlatform>)

/** An unfiled car started from a log, and the id of the log in it (`CarSection.Plotter(initialLogId)`). */
data class QuickLogCar(val car: Car, val logId: String)

/** A refusal with the reason a screen shows as it is. */
class QuickStartRefused(val reason: String) : Exception(reason)
