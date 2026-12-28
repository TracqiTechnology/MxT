package support

import data.model.EcuPlatform
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import replay.ReplayHarness
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** Where the first write's copy of the open revision lies in [carDir] until the write is confirmed. */
fun firstWriteCopy(carDir: File): File = File(File(carDir, "draft"), "first-write.bin")

/**
 * Puts a car with an open draft under a test, through the app's own store-backed [TestCarFixture]:
 * R0 is a copy of [bin] as it is now (the store's own R0, read-only), the draft is created from
 * it with [domain.port.DraftRepository.create], and the draft's BIN is the open file. Writes land
 * in [draftBin]; R0 stays at [r0] and keeps the bytes of the source ([r0Sha256]).
 */
class DraftTestCar private constructor(
    val fixture: TestCarFixture,
    val root: File,
    val store: ProjectStore,
    val car: DraftCar,
    val draft: Draft,
    val r0: File,
    val r0Sha256: String,
    private val ownsFixture: Boolean,
) {
    val draftBin: File get() = draft.binFile

    fun close() {
        if (ownsFixture) {
            if (ReplayHarness.activeFixture === fixture) {
                ReplayHarness.setActiveFixture(null)
            }
            fixture.close()
        }
    }

    companion object {
        fun sha256(file: File): String =
            MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

        fun fromFixture(fixture: TestCarFixture, opened: TestCarFixture.OpenedCar): DraftTestCar {
            val draftCar = requireNotNull(opened.draftCar) { "OpenedCar has no draftCar" }
            val draft = requireNotNull(opened.draft) { "OpenedCar has no open draft" }
            val r0 = requireNotNull(opened.r0Bin) { "OpenedCar has no R0 bin" }
            val sha = opened.r0Sha256 ?: sha256(r0)
            return DraftTestCar(
                fixture = fixture,
                root = fixture.root,
                store = fixture.store,
                car = draftCar,
                draft = draft,
                r0 = r0,
                r0Sha256 = sha,
                ownsFixture = false,
            )
        }

        /**
         * A car of [family] made from [bin] (and optional [xdf]), with its draft open, backed by
         * an isolated [TestCarFixture].
         */
        fun start(
            bin: File,
            family: EcuPlatform = EcuPlatform.ME7,
            xdf: File? = null,
            root: File = Files.createTempDirectory("draft_test_car_").toFile(),
        ): DraftTestCar {
            val fixture = TestCarFixture(root = root, deleteRootOnClose = true)
            ReplayHarness.setActiveFixture(fixture)
            val opened = fixture.openCar(
                family = family,
                bin = bin,
                xdf = xdf,
                openDraft = true,
                awaitParse = xdf != null,
                awaitDefinitions = xdf != null,
            )
            val draftCar = requireNotNull(opened.draftCar)
            val draft = requireNotNull(opened.draft)
            val r0 = requireNotNull(opened.r0Bin)
            check(TestCarFixture.sameFile(fixture.controller.openBinFlow.value, draft.binFile)) {
                "the draft's BIN must be the open file"
            }
            return DraftTestCar(
                fixture = fixture,
                root = root,
                store = fixture.store,
                car = draftCar,
                draft = draft,
                r0 = r0,
                r0Sha256 = opened.r0Sha256 ?: sha256(r0),
                ownsFixture = true,
            )
        }
    }
}
