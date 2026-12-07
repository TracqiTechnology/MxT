package support

import data.model.EcuPlatform
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.Drafts
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Puts a car with an open draft under a test, through the app's own project store: R0 is a copy
 * of [bin] as it is now (the store's own R0, read-only), the draft is created from it with
 * [Drafts.create], and the draft's BIN is the open file ([Drafts.open]). Writes land in
 * [draftBin]; R0 stays at [r0] and keeps the bytes of the source ([r0Sha256]).
 */
class DraftTestCar private constructor(
    val root: File,
    val store: ProjectStore,
    val car: DraftCar,
    val draft: Draft,
    val r0: File,
    val r0Sha256: String,
) {
    val draftBin: File get() = draft.binFile

    /** R0's bytes still hash to what was copied in. */
    fun assertR0Unchanged() {
        check(sha256(r0) == r0Sha256) { "R0 changed: ${r0.path}" }
    }

    fun close() {
        CurrentProject.resetForTesting()
        Drafts.unbind()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    companion object {
        fun sha256(file: File): String =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

        /**
         * A car of [family] made from [bin] (the XDF in the preferences, if one is set, is its
         * definition), with its draft open.
         */
        fun start(
            bin: File,
            family: EcuPlatform = EcuPlatformPreference.platform,
            root: File = Files.createTempDirectory("draft_test_car_").toFile(),
        ): DraftTestCar {
            val store = ProjectStore(root)
            CurrentProject.useStore(store)
            val customer = store.addCustomer("You")
            val xdf = XdfFilePreferences.getStoredFile().takeIf { it.path.isNotEmpty() }
            val car = store.createCar(
                customerId = customer.id, name = "Test car", family = family, stockBin = bin,
                definitions = CarDefinitions(xdf = xdf?.absolutePath), profileName = null, partNumber = null,
            )
            CurrentProject.openCustomer(customer.id)
            CurrentProject.openCar(car.id)
            val draftCar = DraftCar(car.id, store.carDir(car.id))
            val draft = Drafts.create(draftCar)
            Drafts.open(draftCar)
            check(BinFilePreferences.file.value == draft.binFile) { "the draft's BIN must be the open file" }
            val r0 = store.revisionBin(car.id, 0)
            DraftR0Guard.register(r0)
            return DraftTestCar(root, store, draftCar, draft, r0, sha256(r0))
        }
    }
}
