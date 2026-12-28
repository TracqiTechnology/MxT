package domain.session

import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.port.FuelTrimLogOutcome
import domain.port.LogSessionRepository
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import java.io.File
import java.lang.ref.SoftReference

/**
 * The log reader of the status dots. A scan needs the same logs for several pages, and a write starts a new scan but
 * changes no log. So a parsed selection is kept until one of its files or [readAs], what else decides how a file is
 * read, changes, or until the memory is needed.
 */
class RememberingLogReader(
    private val reader: LogSessionRepository,
    private val readAs: (List<File>) -> Any?,
) : LogSessionRepository by reader {

    private val kept = object : LinkedHashMap<List<Any?>, SoftReference<Any>>(MOST_KEPT, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<List<Any?>, SoftReference<Any>>) = size > MOST_KEPT
    }

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
    ): EcuLogAdapter.ParsedLdrpidLogs =
        remember(files, "ldrpid", ecuModule.platform, label, emptyMessage, kfldimxXSlope, carIs5120) {
            reader.parseLdrpidLogs(ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress)
        }

    override suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedOptimizerLogs =
        remember(files, "optimizer", ecuModule.platform, label, minThrottleAngle, keep = { it.fatalError == null }) {
            reader.parseOptimizerLogs(ecuModule, files, label, minThrottleAngle)
        }

    override suspend fun summarizeKfmiopEnvelope(
        ecuModule: EcuModule,
        files: List<File>,
        normalizedKfmiop: Map3d?,
    ): Kfmiop.LoggedEnvelopeSummary? =
        remember(files, "envelope", ecuModule.platform, normalizedKfmiop) {
            reader.summarizeKfmiopEnvelope(ecuModule, files, normalizedKfmiop)
        }

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome =
        remember(files, "fuel trim", keep = { it is FuelTrimLogOutcome.Loaded }) { reader.loadFuelTrimFiles(files) }

    /** Only what could be read is kept: a file that is locked now may be readable in the next scan. */
    private suspend fun <T : Any?> remember(
        files: List<File>,
        vararg asked: Any?,
        keep: (T & Any) -> Boolean = { true },
        read: suspend () -> T,
    ): T {
        val key = asked.toList() + files.map { listOf(it, it.lastModified(), it.length()) } + listOf(readAs(files))
        synchronized(kept) { kept[key]?.get() }?.let {
            @Suppress("UNCHECKED_CAST")
            return it as T
        }
        return read().also { value ->
            if (value != null && keep(value)) synchronized(kept) { kept[key] = SoftReference<Any>(value) }
        }
    }

    private companion object {
        /** A scan asks for about six parses; the rest leaves room for a changed selection. */
        const val MOST_KEPT = 12
    }
}
