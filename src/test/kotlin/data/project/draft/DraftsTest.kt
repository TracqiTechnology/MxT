package data.project.draft

import data.preferences.bin.BinFilePreferences
import support.FakeDraftProjects
import support.GlobalTestStateSnapshot
import java.io.File
import java.nio.file.Files
import java.time.Instant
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
        assertEquals(File(File(car.dir, "draft"), r0().name), draft.binFile)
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
    }

    @Test
    fun `markFlashed refuses a draft and sets a finished revision on the car`() {
        val draft = Drafts.create(car)
        val e = assertFailsWith<DraftRefused> { Drafts.markFlashed(car, draft.number) }
        assertContains(e.reason, "finish it")
        assertNull(projects.onTheCar(car.id))
        Drafts.finish(car, "First")
        Drafts.markFlashed(car, 1, Instant.parse("2026-01-02T03:04:05Z"))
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
        projects.addRevision(car.id, draft.number, "Crashed", draft.parent, copy)
        assertNull(Drafts.draftOf(car), "a registered number is no draft")
        Drafts.recover(car)
        assertFalse(File(car.dir, "draft").exists())
        assertEquals(1, projects.revisions(car.id).count { it.number == 1 })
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
        assertTrue(File(File(car.dir, "draft"), r0().name).isFile)
    }

    @Test
    fun `an unfinished create without draft json is not a draft and is replaced`() {
        val dir = File(car.dir, "draft").also { it.mkdirs() }
        File(dir, r0().name).writeBytes(ByteArray(3))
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
}
