package data.logs

import data.logger.CsvExporter
import data.logger.LogSession
import data.project.Car
import data.project.ProjectStore
import data.project.revLabel
import domain.session.holdingOpen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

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
    /** Stable within a car: the revision (or `logs` when no BIN revision exists) and the file name. */
    val id: String get() = if (revision == RevisionLogStore.UNASSIGNED_REVISION) "logs/${file.name}" else "R$revision/${file.name}"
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
fun ImportResult.summary(revision: Int): String {
    val dest = RevisionLogStore.revisionLabel(revision)
    return when (this) {
        is ImportResult.Imported -> "Imported $fileName into $dest" + if (log.name != fileName) " as ${log.name}" else ""
        is ImportResult.AlreadyIn -> "$fileName is already in ${RevisionLogStore.revisionLabel(this.revision)}"
        is ImportResult.Refused -> reason
        is ImportResult.Failed -> "Couldn't import $fileName into $dest: $reason"
    }
}

/**
 * A car's logs as far as they are known without reading one. [unread] are the files that would have to be read and
 * nobody has tried yet; [unreadable] are the ones that were tried and could not be opened or read. [byRevision] leaves
 * both out, except a log its `logs.json` lists, which is there without what only reading it tells.
 */
data class CarLogListing(
    val byRevision: Map<Int, List<StoredLog>>,
    val unread: List<File> = emptyList(),
    val unreadable: List<File> = emptyList(),
)

/**
 * The logs inside each revision's log folder (`ProjectStore.revisionLogDir`). A log is copied in byte for
 * byte (checksum-verified, then moved into place) and never changed afterwards. A `logs.json` beside the
 * files records where each came from and what the file stated about itself; a file in the folder that it
 * does not list is read on listing and shown with an unknown origin.
 */
class RevisionLogStore(
    private val project: ProjectStore,
    private val timeNameForCar: (String) -> String?,
    private val inspect: ((File) -> LogFacts)? = null,
) {
    @Serializable
    private data class IndexEntry(
        val fileName: String,
        val origin: LogOrigin,
        val originalName: String,
        val addedAt: String,
        val sha256: String,
        val facts: LogFacts,
        /** Older DS1 entries stored the raw time span even when the cells held milliseconds. */
        val normalizedDs1Duration: Boolean = false,
    )

    @Serializable
    private data class Index(val schemaVersion: Int = 1, val entries: List<IndexEntry> = emptyList())

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private data class CachedFacts(val timeName: String?, val answer: Pair<String, LogFacts>)

    /** Facts of unindexed files by path, size and mtime. A Setup rename can change recognition without editing the file. */
    private val unindexed = ConcurrentHashMap<Triple<String, Long, Long>, CachedFacts>()

    private fun cached(key: Triple<String, Long, Long>, timeName: String?): Pair<String, LogFacts>? =
        unindexed[key]?.takeIf { it.timeName == timeName }?.answer

    /** Files that could not be opened or read. Another program may let go of one without changing its key. */
    private val failed = ConcurrentHashMap.newKeySet<Triple<String, Long, Long>>()

    /** By path, held while that file is read. Nothing takes [lock] while holding one. */
    private val reading = ConcurrentHashMap<String, Any>()

    /** Test hook: told of every try to read a file. */
    var onRead: ((File) -> Unit)? = null

    private val _changes = MutableStateFlow(0L)

    /** Counts up whenever a log is added, or a listing reads one that had failed; screens re-read their lists on it. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    private fun dir(carId: String, revision: Int): File = project.revisionLogDir(carId, revision)
    private fun indexFile(dir: File) = File(dir, INDEX)

    private fun readIndex(dir: File): Index = try {
        indexFile(dir).takeIf { it.isFile }?.let { json.decodeFromString(Index.serializer(), ProjectStore.readSharedText(it)) } ?: Index()
    } catch (_: Exception) {
        Index()
    }

    private fun writeIndex(dir: File, index: Index) =
        ProjectStore.writeAtomic(indexFile(dir), json.encodeToString(Index.serializer(), index))

    /** The logs of one revision, oldest first. */
    fun list(carId: String, revision: Int): List<StoredLog> = listReading(carId) { listLocked(carId, revision, it) }

    /** The logs of every revision of [car] (plus any pre-BIN car logs), by revision number. */
    fun listCar(car: Car): Map<Int, List<StoredLog>> = listReading(car.id) { listCarLocked(car, it) }

    /** [listCar] for a caller that must not wait for a file to be read, such as a screen being composed. */
    fun listCarNow(car: Car): CarLogListing = synchronized(lock) {
        val left = NotRead(timeNameForCar(car.id))
        CarLogListing(listCarLocked(car, left), left.unread, left.unreadable)
    }

    /**
     * Tries to read those of [files] that have no answer, outside the store's lock so that no listing waits for it.
     * True when a listing now says something else because of this call: it read a file, or one failed for the first
     * time.
     */
    fun detect(files: List<File>, carId: String? = null): Boolean {
        val timeName = carId?.let(timeNameForCar)
        var changed = false
        for (file in files) {
            oneReader(file) { key ->
                if (cached(key, timeName) != null) return@oneReader
                val answer = read(file, timeName)
                if (answer == null) {
                    if (failed.add(key)) changed = true
                } else {
                    unindexed[key] = CachedFacts(timeName, answer)
                    failed.remove(key)
                    changed = true
                }
            }
        }
        return changed
    }

    /** Whether there is an answer for [file] as it is now. */
    fun isRead(file: File, carId: String? = null): Boolean = cached(fileKey(file), carId?.let(timeNameForCar)) != null

    /** Whether [file], as it is now, could not be read and has not been since. */
    fun isUnreadable(file: File, carId: String? = null): Boolean =
        fileKey(file).let { it in failed && cached(it, carId?.let(timeNameForCar)) == null }

    /** Forgets the failures of [file] as it no longer is: deleted or changed. True when there was one. */
    fun forgetFailures(file: File): Boolean {
        val now = if (file.isFile) fileKey(file) else null
        return failed.removeIf { it.first == file.absolutePath && it != now }
    }

    private fun fileKey(file: File) = Triple(file.absolutePath, file.length(), file.lastModified())

    /**
     * One caller reads a file at a time. Another one waits and then finds the answer, so that a file that has become
     * free is read once, and its pages are told once. [block] gets the file as it is when its turn has come.
     */
    private fun <T> oneReader(file: File, block: (key: Triple<String, Long, Long>) -> T): T =
        synchronized(reading.computeIfAbsent(file.absolutePath) { Any() }) { block(fileKey(file)) }

    /** What [file] is, or null when it could not be opened or read to its end, which says nothing about it. */
    private fun read(file: File, timeName: String?): Pair<String, LogFacts>? {
        onRead?.invoke(file)
        return try {
            holdingOpen(listOf(file)) { opened ->
                if (!opened) return@holdingOpen null
                val sha = ProjectStore.sha256(file)
                val facts = inspect?.invoke(file) ?: LogDetector.inspect(file, timeName)
                // The detector answers "not a log" when a read failed under it, and only its reason says so.
                if (facts.reason?.startsWith(DETECTOR_COULD_NOT_READ) == true) null else sha to facts
            }
        } catch (_: Exception) {
            null
        }
    }

    /** The answer for [file], read now if there is none; null when it cannot be read. */
    private fun readInPlace(file: File, timeName: String?): Pair<String, LogFacts>? {
        var recovered = false
        val answer = oneReader(file) { key ->
            cached(key, timeName) ?: read(file, timeName)?.also {
                unindexed[key] = CachedFacts(timeName, it)
                recovered = failed.remove(key)
            }
        }
        // The screens that list without reading were told it is unreadable.
        if (recovered) _changes.update { it + 1 }
        return answer
    }

    /** What a listing could not answer without reading, and what has already been read for it. */
    private class NotRead(val timeName: String?, val got: Map<File, Pair<String, LogFacts>?> = emptyMap()) {
        val unread = mutableListOf<File>()
        val unreadable = mutableListOf<File>()
    }

    /** [list], with every file it needs read outside the store's lock, so that no [listCarNow] waits for a read. */
    private fun <T> listReading(carId: String, list: (NotRead) -> T): T {
        val timeName = timeNameForCar(carId)
        val got = mutableMapOf<File, Pair<String, LogFacts>?>()
        while (true) {
            val left = NotRead(timeName, got)
            val listed = synchronized(lock) { list(left) }
            val missing = left.unread + left.unreadable
            if (missing.isEmpty()) return listed
            for (file in missing) got[file] = readInPlace(file, timeName)
        }
    }

    private fun listCarLocked(car: Car, left: NotRead?): Map<Int, List<StoredLog>> = buildMap {
        val unassigned = listLocked(car.id, UNASSIGNED_REVISION, left)
        if (unassigned.isNotEmpty()) put(UNASSIGNED_REVISION, unassigned)
        for (rev in car.revisions) {
            put(rev.number, listLocked(car.id, rev.number, left))
        }
    }

    fun count(carId: String, revision: Int): Int =
        listReading(carId) { listLocked(carId, revision, it, refreshLegacyDurations = false).size }

    fun find(carId: String, id: String): StoredLog? {
        val prefix = id.substringBefore('/')
        val revision = if (prefix == "logs") UNASSIGNED_REVISION else prefix.removePrefix("R").toIntOrNull() ?: return null
        return list(carId, revision).firstOrNull { it.id == id }
    }

    /** With [left] given, a file that would have to be read is added to it instead of being read in place. */
    private fun listLocked(
        carId: String,
        revision: Int,
        left: NotRead? = null,
        refreshLegacyDurations: Boolean = true,
    ): List<StoredLog> {
        val timeName = if (left != null) left.timeName else timeNameForCar(carId)
        val dir = dir(carId, revision)
        val files = dir.listFiles { f ->
            f.isFile &&
                f.name != INDEX &&
                !f.name.endsWith(".tmp") &&
                !f.name.endsWith(".ecu", ignoreCase = true) &&
                !f.name.startsWith(".")
        } ?: return emptyList()
        val byName = readIndex(dir).entries.associateBy { it.fileName }
        return files.mapNotNull { file ->
            val entry = byName[file.name]
            if (entry != null) {
                val oldDs1Duration = refreshLegacyDurations && !entry.normalizedDs1Duration &&
                    entry.facts.kind == LogKind.DS1_CSV && entry.facts.durationSeconds != null
                val facts = if (oldDs1Duration) {
                    // Until the file is read its stored span may be milliseconds: list the log without one.
                    entry.facts.copy(durationSeconds = cachedOrRead(file, timeName, left)?.second?.durationSeconds)
                } else {
                    entry.facts
                }
                StoredLog(carId, revision, file, entry.origin, entry.originalName, entry.addedAt, entry.sha256, facts)
            } else {
                val (sha, facts) = cachedOrRead(file, timeName, left) ?: return@mapNotNull null
                if (!facts.recognised) null
                else StoredLog(carId, revision, file, LogOrigin.UNKNOWN, file.name, null, sha, facts)
            }
        }.sortedWith(compareBy({ it.addedAt ?: "" }, { it.name }))
    }

    private fun cachedOrRead(file: File, timeName: String?, left: NotRead?): Pair<String, LogFacts>? {
        val key = fileKey(file)
        cached(key, timeName)?.let { return it }
        if (left == null) return readInPlace(file, timeName)
        // A file that changed since it was read for this listing keeps that answer.
        if (file in left.got) return left.got[file]
        (if (key in failed) left.unreadable else left.unread).add(file)
        return null
    }

    /** Imports each of [sources] into R[revision] of [car]; one result per file, in order. */
    fun import(car: Car, revision: Int, sources: List<File>): List<ImportResult> =
        sources.map { importOne(car, revision, it) }

    fun importOne(car: Car, revision: Int, source: File): ImportResult = synchronized(lock) {
        val name = source.name
        try {
            if (revision != UNASSIGNED_REVISION && car.revisions.none { it.number == revision }) {
                return ImportResult.Failed(name, "${car.name} has no ${revLabel(revision)}")
            }
            val facts = LogDetector.inspect(source, timeNameForCar(car.id))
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
            val facts = LogDetector.inspect(tmp, timeNameForCar(car.id))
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

    private fun existing(car: Car, sha: String): StoredLog? {
        listLocked(car.id, UNASSIGNED_REVISION).firstOrNull { it.sha256 == sha }?.let { return it }
        return car.revisions.sortedBy { it.number }.firstNotNullOfOrNull { rev ->
            listLocked(car.id, rev.number).firstOrNull { it.sha256 == sha }
        }
    }

    /**
     * Crash-safely moves [logId] into [targetRevision]: copies and SHA-256-verifies into the target
     * revision's log folder and atomically writes the target `logs.json` BEFORE removing the entry
     * from the source revision's `logs.json` and deleting the old file. The old file is deleted only
     * after the file now in place has been read and has the bytes the old one has now; a checksum a
     * `logs.json` recorded earlier proves neither.
     */
    fun moveToRevision(car: Car, logId: String, targetRevision: Int): StoredLog = synchronized(lock) {
        require(targetRevision == UNASSIGNED_REVISION || car.revisions.any { it.number == targetRevision }) {
            "${car.name} has no ${revLabel(targetRevision)}"
        }
        val prefix = logId.substringBefore('/')
        val sourceRevision = if (prefix == "logs") UNASSIGNED_REVISION else prefix.removePrefix("R").toIntOrNull()
            ?: throw IllegalArgumentException("Invalid log id: $logId")
        val existing = listLocked(car.id, sourceRevision).firstOrNull { it.id == logId }
            ?: throw IllegalArgumentException("Log not found: $logId")
        if (existing.revision == targetRevision) return@synchronized existing

        val sha = ProjectStore.sha256(existing.file)
        val destDir = dir(car.id, targetRevision)
        destDir.mkdirs()
        // A move that stopped after its copy left the same bytes there: finish it, without a second file.
        // A file that only claims to be this log (damaged since, or unreadable) is kept but loses its entry.
        val (same, stale) = listLocked(car.id, targetRevision)
            .filter { it.sha256 == existing.sha256 || it.sha256 == sha }
            .partition { hasBytes(it.file, sha) }
        val staleNames = stale.map { it.name }.toSet()
        val copied = same.firstOrNull()?.file
        val destFile = copied ?: freeName(destDir, existing.name).also { ProjectStore.copyVerified(existing.file, it) }
        val addedAt = existing.addedAt ?: Instant.now().toString()
        val movedEntry = IndexEntry(
            fileName = destFile.name,
            origin = existing.origin,
            originalName = existing.originalName,
            addedAt = addedAt,
            sha256 = sha,
            facts = existing.facts,
            normalizedDs1Duration = existing.facts.kind == LogKind.DS1_CSV,
        )
        val others = readIndex(destDir).entries.filter { it.fileName != destFile.name && it.fileName !in staleNames }
        try {
            writeIndex(destDir, Index(entries = others + movedEntry))
        } catch (e: Exception) {
            if (copied == null) destFile.delete()
            throw if (e is IOException) e else IOException(e.message, e)
        }

        // Copy companion ME7Logger .ecu definition if one sits beside the moved log.
        copyCompanionEcu(existing.facts, existing.file, destDir)

        if (!hasBytes(destFile, sha)) {
            runCatching { writeIndex(destDir, Index(entries = others)) }
            throw IOException("The copy of ${existing.name} does not match the original (checksum differs)")
        }

        // Destination is now safely committed; remove source entry and file.
        val srcDir = dir(car.id, sourceRevision)
        val srcIndex = readIndex(srcDir)
        val filtered = srcIndex.entries.filter { it.fileName != existing.name }
        if (filtered.size != srcIndex.entries.size) {
            writeIndex(srcDir, Index(entries = filtered))
        }
        existing.file.delete()

        val moved = StoredLog(
            carId = car.id,
            revision = targetRevision,
            file = destFile,
            origin = existing.origin,
            originalName = existing.originalName,
            addedAt = addedAt,
            sha256 = sha,
            facts = existing.facts,
        )
        _changes.value = _changes.value + 1
        moved
    }

    /** Whether [file], read now, has the checksum [sha]; false when it cannot be read. */
    private fun hasBytes(file: File, sha: String): Boolean =
        runCatching { ProjectStore.sha256(file) == sha }.getOrDefault(false)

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
            val entry = IndexEntry(
                target.name, origin, originalName, Instant.now().toString(), sha, facts,
                normalizedDs1Duration = facts.kind == LogKind.DS1_CSV,
            )
            writeIndex(dir, Index(entries = index.entries.filter { it.fileName != target.name } + entry))
            copyCompanionEcu(facts, source, dir)
            val log = StoredLog(carId, revision, target, origin, originalName, entry.addedAt, sha, facts)
            _changes.value = _changes.value + 1
            return ImportResult.Imported(originalName, log)
        } catch (e: Exception) {
            target.delete()
            throw if (e is IOException) e else IOException(e.message, e)
        }
    }

    /**
     * Issue #241 item 5: when importing an ME7Logger CSV that names `Used EcuDefinition file: <name>.ecu`,
     * copy that `.ecu` beside the imported log if it sits next to [source] or in `../ecus/<name>.ecu`.
     */
    private fun copyCompanionEcu(facts: LogFacts, source: File, destDir: File) {
        if (facts.kind != LogKind.ME7LOGGER_CSV) return
        val ecuName = extractSafeEcuFileName(facts.headerLines) ?: return
        val destEcu = File(destDir, ecuName)
        if (destEcu.exists()) return
        val candidates = listOfNotNull(
            source.parentFile?.let { File(it, ecuName) },
            source.parentFile?.parentFile?.let { File(File(it, "ecus"), ecuName) },
        )
        val found = candidates.firstOrNull { it.isFile } ?: return
        runCatching { ProjectStore.copyVerified(found, destEcu) }
    }


    /**
     * `name.csv`, else `name (2).csv`, `name (3).csv`: an existing file is never replaced, and a name the store
     * keeps for itself or hides from listings (`logs.json`, `*.tmp`, a leading dot) or that Windows forbids
     * (`<>:"/\|?*`, trailing dots/spaces, DOS device names) is never given to a log.
     */
    private fun freeName(dir: File, name: String): File {
        val safe = sanitizeFileName(name)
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
        internal fun extractSafeEcuFileName(headerLines: List<String>): String? {
            val raw = headerLines.firstNotNullOfOrNull { line ->
                val idx = line.indexOf("Used EcuDefinition file:", ignoreCase = true)
                if (idx < 0) null else line.substring(idx + "Used EcuDefinition file:".length).trim().ifEmpty { null }
            } ?: return null
            val base = raw.replace('\\', '/').substringAfterLast('/').trim()
            if (base.isEmpty() || !base.endsWith(".ecu", ignoreCase = true)) return null
            if (".." in base || '/' in base || '\\' in base) return null
            return base
        }

        const val INDEX = "logs.json"

        /** How [LogDetector] begins its reason when a read failed. */
        private const val DETECTOR_COULD_NOT_READ = "could not be read"

        /** Sentinel revision number for logs recorded/imported on a car that has no BIN revision yet. */
        const val UNASSIGNED_REVISION = -1

        /** Display label for a revision number (`"Rev. 0"`, `"Rev. 1"`, or `"Car logs"` when [UNASSIGNED_REVISION]). */
        fun revisionLabel(revision: Int): String =
            if (revision == UNASSIGNED_REVISION) "Car logs" else revLabel(revision)

        private val WINDOWS_ILLEGAL_CHARS = Regex("""[<>:"/\\|?*\u0000-\u001F]""")
        private val WINDOWS_RESERVED_STEMS = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )

        fun sanitizeFileName(name: String): String {
            var cleaned = name
                .replace(WINDOWS_ILLEGAL_CHARS, "_")
                .trimStart('.')
                .trimEnd(' ', '.')
                .ifBlank { "log.csv" }
            if (cleaned.endsWith(".tmp", ignoreCase = true)) {
                cleaned = cleaned.dropLast(4) + "-tmp"
            }
            val stem = cleaned.substringBeforeLast('.', cleaned)
            if (stem.uppercase(java.util.Locale.ROOT) in WINDOWS_RESERVED_STEMS) {
                cleaned = "_$cleaned"
            }
            return cleaned
        }
    }
}
