package data.logs

import data.project.Car
import data.project.CurrentProject
import data.project.ProjectStore
import data.project.Revision

/**
 * The only place the log code reads the car and revision model. Everything else in `data.logs` and the
 * screens takes a [Car] / revision number and calls the [RevisionLogStore].
 */
object ProjectAccess {
    private var cached: Pair<ProjectStore, RevisionLogStore>? = null

    /** The log store of the project store that is open now. */
    @Synchronized
    fun logs(): RevisionLogStore {
        val project = CurrentProject.store.value
        cached?.takeIf { it.first === project }?.let { return it.second }
        return RevisionLogStore(project).also { cached = project to it }
    }

    fun car(): Car? = CurrentProject.car.value

    /** The revision that is on the car, or null when none is marked. */
    fun onTheCar(car: Car): Revision? = car.revisions.firstOrNull { it.onTheCar }

    /**
     * The revision a tool reads its logs from by default: the one on the car and, when none is marked,
     * the newest. Null for a car without revisions.
     */
    fun defaultRevision(car: Car): Revision? = onTheCar(car) ?: car.latestRevision
}
