package data.project

import data.model.EcuPlatform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

    init { reload() }

    /** Re-reads everything from disk. */
    fun reload() = locked {
        index = runCatching { json.decodeFromString(Index.serializer(), indexFile.readText()) }.getOrDefault(Index())
        _customers.value = customersDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
            .mapNotNull { runCatching { json.decodeFromString(Customer.serializer(), it.readText()) }.getOrNull() }
            .sortedBy { it.createdAt }
        val readable = mutableListOf<Car>()
        val unreadable = mutableListOf<UnreadableCar>()
        carsDir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.forEach { dir ->
            val file = File(dir, CAR_FILE)
            if (!file.isFile) return@forEach
            try {
                readable += json.decodeFromString(Car.serializer(), file.readText())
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
    ): Car = locked {
        val id = newCarId(customerId, name)
        val now = Instant.now().toString()
        try {
            copyVerified(stockBin, revisionBin(id, 0))
            revisionBin(id, 0).setReadOnly()
            revisionLogDir(id, 0).mkdirs()
            val car = Car(
                id = id, customerId = customerId, name = name.trim(), family = family,
                workingBin = workingBin.absolutePath, definitions = definitions, profileName = profileName,
                partNumber = partNumber, setup = setup, createdAt = now,
                revisions = listOf(
                    Revision(0, r0Name, null, "R0.bin", stockBin.name, null, false, now)
                ),
            )
            persistNewCar(car)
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
    ): Car = locked {
        val id = newCarId(customerId, name)
        try {
            persistNewCar(
                Car(
                    id = id, customerId = customerId, name = name.trim(), family = family,
                    workingBin = workingBin, definitions = definitions, profileName = profileName,
                    partNumber = partNumber, setup = setup, createdAt = Instant.now().toString(),
                )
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
     */
    fun importRevision(
        carId: String, bin: File, name: String, flashedOn: LocalDate?, onTheCar: Boolean, parent: Int? = null,
    ): Revision =
        locked {
            val car = requireCar(carId)
            val number = (car.revisions.maxOfOrNull { it.number } ?: -1) + 1
            require(parent == null || car.revisions.any { it.number == parent }) { "No revision R$parent to import from" }
            val revision = Revision(
                number = number,
                name = name.trim().ifEmpty { bin.nameWithoutExtension },
                parent = parent ?: car.revisions.maxOfOrNull { it.number },
                binFileName = "R$number.bin",
                sourceFileName = bin.name,
                flashedOn = flashedOn?.toString(),
                onTheCar = onTheCar,
                createdAt = Instant.now().toString(),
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
                        revisions = car.revisions.map { if (onTheCar) it.copy(onTheCar = false) else it } + revision
                    )
                )
            } catch (e: Exception) {
                target.setWritable(true); target.delete()
                revisionLogDir(carId, number).deleteRecursively()
                throw e
            }
            revision
        }

    fun setRevisionName(carId: String, number: Int, name: String) {
        updateRevision(carId, number) { it.copy(name = name.trim()) }
    }

    /** Re-parents a revision. R0 has no parent; a revision cannot be its own parent. */
    fun setRevisionParent(carId: String, number: Int, parent: Int?) {
        require(number != 0 || parent == null) { "R0 has no parent" }
        require(parent != number) { "R$number cannot be its own parent" }
        if (parent != null) require(requireCar(carId).revisions.any { it.number == parent }) { "No revision R$parent" }
        updateRevision(carId, number) { it.copy(parent = parent) }
    }

    fun setFlashedOn(carId: String, number: Int, date: LocalDate?) {
        updateRevision(carId, number) { it.copy(flashedOn = date?.toString()) }
    }

    /** Marks [number] as the revision on the car (null clears it); every other revision's flag is cleared. */
    fun setOnTheCar(carId: String, number: Int?) = locked {
        val car = requireCar(carId)
        if (number != null) require(car.revisions.any { it.number == number }) { "No revision R$number" }
        persistCar(car.copy(revisions = car.revisions.map { it.copy(onTheCar = it.number == number) }))
        Unit
    }

    /** Records the car's VIN, [Car.normalizeVin]ed (blank clears it). */
    fun setVin(carId: String, raw: String?): Car = updateCar(carId) { it.copy(vin = Car.normalizeVin(raw)) }

    fun updateCar(carId: String, transform: (Car) -> Car): Car = locked {
        val car = requireCar(carId)
        val updated = transform(car).copy(id = car.id)
        if (updated == car) car else persistCar(updated)
    }

    fun carDir(carId: String): File = File(carsDir, carId)

    fun revisionBin(carId: String, number: Int): File = File(File(carDir(carId), "revisions"), "R$number.bin")

    /** Created with the revision; its contents belong to whoever stores logs. */
    fun revisionLogDir(carId: String, number: Int): File =
        File(File(File(carDir(carId), "revisions"), "R$number"), "logs")

    /** Removes a car and its folder (migration rollback). */
    internal fun deleteCar(carId: String) = locked {
        discardCarDir(carId)
        published.value = published.value.filter { it.id != carId }
        if (index.lastCarId == carId) { index = index.copy(lastCarId = null); writeIndex() }
    }

    /** Removes a customer record (migration rollback). */
    internal fun deleteCustomer(customerId: String) = locked {
        File(customersDir, "$customerId.json").delete()
        _customers.value = _customers.value.filter { it.id != customerId }
        if (index.lastCustomerId == customerId) { index = index.copy(lastCustomerId = null); writeIndex() }
    }

    // ── internals ──────────────────────────────────────────────────────────

    private val indexFile get() = File(root, "projects.json")
    private val customersDir get() = File(root, "customers")
    private val carsDir get() = File(root, "cars")

    private fun requireCar(carId: String): Car =
        published.value.firstOrNull { it.id == carId } ?: throw NoSuchElementException("No car $carId")

    private fun newCarId(customerId: String, name: String): String {
        require(name.isNotBlank()) { "A car needs a name" }
        require(_customers.value.any { it.id == customerId }) { "No customer $customerId" }
        return UUID.randomUUID().toString()
    }

    private fun updateRevision(carId: String, number: Int, change: (Revision) -> Revision) = locked {
        val car = requireCar(carId)
        require(car.revisions.any { it.number == number }) { "No revision R$number" }
        persistCar(car.copy(revisions = car.revisions.map { if (it.number == number) change(it) else it }))
        Unit
    }

    private fun persistNewCar(car: Car): Car {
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

    /** Removes everything of a car except `draft/`, which is not this store's to touch. */
    private fun discardCarDir(carId: String) {
        val dir = carDir(carId)
        val draft = File(dir, DRAFT_DIR)
        dir.walkBottomUp()
            .filter { it != draft && !it.startsWith(draft) }
            .forEach { it.setWritable(true); it.delete() }   // a directory holding draft/ stays: delete() fails on it
    }

    companion object {
        private const val CAR_FILE = "car.json"
        private const val DRAFT_DIR = "draft"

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

        /** Writes [text] to a `.tmp` sibling and moves it over [file]. */
        internal fun writeAtomic(file: File, text: String) {
            val dir = file.absoluteFile.parentFile
            Files.createDirectories(dir.toPath())
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(text)
            moveOver(tmp, file)
        }

        private fun moveOver(tmp: File, target: File) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /** Copies [source] to [target] through a `.tmp` file whose SHA-256 must equal the source's. */
        internal fun copyVerified(source: File, target: File) {
            val dir = target.absoluteFile.parentFile
            Files.createDirectories(dir.toPath())
            val tmp = File(dir, target.name + ".tmp")
            try {
                val expected = sha256(source)
                source.inputStream().use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
                val actual = sha256(tmp)
                if (actual != expected) {
                    throw IOException("The copy of ${source.name} does not match the original (checksum differs)")
                }
                moveOver(tmp, target)
            } catch (e: Exception) {
                tmp.delete()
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
            return digest.digest().joinToString("") { "%02x".format(it) }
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
