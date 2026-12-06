package support

import data.project.draft.DraftCar
import data.project.draft.DraftProjects
import data.project.draft.DraftRevision
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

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
        val r0 = File(File(dir, "R0").also { it.mkdirs() }, bin.name)
        Files.copy(bin.toPath(), r0.toPath(), StandardCopyOption.REPLACE_EXISTING)
        revs[id] = mutableListOf(DraftRevision(0, "Stock", null, r0))
        _current.value = car
        return car
    }

    fun open(id: String) { _current.value = cars.getValue(id) }
    fun close() { _current.value = null }

    override fun revisions(carId: String): List<DraftRevision> = revs[carId].orEmpty().toList()
    override fun onTheCar(carId: String): Int? = flashed[carId]

    override fun addRevision(carId: String, number: Int, name: String, parent: Int, bin: File): DraftRevision {
        val car = cars.getValue(carId)
        val dest = File(File(car.dir, "R$number").also { it.mkdirs() }, bin.name)
        Files.move(bin.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return DraftRevision(number, name, parent, dest).also { revs.getValue(carId) += it }
    }

    override fun setOnTheCar(carId: String, number: Int, at: Instant) { flashed[carId] = number }

    override fun revisionOwning(file: File): Pair<String, DraftRevision>? {
        val target = runCatching { file.canonicalFile }.getOrNull() ?: return null
        for ((id, list) in revs) for (r in list) {
            if (runCatching { r.binFile.canonicalFile }.getOrNull() == target) return id to r
        }
        return null
    }
}
