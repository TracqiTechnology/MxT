package di

import data.adapter.FileBinWriteGateway
import data.adapter.WriteCommitObservable
import data.logger.MockLoggerProcess
import data.model.EcuPlatform
import data.project.CarContext
import data.project.ProjectStore
import data.project.draft.DraftService
import data.project.draft.DraftState
import data.project.draft.StoreBackedDraftProjects
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.RecordingCoordinator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.screens.fueltrim.FuelTrimViewModel
import support.TestCarFixture
import support.firstWriteCopy
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FirstWriteOnStoreTest {
    @TempDir
    lateinit var tmp: File

    private fun withStock(registered: Boolean = true, test: (TestCarFixture, TestCarFixture.OpenedCar) -> Unit) {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(tmp, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(tmp, "definition.xdf"))
        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf)
            if (registered) fixture.controller.openRevision(0)
            val expected = if (registered) opened.r0Bin else bin
            fixture.awaitCalibrationState { it.mapSource == expected && it.tables.isNotEmpty() }
            fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
            test(fixture, opened)
        }
    }

    private fun krkte(value: Double) = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))

    @Test
    fun `first write publishes the next revision and keeps stock bytes`() = withStock { fixture, opened ->
        val stock = requireNotNull(opened.r0Bin)
        val before = ProjectStore.sha256(stock)
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        val writer = fixture.binWriter
        val commitCount = writer.commitCount.value

        // KRKTE, 0x1C2BC, u16 little-endian, 0.000111 ms/% per count. 0.0666 ms/% is 600 (0x0258).
        assertEquals(BinWriteOutcome.Success, writer.writeToDraft(definition, krkte(0.0666)))
        val draft = assertIs<WriteTarget.ToDraft>(writer.resolveWriteTarget()).draft
        assertEquals(1, draft.number)
        assertEquals(0, draft.parent)
        assertEquals(draft.binFile.absolutePath, fixture.openCar?.workingBin)
        assertTrue(File(draft.binFile.parentFile, "draft.json").isFile)
        assertContentEquals(byteArrayOf(0x58, 0x02), draft.binFile.readBytes().copyOfRange(0x1c2bc, 0x1c2be))
        assertEquals(before, ProjectStore.sha256(stock))
        assertFalse(stock.canWrite())
        assertEquals(commitCount + 1, writer.commitCount.value)
    }

    @Test
    fun `a picked BIN matching stock offers the first write and stays unchanged`() =
        withStock(registered = false) { fixture, opened ->
            val stock = requireNotNull(opened.r0Bin)
            val picked = fixture.controller.openBinFlow.value
            assertTrue(picked.canonicalFile != stock.canonicalFile)
            val before = stock.readBytes()
            val writer = fixture.binWriter
            val asked = assertIs<WriteTarget.ToNewDraft>(writer.resolveWriteTarget())
            val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first

            assertEquals(BinWriteOutcome.Success, writer.writeToDraft(definition, krkte(0.0666), asked))
            val draft = assertIs<WriteTarget.ToDraft>(writer.resolveWriteTarget()).draft
            assertEquals(1 to 0, draft.number to draft.parent)
            assertEquals(draft.binFile, fixture.controller.openBinFlow.value)
            assertContentEquals(before, stock.readBytes())
            assertContentEquals(before, picked.readBytes())
            assertContentEquals(byteArrayOf(0x58, 0x02), draft.binFile.readBytes().copyOfRange(0x1c2bc, 0x1c2be))
        }

    @Test
    fun `a picked BIN changed after asking refuses the write and the next target`() =
        withStock(registered = false) { fixture, opened ->
            val stock = requireNotNull(opened.r0Bin)
            val picked = fixture.controller.openBinFlow.value
            val writer = fixture.binWriter
            val asked = assertIs<WriteTarget.ToNewDraft>(writer.resolveWriteTarget())
            val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
            val before = stock.readBytes()
            val changed = before.copyOf().apply { this[100] = (this[100].toInt() xor 1).toByte() }
            val previousModified = picked.lastModified()
            picked.writeBytes(changed)
            java.nio.file.Files.setLastModifiedTime(picked.toPath(), java.nio.file.attribute.FileTime.fromMillis(previousModified + 2_000))

            val reason = "Create a draft from Rev. 0 to write"
            assertEquals(WriteTarget.Refused(reason), writer.resolveWriteTarget())
            assertEquals(BinWriteOutcome.Error(reason), writer.writeToDraft(definition, krkte(0.0666), asked))
            assertEquals(picked, fixture.controller.openBinFlow.value)
            assertFalse(File(fixture.store.carDir(opened.car.id), "draft").exists())
            assertContentEquals(before, stock.readBytes())
            assertContentEquals(changed, picked.readBytes())
        }

    @Test
    fun `refused first write leaves stock open and the next write uses revision one`() = withStock { fixture, opened ->
        val stock = requireNotNull(opened.r0Bin)
        val before = ProjectStore.sha256(stock)
        val writer = fixture.binWriter
        val asked = writer.resolveWriteTarget()
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first

        val error = assertIs<BinWriteOutcome.Error>(writer.writeToDraft(definition, krkte(100.0)))
        assertTrue(error.message.startsWith("Refusing to write 'KRKTE'"), error.message)
        val draftDir = File(fixture.store.carDir(opened.car.id), "draft")
        assertFalse(File(draftDir, "draft.json").exists())
        assertFalse(File(draftDir, "R1.bin").exists())
        assertEquals(stock.absolutePath, fixture.openCar?.workingBin)
        assertEquals(asked, writer.resolveWriteTarget())
        assertEquals(before, ProjectStore.sha256(stock))

        assertEquals(BinWriteOutcome.Success, writer.writeToDraft(definition, krkte(0.0666)))
        assertEquals(1, assertIs<WriteTarget.ToDraft>(writer.resolveWriteTarget()).draft.number)
    }

    @Test
    fun `two writes asked about the same new revision commit once`() = withStock { fixture, opened ->
        val writer = fixture.binWriter
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        val stock = requireNotNull(opened.r0Bin)
        val before = ProjectStore.sha256(stock)
        val asked = writer.resolveWriteTarget()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf(0.0666, 0.0777).map { value ->
                executor.submit<BinWriteOutcome> {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    writer.writeToDraft(definition, krkte(value), asked = asked)
                }
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS))
            start.countDown()
            val outcomes = attempts.map { it.get(15, TimeUnit.SECONDS) }
            assertEquals(1, outcomes.count { it == BinWriteOutcome.Success })
            assertEquals(1, outcomes.count { it == BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED) })
            assertEquals(1L, writer.commitCount.value)
            val draft = assertIs<WriteTarget.ToDraft>(writer.resolveWriteTarget()).draft
            val winningBytes = if (outcomes.first() == BinWriteOutcome.Success) byteArrayOf(0x58, 0x02)
                else byteArrayOf(0xBC.toByte(), 0x02) // 700 counts
            assertContentEquals(winningBytes, draft.binFile.readBytes().copyOfRange(0x1c2bc, 0x1c2be))
            assertEquals(before, ProjectStore.sha256(stock))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `a confirmation asked about a new revision cannot join a manually opened draft`() = withStock { fixture, _ ->
        val writer = fixture.binWriter
        val asked = assertIs<WriteTarget.ToNewDraft>(writer.resolveWriteTarget())
        writer.prepareNewDraft(asked)
        assertEquals(DraftState.None, fixture.drafts.state.value)
        val draft = fixture.openDraft()
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        val before = ProjectStore.sha256(draft.binFile)

        assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), writer.writeToDraft(definition, krkte(0.0666), asked))
        assertEquals(before, ProjectStore.sha256(draft.binFile))
        assertEquals(0L, writer.commitCount.value)
    }

    @Test
    fun `a confirmation asked about another parent leaves both registered revisions untouched`() = withStock { fixture, opened ->
        val car = requireNotNull(fixture.drafts.car.value)
        fixture.openDraft()
        fixture.drafts.finish(car, "Previous tune")
        val writer = fixture.binWriter
        val asked = writer.resolveWriteTarget()
        val r0 = requireNotNull(opened.r0Bin)
        val r1 = fixture.store.revisionBin(car.id, 1)
        val hashes = listOf(ProjectStore.sha256(r0), ProjectStore.sha256(r1))
        fixture.controller.openRevision(0)
        fixture.awaitCalibrationState { it.mapSource == r0 && it.tables.isNotEmpty() }
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first

        assertEquals(BinWriteOutcome.Error(WriteTarget.DRAFT_CHANGED), writer.writeToDraft(definition, krkte(0.0666), asked))
        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
        assertEquals(hashes, listOf(ProjectStore.sha256(r0), ProjectStore.sha256(r1)))
    }

    /** The BIN a first write copied and nobody confirmed. */
    private fun stageOf(fixture: TestCarFixture, carId: String) =
        firstWriteCopy(fixture.store.carDir(carId))

    private fun TestCarFixture.askAndSayNo() {
        binWriter.prepareNewDraft(assertIs<WriteTarget.ToNewDraft>(binWriter.resolveWriteTarget()))
        assertEquals(DraftState.None, drafts.state.value)
    }

    @Test
    fun `a No leaves a copy of its own name that closing the car removes`() = withStock { fixture, opened ->
        val stage = stageOf(fixture, opened.car.id)
        fixture.askAndSayNo()
        assertContentEquals(requireNotNull(opened.r0Bin).readBytes(), stage.readBytes())
        assertEquals(listOf(stage.name), stage.parentFile.list()?.toList())

        fixture.controller.closeCar()
        assertFalse(stage.parentFile.exists())
    }

    @Test
    fun `switching the car removes the copy a No left in the first one`() = withStock { fixture, opened ->
        fixture.askAndSayNo()
        val stage = stageOf(fixture, opened.car.id)
        assertTrue(stage.isFile)

        fixture.openCar(family = EcuPlatform.ME7, bin = requireNotNull(opened.r0Bin), carName = "Second car")
        assertFalse(stage.parentFile.exists())
    }

    @Test
    fun `the next start removes the copy a No left in any car`() {
        val root = File(tmp, "store")
        val stages = mutableListOf<File>()
        TestCarFixture.unconfined(root, deleteRootOnClose = false).use { fixture ->
            val bin = File("example/me7/bin/8D0907551M-0002.bin")
            for (name in listOf("First car", "Second car")) {
                val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, carName = name)
                fixture.controller.openRevision(0)
                fixture.askAndSayNo()
                stages += stageOf(fixture, opened.car.id)
            }
            // As a session leaves it that ended with the first car open and the question unanswered.
            stages.last().copyTo(stages.first())
        }
        assertTrue(stages.all { it.isFile })

        TestCarFixture.unconfined(root, deleteRootOnClose = false).use { restarted ->
            restarted.controller.startup()
            assertEquals(listOf(false, false), stages.map { it.parentFile.exists() })
        }
    }

    @Test
    fun `a copy left from another parent is not written into`() = withStock { fixture, opened ->
        val car = requireNotNull(fixture.drafts.car.value)
        val stage = stageOf(fixture, opened.car.id)
        val stock = requireNotNull(opened.r0Bin)
        fixture.askAndSayNo()
        // Rev. 1 is written, finished and open: the next question is about Rev. 2 from Rev. 1.
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, krkte(0.0666)))
        fixture.drafts.finish(car, "Injectors")
        stage.parentFile.mkdirs()
        stock.copyTo(stage)
        val parent = fixture.store.revisionBin(car.id, 1).readBytes()

        fixture.askAndSayNo()
        assertContentEquals(parent, stage.readBytes())
        fixture.controller.closeCar()
        assertFalse(stage.parentFile.exists())
        assertContentEquals(parent, fixture.store.revisionBin(car.id, 1).readBytes())
    }

    @Test
    fun `a draft that lost its json stays through a No, a close and the next start`() {
        val root = File(tmp, "store")
        val lostBytes = byteArrayOf(9, 8, 7)
        lateinit var lost: File
        TestCarFixture.unconfined(root, deleteRootOnClose = false).use { fixture ->
            val bin = File("example/me7/bin/8D0907551M-0002.bin")
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin)
            fixture.controller.openRevision(0)
            val stage = stageOf(fixture, opened.car.id)
            lost = File(stage.parentFile, "R1.bin").apply { parentFile.mkdirs(); writeBytes(lostBytes) }

            fixture.askAndSayNo()
            assertTrue(stage.isFile)
            assertContentEquals(lostBytes, lost.readBytes(), "asking replaces nothing")
            fixture.controller.closeCar()
            assertFalse(stage.exists())
            assertContentEquals(lostBytes, lost.readBytes())
        }
        TestCarFixture.unconfined(root, deleteRootOnClose = false).use { restarted ->
            restarted.controller.startup()
            assertContentEquals(lostBytes, lost.readBytes())
        }
    }

    /** As a crash leaves it: the revision is registered and marked finished, and the draft's folder was not removed. */
    @Test
    fun `what a finished draft left behind does not refuse the next first write`() = withStock { fixture, _ ->
        val car = requireNotNull(fixture.drafts.car.value)
        val folder = File(car.dir, "draft")
        val draft = fixture.openDraft()
        draft.binFile.writeBytes(draft.binFile.readBytes().also { it[100] = (it[100] + 1).toByte() })
        val left = listOf("draft.json", "R1.bin").associateWith { File(folder, it).readBytes() }
        fixture.drafts.finish(car, "First")
        folder.mkdirs()
        left.forEach { (name, bytes) -> File(folder, name).writeBytes(bytes) }
        File(folder, "finished").writeText("1")
        fixture.awaitCalibrationState { it.mapSource == fixture.store.revisionBin(car.id, 1) && it.tables.isNotEmpty() }

        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        fixture.askAndSayNo()
        assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, krkte(0.0666)))
        assertEquals(2, assertIs<WriteTarget.ToDraft>(fixture.binWriter.resolveWriteTarget()).draft.number)
    }

    @Test
    fun `a write that is confirmed is announced for the draft's own file`() = withStock { fixture, _ ->
        val announced = mutableListOf<File>()
        val listen: (FileBinWriteGateway.WriteCommitStamp) -> Unit = { announced += it.file }
        val writer = fixture.binWriter
        (writer as WriteCommitObservable).addWriteCommitListener(listen)
        try {
            val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
            fixture.askAndSayNo()
            assertEquals(BinWriteOutcome.Success, writer.writeToDraft(definition, krkte(0.0666)))
        } finally {
            writer.removeWriteCommitListener(listen)
        }
        val draft = assertIs<WriteTarget.ToDraft>(writer.resolveWriteTarget()).draft
        assertEquals("R1.bin", draft.binFile.name)
        assertEquals(listOf(draft.binFile.absoluteFile), announced)
        assertEquals(setOf("R1.bin", "draft.json"), draft.binFile.parentFile.list()?.toSet())
    }

    @Test
    fun `a crash before confirmation cannot make an orphan BIN the parent of the next write`() =
        withStock { fixture, opened ->
            val stock = requireNotNull(opened.r0Bin)
            val parent = stock.readBytes()
            val car = requireNotNull(fixture.drafts.car.value)
            val asked = assertIs<WriteTarget.ToNewDraft>(fixture.binWriter.resolveWriteTarget())
            fixture.binWriter.prepareNewDraft(asked)
            val copy = stageOf(fixture, car.id)
            assertContentEquals(parent, copy.readBytes())
            copy.writeBytes(ByteArray(parent.size))
            val orphan = File(copy.parentFile, "R1.bin").apply { writeBytes(ByteArray(parent.size)) }
            assertFalse(File(orphan.parentFile, "draft.json").isFile)

            val projects = StoreBackedDraftProjects(fixture.store, MutableStateFlow(opened.car.id))
            val bin = MutableStateFlow(stock)
            try {
                DraftService(projects, bin, onPointOpenBin = { _, file -> bin.value = file }).use { reopened ->
                    val target = assertIs<WriteTarget.ToNewDraft>(reopened.resolveWriteTarget())
                    reopened.writeIntoNewDraft(target) { staged ->
                        assertContentEquals(parent, staged.readBytes())
                    }
                    assertEquals(1, reopened.draftOf(car)?.number)
                    assertEquals(orphan, bin.value)
                    assertContentEquals(parent, stock.readBytes())
                }
            } finally {
                projects.close()
            }
        }

    @Test
    fun `a failed copy and a failed batch leave no draft and the next batch reuses the number`() =
        withStock { fixture, opened ->
            val stock = requireNotNull(opened.r0Bin)
            val parent = stock.readBytes()
            val car = requireNotNull(fixture.drafts.car.value)
            val projects = StoreBackedDraftProjects(fixture.store, MutableStateFlow(opened.car.id))
            val bin = MutableStateFlow(stock)
            var copies = 0
            try {
                DraftService(projects, bin, onPointOpenBin = { _, file -> bin.value = file }, copyBin = { source, dest ->
                    copies++
                    ProjectStore.copyVerified(source, dest)
                    if (copies == 1) error("Copy interrupted")
                }).use { drafts ->
                    val asked = assertIs<WriteTarget.ToNewDraft>(drafts.resolveWriteTarget())
                    drafts.prepareNewDraft(asked)
                    val error = assertFailsWith<data.project.draft.DraftRefused> {
                        drafts.writeIntoNewDraft(asked) { error("Copy failure must prevent the write") }
                    }
                    assertTrue(error.reason.contains("Copy interrupted"))
                    assertEquals(1, copies)
                    assertFalse(File(car.dir, "draft").exists())

                    drafts.prepareNewDraft(asked)
                    val copy = stageOf(fixture, car.id)
                    assertContentEquals(parent, copy.readBytes())
                    assertFailsWith<IllegalStateException> {
                        drafts.writeIntoNewDraft(asked) { staged ->
                            staged.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
                            error("Write interrupted")
                        }
                    }
                    assertEquals(2, copies, "The writer uses the copy made at the click")
                    assertFalse(copy.parentFile.exists())
                    assertNull(drafts.draftOf(car))
                    assertEquals(stock, bin.value)
                    assertEquals(asked, drafts.resolveWriteTarget())

                    drafts.writeIntoNewDraft(asked) { staged -> assertContentEquals(parent, staged.readBytes()) }
                    assertEquals(1, drafts.draftOf(car)?.number)
                    assertEquals(3, copies)
                    assertContentEquals(parent, stock.readBytes())
                }
            } finally {
                projects.close()
            }
        }

    @Test
    fun `a first write whose draft cannot be recorded leaves no draft and the next write is still Rev 1`() =
        withStock { fixture, opened ->
            val stock = requireNotNull(opened.r0Bin)
            val original = stock.readBytes()
            val writer = fixture.binWriter
            val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
            val draftDir = File(fixture.store.carDir(opened.car.id), "draft")
            val commits = writer.commitCount.value
            val asked = assertIs<WriteTarget.ToNewDraft>(writer.resolveWriteTarget())
            writer.prepareNewDraft(asked)

            val mover = ProjectStore.atomicMover
            val outcome = try {
                ProjectStore.atomicMover = { from, to ->
                    if (to == File(draftDir, "draft.json").toPath()) throw IOException("disk full")
                    mover(from, to)
                }
                writer.writeToDraft(definition, krkte(0.0666), asked)
            } finally {
                ProjectStore.atomicMover = mover
            }

            val error = assertIs<BinWriteOutcome.Error>(outcome)
            assertTrue("Could not create the draft: disk full" in error.message, error.message)
            assertEquals(commits, writer.commitCount.value)
            assertEquals(stock.absolutePath, fixture.openCar?.workingBin)
            assertFalse(draftDir.exists(), "left behind: ${draftDir.list()?.toList()}")
            assertContentEquals(original, stock.readBytes())

            val next = assertIs<WriteTarget.ToNewDraft>(writer.resolveWriteTarget())
            assertEquals(1, next.number)
            assertEquals(BinWriteOutcome.Success, writer.writeToDraft(definition, krkte(0.0666), next))
            assertEquals(1, assertIs<WriteTarget.ToDraft>(writer.resolveWriteTarget()).draft.number)
        }

    @Test
    fun `the first write leaves the recording assigned to the revision on the car`() =
        withStock { fixture, opened ->
            fixture.controller.markRevisionOnTheCar(0)
            val logger = MockLoggerProcess(replayDelayMs = 25, holdAfterSamples = 5)
            val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
            runBlocking {
                try {
                    logger.connectWithFile(File("example/me7/logs/me7/log_typical_20201016_211141.csv"))
                    val watch = fixture.recorder.watch(logger, opened.car)
                    watch.begin(opened.car)
                    val recorded = async(start = CoroutineStart.UNDISPATCHED) { logger.samples.first() }
                    logger.startLogging()
                    withTimeout(10_000) { watch.phase.first { it == RecordingCoordinator.Phase.RECORDING } }
                    withTimeout(10_000) { recorded.await() }
                    assertEquals(0, watch.target.value?.revision)
                    assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(definition, krkte(0.0666)))
                    assertEquals(0, watch.target.value?.revision)
                    assertNull(fixture.recorder.stopAndSaveAll())
                    assertEquals(1, fixture.logLibrary.list(opened.car.id, 0).size)
                    assertEquals(1, assertIs<WriteTarget.ToDraft>(fixture.binWriter.resolveWriteTarget()).draft.number)
                } finally {
                    logger.disconnect()
                }
            }
        }

    @Test
    @RequiresPrivateTestData
    fun `Fuel Trim writes its correction into a new draft from stock`() {
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
            .copyTo(File(tmp, "404e_stock.bin"))
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
            .copyTo(File(tmp, "404e.xdf"))
        val log = PrivateTestData.file("example/med17/logs/2026-03-22_18.13.11_log.csv")

        TestCarFixture.unconfined(File(tmp, "store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin,
                xdf = xdf,
                profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
            )
            val stock = requireNotNull(opened.r0Bin)
            val before = stock.readBytes()
            fixture.controller.openRevision(0)
            fixture.awaitCalibrationState { it.mapSource == stock && it.tables.isNotEmpty() }
            val context = CarContext.forCar(requireNotNull(fixture.openCar))
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "fuel-trim-first-write")
            val vm = scope.get<FuelTrimViewModel> { parametersOf(context) }
            try {
                vm.syncToolContext(
                    carId = opened.car.id,
                    logSignature = "404e-e5-r0",
                    logFiles = listOf(log),
                    logRevisions = setOf(0),
                    hasLogs = true,
                    writeTarget = fixture.binWriter.resolveWriteTarget(),
                )
                vm.loadFiles(listOf(log))
                vm.updateTrimThresholdText("1.0")
                assertTrue(vm.applySettingsFromInputs())
                assertIs<WriteTarget.ToNewDraft>(vm.uiState.value.writeTarget)
                vm.executeBulkApply()
                assertIs<BinWriteOutcome.Success>(vm.uiState.value.writeOutcome)
                val draft = assertIs<WriteTarget.ToDraft>(fixture.binWriter.resolveWriteTarget()).draft
                assertEquals(0, draft.parent)
                assertEquals(1, draft.number)
                assertTrue(!before.contentEquals(draft.binFile.readBytes()))
                assertContentEquals(before, stock.readBytes())
            } finally {
                vm.close()
                scope.close()
            }
        }
    }

    @Test
    fun `discard restores the parent and preserves registered revision bytes`() = withStock { fixture, opened ->
        val stock = requireNotNull(opened.r0Bin)
        val before = ProjectStore.sha256(stock)
        val definition = requireNotNull(fixture.findMap(CalibrationMapSlot.KRKTE)).first
        val writer = fixture.binWriter
        val asked = writer.resolveWriteTarget()
        assertEquals(BinWriteOutcome.Success, writer.writeToDraft(definition, krkte(0.0666)))
        val car = requireNotNull(fixture.drafts.car.value)
        val draft = requireNotNull(fixture.drafts.discard(car))

        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
        assertFalse(draft.binFile.exists())
        assertEquals(stock.absolutePath, fixture.openCar?.workingBin)
        assertEquals(before, ProjectStore.sha256(stock))
        assertFalse(stock.canWrite())
        assertEquals(asked, writer.resolveWriteTarget())
    }
}
