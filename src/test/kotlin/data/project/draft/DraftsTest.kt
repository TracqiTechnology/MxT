package data.project.draft

import data.preferences.bin.BinFilePreferences
import support.FakeDraftProjects
import support.GlobalTestStateSnapshot
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DraftsTest {
    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var root: File
    private lateinit var projects: FakeDraftProjects
    private lateinit var car: DraftCar
    private val stockBytes = ByteArray(256) { (it * 7 + 3).toByte() }

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        root = Files.createTempDirectory("drafts_").toFile()
        val source = File(root, "stock.bin").also { it.writeBytes(stockBytes) }
        projects = FakeDraftProjects(File(root, "cars"))
        Drafts.bind(projects)
        car = projects.addCar("car-a", source)
        BinFilePreferences.setFile(projects.revisions("car-a").single().binFile)
    }

    @AfterTest
    fun tearDown() {
        heldDir?.release()
        Drafts.unbind()
        root.deleteRecursively()
        snapshot.restore()
    }

    private fun r0() = projects.revisions(car.id).single { it.number == 0 }.binFile

    @Test
    fun `create copies the latest revision's bytes and names its parent`() {
        val draft = Drafts.create(car)
        assertEquals(1, draft.number)
        assertEquals(0, draft.parent)
        assertContentEquals(stockBytes, draft.binFile.readBytes())
        assertEquals(File(File(car.dir, "draft"), "R1.bin"), draft.binFile)
        assertEquals(draft.binFile, projects.workingBin(car.id), "the car's working BIN is the draft")
        assertTrue(File(File(car.dir, "draft"), "draft.json").isFile)
    }

    @Test
    fun `a second create is refused and changes nothing on disk`() {
        val draft = Drafts.create(car)
        draft.binFile.appendBytes(byteArrayOf(9))
        val json = File(File(car.dir, "draft"), "draft.json").readText()
        val e = assertFailsWith<DraftRefused> { Drafts.create(car) }
        assertContains(e.reason, "R1 is already the draft")
        assertEquals(stockBytes.size + 1L, draft.binFile.length(), "the draft's own bytes are untouched")
        assertEquals(json, File(File(car.dir, "draft"), "draft.json").readText())
    }

    @Test
    fun `continue returns the same draft and opens its BIN`() {
        val created = Drafts.create(car)
        BinFilePreferences.setFile(r0())
        val opened = assertNotNull(Drafts.open(car))
        assertEquals(created, opened)
        assertEquals(created.binFile, BinFilePreferences.file.value)
    }

    @Test
    fun `finish with a blank name is refused and keeps the draft`() {
        Drafts.create(car)
        assertFailsWith<DraftRefused> { Drafts.finish(car, "   ") }
        assertNotNull(Drafts.draftOf(car))
        assertTrue(File(car.dir, "draft").isDirectory)
    }

    @Test
    fun `finish registers the next revision with its name and parent and removes the draft folder`() {
        val draft = Drafts.create(car)
        Drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        val rev = Drafts.finish(car, "Stage 1 tune")
        assertEquals(1, rev.number)
        assertEquals("Stage 1 tune", rev.name)
        assertEquals(0, rev.parent)
        assertContentEquals(ByteArray(256) { 1 }, rev.binFile.readBytes())
        assertNull(Drafts.draftOf(car))
        assertFalse(File(car.dir, "draft").exists())
        assertContentEquals(stockBytes, r0().readBytes(), "R0 is untouched")
        assertEquals(rev.binFile, BinFilePreferences.file.value, "the open BIN follows the draft into R1")
        assertEquals(rev.binFile, projects.workingBin(car.id), "the car's working BIN follows too")
    }

    @Test
    fun `markFlashed refuses a draft and sets a finished revision on the car`() {
        val draft = Drafts.create(car)
        val e = assertFailsWith<DraftRefused> { Drafts.markFlashed(car, draft.number) }
        assertContains(e.reason, "finish it")
        assertNull(projects.onTheCar(car.id))
        Drafts.finish(car, "First")
        Drafts.markFlashed(car, 1, LocalDate.of(2026, 1, 2))
        assertEquals(1, projects.onTheCar(car.id))
        Drafts.markFlashed(car, 0)
        assertEquals(0, projects.onTheCar(car.id), "R0 can be on the car")
        assertFailsWith<DraftRefused> { Drafts.markFlashed(car, 7) }
    }

    @Test
    fun `the next draft starts from the finished revision's bytes`() {
        val first = Drafts.create(car)
        val edited = ByteArray(256) { 5 }
        first.binFile.writeBytes(edited)
        Drafts.finish(car, "First")
        Drafts.markFlashed(car, 1)
        val next = Drafts.create(car)
        assertEquals(2, next.number)
        assertEquals(1, next.parent)
        assertContentEquals(edited, next.binFile.readBytes())
    }

    @Test
    fun `a leftover draft folder whose number is registered is cleaned up`() {
        val draft = Drafts.create(car)
        // Crash between registering the revision and removing the folder: register by hand, keep draft/.
        val copy = File(root, "crash.bin").also { draft.binFile.copyTo(it) }
        projects.addRevision(car.id, "Crashed", draft.parent, copy)
        assertNull(Drafts.draftOf(car), "a registered number is no draft")
        Drafts.recover(car)
        assertFalse(File(car.dir, "draft").exists())
        assertEquals(1, projects.revisions(car.id).count { it.number == 1 })
    }

    @Test
    fun `a leftover draft folder that no revision's bytes match is kept as the draft`() {
        val draft = Drafts.create(car)
        draft.binFile.writeBytes(ByteArray(256) { 9 })
        // A revision with the same parent but other bytes is not this draft finished.
        projects.addRevision(car.id, "Other", draft.parent, File(root, "other.bin").also { it.writeBytes(ByteArray(256) { 4 }) })
        Drafts.recover(car)
        val kept = assertNotNull(Drafts.draftOf(car))
        assertContentEquals(ByteArray(256) { 9 }, kept.binFile.readBytes())
    }

    @Test
    fun `the draft's number is live and finish registers exactly that number`() {
        val draft = Drafts.create(car)
        assertEquals(1, draft.number)
        projects.addRevision(car.id, "Imported", 0, File(root, "imported.bin").also { it.writeBytes(ByteArray(256) { 4 }) })
        val live = assertNotNull(Drafts.draftOf(car))
        assertEquals(2, live.number, "R1 is taken, so the draft is R2 now")
        assertEquals(2, Drafts.finish(car, "After import").number)
    }

    @Test
    fun `a draft json that does not parse is reported and left alone`() {
        Drafts.create(car)
        val json = File(File(car.dir, "draft"), "draft.json")
        json.writeText("{ not json")
        assertIs<DraftState.Unreadable>(Drafts.stateOf(car))
        val target = Drafts.resolveWriteTarget()
        assertIs<WriteTarget.Refused>(target)
        assertContains(target.reason, "can't be read")
        assertFailsWith<DraftRefused> { Drafts.create(car) }
        assertEquals("{ not json", json.readText())
        assertTrue(File(File(car.dir, "draft"), "R1.bin").isFile)
    }

    @Test
    fun `an unfinished create without draft json is not a draft and is replaced`() {
        val dir = File(car.dir, "draft").also { it.mkdirs() }
        File(dir, "R1.bin").writeBytes(ByteArray(3))
        assertNull(Drafts.draftOf(car))
        val draft = Drafts.create(car)
        assertContentEquals(stockBytes, draft.binFile.readBytes())
    }

    @Test
    fun `write target moves from no car to refused to the draft to refused after finish`() {
        projects.close()
        assertEquals(WriteTarget.Refused("Open a car to write"), Drafts.resolveWriteTarget())
        projects.open(car.id)
        assertEquals(WriteTarget.Refused("Create a draft from R0 to write"), Drafts.resolveWriteTarget())
        val draft = Drafts.create(car)
        assertEquals(WriteTarget.ToDraft(draft), Drafts.resolveWriteTarget(), "creating a draft opens it")
        BinFilePreferences.setFile(r0())
        assertIs<WriteTarget.Refused>(Drafts.resolveWriteTarget(), "the draft exists but its BIN is not the open file")
        Drafts.open(car)
        assertEquals(WriteTarget.ToDraft(draft), Drafts.resolveWriteTarget())
        Drafts.finish(car, "First")
        assertEquals(WriteTarget.Refused("Create a draft from R1 to write"), Drafts.resolveWriteTarget())
    }

    @Test
    fun `the write target follows the open BIN`() {
        val draft = Drafts.create(car)
        Drafts.open(car)
        BinFilePreferences.setFile(r0())
        val target = Drafts.resolveWriteTarget()
        assertIs<WriteTarget.Refused>(target)
        assertContains(target.reason, "R${draft.number}")
    }

    @Test
    fun `a fresh bind over the same folder shows the same draft`() {
        val draft = Drafts.create(car)
        Drafts.unbind()
        val again = FakeDraftProjects(File(root, "cars"))
        // The fake is in-memory; re-register what is on disk the way a real store would reload it.
        again.addCar("car-a", r0())
        Drafts.bind(again)
        val reopened = assertNotNull(Drafts.draftOf(again.currentCar.value!!))
        assertEquals(draft.number, reopened.number)
        assertEquals(draft.parent, reopened.parent)
        assertEquals(draft.createdAt, reopened.createdAt)
    }

    @Test
    fun `lockedReason names R0 and finished revisions and nothing else`() {
        val draft = Drafts.create(car)
        assertContains(Drafts.lockedReason(r0())!!, "R0 is the stock BIN")
        assertNull(Drafts.lockedReason(draft.binFile))
        val rev = Drafts.finish(car, "First")
        assertEquals("R1 is finished; MxT writes only into the draft.", Drafts.lockedReason(rev.binFile))
        assertNull(Drafts.lockedReason(File(root, "stock.bin")))
    }

    @Test
    fun `the open BIN is repointed only for the car that is open`() {
        val other = projects.addCar("car-b", File(root, "stock.bin"))
        projects.open("car-a")
        BinFilePreferences.setFile(r0())
        val before = BinFilePreferences.file.value
        val draftB = Drafts.create(other)
        assertEquals(before, BinFilePreferences.file.value, "car-b is not open: the open BIN stays")
        assertEquals(draftB.binFile, projects.workingBin("car-b"), "its working BIN is the draft")
        projects.open("car-b")
        Drafts.open(other)
        assertEquals(draftB.binFile, BinFilePreferences.file.value)
    }

    private fun draftDir() = File(car.dir, "draft")

    private var heldDir: HeldDraftDir? = null

    /**
     * #265: the disk state a Finish leaves when its delete of draft/ cannot finish: revision registered, the
     * Finish marker written, the draft's BIN gone, draft.json kept (held). Made by a real `Drafts.finish` whose
     * folder is held from just after the revision is registered; it was a hand-built "no marker" state, which is
     * now what a lost draft looks like. The folder stays held until [releaseLeftover].
     */
    private fun finishedLeftover(bytes: Byte = 5, beforeFinish: () -> Unit = {}): Draft {
        HeldDraftDir.assumeItHolds()
        val draft = Drafts.create(car)
        draft.binFile.writeBytes(ByteArray(256) { bytes })
        beforeFinish()
        val hold = HeldDraftDir(draftDir()).also { heldDir = it }
        val hooked = RepointHook(projects)
        hooked.onRepoint = { assertTrue(draft.binFile.delete()); hold.acquire() }
        Drafts.bind(hooked)
        Drafts.finish(car, "First")
        assertTrue(File(draftDir(), "draft.json").isFile)
        assertFalse(draft.binFile.exists())
        return draft
    }

    private fun releaseLeftover() = heldDir!!.release()

    /** Lets the background retry give up (about a second), then frees the folder: only [Drafts.recover] can remove it now. */
    private fun releaseAfterTheRetryGaveUp() {
        Thread.sleep(1_300)
        releaseLeftover()
    }

    @Test
    fun `a leftover draft json whose BIN is gone and whose revision is registered is no draft and the next create succeeds`() {
        val draft = finishedLeftover()
        assertEquals(DraftState.None, Drafts.stateOf(car))
        assertEquals(WriteTarget.Refused("Create a draft from R1 to write"), Drafts.resolveWriteTarget())
        releaseLeftover()
        val next = Drafts.create(car)
        assertEquals(2, next.number)
        assertEquals(1, next.parent)
        assertContentEquals(ByteArray(256) { 5 }, next.binFile.readBytes())
        assertTrue(draft.binFile != next.binFile)
        assertTrue(File(draftDir(), "draft.json").readText().contains("\"number\": 2"), "the leftover is gone, the new draft took its place")
    }

    @Test
    fun `a leftover whose draft number was passed by an import before finish is still recognised`() {
        // #265: the finish is a real one (it leaves its marker) instead of a hand-written draft.json.
        finishedLeftover { projects.addRevision(car.id, "Imported", 0, File(root, "imported.bin").also { it.writeBytes(ByteArray(256) { 4 }) }) }
        assertEquals(setOf(0, 1, 2), projects.revisions(car.id).map { it.number }.toSet(), "finish registered R2 although draft.json says 1")
        assertEquals(DraftState.None, Drafts.stateOf(car))
        releaseLeftover()
        val next = Drafts.create(car)
        assertEquals(3, next.number)
        assertEquals(2, next.parent)
    }

    @Test
    fun `a draft json whose BIN is gone and that no revision explains stays unreadable and is not deleted`() {
        val draft = Drafts.create(car)
        val json = File(draftDir(), "draft.json")
        val before = json.readText()
        assertTrue(draft.binFile.delete())
        val state = assertIs<DraftState.Unreadable>(Drafts.stateOf(car))
        assertContains(state.reason, "its BIN is missing")
        assertIs<WriteTarget.Refused>(Drafts.resolveWriteTarget())
        assertFailsWith<DraftRefused> { Drafts.create(car) }
        Drafts.recover(car)
        assertEquals(before, json.readText(), "draft.json is untouched")
        assertEquals(1, projects.revisions(car.id).size, "no revision was added")
    }

    private fun closeAfter(delayMs: Long, stream: java.io.Closeable): Thread =
        Thread { Thread.sleep(delayMs); stream.close() }.also { it.start() }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `finish removes draft while a reader holds the draft BIN`() {
        val draft = Drafts.create(car)
        Drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        val reader = java.io.FileInputStream(draft.binFile) // like File.readBytes: no FILE_SHARE_DELETE, so the delete fails while it is open
        val closer = closeAfter(200, reader)
        try {
            Drafts.finish(car, "First")
        } finally {
            closer.join()
        }
        awaitDraftDirGone() // #265: the retry runs off the caller, so the folder goes after finish returns
        assertEquals(2, Drafts.create(car).number)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `finish removes draft while a reader holds draft json`() {
        val draft = Drafts.create(car)
        Drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        val reader = java.io.FileInputStream(File(draftDir(), "draft.json"))
        val closer = closeAfter(200, reader)
        try {
            Drafts.finish(car, "First")
        } finally {
            closer.join()
        }
        awaitDraftDirGone() // #265: the retry runs off the caller, so the folder goes after finish returns
        assertEquals(2, Drafts.create(car).number)
    }

    private fun awaitDraftDirGone() {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (draftDir().exists() && System.nanoTime() < deadline) Thread.sleep(10)
        assertFalse(draftDir().exists(), "the background retry removes draft/ once the reader lets go")
    }

    @Test
    fun `recover and continue remove a leftover draft json whose BIN is gone and whose revision is registered`() {
        finishedLeftover()
        releaseAfterTheRetryGaveUp()
        Drafts.recover(car)
        assertFalse(draftDir().exists(), "recover removes the finished leftover")
        // #265: the second leftover is a real finish of the next draft too.
        finishedLeftover(bytes = 6)
        releaseAfterTheRetryGaveUp()
        assertNull(Drafts.open(car), "a finished leftover is no draft to continue")
        assertFalse(draftDir().exists(), "continue removes the finished leftover")
    }

    @Test
    fun `a BIN-less draft json is not explained by a later revision that has another parent`() {
        Drafts.create(car)
        assertEquals(1, Drafts.finish(car, "First").number)
        val draft = Drafts.create(car)
        assertEquals(1, draft.parent)
        // An import numbered at the draft's number, but started from R0: not what this draft became.
        val imported = projects.addRevision(car.id, "Imported", 0, File(root, "imported.bin").also { it.writeBytes(ByteArray(256) { 4 }) })
        assertEquals(draft.number, imported.number)
        val json = File(draftDir(), "draft.json")
        val before = json.readText()
        assertTrue(draft.binFile.delete())
        val state = assertIs<DraftState.Unreadable>(Drafts.stateOf(car))
        assertContains(state.reason, "its BIN is missing")
        assertFailsWith<DraftRefused> { Drafts.create(car) }
        Drafts.recover(car)
        assertEquals(before, json.readText(), "draft.json is untouched")
    }

    @Test
    fun `finish moves the working BIN and the open BIN to the revision while the draft folder is still whole`() {
        val draft = Drafts.create(car)
        Drafts.open(car)
        var draftWholeAtRepoint: Boolean? = null
        val recording = object : DraftProjects by projects {
            override fun setWorkingBin(carId: String, bin: File) {
                if (bin != draft.binFile) {
                    draftWholeAtRepoint = File(draftDir(), "draft.json").isFile && draft.binFile.isFile
                }
                projects.setWorkingBin(carId, bin)
            }
        }
        Drafts.bind(recording)
        val registered = Drafts.finish(car, "First")
        assertEquals(true, draftWholeAtRepoint, "the working BIN left the draft before draft/ was removed")
        assertEquals(registered.binFile, projects.workingBin(car.id))
        assertEquals(registered.binFile, BinFilePreferences.file.value)
        assertFalse(draftDir().exists())
    }

    /**
     * A store whose next `revisions` call on the thread that armed it runs [finish] (for a real Finish: it
     * registers the revision, then removes `draft/`). That is a Finish landing at that point of `stateOf` or
     * `recover`. The armed call returns the list as it was before [finish] by default, or, with
     * [listAfterFinish], the list read once [finish] is done. Other threads (Drafts' own state flows compute on
     * Dispatchers.Default) never take the armed call.
     */
    private class FinishDuringRevisions(
        private val inner: FakeDraftProjects,
        private val listAfterFinish: Boolean = false,
        private val finish: () -> Unit,
    ) : DraftProjects by inner {
        private val armed = AtomicBoolean(false)
        @Volatile private var armedOn: Thread? = null
        @Volatile var fired = false
            private set

        fun arm() {
            armedOn = Thread.currentThread()
            armed.set(true)
        }

        override fun revisions(carId: String): List<DraftRevision> {
            if (Thread.currentThread() === armedOn && armed.compareAndSet(true, false)) {
                val snapshot = inner.revisions(carId)
                fired = true
                finish()
                return if (listAfterFinish) inner.revisions(carId) else snapshot
            }
            return inner.revisions(carId)
        }
    }

    private fun assertNoneOrTheDraftAsItWas(seen: DraftState, opened: Draft) =
        assertTrue(
            seen == DraftState.None || seen == DraftState.Open(opened),
            "a finish during stateOf must read as no draft or as the draft it was, not: $seen",
        )

    private fun assertSettled() {
        assertEquals(DraftState.None, Drafts.stateOf(car))
        assertEquals(2, Drafts.create(car).number)
    }

    @Test
    fun `stateOf when a finish lands right after the revision read does not turn the draft into another one or unreadable`() {
        Drafts.create(car)
        val opened = assertNotNull(Drafts.open(car))
        val racing = FinishDuringRevisions(projects) { Drafts.finish(car, "First") }
        Drafts.bind(racing)
        racing.arm()
        val seen = Drafts.stateOf(car)
        assertTrue(racing.fired, "the finish never ran inside stateOf, so this proves nothing")
        assertNoneOrTheDraftAsItWas(seen, opened)
        assertSettled()
    }

    @Test
    fun `stateOf when a finish lands inside the revision read and the read returns the list after it is no other draft`() {
        Drafts.create(car)
        val opened = assertNotNull(Drafts.open(car))
        val racing = FinishDuringRevisions(projects, listAfterFinish = true) { Drafts.finish(car, "First") }
        Drafts.bind(racing)
        racing.arm()
        val seen = Drafts.stateOf(car)
        assertTrue(racing.fired, "the finish never ran inside stateOf, so this proves nothing")
        assertNoneOrTheDraftAsItWas(seen, opened)
        assertSettled()
    }

    @Test
    fun `a write target resolved while a finish lands inside stateOf never points at a draft on the removed BIN`() {
        Drafts.create(car)
        val opened = assertNotNull(Drafts.open(car))
        val racing = FinishDuringRevisions(projects, listAfterFinish = true) { Drafts.finish(car, "First") }
        Drafts.bind(racing)
        racing.arm()
        val target = Drafts.resolveWriteTarget()
        assertTrue(racing.fired, "the finish never ran inside resolveWriteTarget, so this proves nothing")
        assertTrue(
            target is WriteTarget.Refused || target == WriteTarget.ToDraft(opened),
            "a write must not be aimed at another draft on a BIN Finish removed, got: $target",
        )
        assertSettled()
    }

    /**
     * #265: a real Finish, which removes draft/ whole (draft.json first). It was a hand-built "revision
     * registered, BIN gone, draft.json kept" state without the Finish marker, which now reads as a lost draft.
     */
    private fun halfFinished(): () -> Unit {
        val draft = Drafts.create(car)
        draft.binFile.writeBytes(ByteArray(256) { 5 })
        return { Drafts.finish(car, "First") }
    }

    @Test
    fun `recover removes the leftover when a finish lands inside its revision read and the read returns the list after it`() {
        val racing = FinishDuringRevisions(projects, listAfterFinish = true, finish = halfFinished())
        Drafts.bind(racing)
        racing.arm()
        Drafts.recover(car)
        assertTrue(racing.fired, "the finish never ran inside recover, so this proves nothing")
        assertFalse(draftDir().exists(), "recover removes the finished leftover")
        assertSettled()
    }

    @Test
    fun `recover removes the leftover when a finish lands right after its revision read`() {
        val racing = FinishDuringRevisions(projects, finish = halfFinished())
        Drafts.bind(racing)
        racing.arm()
        Drafts.recover(car)
        assertTrue(racing.fired, "the finish never ran inside recover, so this proves nothing")
        assertFalse(draftDir().exists(), "recover removes the finished leftover")
        assertSettled()
    }
}
