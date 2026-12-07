package data.logs

import data.logger.CsvExporter
import data.logger.LogSession
import data.project.Car
import data.project.ProjectStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.Instant

enum class LogOrigin { IMPORTED, RECORDED, UNKNOWN }

/** A log stored in a revision's log folder. */
data class StoredLog(
    val carId: String,
    val revision: Int,
    val file: File,
    val origin: LogOrigin,
    /** The name the file had where it came from. */
    val originalName: String,
    /** ISO instant the file was imported or recorded; null for a file nobody registered. */
    val addedAt: String?,
    val sha256: String,
    val facts: LogFacts,
) {
    /** Stable within a car: the revision and the file name. */
    val id: String get() = "R$revision/${file.name}"
    val name: String get() = file.name
}

sealed interface ImportResult {
    val fileName: String

    data class Imported(override val fileName: String, val log: StoredLog) : ImportResult
    data class AlreadyIn(override val fileName: String, val revision: Int, val log: StoredLog) : ImportResult
    data class Refused(override val fileName: String, val reason: String) : ImportResult
    data class Failed(override val fileName: String, val reason: String) : ImportResult
}

/** The one-line text a screen shows for [this]. */
fun ImportResult.summary(revision: Int): String = when (this) {
    is ImportResult.Imported -> "Imported $fileName into R$revision" + if (log.name != fileName) " as ${log.name}" else ""
    is ImportResult.AlreadyIn -> "$fileName is already in R${this.revision}"
    is ImportResult.Refused -> reason
    is ImportResult.Failed -> "Couldn't import $fileName into R$revision: $reason"
}

/**
 * The logs inside each revision's log folder (`ProjectStore.revisionLogDir`). A log is copied in byte for
 * byte (checksum-verified, then moved into place) and never changed afterwards. A `logs.json` beside the
 * files records where each came from and what the file stated about itself; a file in the folder that it
 * does not list is read on listing and shown with an unknown origin.
 */
class RevisionLogStore(private val project: ProjectStore) {
    @Serializable
    private data class IndexEntry(
        val fileName: String,
        val origin: LogOrigin,
        val originalName: String,
        val addedAt: String,
        val sha256: String,
        val facts: LogFacts,
    )

    @Serializable
    private data class Index(val schemaVersion: Int = 1, val entries: List<IndexEntry> = emptyList())

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    /** Detection results for files nobody registered, keyed by path, size and mtime. */
    private val unindexed = HashMap<Triple<String, Long, Long>, Pair<String, LogFacts>>()

    private val _changes = MutableStateFlow(0L)

    /** Counts up whenever a log is added; screens re-read their lists on it. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    private fun dir(carId: String, revision: Int): File = project.revisionLogDir(carId, revision)
    private fun indexFile(dir: File) = File(dir, INDEX)

    private fun readIndex(dir: File): Index = try {
        indexFile(dir).takeIf { it.isFile }?.let { json.decodeFromString(Index.serializer(), it.readText()) } ?: Index()
    } catch (_: Exception) {
        Index()
    }

    private fun writeIndex(dir: File, index: Index) =
        ProjectStore.writeAtomic(indexFile(dir), json.encodeToString(Index.serializer(), index))

    /** The logs of one revision, oldest first. */
    fun list(carId: String, revision: Int): List<StoredLog> = synchronized(lock) { listLocked(carId, revision) }

    /** The logs of every revision of [car], by revision number. */
    fun listCar(car: Car): Map<Int, List<StoredLog>> = synchronized(lock) {
        car.revisions.associate { it.number to listLocked(car.id, it.number) }
    }

    fun count(carId: String, revision: Int): Int = list(carId, revision).size

    fun find(carId: String, id: String): StoredLog? {
        val revision = id.substringBefore('/').removePrefix("R").toIntOrNull() ?: return null
        return list(carId, revision).firstOrNull { it.id == id }
    }

    private fun listLocked(carId: String, revision: Int): List<StoredLog> {
        val dir = dir(carId, revision)
        val files = dir.listFiles { f -> f.isFile && f.name != INDEX && !f.name.endsWith(".tmp") && !f.name.startsWith(".") }
            ?: return emptyList()
        val byName = readIndex(dir).entries.associateBy { it.fileName }
        return files.mapNotNull { file ->
            val entry = byName[file.name]
            if (entry != null) {
                StoredLog(carId, revision, file, entry.origin, entry.originalName, entry.addedAt, entry.sha256, entry.facts)
            } else {
                val key = Triple(file.absolutePath, file.length(), file.lastModified())
                val (sha, facts) = unindexed.getOrPut(key) { ProjectStore.sha256(file) to LogDetector.inspect(file) }
                if (!facts.recognised) null
                else StoredLog(carId, revision, file, LogOrigin.UNKNOWN, file.name, null, sha, facts)
            }
        }.sortedWith(compareBy({ it.addedAt ?: "" }, { it.name }))
    }

    /** Imports each of [sources] into R[revision] of [car]; one result per file, in order. */
    fun import(car: Car, revision: Int, sources: List<File>): List<ImportResult> =
        sources.map { importOne(car, revision, it) }

    fun importOne(car: Car, revision: Int, source: File): ImportResult = synchronized(lock) {
        val name = source.name
        try {
            if (car.revisions.none { it.number == revision }) {
                return ImportResult.Failed(name, "${car.name} has no R$revision")
            }
            val facts = LogDetector.inspect(source)
            when (val verdict = LogPolicy.judge(name, facts, car.family)) {
                is LogPolicy.Verdict.Refused -> return ImportResult.Refused(name, verdict.text)
                LogPolicy.Verdict.Accepted -> Unit
            }
            val sha = ProjectStore.sha256(source)
            existing(car, sha)?.let { return ImportResult.AlreadyIn(name, it.revision, it) }
            register(car.id, revision, source, name, LogOrigin.IMPORTED, sha, facts)
        } catch (e: Exception) {
            ImportResult.Failed(name, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Stores [session] in R[revision] as a recording of the Logger. The text is written to a temporary
     * file in the log folder, then registered like an import; a name already taken gets a number.
     */
    fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult = synchronized(lock) {
        val dir = dir(car.id, revision)
        var tmp: File? = null
        try {
            dir.mkdirs()
            tmp = File.createTempFile("recording", ".csv.tmp", dir)
            CsvExporter.export(session, tmp)
            val facts = LogDetector.inspect(tmp)
            if (!facts.recognised) return ImportResult.Failed(fileName, "the recording is not a readable log: ${facts.reason}")
            val sha = ProjectStore.sha256(tmp)
            val stored = register(car.id, revision, tmp, fileName, LogOrigin.RECORDED, sha, facts)
            stored
        } catch (e: Exception) {
            ImportResult.Failed(fileName, e.message ?: e.javaClass.simpleName)
        } finally {
            tmp?.delete()
        }
    }

    private fun existing(car: Car, sha: String): StoredLog? =
        car.revisions.sortedBy { it.number }.firstNotNullOfOrNull { rev ->
            listLocked(car.id, rev.number).firstOrNull { it.sha256 == sha }
        }

    /** Copies [source] into the folder under a name that is free, verifies it, records it. */
    private fun register(
        carId: String, revision: Int, source: File, originalName: String,
        origin: LogOrigin, sha: String, facts: LogFacts,
    ): ImportResult {
        val dir = dir(carId, revision)
        dir.mkdirs()
        val target = freeName(dir, originalName)
        ProjectStore.copyVerified(source, target)
        try {
            val index = readIndex(dir)
            val entry = IndexEntry(target.name, origin, originalName, Instant.now().toString(), sha, facts)
            writeIndex(dir, Index(entries = index.entries.filter { it.fileName != target.name } + entry))
            val log = StoredLog(carId, revision, target, origin, originalName, entry.addedAt, sha, facts)
            _changes.value = _changes.value + 1
            return ImportResult.Imported(originalName, log)
        } catch (e: Exception) {
            target.delete()
            throw if (e is IOException) e else IOException(e.message, e)
        }
    }

    /**
     * `name.csv`, else `name (2).csv`, `name (3).csv`: an existing file is never replaced, and a name the store
     * keeps for itself or hides from listings (`logs.json`, `*.tmp`, a leading dot) is never given to a log.
     */
    private fun freeName(dir: File, name: String): File {
        val safe = name.replace('/', '_').replace('\\', '_').trimStart('.').ifBlank { "log.csv" }
            .let { if (it.endsWith(".tmp", ignoreCase = true)) it.dropLast(4) + "-tmp" else it }
        var candidate = File(dir, safe)
        var n = 2
        val stem = safe.substringBeforeLast('.', safe)
        val ext = safe.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        while (candidate.exists() || candidate.name.equals(INDEX, ignoreCase = true)) {
            candidate = File(dir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    companion object {
        const val INDEX = "logs.json"
    }
}
