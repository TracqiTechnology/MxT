package domain.port

import data.logger.LogSession
import data.logs.CarLogAnalysisSnapshot
import data.logs.CarLogListing
import data.logs.ImportResult
import data.logs.StoredLog
import data.project.Car
import data.project.Revision
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * App-scoped domain port for stored car/revision logs, default revision resolution, and
 * per-car/per-tool log selections.
 *
 * Replaces `ProjectAccess` and `LogChoices` global singletons.
 */
interface CarLogLibraryRepository {
    val changes: StateFlow<Long>

    fun listCar(car: Car): Map<Int, List<StoredLog>>
    /**
     * [listCar] without reading any log's content, for a screen being composed. Implementations read the files left
     * out in the background and bump [changes] when they are in.
     */
    fun listCarCached(car: Car): CarLogListing = CarLogListing(listCar(car))

    fun list(carId: String, revision: Int): List<StoredLog>
    fun count(carId: String, revision: Int): Int
    fun find(carId: String, logId: String): StoredLog?

    fun import(car: Car, revision: Int, files: List<File>): List<ImportResult>
    fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult

    /** Moves [logId] into [targetRevision], remapping any [ToolLogChoice] referencing [logId]. */
    fun moveToRevision(car: Car, logId: String, targetRevision: Int): StoredLog {
        throw UnsupportedOperationException("moveToRevision is not supported by ${javaClass.simpleName}")
    }

    /**
     * Non-blocking snapshot of cached per-log boost/contribution analysis and revision fueling
     * fingerprints for [car]. Implementations schedule background work for cache misses and bump
     * [changes] when ready.
     */
    fun analysisSnapshot(car: Car): CarLogAnalysisSnapshot = CarLogAnalysisSnapshot.EMPTY

    /**
     * Resolved 5120 pressure scale by revision number for [car], including unassigned logs at -1.
     * An absent key is still being read. Implementations without files have only stored values.
     */
    fun resolvedRevisionHack5120(car: Car): Map<Int, Boolean> =
        car.revisions.associate { it.number to car.hack5120For(it.number) } + (UNASSIGNED_REVISION to car.hack5120)

    /** The revision marked on the car, or `null` when none is marked. */
    fun onTheCar(car: Car): Revision?

    /** The revision tools read logs from by default: active revision, else on-the-car, else latest. */
    fun defaultRevision(car: Car): Revision?

    // Per-session user log selection overrides (carId + toolKey)
    data class ToolLogChoice(
        val defaultRevision: Int,
        val ids: Set<String>,
        /** IDs in [ids] added by import that still follow the page's per-log automatic exclusions. */
        val autoImportedIds: Set<String> = emptySet(),
    )

    fun getChoice(carId: String, toolKey: String): ToolLogChoice?
    fun setChoice(carId: String, toolKey: String, choice: ToolLogChoice)
    fun resetChoice(carId: String, toolKey: String)
    fun reloadCount(carId: String, toolKey: String): Int
    fun bumpReload(carId: String, toolKey: String)
    fun clearChoices()

    companion object {
        /** Sentinel revision number for logs saved on a car before its first BIN revision exists. */
        const val UNASSIGNED_REVISION: Int = -1
    }
}
