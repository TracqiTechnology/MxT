package replay

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.preferences.platform.EcuPlatformPreference
import data.project.CarDefinitions
import data.project.CurrentProject
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.Drafts
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The real-wiring sessions on the draft flow. [open] does what [ReplayHarness.open] does (private
 * copies of the XDF and BIN, the app's own parse), but the BIN is the source of a car: it becomes
 * the car's R0 through the project store, a draft is created from R0 and opened, and the returned
 * [ReplaySession] works on the DRAFT's BIN. Every write of the session lands there; R0 keeps the
 * fixture's bytes, which [assertR0Unchanged] proves at the end of a session.
 *
 * [ReplayHarness] itself is untouched: tools/bug-zoo/run-zoo.sh copies it onto old commits.
 */
object DraftSessions {

    /** What a session started from: the car, its R0 and the hash of the bytes R0 was made from. */
    class Origin(val draft: Draft, val car: DraftCar, val r0: File, val sourceSha256: String, val store: ProjectStore)

    private val origins: MutableMap<ReplaySession, Origin> = Collections.synchronizedMap(IdentityHashMap())

    fun open(
        xdf: File,
        bin: File,
        xdfTransform: ((ByteArray) -> ByteArray)? = null,
        expectNamesFrom: File = xdf,
        timeoutMs: Long = ReplayHarness.DEFAULT_TIMEOUT_MS,
        family: EcuPlatform = EcuPlatformPreference.platform,
    ): ReplaySession {
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        ReplayHarness.ensureStarted()
        val dir = Files.createTempDirectory("mxt-replay").toFile()
        val xdfCopy = File(dir, xdf.name)
        val source = File(dir, bin.name)
        val xdfBytes = xdf.readBytes()
        xdfCopy.writeBytes(xdfTransform?.invoke(xdfBytes) ?: xdfBytes)
        bin.copyTo(source)
        val expectedNames = XdfParser.parseToList(ByteArrayInputStream(expectNamesFrom.readBytes()))
            .second.map { it.tableName }

        val store = ProjectStore(File(dir, "store"))
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val car = store.createCar(
            customerId = customer.id, name = "Session car", family = family, stockBin = source,
            definitions = CarDefinitions(xdf = xdfCopy.absolutePath), profileName = null, partNumber = null,
        )
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)
        val draftCar = DraftCar(car.id, store.carDir(car.id))
        val draft = Drafts.create(draftCar)
        Drafts.open(draftCar)
        val sha = sha256(source)
        source.delete()

        return ReplaySession(dir, xdfCopy, draft.binFile, expectedNames, timeoutMs).also {
            origins[it] = Origin(draft, draftCar, store.revisionBin(car.id, 0), sha, store)
            it.load()
        }
    }

    fun originOf(session: ReplaySession): Origin =
        origins[session] ?: error("This session was not opened through DraftSessions")

    /** R0 is still the bytes the session's BIN fixture had. */
    fun assertR0Unchanged(session: ReplaySession) {
        val origin = originOf(session)
        check(sha256(origin.r0) == origin.sourceSha256) { "R0 changed during the session: ${origin.r0.path}" }
    }

    fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
