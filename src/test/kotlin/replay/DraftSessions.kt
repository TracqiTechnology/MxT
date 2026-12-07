package replay

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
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

        val origin = startCar(dir, source, CarDefinitions(xdf = xdfCopy.absolutePath), family)
        return ReplaySession(dir, xdfCopy, origin.draft.binFile, expectedNames, timeoutMs).also {
            origins[it] = origin
            it.load()
        }
    }

    /**
     * A car whose R0 is a copy of [source] (deleted afterwards), under [dir]'s own store, with its draft
     * created and open: the draft's BIN is what the preferences hold from here on. The setup of the car
     * is what the preferences hold now (map assignments, settings): a session opens its BIN under the
     * user's current setup, as ReplayHarness.open left the preferences alone.
     */
    fun startCar(dir: File, source: File, definitions: CarDefinitions, family: EcuPlatform): Origin {
        // The store lives beside the session's folder, not in it: closing the session removes its folder,
        // and R0 must still be there when the test ends (support.DraftR0Guard checks it then).
        val storeRoot = Files.createTempDirectory("mxt-replay-store").toFile()
        val store = ProjectStore(File(storeRoot, "store"))
        CurrentProject.useStore(store)
        val customer = store.addCustomer("You")
        val car = store.createCar(
            customerId = customer.id, name = "Session car", family = family, stockBin = source,
            definitions = definitions, profileName = null, partNumber = null,
            setup = data.project.PrefsBridge.captureSetup("Session car"),
        )
        CurrentProject.openCustomer(customer.id)
        CurrentProject.openCar(car.id)
        val draftCar = DraftCar(car.id, store.carDir(car.id))
        val draft = Drafts.create(draftCar)
        Drafts.open(draftCar)
        val sha = sha256(source)
        source.delete()
        support.DraftR0Guard.register(store.revisionBin(car.id, 0), cleanup = storeRoot)
        return Origin(draft, draftCar, store.revisionBin(car.id, 0), sha, store)
    }

    /** Registers [session] (built by a caller that loads its definitions its own way) as started from [origin]. */
    fun adopt(session: ReplaySession, origin: Origin): ReplaySession = session.also { origins[it] = origin }

    fun originOf(session: ReplaySession): Origin =
        origins[session] ?: error("This session was not opened through DraftSessions")

    /**
     * The app restarted on the same car: the car is opened again from a new store on the same root, as
     * `Main.main()` does. The car's record says the draft is its BIN, so the preferences point at the draft.
     * (The preferences are not cleared first: that would be recorded into the car as "no BIN".)
     */
    fun reopenSameCar(session: ReplaySession) {
        val origin = originOf(session)
        CurrentProject.startup(ProjectStore(origin.store.root))
        check(CurrentProject.car.value?.id == origin.car.id) { "the car is not open after the restart" }
        check(BinFilePreferences.getStoredFile().canonicalFile == origin.draft.binFile.canonicalFile) {
            "after the restart the open BIN must be the draft: ${BinFilePreferences.getStoredFile()}"
        }
        session.awaitShownMatchesDisk()
    }

    /** R0 is still the bytes the session's BIN fixture had. */
    fun assertR0Unchanged(session: ReplaySession) {
        val origin = originOf(session)
        check(sha256(origin.r0) == origin.sourceSha256) { "R0 changed during the session: ${origin.r0.path}" }
    }

    fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
