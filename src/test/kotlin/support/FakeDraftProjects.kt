package support

import data.project.draft.DraftCar
import data.project.draft.DraftProjects
import data.project.draft.DraftRevision
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/**
 * In-memory stand-in for the project store, laid out like one on disk:
 * `<root>/<carId>/R<n>/<bin name>`. Tests use it to put a car with an R0 under the draft workflow.
 */
class FakeDraftProjects(val root: File) : DraftProjects {
    private val cars = LinkedHashMap<String, DraftCar>()
    private val revs = HashMap<String, MutableList<DraftRevision>>()
    private val flashed = HashMap<String, Int>()
    private val _current = MutableStateFlow<DraftCar?>(null)
    override val currentCar: StateFlow<DraftCar?> = _current

    /** Adds a car whose R0 is a copy of [bin], and makes it current. */
    fun addCar(id: String, bin: File): DraftCar {
        val dir = File(root, id).also { it.mkdirs() }
        val car = DraftCar(id, dir)
        cars[id] = car
        val r0 = File(File(dir, "revisions").also { it.mkdirs() }, "R0.bin")
        Files.copy(bin.toPath(), r0.toPath(), StandardCopyOption.REPLACE_EXISTING)
        revs[id] = mutableListOf(DraftRevision(0, "Stock", null, r0))
        _current.value = car
        return car
    }

    fun open(id: String) { _current.value = cars.getValue(id) }
    fun close() { _current.value = null }

    override fun car(carId: String): DraftCar? = cars[carId]
    override fun revisions(carId: String): List<DraftRevision> = revs[carId].orEmpty().toList()
    override fun onTheCar(carId: String): Int? = flashed[carId]

    override fun addRevision(carId: String, name: String, parent: Int, bin: File): DraftRevision {
        val car = cars.getValue(carId)
        val number = revs.getValue(carId).maxOf { it.number } + 1
        val dest = File(File(car.dir, "revisions").also { it.mkdirs() }, "R$number.bin")
        Files.copy(bin.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return DraftRevision(number, name, parent, dest).also { revs.getValue(carId) += it }
    }

    override fun markFlashed(carId: String, number: Int, on: LocalDate) { flashed[carId] = number }

    private val working = HashMap<String, File>()
    override fun setWorkingBin(carId: String, bin: File) { working[carId] = bin }
    fun workingBin(carId: String): File? = working[carId]

    override fun revisionOwning(file: File): Pair<String, DraftRevision>? {
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return null
        for ((id, list) in revs) for (r in list) {
            if (runCatching { r.binFile.canonicalFile }.getOrNull() == target) return id to r
        }
        return null
    }
}
