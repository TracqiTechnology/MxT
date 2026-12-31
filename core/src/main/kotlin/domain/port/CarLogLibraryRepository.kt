package domain.port

import data.logger.LogSession
import data.logs.CarLogAnalysisSnapshot
import data.logs.CarLogListing
import data.logs.ImportResult
import data.logs.StoredLog
import data.profile.ConfigurationProfile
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

    /** Settings in force for channel checks, including the recorded profile before the first save. */
    fun effectiveSettingsFor(car: Car): ConfigurationProfile?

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
    /**
     * Stores [session] in [revision] of [car] as it was when the recording started, and marks that revision on the
     * car if it was not yet. Throws [LogSavedButNotMarked] when the log is stored and the mark is not.
     */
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
        /**
         * The revision that was open when the pick was made. Once another one is open, a page that corrects maps
         * drops the pick where its maps differ between the two. Held in memory only.
         */
        val openRevision: Int? = null,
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

        /**
         * The revision new logs of [car] go to: the newest finished one, if it is newer than the one on the car, has
         * no logs in [listing] yet and no mark was made by hand since it was finished; else the one on the car. With
         * none on the car, the newest. null without revisions: the logs are the car's own.
         */
        fun logTarget(car: Car, listing: CarLogListing): Revision? {
            val newest = car.latestRevision ?: return null
            val onTheCar = car.revisions.firstOrNull { it.onTheCar } ?: return newest
            val waits = newest.number > onTheCar.number &&
                newest.number > (car.manualMarkThroughRevision ?: UNASSIGNED_REVISION) &&
                !holdsLogs(listing, newest.number)
            return if (waits) newest else onTheCar
        }

        /** Whether [revision] has a log; one that is not read yet, or cannot be, is a log all the same. */
        fun holdsLogs(listing: CarLogListing, revision: Int): Boolean =
            !listing.byRevision[revision].isNullOrEmpty() ||
                (listing.unread + listing.unreadable).any { it.parentFile?.parentFile?.name == "R$revision" }
    }
}

/** The recording is stored as [log], but its revision could not be marked on the car; saving it again marks it. */
class LogSavedButNotMarked(val log: StoredLog, cause: Throwable) : Exception(cause.message ?: cause.javaClass.simpleName, cause)
