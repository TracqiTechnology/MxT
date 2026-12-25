package data.logs

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarDefinitions
import data.project.MapAssignment
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCarLogLibraryRepository
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogLibraryCalibrationRefreshTest {

    @TempDir
    lateinit var tempDir: File

    private val immediate = object : DispatcherProvider {
        override val main: CoroutineDispatcher = Dispatchers.Unconfined
        override val io: CoroutineDispatcher = Dispatchers.Unconfined
        override val default: CoroutineDispatcher = Dispatchers.Unconfined
    }

    private val krkte = TableDefinition(
        tableName = "KRKTE",
        tableDescription = "KRKTE",
        xAxis = null,
        yAxis = null,
        zAxis = AxisDefinition("z", 0, 0x100, 1, 16, 1, 1, "ms/%", "X", "X", emptyList()),
    )

    @Test
    fun `definitions parsed after the first look still give the revisions since the last fuel change`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val store = ProjectStore(File(tempDir, "store"))
        val customer = store.addCustomer("You")
        val created = store.createCar(
            customer.id, "2001 Audi S4", EcuPlatform.ME7, bin,
            CarDefinitions(xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").absolutePath), null, "8D0907551M",
        )
        val controller = AppProjectController(store, dispatchers = immediate)
        controller.openCar(created.id)
        controller.importRevision(created.id, bin, "same fuel", null, false, null)
        val car = controller.openCar.value!!.let {
            it.copy(
                setup = it.setup.copy(
                    maps = mapOf(CalibrationMapSlot.KRKTE.storageKey to MapAssignment("KRKTE", "KRKTE", "ms/%")),
                ),
            )
        }
        val calibration = MutableStateFlow(CalibrationState())
        val library = StoreCarLogLibraryRepository(controller, immediate, calibrationState = { calibration })
        try {
            // The definitions are still being read: nothing can be said about fuel changes yet.
            assertNull(library.analysisSnapshot(car).fuelAgreeingRevisions)
            val before = library.changes.value

            calibration.value = CalibrationState(tableDefinitions = listOf(krkte))

            assertTrue(library.changes.value > before, "screens must be told to resolve their logs again")
            library.analysisSnapshot(car)
            assertEquals(setOf(0, 1), library.analysisSnapshot(car).fuelAgreeingRevisions)
        } finally {
            library.close()
            controller.close()
        }
    }
}
