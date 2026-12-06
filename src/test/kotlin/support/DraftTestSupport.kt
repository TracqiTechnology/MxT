package support

import data.preferences.bin.BinFilePreferences
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.Drafts
import java.io.File
import java.nio.file.Files

/**
 * Puts a car with an open draft under a test: R0 is a copy of [bin] as it is now, the draft is
 * created from it, and the draft's BIN is the open file. Writes land in [draft]`.binFile`; R0
 * stays at [r0].
 */
class DraftTestCar private constructor(
    val root: File,
    val projects: FakeDraftProjects,
    val car: DraftCar,
    val draft: Draft,
    val r0: File
) {
    val draftBin: File get() = draft.binFile

    fun close() {
        Drafts.unbind()
        root.deleteRecursively()
    }

    companion object {
        fun start(bin: File, carId: String = "test-car"): DraftTestCar {
            val root = Files.createTempDirectory("draft_test_car_").toFile()
            val projects = FakeDraftProjects(File(root, "cars"))
            val car = projects.addCar(carId, bin)
            Drafts.bind(projects)
            val draft = Drafts.create(car)
            Drafts.open(car)
            check(BinFilePreferences.file.value == draft.binFile) { "the draft's BIN must be the open file" }
            return DraftTestCar(root, projects, car, draft, projects.revisions(carId).single().binFile)
        }
    }
}
