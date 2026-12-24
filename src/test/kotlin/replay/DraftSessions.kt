package replay

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import domain.port.DispatcherProvider
import support.AppDispatchers
import support.DraftR0Guard
import support.TestCarFixture
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Pure store-backed real-wiring sessions on the draft flow, backed by [TestCarFixture].
 *
 * The source BIN becomes the car's R0 through [ProjectStore], a draft is created from R0 and
 * opened, and the returned [ReplaySession] works on the draft's BIN. R0 keeps the fixture's
 * bytes, verified by [DraftR0Guard] when the test ends.
 */
object DraftSessions {

    /** What a session started from: the car, its R0, its hash, and its store/fixture. */
    class Origin(
        val draft: Draft,
        val car: DraftCar,
        val r0: File,
        val sourceSha256: String,
        val store: ProjectStore,
        val fixture: TestCarFixture,
    )

    private val origins: MutableMap<ReplaySession, Origin> = Collections.synchronizedMap(IdentityHashMap())

    fun open(
        xdf: File,
        bin: File,
        xdfTransform: ((ByteArray) -> ByteArray)? = null,
        expectNamesFrom: File = xdf,
        timeoutMs: Long = ReplayHarness.DEFAULT_TIMEOUT_MS,
        family: EcuPlatform = EcuPlatform.ME7,
        setup: CarSetup = CarSetup(),
        dispatchers: DispatcherProvider = AppDispatchers,
    ): ReplaySession {
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-replay").toFile()
        val xdfCopy = File(dir, xdf.name)
        val source = File(dir, bin.name)
        val xdfBytes = xdf.readBytes()
        xdfCopy.writeBytes(xdfTransform?.invoke(xdfBytes) ?: xdfBytes)
        bin.copyTo(source)
        val expectedNames = XdfParser.parseToList(ByteArrayInputStream(expectNamesFrom.readBytes()))
            .second.map { it.tableName }

        val previous = ReplayHarness.activeFixture
        val origin = startCar(dir, source, CarDefinitions(xdf = xdfCopy.absolutePath), family, setup, dispatchers)
        return ReplaySession(
            dir = dir,
            xdfFile = xdfCopy,
            binFile = origin.draft.binFile,
            expectedNames = expectedNames,
            timeoutMs = timeoutMs,
            fixture = origin.fixture,
            ownsFixture = true,
            previousFixture = previous,
        ).also {
            origins[it] = origin
            it.load()
        }
    }

    /**
     * A car whose R0 is a copy of [source] (deleted afterwards), under its own [TestCarFixture],
     * with its draft created and open. R0 cleanup is delegated to [DraftR0Guard] so closing the
     * session never deletes R0 before the end-of-test hash check.
     */
    fun startCar(
        dir: File,
        source: File,
        definitions: CarDefinitions,
        family: EcuPlatform = EcuPlatform.ME7,
        setup: CarSetup = CarSetup(),
        dispatchers: DispatcherProvider = AppDispatchers,
    ): Origin {
        val storeRoot = Files.createTempDirectory("mxt-replay-store").toFile()
        val storeDir = File(storeRoot, "store")
        val fixture = TestCarFixture(root = storeDir, dispatchers = dispatchers, deleteRootOnClose = false)
        val customer = fixture.ensureCustomer("You")
        val car = fixture.controller.createCar(
            customerId = customer.id,
            name = "Session car",
            family = family,
            stockBin = source,
            definitions = definitions,
            profileName = null,
            partNumber = null,
            setup = setup,
        )
        fixture.controller.openCustomer(customer.id)
        fixture.controller.openCar(car.id)
        val draftCar = DraftCar(car.id, fixture.store.carDir(car.id))
        val draft = fixture.drafts.create(draftCar)
        fixture.drafts.open(draftCar)
        val sha = sha256(source)
        source.delete()
        val r0 = fixture.store.revisionBin(car.id, 0)
        DraftR0Guard.register(r0, cleanup = storeRoot)
        ReplayHarness.setActiveFixture(fixture)
        return Origin(draft, draftCar, r0, sha, fixture.store, fixture)
    }

    /** Registers [session] (built by a caller that loads its definitions its own way) as started from [origin]. */
    fun adopt(session: ReplaySession, origin: Origin): ReplaySession = session.also { origins[it] = origin }

    fun originOf(session: ReplaySession): Origin =
        origins[session] ?: error("This session was not opened through DraftSessions")

    /**
     * The app restarted on the same car: the car is opened again from a fresh [TestCarFixture]
     * on the same store root, as `Main.main()` does.
     */
    fun reopenSameCar(session: ReplaySession) {
        val origin = originOf(session)
        val newFixture = TestCarFixture(root = origin.store.root, deleteRootOnClose = false)
        session.swapFixture(newFixture)
        newFixture.controller.startup()
        check(newFixture.openCar?.id == origin.car.id) { "the car is not open after the restart" }
        val openBin = newFixture.controller.openBinFlow.value
        check(openBin.canonicalFile == origin.draft.binFile.canonicalFile) {
            "after the restart the open BIN must be the draft: $openBin"
        }
        session.awaitShownMatchesDisk()
    }

    fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}
