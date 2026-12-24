package data.project.draft

import kotlinx.coroutines.flow.MutableStateFlow
import support.FakeDraftProjects
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * #265 part 1: Finish and Create never wait on the calling thread for a draft folder that cannot be deleted
 * yet, and the retry that runs off-thread never touches a draft created after it was asked to clean up.
 */
class DraftCleanupTest {
    private lateinit var root: File
    private lateinit var projects: FakeDraftProjects
    private lateinit var hooked: RepointHook
    private lateinit var openBin: MutableStateFlow<File>
    private lateinit var drafts: DraftService
    private lateinit var car: DraftCar
    private lateinit var hold: HeldDraftDir
    private val stockBytes = ByteArray(256) { (it * 7 + 3).toByte() }

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("draft_cleanup_").toFile()
        val source = File(root, "stock.bin").also { it.writeBytes(stockBytes) }
        projects = FakeDraftProjects(File(root, "cars"))
        hooked = RepointHook(projects)
        openBin = MutableStateFlow(File(""))
        drafts = DraftService(
            initialProjects = hooked,
            openBinFlow = openBin,
            onPointOpenBin = { _, bin -> openBin.value = bin },
        )
        car = projects.addCar("car-a", source)
        openBin.value = projects.revisions("car-a").single().binFile
        hold = HeldDraftDir(draftDir())
    }

    @AfterTest
    fun tearDown() {
        hold.release()
        drafts.close()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun draftDir() = File(car.dir, "draft")

    private fun until(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("gave up after $timeoutMs ms waiting for $what")
            Thread.sleep(10)
        }
    }

    /** Finish R1 (bytes 1) with `draft/` held from just after the revision is registered. */
    private fun finishWhileHeld(): DraftRevision {
        val draft = drafts.create(car)
        drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        hooked.onRepoint = { hold.acquire() }
        return drafts.finish(car, "First")
    }

    @Test
    fun `finish does not wait for a folder that cannot be deleted yet, and the folder goes once it is free`() {
        HeldDraftDir.assumeItHolds()
        val startedAt = System.nanoTime()
        val rev = finishWhileHeld()
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue(tookMs < 300, "finish blocked its caller for $tookMs ms on a held draft folder")

        assertEquals(1, rev.number)
        assertContentEquals(ByteArray(256) { 1 }, rev.binFile.readBytes())
        assertEquals(DraftState.None, drafts.stateOf(car), "R1 is registered: the held folder is no draft")
        assertEquals(WriteTarget.Refused("Create a draft from Rev. 1 to write"), drafts.resolveWriteTarget())
        assertTrue(draftDir().exists(), "the folder is held, so it is still there")

        val before = drafts.version.value
        Thread.sleep(300)
        hold.release()
        until(3_000, "the background clean-up to remove draft/") { !draftDir().exists() }
        until(1_000, "the view version to advance") { drafts.version.value > before }
    }

    @Test
    fun `create does not wait for a held leftover either, loses nothing, and works once the folder is free`() {
        HeldDraftDir.assumeItHolds()
        finishWhileHeld()

        val startedAt = System.nanoTime()
        val outcome = runCatching { drafts.create(car) }
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        assertTrue(tookMs < 300, "create blocked its caller for $tookMs ms on a held leftover")
        assertIs<DraftRefused>(outcome.exceptionOrNull(), "the held leftover is not replaced under the holder")

        val revisions = projects.revisions(car.id).associateBy { it.number }
        assertEquals(setOf(0, 1), revisions.keys, "no revision was added or lost")
        assertContentEquals(ByteArray(256) { 1 }, revisions.getValue(1).binFile.readBytes())
        assertContentEquals(stockBytes, revisions.getValue(0).binFile.readBytes())

        hold.release()
        var next: Draft? = null
        until(3_000, "create to succeed once the folder is free") {
            next = runCatching { drafts.create(car) }.getOrNull()
            next != null
        }
        assertEquals(2, next!!.number)
        assertEquals(1, next!!.parent)
        assertContentEquals(ByteArray(256) { 1 }, next!!.binFile.readBytes())
    }

    @Test
    fun `a clean-up retry that is still pending never deletes a draft created after it`() {
        HeldDraftDir.assumeItHolds()
        finishWhileHeld()
        hold.release()
        // Straight away: the retry for R1's folder is still running while R2 is created in its place.
        var next: Draft? = null
        until(3_000, "create to succeed once the folder is free") {
            next = runCatching { drafts.create(car) }.getOrNull()
            next != null
        }
        val created = next!!
        val json = File(draftDir(), "draft.json").readText()
        Thread.sleep(1_500) // past the retry's whole budget
        assertEquals(json, File(draftDir(), "draft.json").readText(), "R2's draft.json is intact")
        assertContentEquals(ByteArray(256) { 1 }, File(draftDir(), "R2.bin").readBytes(), "R2's BIN is intact")
        assertEquals(DraftState.Open(created), drafts.stateOf(car))
    }

    @Test
    fun `a finished leftover whose BIN is gone reads as no draft and is removed without a word`() {
        HeldDraftDir.assumeItHolds()
        val draft = drafts.create(car)
        drafts.open(car)
        draft.binFile.writeBytes(ByteArray(256) { 1 })
        hooked.onRepoint = { assertTrue(draft.binFile.delete()); hold.acquire() }
        drafts.finish(car, "First")
        assertTrue(File(draftDir(), "draft.json").isFile, "the held folder keeps draft.json")
        assertFalse(draft.binFile.exists())

        assertEquals(DraftState.None, drafts.stateOf(car))
        assertEquals(WriteTarget.Refused("Create a draft from Rev. 1 to write"), drafts.resolveWriteTarget())

        Thread.sleep(1_300) // the background retry has given up; the leftover waits for recover
        hold.release()
        drafts.recover(car)
        assertFalse(draftDir().exists())
        assertEquals(DraftState.None, drafts.stateOf(car))
        assertEquals(WriteTarget.Refused("Create a draft from Rev. 1 to write"), drafts.resolveWriteTarget())
    }
}
