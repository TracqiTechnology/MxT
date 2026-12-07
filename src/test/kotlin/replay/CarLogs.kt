package replay

import data.logs.ImportResult
import data.logs.ProjectAccess
import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import data.project.Car
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectMigration
import data.project.ProjectStore
import java.io.File
import java.nio.file.Files

/**
 * The open car a tool screen reads its logs from: the car a draft session already opened, else the car the
 * session's preferences describe (its BIN and definitions, as [ProjectMigration.adoptPreferences] makes it), or a
 * car of the current family over a stand-in BIN when nothing is loaded, with [logs] imported into the revision the
 * tools read ("N logs from R0").
 * There is no other way to give a tool screen logs: the file dialogs only import into a revision.
 * Close it with [CurrentProject.resetForTesting].
 */
object CarLogs {
    fun open(logs: List<File>, family: EcuPlatform? = null): Car {
        // A draft session's car (DraftSessions, ReplayCar, DraftTestCar) is already open: its revision takes the
        // logs and its draft stays open, so the tools still write to the draft.
        CurrentProject.car.value?.takeIf { family == null || it.family == family }?.let { return importInto(it, logs) }
        val store = ProjectStore(Files.createTempDirectory("mxt-car-logs").toFile().also { it.deleteOnExit() })
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val adopted = if (family == null) ProjectMigration.adoptPreferences(store, customer) else null
        val car = adopted?.takeIf { it.revisions.isNotEmpty() } ?: run {
            adopted?.let { store.deleteCar(it.id) }
            val bin = Files.createTempFile("mxt-car-logs", ".bin").toFile().also { it.writeBytes(ByteArray(16)); it.deleteOnExit() }
            store.createCar(customer.id, "Test car", family ?: EcuPlatformPreference.platform, bin, CarDefinitions(), null, null)
        }
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)
        return importInto(CurrentProject.car.value ?: error("The car did not open"), logs)
    }

    private fun importInto(open: Car, logs: List<File>): Car {
        val revision = ProjectAccess.defaultRevision(open)?.number ?: error("The car has no revision")
        ProjectAccess.logs().import(open, revision, logs).forEach {
            check(it is ImportResult.Imported) { "The car did not take a log the test gives its tools: $it" }
        }
        return open
    }
}
