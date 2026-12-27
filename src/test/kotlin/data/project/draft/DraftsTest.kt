package data.project.draft

import kotlinx.coroutines.flow.MutableStateFlow
import support.FakeDraftProjects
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
    private lateinit var root: File
    private lateinit var projects: FakeDraftProjects
    private lateinit var openBin: MutableStateFlow<File>
    private lateinit var drafts: DraftService
    private lateinit var car: DraftCar
    private val stockBytes = ByteArray(256) { (it * 7 + 3).toByte() }

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("drafts_").toFile()
        val source = File(root, "stock.bin").also { it.writeBytes(stockBytes) }
        projects = FakeDraftProjects(File(root, "cars"))
        openBin = MutableStateFlow(File(""))
        drafts = DraftService(
            initialProjects = projects,
            openBinFlow = openBin,
            onPointOpenBin = { _, bin -> openBin.value = bin },
        )
        car = projects.addCar("car-a", source)
        openBin.value = projects.revisions("car-a").single().binFile
    }

    @AfterTest
    fun tearDown() {
        heldDir?.release()
        drafts.close()
        root.deleteRecursively()
    }

    private fun r0() = projects.revisions(car.id).single { it.number == 0 }.binFile

    @Test
    fun `create copies the latest revision's bytes and names its parent`() {
        val draft = drafts.create(car)
        assertEquals(1, draft.number)
        assertEquals(0, draft.parent)
        assertContentEquals(stockBytes, draft.binFile.readBytes())
        assertEquals(File(File(car.dir, "draft"), "R1.bin"), draft.binFile)
        assertEquals(draft.binFile, projects.workingBin(car.id), "the car's working BIN is the draft")
        assertTrue(File(File(car.dir, "draft"), "draft.json").isFile)
    }

    @Test
    fun `a second create is refused and changes nothing on disk`() {
        val draft = drafts.create(car)
        draft.binFile.appendBytes(byteArrayOf(9))
        val json = File(File(car.dir, "draft"), "draft.json").readText()
        val e = assertFailsWith<DraftRefused> { drafts.create(car) }
        assertContains(e.reason, "Rev. 1 is already the draft")
        assertEquals(stockBytes.size + 1L, draft.binFile.length(), "the draft's own bytes are untouched")
        assertEquals(json, File(File(car.dir, "draft"), "draft.json").readText())
    }

    @Test
    fun `continue returns the same draft and opens its BIN`() {
        val created = drafts.create(car)
        openBin.value = r0()
        val opened = assertNotNull(drafts.open(car))
        assertEquals(created, opened)
        assertEquals(created.binFile, openBin.value)
    }

    @Test
    fun `finish with a blank name is refused and keeps the draft`() {
        drafts.create(car)
        assertFailsWith<DraftRefused> { drafts.finish(car, "   ") }
        assertNotNull(drafts.draftOf(car))
        assertTrue(File(car.dir, "draft").isDirectory)
    }

    @Test
    fun `finish registers the next revision with its name and parent and removes the draft folder`() {
        val draft = drafts.create(car)
        drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        val rev = drafts.finish(car, "Stage 1 tune")
        assertEquals(1, rev.number)
        assertEquals("Stage 1 tune", rev.name)
        assertEquals(0, rev.parent)
        assertContentEquals(ByteArray(256) { 1 }, rev.binFile.readBytes())
        assertNull(drafts.draftOf(car))
        assertFalse(File(car.dir, "draft").exists())
        assertContentEquals(stockBytes, r0().readBytes(), "R0 is untouched")
        assertEquals(rev.binFile, openBin.value, "the open BIN follows the draft into R1")
        assertEquals(rev.binFile, projects.workingBin(car.id), "the car's working BIN follows too")
    }

    @Test
    fun `markFlashed refuses a draft and sets a finished revision on the car`() {
        val draft = drafts.create(car)
        val e = assertFailsWith<DraftRefused> { drafts.markFlashed(car, draft.number) }
        assertContains(e.reason, "finish it")
        assertNull(projects.onTheCar(car.id))
        drafts.finish(car, "First")
        drafts.markFlashed(car, 1, LocalDate.of(2026, 1, 2))
        assertEquals(1, projects.onTheCar(car.id))
        drafts.markFlashed(car, 0)
        assertEquals(0, projects.onTheCar(car.id), "R0 can be on the car")
        assertFailsWith<DraftRefused> { drafts.markFlashed(car, 7) }
    }

    @Test
    fun `the next draft starts from the finished revision's bytes`() {
        val first = drafts.create(car)
        val edited = ByteArray(256) { 5 }
        first.binFile.writeBytes(edited)
        drafts.finish(car, "First")
        drafts.markFlashed(car, 1)
        val next = drafts.create(car)
        assertEquals(2, next.number)
        assertEquals(1, next.parent)
        assertContentEquals(edited, next.binFile.readBytes())
    }

    @Test
    fun `a leftover draft folder whose number is registered is cleaned up`() {
        val draft = drafts.create(car)
        // Crash between registering the revision and removing the folder: register by hand, keep draft/.
        val copy = File(root, "crash.bin").also { draft.binFile.copyTo(it) }
        projects.addRevision(car.id, "Crashed", draft.parent, copy)
        assertNull(drafts.draftOf(car), "a registered number is no draft")
        drafts.recover(car)
        assertFalse(File(car.dir, "draft").exists())
        assertEquals(1, projects.revisions(car.id).count { it.number == 1 })
    }

    @Test
    fun `a leftover draft folder that no revision's bytes match is kept as the draft`() {
        val draft = drafts.create(car)
        draft.binFile.writeBytes(ByteArray(256) { 9 })
        // A revision with the same parent but other bytes is not this draft finished.
        projects.addRevision(car.id, "Other", draft.parent, File(root, "other.bin").also { it.writeBytes(ByteArray(256) { 4 }) })
        drafts.recover(car)
        val kept = assertNotNull(drafts.draftOf(car))
        assertContentEquals(ByteArray(256) { 9 }, kept.binFile.readBytes())
    }

    @Test
    fun `the draft's number is live and finish registers exactly that number`() {
        val draft = drafts.create(car)
        assertEquals(1, draft.number)
        projects.addRevision(car.id, "Imported", 0, File(root, "imported.bin").also { it.writeBytes(ByteArray(256) { 4 }) })
        val live = assertNotNull(drafts.draftOf(car))
        assertEquals(2, live.number, "R1 is taken, so the draft is R2 now")
        assertEquals(2, drafts.finish(car, "After import").number)
    }

    @Test
    fun `a draft json that does not parse is reported and left alone`() {
        drafts.create(car)
        val json = File(File(car.dir, "draft"), "draft.json")
        json.writeText("{ not json")
        assertIs<DraftState.Unreadable>(drafts.stateOf(car))
        val target = drafts.resolveWriteTarget()
        assertIs<WriteTarget.Refused>(target)
        assertContains(target.reason, "can't be read")
        assertFailsWith<DraftRefused> { drafts.create(car) }
        assertEquals("{ not json", json.readText())
        assertTrue(File(File(car.dir, "draft"), "R1.bin").isFile)
    }

    @Test
    fun `an unfinished create without draft json is not a draft and is replaced`() {
        val dir = File(car.dir, "draft").also { it.mkdirs() }
        File(dir, "R1.bin").writeBytes(ByteArray(3))
        assertNull(drafts.draftOf(car))
        val draft = drafts.create(car)
        assertContentEquals(stockBytes, draft.binFile.readBytes())
    }

    @Test
    fun `write target moves from no car to a first write to the draft and the next revision after finish`() {
        projects.close()
        assertEquals(WriteTarget.Refused("Open a car to write"), drafts.resolveWriteTarget())
        projects.open(car.id)
        assertEquals(WriteTarget.ToNewDraft(car.id, 1, 0), drafts.resolveWriteTarget())
        val draft = drafts.create(car)
        assertEquals(WriteTarget.ToDraft(draft), drafts.resolveWriteTarget(), "creating a draft opens it")
        openBin.value = r0()
        assertIs<WriteTarget.Refused>(drafts.resolveWriteTarget(), "the draft exists but its BIN is not the open file")
        drafts.open(car)
        assertEquals(WriteTarget.ToDraft(draft), drafts.resolveWriteTarget())
        drafts.finish(car, "First")
        assertEquals(WriteTarget.ToNewDraft(car.id, 2, 1), drafts.resolveWriteTarget())
    }

    @Test
    fun `the write target follows the open BIN`() {
        val draft = drafts.create(car)
        drafts.open(car)
        openBin.value = r0()
        val target = drafts.resolveWriteTarget()
        assertIs<WriteTarget.Refused>(target)
        assertContains(target.reason, "Rev. ${draft.number}")
    }

    @Test
    fun `a fresh bind over the same folder shows the same draft`() {
        val draft = drafts.create(car)
        val again = FakeDraftProjects(File(root, "cars"))
        // The fake is in-memory; re-register what is on disk the way a real store would reload it.
        again.addCar("car-a", r0())
        val freshService = DraftService(
            initialProjects = again,
            openBinFlow = openBin,
            onPointOpenBin = { _, bin -> openBin.value = bin },
        )
        try {
            val reopened = assertNotNull(freshService.draftOf(again.currentCar.value!!))
            assertEquals(draft.number, reopened.number)
            assertEquals(draft.parent, reopened.parent)
            assertEquals(draft.createdAt, reopened.createdAt)
        } finally {
            freshService.close()
        }
    }

    @Test
    fun `lockedReason names R0 and finished revisions and nothing else`() {
        val draft = drafts.create(car)
        assertContains(drafts.lockedReason(r0())!!, "Rev. 0 is the stock BIN")
        assertNull(drafts.lockedReason(draft.binFile))
        val rev = drafts.finish(car, "First")
        assertEquals("Rev. 1 is finished; MxT writes only into the draft.", drafts.lockedReason(rev.binFile))
        assertNull(drafts.lockedReason(File(root, "stock.bin")))
    }

    @Test
    fun `the open BIN is repointed only for the car that is open`() {
        val other = projects.addCar("car-b", File(root, "stock.bin"))
        projects.open("car-a")
        openBin.value = r0()
        val before = openBin.value
        val draftB = drafts.create(other)
        assertEquals(before, openBin.value, "car-b is not open: the open BIN stays")
        assertEquals(draftB.binFile, projects.workingBin("car-b"), "its working BIN is the draft")
        projects.open("car-b")
        drafts.open(other)
        assertEquals(draftB.binFile, openBin.value)
    }

    private fun draftDir() = File(car.dir, "draft")

    private var heldDir: HeldDraftDir? = null

    /**
     * #265: the disk state a Finish leaves when its delete of draft/ cannot finish: revision registered, the
     * Finish marker written, the draft's BIN gone, draft.json kept (held). Made by a real `DraftService.finish` whose
     * folder is held from just after the revision is registered; it was a hand-built "no marker" state, which is
     * now what a lost draft looks like. The folder stays held until [releaseLeftover].
     */
    private fun finishedLeftover(bytes: Byte = 5, beforeFinish: () -> Unit = {}): Draft {
        HeldDraftDir.assumeItHolds()
        val draft = drafts.create(car)
        draft.binFile.writeBytes(ByteArray(256) { bytes })
        beforeFinish()
        val hold = HeldDraftDir(draftDir()).also { heldDir = it }
        val hooked = RepointHook(projects)
        hooked.onRepoint = { assertTrue(draft.binFile.delete()); hold.acquire() }
        drafts.bind(hooked)
        drafts.finish(car, "First")
        assertTrue(File(draftDir(), "draft.json").isFile)
        assertFalse(draft.binFile.exists())
        return draft
    }

    private fun releaseLeftover() = heldDir!!.release()

    /** Lets the background retry give up (about a second), then frees the folder: only [DraftService.recover] can remove it now. */
    private fun releaseAfterTheRetryGaveUp() {
        Thread.sleep(1_300)
        releaseLeftover()
    }

    @Test
    fun `a leftover draft json whose BIN is gone and whose revision is registered is no draft and the next create succeeds`() {
        val draft = finishedLeftover()
        assertEquals(DraftState.None, drafts.stateOf(car))
        assertEquals(WriteTarget.ToNewDraft(car.id, 2, 1), drafts.resolveWriteTarget())
        releaseLeftover()
        val next = drafts.create(car)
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
        assertEquals(DraftState.None, drafts.stateOf(car))
        releaseLeftover()
        val next = drafts.create(car)
        assertEquals(3, next.number)
        assertEquals(2, next.parent)
    }

    @Test
    fun `a draft json whose BIN is gone and that no revision explains stays unreadable and is not deleted`() {
        val draft = drafts.create(car)
        val json = File(draftDir(), "draft.json")
        val before = json.readText()
        assertTrue(draft.binFile.delete())
        val state = assertIs<DraftState.Unreadable>(drafts.stateOf(car))
        assertContains(state.reason, "its BIN is missing")
        assertIs<WriteTarget.Refused>(drafts.resolveWriteTarget())
        assertFailsWith<DraftRefused> { drafts.create(car) }
        drafts.recover(car)
        assertEquals(before, json.readText(), "draft.json is untouched")
        assertEquals(1, projects.revisions(car.id).size, "no revision was added")
    }

    private fun closeAfter(delayMs: Long, stream: java.io.Closeable): Thread =
        Thread { Thread.sleep(delayMs); stream.close() }.also { it.start() }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `finish removes draft while a reader holds the draft BIN`() {
        val draft = drafts.create(car)
        drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        val reader = java.io.FileInputStream(draft.binFile) // like File.readBytes: no FILE_SHARE_DELETE, so the delete fails while it is open
        val closer = closeAfter(200, reader)
        try {
            drafts.finish(car, "First")
        } finally {
            closer.join()
        }
        awaitDraftDirGone() // #265: the retry runs off the caller, so the folder goes after finish returns
        assertEquals(2, drafts.create(car).number)
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `finish removes draft while a reader holds draft json`() {
        val draft = drafts.create(car)
        drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        val reader = java.io.FileInputStream(File(draftDir(), "draft.json"))
        val closer = closeAfter(200, reader)
        try {
            drafts.finish(car, "First")
        } finally {
            closer.join()
        }
        awaitDraftDirGone() // #265: the retry runs off the caller, so the folder goes after finish returns
        assertEquals(2, drafts.create(car).number)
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
        drafts.recover(car)
        assertFalse(draftDir().exists(), "recover removes the finished leftover")
        // #265: the second leftover is a real finish of the next draft too.
        finishedLeftover(bytes = 6)
        releaseAfterTheRetryGaveUp()
        assertNull(drafts.open(car), "a finished leftover is no draft to continue")
        assertFalse(draftDir().exists(), "continue removes the finished leftover")
    }

    @Test
    fun `a BIN-less draft json is not explained by a later revision that has another parent`() {
        drafts.create(car)
        assertEquals(1, drafts.finish(car, "First").number)
        val draft = drafts.create(car)
        assertEquals(1, draft.parent)
        // An import numbered at the draft's number, but started from R0: not what this draft became.
        val imported = projects.addRevision(car.id, "Imported", 0, File(root, "imported.bin").also { it.writeBytes(ByteArray(256) { 4 }) })
        assertEquals(draft.number, imported.number)
        val json = File(draftDir(), "draft.json")
        val before = json.readText()
        assertTrue(draft.binFile.delete())
        val state = assertIs<DraftState.Unreadable>(drafts.stateOf(car))
        assertContains(state.reason, "its BIN is missing")
        assertFailsWith<DraftRefused> { drafts.create(car) }
        drafts.recover(car)
        assertEquals(before, json.readText(), "draft.json is untouched")
    }

    @Test
    fun `finish moves the working BIN and the open BIN to the revision while the draft folder is still whole`() {
        val draft = drafts.create(car)
        drafts.open(car)
        var draftWholeAtRepoint: Boolean? = null
        val recording = object : DraftProjects by projects {
            override fun setWorkingBin(carId: String, bin: File) {
                if (bin != draft.binFile) {
                    draftWholeAtRepoint = File(draftDir(), "draft.json").isFile && draft.binFile.isFile
                }
                projects.setWorkingBin(carId, bin)
            }
        }
        drafts.bind(recording)
        val registered = drafts.finish(car, "First")
        assertEquals(true, draftWholeAtRepoint, "the working BIN left the draft before draft/ was removed")
        assertEquals(registered.binFile, projects.workingBin(car.id))
        assertEquals(registered.binFile, openBin.value)
        assertFalse(draftDir().exists())
    }

    /**
     * A store whose next `revisions` call on the thread that armed it runs [finish] (for a real Finish: it
     * registers the revision, then removes `draft/`). That is a Finish landing at that point of `stateOf` or
     * `recover`. The armed call returns the list as it was before [finish] by default, or, with
     * [listAfterFinish], the list read once [finish] is done. Other threads (DraftService's own state flows compute on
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
        assertEquals(DraftState.None, drafts.stateOf(car))
        assertEquals(2, drafts.create(car).number)
    }

    @Test
    fun `stateOf when a finish lands right after the revision read does not turn the draft into another one or unreadable`() {
        drafts.create(car)
        val opened = assertNotNull(drafts.open(car))
        val racing = FinishDuringRevisions(projects) { drafts.finish(car, "First") }
        drafts.bind(racing)
        racing.arm()
        val seen = drafts.stateOf(car)
        assertTrue(racing.fired, "the finish never ran inside stateOf, so this proves nothing")
        assertNoneOrTheDraftAsItWas(seen, opened)
        assertSettled()
    }

    @Test
    fun `stateOf when a finish lands inside the revision read and the read returns the list after it is no other draft`() {
        drafts.create(car)
        val opened = assertNotNull(drafts.open(car))
        val racing = FinishDuringRevisions(projects, listAfterFinish = true) { drafts.finish(car, "First") }
        drafts.bind(racing)
        racing.arm()
        val seen = drafts.stateOf(car)
        assertTrue(racing.fired, "the finish never ran inside stateOf, so this proves nothing")
        assertNoneOrTheDraftAsItWas(seen, opened)
        assertSettled()
    }

    @Test
    fun `a write target resolved while a finish lands inside stateOf never points at a draft on the removed BIN`() {
        drafts.create(car)
        val opened = assertNotNull(drafts.open(car))
        val racing = FinishDuringRevisions(projects, listAfterFinish = true) { drafts.finish(car, "First") }
        drafts.bind(racing)
        racing.arm()
        val target = drafts.resolveWriteTarget()
        assertTrue(racing.fired, "the finish never ran inside resolveWriteTarget, so this proves nothing")
        assertTrue(
            target is WriteTarget.Refused || target == WriteTarget.ToDraft(opened) || target == WriteTarget.ToNewDraft(car.id, 2, 1),
            "a write must not be aimed at another draft on a BIN Finish removed, got: $target",
        )
        assertSettled()
    }

    /**
     * #265: a real Finish, which removes draft/ whole (draft.json first). It was a hand-built "revision
     * registered, BIN gone, draft.json kept" state without the Finish marker, which now reads as a lost draft.
     */
    private fun halfFinished(): () -> Unit {
        val draft = drafts.create(car)
        draft.binFile.writeBytes(ByteArray(256) { 5 })
        return { drafts.finish(car, "First") }
    }

    @Test
    fun `recover removes the leftover when a finish lands inside its revision read and the read returns the list after it`() {
        val racing = FinishDuringRevisions(projects, listAfterFinish = true, finish = halfFinished())
        drafts.bind(racing)
        racing.arm()
        drafts.recover(car)
        assertTrue(racing.fired, "the finish never ran inside recover, so this proves nothing")
        assertFalse(draftDir().exists(), "recover removes the finished leftover")
        assertSettled()
    }

    @Test
    fun `recover removes the leftover when a finish lands right after its revision read`() {
        val racing = FinishDuringRevisions(projects, finish = halfFinished())
        drafts.bind(racing)
        racing.arm()
        drafts.recover(car)
        assertTrue(racing.fired, "the finish never ran inside recover, so this proves nothing")
        assertFalse(draftDir().exists(), "recover removes the finished leftover")
        assertSettled()
    }
}
