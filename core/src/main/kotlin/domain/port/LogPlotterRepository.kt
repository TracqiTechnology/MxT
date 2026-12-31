package domain.port

import data.logs.StoredLog
import data.project.Car
import domain.model.logplotter.LogTable
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Domain port supplying stored car logs, sibling cars for cross-car Aggregate Sets, and
 * parsed [LogTable] streams to the Log Plotter without exposing `CurrentProject` or
 * `ProjectAccess` singletons to presentation code.
 */
interface LogPlotterRepository {
    /** Monotonic change counter bumped whenever stored logs or the customer's car roster change. */
    val changes: StateFlow<Long>

    /** All cars in the active project store (used to list sibling cars for cross-car cohorts). */
    fun allCars(): List<Car>

    /** Every stored log belonging to [car], grouped by revision number. */
    fun listCarLogs(car: Car): Map<Int, List<StoredLog>>

    /** Stored logs attached to [carId]'s [revision]. */
    fun listRevisionLogs(carId: String, revision: Int): List<StoredLog>

    /** Load and normalize a CSV/log [file] into a [LogTable], or `null` if unreadable/empty. */
    fun loadLogTable(
        file: File,
        id: String,
        label: String,
        revision: Int?,
        hack5120: Boolean,
        carId: String? = null,
    ): LogTable?

    /** Discover CSV/log files inside a cohort [folder]. */
    fun scanLogFilesInFolder(folder: File): List<File>
}
