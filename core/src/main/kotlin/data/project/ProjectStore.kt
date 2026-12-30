package data.project

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The customers, cars and revisions on disk.
 *
 * ```
 * <appData>/                         macOS ~/Library/Application Support/MxT · Windows %APPDATA%\MxT · Linux ${XDG_DATA_HOME:-~/.local/share}/mxt
 *   projects.json                    {schemaVersion, lastCustomerId, lastCarId, migratedFromPreferences}
 *   customers/<customerId>.json
 *   cars/<carId>/car.json
 *   cars/<carId>/revisions/R0.bin    read-only (File.setReadOnly / POSIX r--); never opened for writing
 *   cars/<carId>/revisions/R1.bin …
 *   cars/<carId>/revisions/R<n>/logs/   reserved, created with the revision, empty until logs are stored
 *   cars/<carId>/draft/              reserved for draft revisions: this store never reads, writes, lists or
 *                                    deletes it (not in migration, not in a rollback or any clean-up)
 * ```
 *
 * `Car.workingBin` is written only through [updateCar] (and set once when a car is created);
 * [CurrentProject] applies it to the preferences when a car is opened and at startup.
 *
 * The system property `mxt.appDataDir` overrides the location (tests and the screenshot harness
 * point it under `build/`). Every record is written to a `.tmp` file and moved over the old one,
 * so a crash leaves the old record readable; a leftover `.tmp` file is never read. Every mutator
 * persists before it returns and then updates the flows. A restart is a new [ProjectStore] on the
 * same root.
 *
 * A BIN is copied to `<name>.tmp`, its SHA-256 is compared with the source's, and only then is it
 * moved into place; on a mismatch or an I/O error the partial file is deleted, no record is
 * created and the error is thrown.
 */
class ProjectStore(val root: File) {

    private val lock = Any()

    /**
     * Runs [block] under the store's lock, then shows the cars it changed to the flow's collectors
     * with no lock held: setting a StateFlow resumes its collectors on their own dispatchers, and
     * the UI's dispatcher can be held by a thread that is waiting for this lock.
     */
    private inline fun <R> locked(block: () -> R): R {
        val result = synchronized(lock, block)
        published.publish()
        return result
    }

    private val _customers = MutableStateFlow<List<Customer>>(emptyList())
    val customers: StateFlow<List<Customer>> = _customers.asStateFlow()

    private val published = PublishedState<List<Car>>(emptyList())
    val cars: StateFlow<List<Car>> = published.state

    private val _unreadableCars = MutableStateFlow<List<UnreadableCar>>(emptyList())
    /** Car folders whose `car.json` could not be read, with the reason. */
    val unreadableCars: StateFlow<List<UnreadableCar>> = _unreadableCars.asStateFlow()

    @Serializable
    private data class Index(
        val schemaVersion: Int = 1,
        val lastCustomerId: String? = null,
        val lastCarId: String? = null,
        val migratedFromPreferences: Int = 0,
    )

    private var index = Index()

    var lastCustomerId: String?
        get() = locked { index.lastCustomerId }
        set(value) = locked { index = index.copy(lastCustomerId = value); writeIndex() }

    var lastCarId: String?
        get() = locked { index.lastCarId }
        set(value) = locked { index = index.copy(lastCarId = value); writeIndex() }

    /** True once the first-start migration of today's preferences has finished (or found nothing to migrate). */
    val migratedFromPreferences: Boolean get() = locked { index.migratedFromPreferences == 1 }

    fun markMigratedFromPreferences() = locked {
        index = index.copy(migratedFromPreferences = 1)
        writeIndex()
    }

    init { reload(); purgeTrash() }

    /** Re-reads everything from disk. */
    fun reload() = locked {
        index = runCatching { json.decodeFromString(Index.serializer(), readSharedText(indexFile)) }.getOrDefault(Index())
        _customers.value = customersDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { runCatching { json.decodeFromString(Customer.serializer(), readSharedText(it)) }.getOrNull() }
            .sortedBy { it.createdAt }
        val readable = mutableListOf<Car>()
        val unreadable = mutableListOf<UnreadableCar>()
        carsDir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.forEach { dir ->
            val file = File(dir, CAR_FILE)
            if (!file.isFile) return@forEach
            try {
                val tree = json.parseToJsonElement(readSharedText(file)).jsonObject
                val car = json.decodeFromJsonElement(Car.serializer(), tree)
                readable += ProjectMigration.withHardware(car, tree).withHack5120PerRevision()
            } catch (e: Exception) {
                unreadable += UnreadableCar(dir.name, e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName)
            }
        }
        published.value = readable.sortedBy { it.createdAt }
        _unreadableCars.value = unreadable
    }

    fun addCustomer(name: String, email: String? = null): Customer = locked {
        require(name.isNotBlank()) { "A customer needs a name" }
        val customer = Customer(
            id = UUID.randomUUID().toString(),
            name = name.trim(),
            email = email?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = Instant.now().toString(),
        )
        writeAtomic(File(customersDir, "${customer.id}.json"), json.encodeToString(Customer.serializer(), customer))
        _customers.value = _customers.value + customer
        customer
    }

    /**
     * The reserved customer that holds cars started without one. Its id is [UNFILED_CUSTOMER_ID] (real
     * customers have UUIDs), written on first use and never at startup. Idempotent.
     */
    fun ensureUnfiledCustomer(): Customer = locked {
        _customers.value.firstOrNull { it.id == UNFILED_CUSTOMER_ID }?.let { return@locked it }
        val customer = Customer(id = UNFILED_CUSTOMER_ID, name = UNFILED_CUSTOMER_NAME, createdAt = Instant.now().toString())
        writeAtomic(File(customersDir, "${customer.id}.json"), json.encodeToString(Customer.serializer(), customer))
        _customers.value = _customers.value + customer
        customer
    }

    /**
     * Files [carId] under [customerId]: one atomic rewrite of `car.json` that changes `customerId` and
     * nothing else. Refuses an unknown car, an unknown customer and the Unfiled customer as a target.
     */
    fun moveCar(carId: String, customerId: String): Car = locked {
        val car = requireCar(carId)
        require(customerId != UNFILED_CUSTOMER_ID) { "A car is filed under a customer, not under Unfiled" }
        require(_customers.value.any { it.id == customerId }) { "No customer $customerId" }
        if (car.customerId == customerId) car else persistCar(car.copy(customerId = customerId))
    }

    /**
     * Makes a car from [stockBin]: copies it in as R0 (verified, read-only), and records the car.
     * [workingBin] is the file Calibration writes to; it defaults to [stockBin] itself, so R0 is a
     * copy and never the write target.
     */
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
        /** Record the car's own R0 as the working BIN instead of [workingBin] (the caller's file is never kept). */
        workingBinIsR0: Boolean = false,
        copyNoticePending: Boolean = false,
        profileSource: String? = null,
    ): Car = locked {
        val id = newCarId(customerId, name)
        val now = Instant.now().toString()
        val importedSettings = setup.settings != null
        val own = setup.ownProfile(family, profileName, profileSource)
        try {
            copyVerified(stockBin, revisionBin(id, 0))
            revisionBin(id, 0).setReadOnly()
            revisionLogDir(id, 0).mkdirs()
            val initialDef = if (definitions.hasDefinitionSource) {
                DefinitionEntry(
                    id = UUID.randomUUID().toString(),
                    name = definitions.primaryFileName ?: "Default",
                    definitions = definitions.normalized(),
                    maps = setup.maps,
                    kfzwSwitchMaps = setup.kfzwSwitchMaps,
                )
            } else null
            val car = Car(
                id = id, customerId = customerId, name = name.trim(), family = family,
                workingBin = (if (workingBinIsR0) revisionBin(id, 0) else workingBin).absolutePath,
                definitions = definitions, profileName = profileName,
                    profileSource = profileSource.takeIf { !profileName.isNullOrEmpty() },
                partNumber = partNumber, setup = setup.forNewCar(family, profileName, stockBin, profileSource, own), createdAt = now, copyNoticePending = copyNoticePending,
                revisions = listOf(
                    Revision(
                        0, r0Name, null, "R0.bin", stockBin.name, null, false, now,
                        definitionId = initialDef?.id, sourcePath = stockBin.absolutePath, hack5120 = false,
                    )
                ),
                definitionLibrary = listOfNotNull(initialDef),
            )
            persistNewCar(car, importedSettings)
        } catch (e: Exception) {
            discardCarDir(id)
            throw e
        }
    }

    /** A car with no revisions: its BIN is missing, so there is nothing to copy as R0. */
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
    ): Car = locked {
        val id = newCarId(customerId, name)
        val importedSettings = setup.settings != null
        val own = setup.ownProfile(family, profileName, profileSource)
        try {
            val initialDef = if (definitions.hasDefinitionSource) {
                DefinitionEntry(
                    id = UUID.randomUUID().toString(),
                    name = definitions.primaryFileName ?: "Default",
                    definitions = definitions.normalized(),
                    maps = setup.maps,
                    kfzwSwitchMaps = setup.kfzwSwitchMaps,
                )
            } else null
            persistNewCar(
                Car(
                    id = id, customerId = customerId, name = name.trim(), family = family,
                    workingBin = workingBin, definitions = definitions, profileName = profileName,
                    profileSource = profileSource.takeIf { !profileName.isNullOrEmpty() },
                    partNumber = partNumber, setup = setup.forNewCar(family, profileName, profileSource = profileSource, own = own), createdAt = Instant.now().toString(),
                    definitionLibrary = listOfNotNull(initialDef),
                ),
                importedSettings,
            )
        } catch (e: Exception) {
            discardCarDir(id)
            throw e
        }
    }

    /**
     * Imports [bin] as revision `max(number in car.json) + 1`, a child of [parent] or, when that is
     * null, of the newest revision at import time. The file is COPIED (the caller may delete the
     * source afterwards): to `R<n>.bin.tmp`, verified byte for byte, moved atomically to `R<n>.bin`,
     * `R<n>/logs/` is created, and then `car.json` is written atomically with the new revision and
     * its parent. An `R<n>.bin` that car.json does not list (a crash between the move and the
     * write) is no revision: it is overwritten by the next import.
     *
     * The revision starts with its parent's 5120-hack mode, unless [bin] is the draft or the open BIN, which has one.
     */
    fun importRevision(
        carId: String,
        bin: File,
        name: String,
        flashedOn: LocalDate?,
        onTheCar: Boolean,
        parent: Int? = null,
        definitionId: String? = null,
    ): Revision =
        locked {
            var car = requireCar(carId)
            val number = (car.revisions.maxOfOrNull { it.number } ?: -1) + 1
            require(parent == null || car.revisions.any { it.number == parent }) { "No revision $parent to import from" }
            val resolvedParent = parent ?: car.revisions.maxOfOrNull { it.number }
            if (definitionId == Car.LEGACY_DEFINITION_ID) {
                car = ensureLibrarySeeded(car)
            }
            val resolvedDefId = if (definitionId == Car.LEGACY_DEFINITION_ID) {
                car.definitionLibrary.firstOrNull()?.id
            } else {
                definitionId
            }
            if (resolvedDefId != null) {
                require(car.effectiveLibrary().any { it.id == resolvedDefId }) { "No definition $resolvedDefId on this car" }
            }
            val inheritedDefId = resolvedDefId
                ?: resolvedParent?.let { p -> car.revisions.firstOrNull { it.number == p }?.definitionId }
                ?: car.definitionLibrary.firstOrNull { it.definitions.normalized() == car.definitions.normalized() }?.id
                ?: car.definitionLibrary.firstOrNull()?.id
            val revision = Revision(
                number = number,
                name = name.trim().ifEmpty { bin.nameWithoutExtension },
                parent = resolvedParent,
                binFileName = "R$number.bin",
                sourceFileName = bin.name,
                sourcePath = bin.absolutePath,
                flashedOn = flashedOn?.toString(),
                onTheCar = onTheCar,
                createdAt = Instant.now().toString(),
                definitionId = inheritedDefId,
                hack5120 = when {
                    isDraftBin(carId, bin) -> car.draftHack5120
                    car.workingBin?.let { sameFile(File(it), bin) } == true -> car.hack5120
                    else -> null
                } ?: car.hack5120For(resolvedParent),
                handoffWindowSeconds = if (isDraftBin(carId, bin)) car.draftHandoffWindowSeconds
                else car.revisions.firstOrNull { it.number == resolvedParent }?.handoffWindowSeconds,
            )
            val target = revisionBin(carId, number)
            try {
                // An orphan left by a crash is replaced, read-only or not.
                if (target.exists()) { target.setWritable(true); target.delete() }
                copyVerified(bin, target)
                // R0 is locked wherever it comes from (a car migrated without its BIN gets it here).
                if (number == 0) target.setReadOnly()
                revisionLogDir(carId, number).mkdirs()
                persistCar(
                    car.copy(
                        revisions = car.revisions.map { if (onTheCar) it.copy(onTheCar = false) else it } + revision,
                        manualMarkThroughRevision = if (onTheCar) number else car.manualMarkThroughRevision,
                    )
                )
            } catch (e: Exception) {
                target.setWritable(true); target.delete()
                revisionLogDir(carId, number).deleteRecursively()
                throw e
            }
            revision
        }

    /**
     * Registers [definitions] in [carId]'s definition library without duplicating existing files.
     * If an entry with the same normalized paths already exists, returns it unchanged.
     */
    fun addDefinition(
        carId: String,
        definitions: CarDefinitions,
        name: String? = null,
        maps: Map<String, MapAssignment> = emptyMap(),
        kfzwSwitchMaps: List<data.profile.MapDefinitionRef> = emptyList(),
    ): DefinitionEntry = locked {
        require(definitions.hasDefinitionSource) { "A definition entry needs an XDF, KP, A2L or WinOLS CSV file" }
        val normalized = definitions.normalized()
        var car = ensureLibrarySeeded(requireCar(carId))
        car.definitionLibrary.firstOrNull { it.definitions.normalized() == normalized }?.let { return@locked it }
        val entry = DefinitionEntry(
            id = UUID.randomUUID().toString(),
            name = name?.trim()?.takeIf { it.isNotEmpty() } ?: normalized.primaryFileName ?: "Definition",
            definitions = normalized,
            maps = maps,
            kfzwSwitchMaps = kfzwSwitchMaps,
        )
        car = persistCar(car.copy(definitionLibrary = car.definitionLibrary + entry))
        entry
    }

    /** Assigns which [DefinitionEntry] from the car's library revision [number] uses. */
    fun setRevisionDefinition(carId: String, number: Int, definitionId: String?) = locked {
        var car = ensureLibrarySeeded(requireCar(carId))
        require(car.revisions.any { it.number == number }) { "No revision $number" }
        val targetId = if (definitionId == Car.LEGACY_DEFINITION_ID) car.definitionLibrary.firstOrNull()?.id else definitionId
        if (targetId != null) {
            require(car.definitionLibrary.any { it.id == targetId }) { "No definition $targetId on this car" }
        }
        persistCar(car.copy(revisions = car.revisions.map { if (it.number == number) it.copy(definitionId = targetId) else it }))
        Unit
    }

    /** Sets the car's active revision (the binary currently open for viewing/analyzing/drafting). */
    fun setActiveRevision(carId: String, number: Int?) = locked {
        val car = requireCar(carId)
        if (number != null) require(car.revisions.any { it.number == number }) { "No revision $number" }
        persistCar(car.copy(activeRevision = number))
        Unit
    }

    /** Materializes a legacy car's single [Car.definitions] into [Car.definitionLibrary] before mutating it. */
    private fun ensureLibrarySeeded(car: Car): Car {
        if (car.definitionLibrary.isNotEmpty() || !car.definitions.hasDefinitionSource) return car
        val seeded = DefinitionEntry(
            // The id the car's draft.json may already name.
            id = Car.LEGACY_DEFINITION_ID,
            name = car.definitions.primaryFileName ?: "Default",
            definitions = car.definitions.normalized(),
            maps = car.setup.maps,
            kfzwSwitchMaps = car.setup.kfzwSwitchMaps,
        )
        return persistCar(
            car.copy(
                definitionLibrary = listOf(seeded),
                revisions = car.revisions.map {
                    if (it.definitionId == null || it.definitionId == Car.LEGACY_DEFINITION_ID) it.copy(definitionId = seeded.id) else it
                },
            )
        )
    }

    fun setRevisionName(carId: String, number: Int, name: String) {
        updateRevision(carId, number) { it.copy(name = name.trim()) }
    }

    /** Re-parents a revision. R0 has no parent; a revision cannot be its own parent. */
    fun setRevisionParent(carId: String, number: Int, parent: Int?) {
        require(number != 0 || parent == null) { "Rev. 0 has no parent" }
        require(parent != number) { "${revLabel(number)} cannot be its own parent" }
        if (parent != null) require(requireCar(carId).revisions.any { it.number == parent }) { "No revision $parent" }
        updateRevision(carId, number) { it.copy(parent = parent) }
    }

    fun setFlashedOn(carId: String, number: Int, date: LocalDate?) {
        updateRevision(carId, number) { it.copy(flashedOn = date?.toString()) }
    }

    /**
     * The tuner's own mark: [number] is the revision on the car (null clears it), every other revision's flag is
     * cleared, and [flashedOn], when given, is the date it was flashed.
     */
    fun setOnTheCar(carId: String, number: Int?, flashedOn: LocalDate? = null) = locked {
        val car = requireCar(carId)
        if (number != null) require(car.revisions.any { it.number == number }) { "No revision $number" }
        persistCar(
            car.copy(
                revisions = car.revisions.map {
                    val marked = it.number == number
                    it.copy(onTheCar = marked, flashedOn = flashedOn?.takeIf { marked }?.toString() ?: it.flashedOn)
                },
                manualMarkThroughRevision = number?.let { car.latestRevision?.number },
            )
        )
        Unit
    }

    /** Records the car's VIN, [Car.normalizeVin]ed (blank clears it). */
    fun setVin(carId: String, raw: String?): Car = updateCar(carId) { it.copy(vin = Car.normalizeVin(raw)) }

    /** Renames [carId], trimming surrounding whitespace; refuses blank names. */
    fun setCarName(carId: String, name: String): Car {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "A car needs a name" }
        return updateCar(carId) { it.copy(name = trimmed) }
    }

    /** Persists a user-loaded or user-saved profile under `<root>/profiles/` atomically. */
    fun saveUserProfile(profile: ConfigurationProfile) = locked {
        val name = profile.name.trim()
        require(name.isNotEmpty()) { "A profile needs a name" }
        val file = File(profilesDir, userProfileFileName(name))
        writeAtomic(file, json.encodeToString(ConfigurationProfile.serializer(), profile))
    }

    /**
     * Persists [profile] under `<root>/profiles/` and updates [carId] in one operation: stages both `.tmp`
     * files (and a backup when replacing an existing profile) before moving either into place, and restores
     * the profile file if moving `car.json` fails. A backup that cannot be put back stays, and the failure names it.
     */
    fun saveUserProfileAndUpdateCar(
        profile: ConfigurationProfile,
        carId: String,
        mutate: (Car) -> Car,
    ): Car = locked {
        val name = profile.name.trim()
        require(name.isNotEmpty()) { "A profile needs a name" }
        val current = requireCar(carId)
        val updated = mutate(current).withHardwareInSettings()
        val profileFile = File(profilesDir, userProfileFileName(name))
        val carFile = File(carDir(carId), CAR_FILE)
        val profileText = json.encodeToString(ConfigurationProfile.serializer(), profile)
        val carText = json.encodeToString(Car.serializer(), updated)
        val profileTmp = File(profileFile.absoluteFile.parentFile, profileFile.name + ".tmp")
        val carTmp = File(carFile.absoluteFile.parentFile, carFile.name + ".tmp")
        var profileBackup: File? = null
        var profileMoved = false
        try {
            Files.createDirectories(profileFile.absoluteFile.parentFile.toPath())
            Files.createDirectories(carFile.absoluteFile.parentFile.toPath())
            profileTmp.writeText(profileText, Charsets.UTF_8)
            carTmp.writeText(carText, Charsets.UTF_8)
            if (profileFile.isFile) {
                val dir = profileFile.absoluteFile.parentFile
                var n = 1
                var backup: File
                while (true) {
                    val suffix = if (n == 1) ".bak" else ".bak$n"
                    backup = File(dir, profileFile.name + suffix)
                    if (!Files.exists(backup.toPath(), LinkOption.NOFOLLOW_LINKS)) break
                    n++
                }
                try {
                    Files.copy(profileFile.toPath(), backup.toPath())
                } catch (copyError: Exception) {
                    runCatching { Files.deleteIfExists(backup.toPath()) }
                    throw copyError
                }
                profileBackup = backup
            }
            moveOver(profileTmp, profileFile)
            profileMoved = true
            moveOver(carTmp, carFile)
            profileBackup?.delete()
            published.value = published.value.map { if (it.id == carId) updated else it }
            updated
        } catch (e: Exception) {
            val backup = profileBackup
            val restored = !profileMoved || runCatching {
                if (backup != null && backup.isFile) {
                    runCatching { moveOver(backup, profileFile) }
                        .getOrElse { defaultAtomicMove(backup.toPath(), profileFile.toPath()) }
                } else {
                    profileFile.delete()
                }
            }.isSuccess
            profileTmp.delete()
            carTmp.delete()
            if (restored) backup?.delete()
            else if (backup != null) throw IOException("${e.message}; the earlier profile is kept as '${backup.name}'", e)
            throw e
        }
    }

    /** Loads all readable persisted user profiles from `<root>/profiles/`, skipping malformed files. */
    fun loadUserProfiles(): List<ConfigurationProfile> = locked {
        profilesDir.listFiles { f -> f.isFile && f.name.endsWith(PROFILE_FILE_SUFFIX) }.orEmpty()
            .sortedBy { it.name }
            .mapNotNull { file ->
                runCatching {
                    ProfileCatalog.decodeProfileJson(readSharedText(file))
                }.getOrNull()
            }
    }

    /** Sets the 5120-hack mode of the car's open BIN: its revision's or its draft's, and no other revision's. */
    fun setHack5120(carId: String, enabled: Boolean): Car = updateCar(carId) { car ->
        val bin = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File)
        val open = bin?.let { revisionOpenAs(car, it) }?.number
        car.copy(
            hack5120 = enabled,
            draftHack5120 = if (bin != null && isDraftBin(carId, bin)) enabled else car.draftHack5120,
            revisions = car.revisions.map { if (it.number == open) it.copy(hack5120 = enabled) else it },
        )
    }

    /** A new draft made from revision [parent] starts with that revision's 5120-hack mode and handoff window. */
    fun startDraftHack5120(carId: String, parent: Int): Car =
        updateCar(carId) { car ->
            car.copy(
                draftHack5120 = car.hack5120For(parent),
                draftHandoffWindowSeconds = car.revisions.firstOrNull { it.number == parent }?.handoffWindowSeconds,
            )
        }

    /** Platform of the car's open file, using the current definition or the revision paired with that file. */
    fun platformOfOpenBin(car: Car): ResolvedProjectPlatform {
        val bin = car.workingBin?.takeIf { it.isNotBlank() }?.let(::File)
        val revision = bin?.let { revisionOpenAs(car, it) }
        return ProjectPlatforms.resolve(car, bin, revision, openDefinition(car, revision))
    }

    internal fun cachedOpenBinHack5120(car: Car): Boolean? {
        if (car.family != EcuPlatform.ME7) return false
        val bin = car.workingBin?.takeIf { it.isNotBlank() }?.let(::File)
        val revision = bin?.let { revisionOpenAs(car, it) }
        return ProjectPlatforms.cachedHack5120(car, bin, revision, openDefinition(car, revision))
    }

    private fun openDefinition(car: Car, revision: Revision?): DefinitionEntry? =
        revision?.definitionId?.let { id -> car.effectiveLibrary().firstOrNull { it.id == id } }

    fun platformOfRevision(car: Car, revision: Revision): ResolvedProjectPlatform =
        ProjectPlatforms.resolve(car, revisionBin(car.id, revision.number), revision, car.definitionFor(revision.number))

    fun platformOfDraft(car: Car, bin: File, definitionId: String?): ResolvedProjectPlatform =
        ProjectPlatforms.resolve(car, bin, entry = draftDefinition(car, definitionId))

    internal fun cachedDraftHack5120(car: Car, bin: File, definitionId: String?): Boolean? =
        ProjectPlatforms.cachedHack5120(car, bin, entry = draftDefinition(car, definitionId))

    private fun draftDefinition(car: Car, definitionId: String?): DefinitionEntry? =
        car.effectiveLibrary().firstOrNull { it.id == definitionId }

    /** 5120-hack mode of [file], a BIN or a log of [car]. */
    fun hack5120Of(car: Car, file: File): Boolean? {
        if (isDraftBin(car.id, file)) return car.family == EcuPlatform.ME7 && ProjectPlatforms.resolve(car, file).hack5120
        return revisionHolding(car, file)?.let { car.family == EcuPlatform.ME7 && platformOfRevision(car, it).hack5120 }
    }

    /** Applies [transform] and saves the car. A car whose open BIN changed takes that BIN's 5120-hack mode with it. */
    fun updateCar(carId: String, transform: (Car) -> Car): Car = locked {
        val car = requireCar(carId)
        val changed = transform(car).copy(id = car.id).withHardwareInSettings()
        val sameBin = changed.workingBin == car.workingBin && changed.draftHack5120 == car.draftHack5120
        val updated = if (sameBin) changed else changed.copy(hack5120 = openBinHack5120(changed))
        if (updated == car) car else persistCar(updated)
    }

    fun carDir(carId: String): File = File(carsDir, carId)

    fun revisionBin(carId: String, number: Int): File = File(File(carDir(carId), "revisions"), "R$number.bin")

    /** Created with the revision; its contents belong to whoever stores logs. */
    /** Logs recorded or imported for a car before any BIN revision exists. */
    fun unassignedLogDir(carId: String): File = File(carDir(carId), "logs")

    fun revisionLogDir(carId: String, number: Int): File =
        if (number < 0) unassignedLogDir(carId)
        else File(File(File(carDir(carId), "revisions"), "R$number"), "logs")

    /**
     * Removes a car and its folder. `draft/` is left alone unless [includeDraft] (migration rollback: the
     * caller that owns the draft has discarded it).
     *
     * With [includeDraft] the removal is for good and is checked: the folder is moved out of `cars/` in one
     * step, and when that cannot be done (read-only parent, a Windows lock) this throws and the car is neither
     * touched nor unpublished. A car is therefore never half deleted and still listed as removed.
     */
    fun deleteCar(carId: String, includeDraft: Boolean = false) = locked {
        if (includeDraft) removeCarFolder(carId) else discardCarDir(carId, includeDraft)
        published.value = published.value.filter { it.id != carId }
        if (index.lastCarId == carId) { index = index.copy(lastCarId = null); writeIndex() }
    }

    /** Removes a customer record (migration rollback). */
    fun deleteCustomer(customerId: String) = locked {
        File(customersDir, "$customerId.json").delete()
        _customers.value = _customers.value.filter { it.id != customerId }
        if (index.lastCustomerId == customerId) { index = index.copy(lastCustomerId = null); writeIndex() }
    }

    // ── internals ──────────────────────────────────────────────────────────

    private val indexFile get() = File(root, "projects.json")
    private val customersDir get() = File(root, "customers")
    private val carsDir get() = File(root, "cars")
    private val profilesDir get() = File(root, "profiles")

    private fun userProfileFileName(name: String): String {
        val slug = name.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(40)
            .ifEmpty { "profile" }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
        return "$slug-$hash$PROFILE_FILE_SUFFIX"
    }

    private fun requireCar(carId: String): Car =
        published.value.firstOrNull { it.id == carId } ?: throw NoSuchElementException("No car $carId")

    /** The mode of the BIN [car] has open. A file that is no revision and no draft keeps the mode that was in use. */
    private fun openBinHack5120(car: Car): Boolean {
        val bin = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File) ?: return car.hack5120
        if (isDraftBin(car.id, bin)) return car.draftHack5120 ?: car.hack5120
        return car.hack5120For(revisionOpenAs(car, bin)?.number)
    }

    /**
     * The revision [bin] stands for: the one whose BIN it is, or the newest one copied from it. A car made in the
     * New car screen has the user's own file open until a revision or a draft is opened. Revisions from before
     * [Revision.sourcePath] only know that file's name, so there the file must also still be the same as the copy.
     * null for the draft, and for a file that is no revision.
     */
    fun revisionOpenAs(car: Car, bin: File): Revision? {
        if (isDraftBin(car.id, bin)) return null
        revisionHolding(car, bin)?.let { return it }
        return car.revisions.sortedByDescending { it.number }.firstOrNull { r ->
            r.sourcePath?.let { sameFile(bin, File(it)) }
                ?: (r.sourceFileName == bin.name && sameContent(bin, revisionBin(car.id, r.number)))
        }
    }

    /** The revision of [car] whose BIN or log [file] is, by where it is in the car's folder. */
    fun revisionHolding(car: Car, file: File): Revision? {
        val path = canonical(file).relativeToOrNull(canonical(File(carDir(car.id), "revisions"))) ?: return null
        val number = REVISION_FILE.matchEntire(path.invariantSeparatorsPath)?.groupValues?.get(1)?.toIntOrNull()
        return car.revisions.firstOrNull { it.number == number }
    }

    private fun isDraftBin(carId: String, file: File): Boolean =
        canonical(file).parentFile == canonical(File(carDir(carId), DRAFT_DIR))

    private fun canonical(file: File): File = runCatching { file.canonicalFile }.getOrDefault(file.absoluteFile)

    private fun sameFile(a: File, b: File): Boolean = canonical(a) == canonical(b)

    private fun sameContent(a: File, b: File): Boolean =
        a.isFile && b.isFile && Files.mismatch(a.toPath(), b.toPath()) == -1L

    /** A car from before each revision had its own 5120-hack mode: the car's one setting was used for all of them. */
    private fun Car.withHack5120PerRevision(): Car =
        if (revisions.none { it.hack5120 == null }) this
        else copy(
            revisions = revisions.map { if (it.hack5120 == null) it.copy(hack5120 = hack5120) else it },
            draftHack5120 = draftHack5120 ?: hack5120,
        )

    private fun newCarId(customerId: String, name: String): String {
        require(name.isNotBlank()) { "A car needs a name" }
        require(_customers.value.any { it.id == customerId }) { "No customer $customerId" }
        return UUID.randomUUID().toString()
    }

    private fun updateRevision(carId: String, number: Int, change: (Revision) -> Revision) = locked {
        val car = requireCar(carId)
        require(car.revisions.any { it.number == number }) { "No revision $number" }
        persistCar(car.copy(revisions = car.revisions.map { if (it.number == number) change(it) else it }))
        Unit
    }

    /** The numbers the calculators keep follow the car's hardware, whoever saved them last. */
    private fun Car.withHardwareInSettings(): Car {
        val settings = setup.settings ?: return this
        return copy(setup = setup.copy(settings = settings.withHardware(setup.hardware)))
    }

    /** A new car that arrives with settings (a first-start import) takes its hardware from them. */
    private fun Car.withImportedHardware(): Car {
        val settings = setup.settings ?: return this
        if (setup.hardware != CarHardware()) return withHardwareInSettings()
        return copy(setup = setup.copy(hardware = ProjectMigration.hardwareFrom(family, settings))).withHardwareInSettings()
    }

    /** The tuner's own profile that a new MED17 car takes its settings from; null when it brings its own or has another. */
    private fun CarSetup.ownProfile(family: EcuPlatform, name: String?, source: String?): ConfigurationProfile? {
        if (family != EcuPlatform.MED17 || settings != null || name.isNullOrBlank() || source == Car.BUNDLED_PROFILE) return null
        fun List<ConfigurationProfile>.chosen() = firstOrNull { it.name == name && it.ecuPlatform == family.name }
        if (source == null && ProfileCatalog.loadBundledProfiles().chosen() != null) return null
        return loadUserProfiles().chosen()
    }

    /** Only settings passed in at creation (first-start import) record fitted hardware; profile defaults stay overridable. */
    private fun persistNewCar(new: Car, importedSettings: Boolean): Car {
        val car = if (importedSettings) new.withImportedHardware() else new.withHardwareInSettings()
        writeAtomic(File(carDir(car.id), CAR_FILE), json.encodeToString(Car.serializer(), car))
        published.value = published.value + car
        return car
    }

    private fun persistCar(car: Car): Car {
        writeAtomic(File(carDir(car.id), CAR_FILE), json.encodeToString(Car.serializer(), car))
        published.value = published.value.map { if (it.id == car.id) car else it }
        return car
    }

    private fun writeIndex() = writeAtomic(indexFile, json.encodeToString(Index.serializer(), index))

    /** Moves the car's folder (draft included) into `trash/` in one rename, then clears it out; throws if the rename fails. */
    private fun removeCarFolder(carId: String) {
        val dir = carDir(carId)
        if (!dir.exists()) return
        val trash = File(root, TRASH_DIR)
        val parked = File(trash, "$carId-${UUID.randomUUID()}")
        try {
            Files.createDirectories(trash.toPath())
            Files.move(dir.toPath(), parked.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            throw IOException("Could not remove the car's folder (${e.message ?: e.javaClass.simpleName}); nothing was deleted", e)
        }
        purgeTrash()
    }

    /**
     * Best effort: whatever is left of removed cars is not a car and is never read; a later start clears it.
     * Links are removed as links and never followed, so nothing outside `trash/` is touched.
     */
    private fun purgeTrash() {
        val trash = File(root, TRASH_DIR).toPath()
        if (!Files.isDirectory(trash, LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            Files.walkFileTree(trash, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    dir.toFile().setWritable(true)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink && !attrs.isOther) file.toFile().setWritable(true)
                    runCatching { Files.deleteIfExists(file) }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (dir != trash) runCatching { Files.deleteIfExists(dir) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    /** Removes everything of a car except `draft/`, which is not this store's to touch. */
    private fun discardCarDir(carId: String, includeDraft: Boolean = false) {
        val dir = carDir(carId)
        val draft = File(dir, DRAFT_DIR)
        dir.walkBottomUp()
            .filter { includeDraft || (it != draft && !it.startsWith(draft)) }
            .forEach { it.setWritable(true); it.delete() }   // a directory holding draft/ stays: delete() fails on it
    }

    companion object {
        private const val CAR_FILE = "car.json"
        private const val PROFILE_FILE_SUFFIX = ".mxtprofile.json"

        /** Id of the reserved customer that holds cars without one; real customer ids are UUIDs. */
        const val UNFILED_CUSTOMER_ID = "unfiled"
        const val UNFILED_CUSTOMER_NAME = "Unfiled"
        private const val DRAFT_DIR = "draft"
        /** A revision's BIN or one of its logs, below `revisions/`. */
        private val REVISION_FILE = Regex("""R(\d+)(?:\.bin|/logs/.+)""")
        private const val TRASH_DIR = "trash"

        private val json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /** The store under the app's data folder ([appDataDir]). */
        fun atDefaultLocation(): ProjectStore = ProjectStore(appDataDir())

        /** `-Dmxt.appDataDir`, else the platform's per-user application data folder. */
        fun appDataDir(): File {
            System.getProperty("mxt.appDataDir")?.takeIf { it.isNotBlank() }?.let { base ->
                val worker = System.getProperty("org.gradle.test.worker")?.takeIf { it.isNotBlank() }
                return if (worker != null) File(base, "worker-$worker") else File(base)
            }
            val home = System.getProperty("user.home")
            val os = System.getProperty("os.name").lowercase()
            return when {
                os.contains("mac") -> File(home, "Library/Application Support/MxT")
                os.contains("win") -> File(System.getenv("APPDATA") ?: "$home\\AppData\\Roaming", "MxT")
                else -> File(System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share", "mxt")
            }
        }

        /**
         * Reads UTF-8 text via NIO so Windows opens the file with `FILE_SHARE_DELETE` (unlike
         * `File.readText`), preventing concurrent atomic renames/deletes from hitting sharing violations.
         */
        fun readSharedText(file: File): String =
            String(Files.readAllBytes(file.toPath()), Charsets.UTF_8)

        /** How long [moveOver] waits for a transient Windows sharing/AV lock before giving up. */
        var moveRetryMillis: Long = 2_000L

        /** Test hook for simulating transient Windows lock errors during [moveOver]. */
        var atomicMover: (Path, Path) -> Unit = ::defaultAtomicMove

        fun defaultAtomicMove(source: Path, target: Path) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /** Writes [text] to a `.tmp` sibling and moves it over [file]. */
        fun writeAtomic(file: File, text: String) {
            val dir = file.absoluteFile.parentFile
            Files.createDirectories(dir.toPath())
            val tmp = File(dir, file.name + ".tmp")
            try {
                tmp.writeText(text, Charsets.UTF_8)
                moveOver(tmp, file)
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }

        /**
         * Moves [tmp] over [target], falling back when `ATOMIC_MOVE` is unsupported (e.g. redirected
         * Windows `%APPDATA%` network shares) and retrying transient Windows sharing/access locks
         * (Windows Defender, OneDrive sync, or concurrent readers).
         */
        fun moveOver(tmp: File, target: File) {
            val src = tmp.toPath()
            val dst = target.toPath()
            val deadline = System.nanoTime() + moveRetryMillis * 1_000_000
            var pause = 10L
            while (true) {
                try {
                    atomicMover(src, dst)
                    return
                } catch (e: FileSystemException) {
                    val busy = e is AccessDeniedException || e.javaClass == FileSystemException::class.java
                    if (!busy) throw e
                    if (System.nanoTime() >= deadline) {
                        throw IOException(
                            "Could not replace '${target.name}': it remained in use or access was denied " +
                                "for ${moveRetryMillis / 1000.0} s (${e.message})",
                            e
                        )
                    }
                    Thread.sleep(pause)
                    pause = minOf(pause * 2, 200L)
                }
            }
        }

        /**
         * Copies [source] to [target] through a staging file whose SHA-256 must equal the source's.
         * The staging file is created exclusively with a name of its own beside [target], so no other
         * file (a `<target>.tmp` the user keeps, a link to a BIN) is ever opened or replaced by it.
         */
        fun copyVerified(source: File, target: File) {
            val dir = target.absoluteFile.parentFile
            Files.createDirectories(dir.toPath())
            val tmp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
            var staged = false
            try {
                val expected = sha256(source)
                source.inputStream().use { input ->
                    Files.newOutputStream(tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                        staged = true
                        input.copyTo(output)
                    }
                }
                val actual = sha256(tmp)
                if (actual != expected) {
                    throw IOException("The copy of ${source.name} does not match the original (checksum differs)")
                }
                moveOver(tmp, target)
            } catch (e: Exception) {
                if (staged) tmp.delete()
                throw if (e is IOException) e else IOException("Could not copy ${source.name}: ${e.message}", e)
            }
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
        }
    }
}

/** A [StateFlow] whose value is changed under a lock and handed to the collectors afterwards, outside it. */
private class PublishedState<T>(initial: T) {
    private val flow = MutableStateFlow(initial)
    @Volatile private var latest: T = initial
    val state: StateFlow<T> = flow.asStateFlow()

    /** The newest value; written under the owner's lock, shown to collectors by [publish]. */
    var value: T
        get() = latest
        set(v) { latest = v }

    /** Call with no lock held. Another thread's newer value is published too, in order. */
    fun publish() {
        while (true) {
            val v = latest
            flow.value = v
            if (latest === v) return
        }
    }
}
