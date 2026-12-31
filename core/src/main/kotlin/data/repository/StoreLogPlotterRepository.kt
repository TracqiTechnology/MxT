package data.repository

import data.logs.LogChannelCheck
import data.logs.StoredLog
import data.project.Car
import domain.model.logplotter.AggregateSetAnalyzer
import domain.model.logplotter.LogTable
import domain.model.logplotter.UniversalLogLoader
import domain.port.AppProjectRepository
import domain.port.CarLogLibraryRepository
import domain.port.LogPlotterRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure store-backed [LogPlotterRepository] backed by [AppProjectRepository] and
 * [CarLogLibraryRepository] with zero `CurrentProject` or `ProjectAccess` references.
 */
class StoreLogPlotterRepository(
    private val project: AppProjectRepository,
    private val logLibrary: CarLogLibraryRepository,
) : LogPlotterRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val tick = AtomicLong(0L)
    private val _changes = MutableStateFlow(0L)
    override val changes: StateFlow<Long> = _changes.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(project.cars, logLibrary.changes).collect {
                _changes.value = tick.incrementAndGet()
            }
        }
    }

    override fun allCars(): List<Car> = project.cars.value

    override fun listCarLogs(car: Car): Map<Int, List<StoredLog>> = logLibrary.listCar(car)

    override fun listRevisionLogs(carId: String, revision: Int): List<StoredLog> =
        logLibrary.list(carId, revision)

    override fun loadLogTable(
        file: File,
        id: String,
        label: String,
        revision: Int?,
        hack5120: Boolean,
        carId: String?,
    ): LogTable? = runCatching {
        val timeName = carId?.let { owner ->
            project.cars.value.firstOrNull { it.id == owner }?.let {
                LogChannelCheck.timeNameFor(it, logLibrary.effectiveSettingsFor(it))
            }
        }
        UniversalLogLoader.load(file, id, label, revision, hack5120, timeName)
    }.getOrNull()?.takeIf { it.rowCount > 0 }

    override fun scanLogFilesInFolder(folder: File): List<File> =
        AggregateSetAnalyzer.scanLogFilesInFolder(folder)

    override fun close() {
        scope.cancel()
    }
}
