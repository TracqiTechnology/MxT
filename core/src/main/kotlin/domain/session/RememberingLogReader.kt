package domain.session

import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.port.FuelTrimLogOutcome
import domain.port.LogSessionRepository
import domain.port.ProjectWorkspaceRepository
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import java.io.File
import java.io.IOException
import java.lang.ref.SoftReference
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files

/**
 * The log reader of the status dots. A scan needs the same logs for several pages, and a write starts a new scan but
 * changes no log. So a parse is kept until one of its files, the column names or a file's pressure scale changes, or
 * until the memory is needed.
 */
class RememberingLogReader(
    private val reader: LogSessionRepository,
    private val workspace: ProjectWorkspaceRepository,
) : LogSessionRepository by reader {

    private class Kept(private val most: Int) : LinkedHashMap<List<Any?>, SoftReference<Any>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<List<Any?>, SoftReference<Any>>) = size > most
    }

    /** Whole logs. A scan asks for about six; the rest leaves room for a changed selection. */
    private val parses = Kept(most = 12)

    /** A few numbers per log. Range asks for each log by itself, so these must not push out the parses. */
    private val summaries = Kept(most = 1_000)

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
    ): EcuLogAdapter.ParsedLdrpidLogs = parseLdrpidLogs(
        ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress, minThrottleAngle = 80.0,
    )

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedLdrpidLogs =
        parses.remember(files, "ldrpid", ecuModule.platform, label, emptyMessage, kfldimxXSlope, carIs5120, minThrottleAngle) {
            if (minThrottleAngle == 80.0) {
                reader.parseLdrpidLogs(ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress)
            } else {
                reader.parseLdrpidLogs(ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress, minThrottleAngle)
            }
        }

    override suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
    ): EcuLogAdapter.ParsedOptimizerLogs =
        parses.remember(files, "optimizer", ecuModule.platform, label, minThrottleAngle) {
            reader.parseOptimizerLogs(ecuModule, files, label, minThrottleAngle)
        }

    override suspend fun summarizeKfmiopEnvelope(
        ecuModule: EcuModule,
        files: List<File>,
        normalizedKfmiop: Map3d?,
    ): Kfmiop.LoggedEnvelopeSummary? =
        summaries.remember(files, "envelope", ecuModule.platform, normalizedKfmiop) {
            reader.summarizeKfmiopEnvelope(ecuModule, files, normalizedKfmiop)
        }

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome =
        parses.remember(files, "fuel trim") { reader.loadFuelTrimFiles(files) }

    private suspend fun <T : Any?> Kept.remember(files: List<File>, vararg asked: Any?, read: suspend () -> T): T {
        val state = workspace.state.value
        val key = asked.toList() + state.logHeaders + state.med17LogHeaders +
            files.map { listOf(it, it.lastModified(), it.length(), workspace.hack5120Of(it)) }
        synchronized(this) { get(key)?.get() }?.let {
            @Suppress("UNCHECKED_CAST")
            return it as T
        }
        return holdingOpen(files) { allOpened ->
            read().also { value ->
                if (allOpened && value != null) synchronized(this) { put(key, SoftReference<Any>(value)) }
            }
        }
    }
}

/**
 * Runs [read] while [files] are held open, and tells it whether all of them could be opened and read. A parser leaves
 * out a file that another program has locked, and not every one says so: only a read with all files open may be kept.
 * Holding them open keeps such a lock away until the read is done. A byte is read because a Windows byte-range lock
 * lets a file be opened.
 */
internal inline fun <T> holdingOpen(files: List<File>, read: (allOpened: Boolean) -> T): T {
    val opened = mutableListOf<SeekableByteChannel>()
    try {
        var readable = 0
        for (file in files) {
            try {
                val channel = Files.newByteChannel(file.toPath())
                opened += channel
                channel.read(ByteBuffer.allocate(1))
                readable++
            } catch (_: IOException) {
                break
            }
        }
        return read(readable == files.size)
    } finally {
        opened.forEach { it.close() }
    }
}
